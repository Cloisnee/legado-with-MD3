package io.legado.app.help.readaloud.analysis

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.MalformedJsonException
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.nio.ByteBuffer

internal enum class CardFailure(val label: String, val violation: Boolean = false) {
    NO_MODEL("等待严格答题卡模型验证"),
    STALE("输入或配置已变更"),
    SHAPE("答题卡结构不符", true),
    EVIDENCE("归属或证据不符"),
    NOT_SSE("接口未返回 SSE", true),
    SSE("流式协议不符", true),
    INCOMPLETE("流未正常结束"),
    LENGTH("输出达到上限"),
    REFUSAL("模型拒答"),
    STREAM_ERROR("流内错误"),
    HTTP("HTTP 请求失败"),
    AUTH("鉴权失败"),
    UNSUPPORTED_SCHEMA("接口不支持严格 JSON Schema"),
    RATE_LIMIT("429 限流"),
    NETWORK("网络中断"),
    TIMEOUT("请求超时"),
    PUBLICATION("章节提交失败"),
}

internal val nonChapterFailures = setOf(CardFailure.NO_MODEL, CardFailure.STALE, CardFailure.AUTH,
    CardFailure.RATE_LIMIT, CardFailure.UNSUPPORTED_SCHEMA, CardFailure.PUBLICATION)

internal fun isUnsupportedSchema(errorBody: String): Boolean {
    val text = errorBody.lowercase(java.util.Locale.ROOT)
    return ("response_format" in text || "json_schema" in text || "response format" in text) &&
        listOf("not supported", "does not support", "unsupported", "unknown parameter", "不支持").any { it in text }
}

/** 错误码可记录，解析器异常原文和服务端错误体不能进入朗读日志。 */
internal class CardRejected(val reason: CardFailure, val issue: String = "") : IOException(reason.name)
internal fun requireCard(condition: Boolean, reason: CardFailure = CardFailure.SHAPE, issue: String = "") {
    if (!condition) throw CardRejected(reason, issue)
}

/** 发卷和收卷使用同一组字段声明。读取后才交给业务层，没有补字段或类型强制转换。 */
internal sealed class CardShape {
    abstract fun schema(defs: MutableMap<String, JSONObject>): JSONObject
    abstract fun read(reader: JsonReader, budget: CardValueBudget): Any

    /** 分支覆写既可以是内联 Text，也可以是 $ref 复用的 Shared(Text)。 */
    open fun acceptsText(value: String): Boolean = false

    class Fields(val fields: Map<String, CardShape>, val countAnswers: Boolean = false) : CardShape() {
        override fun schema(defs: MutableMap<String, JSONObject>): JSONObject = objectSchema(
            fields.mapValues { it.value.schema(defs) },
        )

        override fun read(reader: JsonReader, budget: CardValueBudget): JSONObject {
            requireCard(reader.peek() == JsonToken.BEGIN_OBJECT)
            reader.beginObject()
            budget.use(2)
            val result = JSONObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                val field = fields[name] ?: throw CardRejected(CardFailure.SHAPE)
                requireCard(!result.has(name))
                budget.use(name.length + 4)
                result.put(name, field.read(reader, budget))
                if (countAnswers) budget.fieldRead()
            }
            reader.endObject()
            requireCard(result.length() == fields.size)
            return result
        }
    }

    class Items(private val item: CardShape) : CardShape() {
        override fun schema(defs: MutableMap<String, JSONObject>) = JSONObject()
            .put("type", "array").put("items", item.schema(defs))

        override fun read(reader: JsonReader, budget: CardValueBudget): JSONArray {
            requireCard(reader.peek() == JsonToken.BEGIN_ARRAY)
            reader.beginArray()
            budget.use(2)
            val result = JSONArray()
            while (reader.hasNext()) {
                budget.use(1)
                result.put(item.read(reader, budget))
            }
            reader.endArray()
            return result
        }
    }

    class Text(values: Collection<String> = emptyList(), private val maxLength: Int = 160) : CardShape() {
        private val choices = values.toSet()

        override fun schema(defs: MutableMap<String, JSONObject>) = JSONObject().put("type", "string").apply {
            if (choices.isNotEmpty()) put("enum", JSONArray(choices)) else put("minLength", 1)
        }

        override fun read(reader: JsonReader, budget: CardValueBudget): String {
            requireCard(reader.peek() == JsonToken.STRING)
            val value = reader.nextString()
            budget.use(value.toByteArray(Charsets.UTF_8).size + 2)
            requireCard(if (choices.isEmpty()) value.isNotEmpty() else value in choices)
            requireCard(accepts(value), CardFailure.EVIDENCE, "text-value")
            return value
        }

        fun accepts(value: String): Boolean = value.isNotBlank() && value.length <= maxLength &&
            value.none(Char::isISOControl) && (choices.isEmpty() || value in choices)

        override fun acceptsText(value: String): Boolean = accepts(value)
    }

    /** The outer array is strict; complete but malformed leaves are handled by ObservationCard. */
    class LooseItems(private val declared: (MutableMap<String, JSONObject>) -> JSONObject) : CardShape() {
        override fun schema(defs: MutableMap<String, JSONObject>) = JSONObject()
            .put("type", "array").put("items", declared(defs))

        override fun read(reader: JsonReader, budget: CardValueBudget): JSONArray {
            requireCard(reader.peek() == JsonToken.BEGIN_ARRAY)
            reader.beginArray()
            budget.use(2)
            val result = JSONArray()
            while (reader.hasNext()) {
                budget.use(1)
                val value = readLoose(reader, budget)
                result.put(value)
            }
            reader.endArray()
            return result
        }
    }

    class Shared(private val name: String, private val field: CardShape) : CardShape() {
        override fun schema(defs: MutableMap<String, JSONObject>): JSONObject {
            if (name !in defs) defs[name] = field.schema(defs)
            return JSONObject().put("\$ref", "#/\$defs/$name")
        }

        override fun read(reader: JsonReader, budget: CardValueBudget) = field.read(reader, budget)
        override fun acceptsText(value: String): Boolean = field.acceptsText(value)
    }

    companion object {
        private fun objectSchema(properties: Map<String, JSONObject>) = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject(properties))
            .put("required", JSONArray(properties.keys))
            .put("additionalProperties", false)

        fun schema(chapters: Map<String, Fields>): JSONObject {
            val defs = linkedMapOf<String, JSONObject>()
            return objectSchema(chapters.mapValues { it.value.schema(defs) }).apply {
                if (defs.isNotEmpty()) put("\$defs", JSONObject(defs))
            }
        }
    }
}

private fun readLoose(reader: JsonReader, budget: CardValueBudget): Any = when (reader.peek()) {
    JsonToken.BEGIN_OBJECT -> JSONObject().apply {
        reader.beginObject()
        budget.use(2)
        while (reader.hasNext()) {
            val name = reader.nextName()
            requireCard(!has(name), CardFailure.SHAPE)
            budget.use(name.length + 4)
            put(name, readLoose(reader, budget))
        }
        reader.endObject()
    }
    JsonToken.BEGIN_ARRAY -> JSONArray().apply {
        reader.beginArray()
        budget.use(2)
        while (reader.hasNext()) {
            budget.use(1)
            put(readLoose(reader, budget))
        }
        reader.endArray()
    }
    JsonToken.STRING -> reader.nextString().also { budget.use(it.toByteArray(Charsets.UTF_8).size + 2) }
    JsonToken.NUMBER -> reader.nextString().let {
        budget.use(it.length)
        it.toLongOrNull() ?: it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: JSONObject.NULL
    }
    JsonToken.BOOLEAN -> reader.nextBoolean()
    JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
    else -> throw CardRejected(CardFailure.SHAPE)
}

internal class CardValueBudget(private var remaining: Int, val fieldRead: () -> Unit) {
    fun use(bytes: Int) {
        remaining -= bytes
        requireCard(remaining >= 0, CardFailure.LENGTH)
    }
}

/** JsonReader reads forward across SSE events and resolves JSON syntax and escapes once. */
internal class AnswerCardStream(
    private val chapters: Map<String, CardShape.Fields>,
) {
    var fieldsRead = 0
        private set
    var chaptersRead = 0
        private set
    var rejectedChapter: String? = null
        private set

    fun read(body: Reader, onChapter: (String, JSONObject) -> Unit) {
        var single: Pair<String, JSONObject>? = null
        try {
            strictJsonReader(body).use { json ->
                requireCard(json.peek() == JsonToken.BEGIN_OBJECT)
                json.beginObject()
                val seen = HashSet<String>()
                while (json.hasNext()) {
                    val key = json.nextName()
                    val shape = chapters[key] ?: throw CardRejected(CardFailure.SHAPE)
                    requireCard(seen.add(key))
                    rejectedChapter = key
                    val chapter = shape.read(json, CardValueBudget(CHAPTER_DECODE_BYTES) { fieldsRead++ })
                    rejectedChapter = null
                    chaptersRead++
                    if (chapters.size == 1) single = key to chapter else onChapter(key, chapter)
                }
                json.endObject()
                requireCard(json.peek() == JsonToken.END_DOCUMENT && seen.size == chapters.size)
            }
        } catch (_: MalformedJsonException) {
            throw CardRejected(CardFailure.SHAPE)
        } catch (_: EOFException) {
            throw CardRejected(CardFailure.INCOMPLETE)
        } catch (_: IllegalStateException) {
            throw CardRejected(CardFailure.SHAPE)
        }
        // The SSE Reader returns EOF only after a successful stop and [DONE].
        single?.let { (key, chapter) -> onChapter(key, chapter) }
    }

    private companion object {
        /** 单章解码缓冲上限：只防恶意死流 OOM，正常大章远低于此值。 */
        const val CHAPTER_DECODE_BYTES = 16 * 1024 * 1024
    }
}

private fun strictJsonReader(source: Reader) = JsonReader(source).apply {
    strictness = Strictness.STRICT
    nestingLimit = 16
}

/** One OpenAI-compatible SSE event at a time. Only choices[0].delta.content is a body source. */
internal class CardSseBody(response: Response) : Reader() {
    private val source: BufferedSource = response.body.source()
    private var wireBytes = RESPONSE_BODY_BYTES
    private var bodyBytes = RESPONSE_BODY_BYTES
    private var delta = ""
    private var position = 0
    private var done = false
    private var stopped = false
    private var first = true
    private var skipLf = false
    var finish = ""
        private set
    var inputTokens: Int? = null
        private set
    var outputTokens: Int? = null
        private set
    var errorStatus: Int? = null
        private set
    var contentSeen = false
        private set

    init {
        val type = response.body.contentType()
        requireCard(type?.type == "text" && type.subtype == "event-stream", CardFailure.NOT_SSE)
    }

    override fun read(cbuf: CharArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (position == delta.length) {
            if (done) return -1
            delta = nextEvent()
            position = 0
        }
        val count = minOf(len, delta.length - position)
        delta.toCharArray(cbuf, off, position, position + count)
        position += count
        return count
    }

    private fun nextEvent(): String {
        val data = StringBuilder()
        var event = ""
        while (true) {
            var line = readLine()
            if (first) {
                first = false
                line = line.removePrefix("\uFEFF")
            }
            if (line.isEmpty()) {
                if (data.isEmpty()) {
                    if (event == "error") throw CardRejected(CardFailure.STREAM_ERROR)
                    event = ""
                    continue
                }
                break
            }
            if (line.startsWith(':')) continue
            val field = line.substringBefore(':')
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (field) {
                "event" -> event = value
                "data" -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(value)
                    requireCard(data.length <= MAX_FRAME_BYTES, CardFailure.SSE)
                }
                "id", "retry" -> Unit
                else -> requireCard(false, CardFailure.SSE)
            }
        }
        if (event != "error" && data.toString().trim() == "[DONE]") {
            requireCard(stopped, CardFailure.INCOMPLETE)
            done = true
            return ""
        }
        val chunk = try {
            strictJsonReader(StringReader(data.toString())).use { json ->
                val obj = readEnvelope(json) as? JSONObject ?: throw CardRejected(CardFailure.SSE)
                requireCard(json.peek() == JsonToken.END_DOCUMENT, CardFailure.SSE)
                obj
            }
        } catch (_: MalformedJsonException) {
            throw CardRejected(if (event == "error") rateLimitOr(CardFailure.STREAM_ERROR, data.toString()) else CardFailure.SSE)
        } catch (_: EOFException) {
            throw CardRejected(if (event == "error") rateLimitOr(CardFailure.STREAM_ERROR, data.toString()) else CardFailure.SSE)
        }
        val baseResponse = chunk.optJSONObject("base_resp")
        if (event == "error" || !chunk.isNull("error") || (baseResponse?.optInt("status_code") ?: 0) != 0) {
            val error = chunk.optJSONObject("error") ?: baseResponse ?: chunk
            errorStatus = sequenceOf("code", "status", "status_code")
                .map { error.optString(it).toIntOrNull() }.firstOrNull { it != null && it in 400..599 }
            val failure = when (errorStatus) {
                401, 403 -> CardFailure.AUTH
                429 -> CardFailure.RATE_LIMIT
                else -> if (errorStatus in setOf(400, 422) && isUnsupportedSchema(data.toString())) {
                    CardFailure.UNSUPPORTED_SCHEMA
                } else rateLimitOr(CardFailure.STREAM_ERROR, data.toString())
            }
            throw CardRejected(failure)
        }
        chunk.optJSONObject("usage")?.let { usage ->
            inputTokens = (usage.opt("prompt_tokens") as? Number)?.toInt()?.takeIf { it >= 0 }
            outputTokens = (usage.opt("completion_tokens") as? Number)?.toInt()?.takeIf { it >= 0 }
        }
        val choices = chunk.optJSONArray("choices") ?: throw CardRejected(CardFailure.SSE)
        if (choices.length() == 0) return ""
        requireCard(choices.length() == 1, CardFailure.SSE)
        val choice = choices.optJSONObject(0) ?: throw CardRejected(CardFailure.SSE)
        requireCard(!choice.has("index") || (choice.opt("index") as? Number)?.toDouble() == 0.0, CardFailure.SSE)
        if (!choice.isNull("message")) {
            // Some gateways include an empty message record on every delta. Only one field may carry body text.
            val message = choice.optJSONObject("message") ?: throw CardRejected(CardFailure.SSE)
            requireCard(message.keys().asSequence().all { key ->
                message.isNull(key) || message.opt(key) == "" ||
                    key == "role" && message.opt(key) == "assistant"
            }, CardFailure.SSE)
        }
        val part = choice.optJSONObject("delta") ?: throw CardRejected(CardFailure.SSE)
        requireCard(part.isNull("tool_calls") && part.isNull("function_call") && part.isNull("function_calls"), CardFailure.SSE)
        requireCard(part.isNull("refusal") || part.opt("refusal") == "", CardFailure.REFUSAL)
        val reason = if (choice.isNull("finish_reason")) null else choice.opt("finish_reason")
        if (stopped) {
            requireCard(chunk.optJSONObject("usage") != null && part.length() == 0 && reason == null, CardFailure.SSE)
            return ""
        }
        if (reason != null) {
            when (reason) {
                "stop" -> { finish = "stop"; stopped = true }
                "length" -> { finish = "length"; throw CardRejected(CardFailure.LENGTH) }
                "content_filter" -> { finish = "content_filter"; throw CardRejected(CardFailure.REFUSAL) }
                else -> { finish = "unexpected"; throw CardRejected(CardFailure.SSE) }
            }
        }
        if (part.isNull("content")) return ""
        val text = part.opt("content") as? String ?: throw CardRejected(CardFailure.SSE)
        contentSeen = contentSeen || text.isNotEmpty()
        // Three bytes per UTF-16 unit is a safe upper bound even if a surrogate pair crosses deltas.
        bodyBytes -= text.length * 3
        requireCard(bodyBytes >= 0, CardFailure.LENGTH)
        return text
    }

    private fun readLine(): String {
        if (skipLf && source.request(1) && source.buffer[0] == '\n'.code.toByte()) source.skip(1)
        var from = 0L
        val count: Long
        while (true) {
            requireCard(source.request(from + 1), CardFailure.INCOMPLETE)
            val buffer = source.buffer
            val end = minOf(buffer.size, MAX_FRAME_BYTES + 1)
            val cr = buffer.indexOf('\r'.code.toByte(), from, end)
            val lf = buffer.indexOf('\n'.code.toByte(), from, end)
            val next = if (cr < 0) lf else if (lf < 0) cr else minOf(cr, lf)
            if (next >= 0) { count = next; break }
            requireCard(end <= MAX_FRAME_BYTES, CardFailure.SSE)
            from = end
        }
        wireBytes -= count + 1
        requireCard(wireBytes >= 0, CardFailure.LENGTH)
        val bytes = source.readByteArray(count)
        skipLf = source.readByte() == '\r'.code.toByte()
        return try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw CardRejected(CardFailure.SSE)
        }
    }

    override fun close() = Unit // Response.use owns the connection.

    private companion object {
        /** 单行 SSE 帧上限与整次响应正文上限：仅防恶意死流 OOM。 */
        const val MAX_FRAME_BYTES = 1024L * 1024L
        const val RESPONSE_BODY_BYTES = 64L * 1024L * 1024L

        fun rateLimitOr(fallback: CardFailure, data: String): CardFailure {
            val text = data.lowercase()
            return if ("rate_limit" in text || "rate limit" in text || "resource_exhausted" in text ||
                "too many requests" in text || Regex(""""(?:code|status|status_code)"\s*:\s*"?429\b""").containsMatchIn(text)
            ) CardFailure.RATE_LIMIT else fallback
        }

        fun readEnvelope(json: JsonReader): Any = when (json.peek()) {
            JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                json.beginObject()
                while (json.hasNext()) {
                    val key = json.nextName()
                    requireCard(!has(key), CardFailure.SSE)
                    put(key, readEnvelope(json))
                }
                json.endObject()
            }
            JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                json.beginArray()
                while (json.hasNext()) put(readEnvelope(json))
                json.endArray()
            }
            JsonToken.STRING -> json.nextString()
            JsonToken.BOOLEAN -> json.nextBoolean()
            JsonToken.NUMBER -> json.nextString().let { it.toLongOrNull() ?: it.toDoubleOrNull() ?: JSONObject.NULL }
            JsonToken.NULL -> { json.nextNull(); JSONObject.NULL }
            else -> throw CardRejected(CardFailure.SSE)
        }
    }
}
