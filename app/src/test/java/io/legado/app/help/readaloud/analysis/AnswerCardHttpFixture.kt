package io.legado.app.help.readaloud.analysis

import com.sun.net.httpserver.HttpExchange
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.AiProvider
import org.json.JSONArray
import org.json.JSONObject

/** Translates only historical fixed replies. The real client still sends and validates the new protocol. */
object AnswerCardHttpFixture {
    private val request = ThreadLocal<JSONObject>()
    private val chapter = Regex("""^=== ch=(\d+) ===(?: \[c\d+])?$""")
    private val paragraph = Regex("""^\[p(\d+)] (.*)$""")
    private val unitInline = Regex("""\[(p\d+u\d+) □]""")
    private val speechInline = Regex("""\[s(\d+) □]""")

    fun approve(models: AiModelRepository, provider: AiProvider, vararg entries: AiModelEntry) {
        entries.forEach { model ->
            val route = requireNotNull(AnswerCardModels.route(AiSpeechClient.ModelRef(model, provider)))
            models.answerCards.verify(route, true)
        }
    }

    fun schema(request: JSONObject): JSONObject? = request.optJSONObject("response_format")
        ?.getJSONObject("json_schema")?.getJSONObject("schema")

    fun isSelection(request: JSONObject) = schema(request)?.optJSONObject("\$defs")?.has("flag") == true

    fun isLines(request: JSONObject): Boolean = schema(request)?.optJSONObject("\$defs")
        ?.keys()?.asSequence()?.any { it.startsWith("line_c") } == true

    fun isObservation(request: JSONObject): Boolean = schema(request)?.optJSONObject("properties")?.let { props ->
        props.optJSONObject(props.keys().asSequence().firstOrNull().orEmpty())?.optJSONObject("properties")?.has("facts")
    } == true

    fun chapters(request: JSONObject): List<Int> = schema(request)?.getJSONArray("required")?.let { keys ->
        (0 until keys.length()).map { keys.getString(it).removePrefix("c").toInt() }
    }.orEmpty()

    fun prompt(request: JSONObject) = request.getJSONArray("messages").getJSONObject(1).getString("content")

    fun <T> withRequest(value: JSONObject, block: () -> T): T {
        request.set(value)
        try { return block() } finally { request.remove() }
    }

    fun selection(value: JSONObject): String {
        val result = JSONObject()
        var row: JSONObject? = null
        for (line in prompt(value).lineSequence()) {
            chapter.matchEntire(line)?.let { tag -> row = JSONObject().also { result.put("c${tag.groupValues[1]}", it) } }
            val body = paragraph.matchEntire(line)?.groupValues?.get(2) ?: continue
            val markers = unitInline.findAll(body).toList()
            for ((i, marker) in markers.withIndex()) {
                val start = marker.range.last + 1
                val end = markers.getOrNull(i + 1)?.range?.first ?: body.length
                val span = QuoteSpeechRules.quoteSpans(body.substring(start, end))
                row?.put(marker.groupValues[1], if (span.isNotEmpty()) "T" else "F")
            }
        }
        return result.toString()
    }

    fun compatContent(value: JSONObject, payload: String): String = when {
        isSelection(value) -> selection(value)
        isLines(value) -> if (runCatching { JSONObject(payload) }.getOrNull()?.let { root ->
            root.keys().asSequence().any { root.optJSONObject(it)?.has("lines") == true }
        } == true) payload else lineReply(value, listOf(payload))
        isObservation(value) -> observationReply(value, payload)
        else -> payload
    }

    fun reply(exchange: HttpExchange, payload: String, finish: String = "stop") {
        val value = checkNotNull(request.get())
        if (schema(value) == null) {
            val bytes = JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
                JSONObject().put("content", payload)))).toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        } else sse(exchange, when {
            isSelection(value) -> payload
            else -> compatContent(value, payload)
        }, finish)
    }

    fun sse(exchange: HttpExchange, content: String, finish: String = "stop") {
        val bytes = (event(content) + end(finish)).toByteArray()
        exchange.responseHeaders.set("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    fun prefix(payload: String): String = compatContent(checkNotNull(request.get()), payload).dropLast(1) + ","

    fun event(delta: String): String = "data: ${JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0)
        .put("delta", JSONObject().put("content", delta))))}\n\n"
    fun end(reason: String = "stop") = "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"$reason\"}]}\n\ndata: [DONE]\n\n"

    private data class Person(val name: String, val info: JSONObject)
    private data class LegacyChapter(val answers: Map<Int, Pair<String, String>>, val mentions: List<Person>,
        val people: Map<String, Person>, val proofs: List<JSONObject>) {
        fun refs() = buildMap {
            answers.toSortedMap().forEach { (seq, pair) ->
                if (pair.first !in setOf("N", "U")) putIfAbsent(pair.first, "s$seq")
            }
            mentions.forEachIndexed { n, person -> put(person.info.optString("key"), "M${n + 1}") }
        }
    }

    private fun legacyRows(request: JSONObject, raw: String): Map<Int, LegacyChapter> {
        val objects = raw.lineSequence().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.toList()
        val all = runCatching { JSONObject(raw) }.getOrNull()
        val keyed = all?.keys()?.asSequence()?.mapNotNull { key ->
            key.removePrefix("c").toIntOrNull()?.let { ch -> all.optJSONObject(key)?.let { ch to it } }
        }?.toList().orEmpty()
        val rows = keyed.ifEmpty {
            val parsed = objects.filter { it.has("seqmap") }
            if (parsed.isNotEmpty()) parsed.mapNotNull { row ->
                (row.optInt("ch").takeIf { it > 0 } ?: chapters(request).singleOrNull())?.let { it to row }
            } else listOfNotNull(
                all?.takeIf { it.has("seqmap") || it.has("speakers") || it.has("people") }
                    ?.let { row ->
                        (row.optInt("ch").takeIf { it > 0 } ?: chapters(request).singleOrNull())?.let { it to row }
                    },
            )
        }
        return rows.associate { (ch, row) ->
            val speakers = row.optJSONArray("people")?.objects().orEmpty() + row.optJSONArray("speakers")?.objects().orEmpty()
            val locals = row.optJSONObject("localSpeakers")
            val people = speakers.associate { it.getString("key") to Person(it.getString("name"), it) } +
                locals?.keys()?.asSequence()?.associateWith { locals.getJSONObject(it).let { obj -> Person(obj.getString("name"), obj) } }.orEmpty()
            val answers = row.optJSONObject("answers")
            val seqmap = row.optJSONObject("seqmap")
            val reply = if (answers != null) answers.keys().asSequence().mapNotNull { key ->
                key.removePrefix("s").toIntOrNull()?.let { seq ->
                    val answer = answers.getJSONObject(key)
                    seq to (answer.getString("ref") to answer.optString("name"))
                }
            }.toMap() else seqmap?.keys()?.asSequence()?.associate { key ->
                val ref = seqmap.getString(key)
                key.toInt() to (ref to people[ref]?.name.orEmpty())
            }.orEmpty()
            val mentions = row.optJSONArray("mentions")?.objects().orEmpty().map { Person(it.getString("name"), it) }
            ch to LegacyChapter(reply, mentions, people, row.optJSONArray("evidence")?.objects().orEmpty())
        }
    }

    /** Builds an actual 1B answer with independent chapter-local refs. No fake batching keys. */
    fun lineReply(value: JSONObject, replies: List<String>, emotion: (Int) -> String = { "平静" },
        selectName: ((String) -> String)? = null, useBodyFor: Set<Int> = emptySet()): String {
        val rows = replies.map { legacyRows(value, it) }
        val output = JSONObject()
        for (ch in chapters(value)) {
            val legacy = if (ch in useBodyFor) null else rows.firstNotNullOfOrNull { it[ch] }
            val refs = legacy?.refs().orEmpty()
            val paragraphs = promptParagraphs(value, ch)
            val lines = JSONObject()
            val byName = HashMap<String, String>()
            for ((p, text) in paragraphs) {
                val matches = speechInline.findAll(text).toList()
                for ((i, slot) in matches.withIndex()) {
                    val seq = slot.groupValues[1].toInt()
                    val prior = text.substring(matches.getOrNull(i - 1)?.range?.last?.plus(1) ?: 0, slot.range.first)
                        .substringAfterLast('”').substringAfterLast('」').trimEnd(' ', ':', '：')
                    val fixed = legacy?.answers?.get(seq)
                    val guess = Regex("[\u3400-\u9fff]{1,7}(?=说$|问$|喊$|开口$)").find(prior.substringAfterLast('。').substringAfterLast('，'))?.value
                    val name = when (fixed?.first) {
                        "N" -> "旁白"
                        "U" -> "待辨"
                        else -> fixed?.second?.takeIf(String::isNotBlank)
                            ?: selectName?.invoke(text) ?: guess ?: "待辨"
                    }
                    val ref = when (name) {
                        "旁白" -> "N"
                        "待辨" -> "U"
                        else -> fixed?.let { refs[it.first] } ?: byName.getOrPut(name) { "s$seq" }
                    }
                    lines.put("s$seq", JSONObject().put("ref", ref).put("name", name)
                        .put("emotion", if (ref == "N") "平静" else emotion(seq))
                        .put("instruction", "自然朗读").put("at", if (ref == "U") "none" else p))
                }
            }
            output.put("c$ch", JSONObject().put("lines", lines))
        }
        return output.toString()
    }

    /** Preserve old evidence/mention content but never forge a main-text coordinate for a boundary quote. */
    private fun cueName(prior: String): String? {
        val cue = prior.substringAfterLast('。').substringAfterLast('，').trimStart()
        return Regex("^([\\u3400-\\u9fff]{1,12}?)(?:推开门|推门|低声|抬头)?(?:说|问|喊|开口|道)$")
            .matchEntire(cue)?.groupValues?.get(1)
    }

    fun emptyObservations(request: JSONObject): String = JSONObject().apply {
        chapters(request).forEach { ch -> put("c$ch", JSONObject().put("mentions", JSONArray()).put("facts", JSONArray())) }
    }.toString()

    fun body(request: JSONObject): String = chapters(request).joinToString("\n") { ch ->
        "=== ch=$ch ===\n" + promptParagraphs(request, ch).values.joinToString("\n")
    }

    fun changeFirstEmotion(raw: String, ch: Int, value: String): String = JSONObject(raw).apply {
        getJSONObject("c$ch").getJSONObject("lines").getJSONObject("s1").put("emotion", value)
    }.toString()

    fun observationReply(value: JSONObject, payload: String): String {
        val raw = runCatching { JSONObject(payload) }.getOrNull()
        // 新格式观察卡（cN + mentions/facts）必须原样交给生产解析器：
        // 缺 facts 属于坏卡，不能按旧行格式补成空数组冒充通过。
        if (raw != null && raw.keys().asSequence().any { key ->
                if (!key.startsWith("c")) return@any false
                val card = raw.optJSONObject(key) ?: return@any false
                (card.has("facts") || card.has("mentions")) &&
                    !card.has("people") && !card.has("answers") && !card.has("evidence")
            }) return payload
        val rows = legacyRows(value, payload)
        if (rows.isEmpty()) return payload
        val result = JSONObject()
        rows.filterKeys { it in chapters(value) }.forEach { (ch, row) ->
            val refs = row.refs()
            val paras = promptParagraphs(value, ch)
            val mentions = JSONArray()
            row.mentions.forEachIndexed { n, who ->
                val found = paras.entries.firstOrNull { who.name in it.value }
                val p = found?.key ?: "p1"
                mentions.put(JSONObject().put("key", "M${n + 1}").put("surface", who.name).put("at", p)
                    .put("quote", found?.value?.substringBefore('。')?.takeIf { who.name in it } ?: who.name))
            }
            val facts = JSONArray()
            row.proofs.forEach proofs@{ proof ->
                val sub = refs[proof.optString("subject")] ?: return@proofs
                val quote = proof.optString("quote")
                val at = proof.optString("at").ifBlank { "p${proof.optInt("p", 1).coerceAtLeast(1)}" }
                val other = proof.optString("object")
                val kind = when (val type = proof.optString("type")) {
                    "CONTRADICTION" -> "NOT_SAME"
                    "ATTRIBUTE" -> "EVENT"
                    else -> type
                }
                val target = if (kind in setOf("ALIAS_EQUAL", "NOT_SAME")) row.people[other]?.name ?: other else other
                val targetRef = refs[other] ?: "none"
                val payloadAt = if (proof.optInt("ch", ch) != ch) "outside" else at
                facts.put(JSONObject().put("sub", sub).put("kind", kind).put("value", target.ifBlank { "状态" })
                    .put("other", targetRef).put("mode", if ("我叫" in quote || "我是" in quote) "SELF_REPORT" else "NARRATION")
                    .put("polarity", if (kind == "NOT_SAME") "DENY" else "AFFIRM")
                    .put("anchors", JSONArray().put(JSONObject().put("at", payloadAt).put("quote", quote))))
            }
            row.people.forEach { (key, who) ->
                val sub = refs[key] ?: return@forEach
                val role = who.info.optString("roleType", who.info.optString("roletype"))
                val at = paras.entries.firstOrNull { who.name in it.value }?.key ?: return@forEach
                if (role in setOf("路人", "特殊")) facts.put(JSONObject().put("sub", sub).put("kind", "CAST_CLASS")
                    .put("value", role).put("other", "none").put("mode", "NARRATION").put("polarity", "AFFIRM")
                    .put("anchors", JSONArray().put(JSONObject().put("at", at).put("quote", who.name))))
            }
            result.put("c$ch", JSONObject().put("mentions", mentions).put("facts", facts))
        }
        return result.toString()
    }

    private fun promptParagraphs(value: JSONObject, chapter: Int): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var current = 0
        for (line in prompt(value).lineSequence()) {
            chapterKey.matchEntire(line)?.let { current = it.groupValues[1].toInt() }
            if (line.startsWith("【后续·")) current = 0
            val row = paragraph.matchEntire(line) ?: continue
            if (current == chapter) out["p${row.groupValues[1]}"] = row.groupValues[2]
        }
        return out
    }

    private val chapterKey = Regex("""^\[c(\d+)]$""")
    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
}
