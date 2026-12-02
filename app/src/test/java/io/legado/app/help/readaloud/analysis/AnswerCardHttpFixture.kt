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
    private val anchor = Regex("""^\[((?:prev|next)p\d+) 来源章=(\d+) 段=(\d+)] (.*)$""")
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

    fun reply(exchange: HttpExchange, payload: String, finish: String = "stop") {
        val value = checkNotNull(request.get())
        val shape = schema(value)
        if (shape == null) {
            val bytes = JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
                JSONObject().put("content", payload)))).toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        } else {
            val content = if (isSelection(value)) payload else attribution(value, payload)
            val bytes = (event(content) + end(finish)).toByteArray()
            exchange.responseHeaders.set("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    fun prefix(payload: String): String = attribution(checkNotNull(request.get()), payload).dropLast(1) + ","
    fun event(delta: String): String = "data: ${JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0)
        .put("delta", JSONObject().put("content", delta))))}\n\n"
    fun end(reason: String = "stop") = "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"$reason\"}]}\n\ndata: [DONE]\n\n"

    private data class TextAt(val key: String, val chapter: Int, val para: Int, val text: String)

    fun attribution(value: JSONObject, payload: String): String {
        val root = runCatching { JSONObject(payload) }.getOrNull()
        if (root != null && root.keys().asSequence().all { it.matches(Regex("c[0-9]+")) } && root.length() > 0) return payload
        val requested = chapters(value)
        if (requested.isEmpty()) return payload
        val lines = if (root?.has("seqmap") == true) listOf(root.put("ch", requested.single())) else {
            payload.lineSequence().mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }.toList()
        }
        val rows = lines.filter { it.has("seqmap") }
        if (rows.isEmpty()) return payload // Includes deliberate malformed replies.
        val entities = lines.firstOrNull { it.optString("type") == "entities" }?.optJSONArray("entities")
            ?.objects()?.associateBy { it.getString("bkey") }.orEmpty()
        val keysUsed = rows.flatMap { row -> row.getJSONObject("seqmap").let { map -> map.keys().asSequence().map(map::getString).toList() } }
            .filter { it != "N" }.distinct()
        val allowed = schema(value)!!.getJSONObject("\$defs").getJSONObject("person").getJSONObject("properties")
            .getJSONObject("key").getJSONArray("enum")
        val free = (0 until allowed.length()).map(allowed::getString).toMutableList()
        val keyMap = keysUsed.filter { it in free }.associateWith { free.remove(it); it }.toMutableMap()
        keysUsed.filterNot(keyMap::containsKey).zip(free).forEach { (old, new) -> keyMap[old] = new }
        val textByChapter = HashMap<Int, MutableMap<Int, TextAt>>()
        val paragraphText = linkedMapOf<Pair<Int, Int>, String>()
        val context = ArrayList<TextAt>()
        var ch = requested.first()
        for (line in prompt(value).lineSequence()) {
            chapter.matchEntire(line)?.let { ch = it.groupValues[1].toInt() }
            anchor.matchEntire(line)?.let { context.add(TextAt(it.groupValues[1], it.groupValues[2].toInt(),
                it.groupValues[3].toInt(), it.groupValues[4])) }
            val m = paragraph.matchEntire(line) ?: continue
            val p = m.groupValues[1].toInt()
            val body = m.groupValues[2]
            paragraphText[ch to p] = body
            val markers = speechInline.findAll(body).toList()
            for ((i, marker) in markers.withIndex()) {
                val start = marker.range.last + 1
                val end = markers.getOrNull(i + 1)?.range?.first ?: body.length
                textByChapter.getOrPut(ch) { HashMap() }[marker.groupValues[1].toInt()] =
                    TextAt("p$p", ch, p, body.substring(start, end).trim())
            }
        }
        val result = JSONObject()
        for (row in rows) {
            val display = row.getInt("ch")
            val local = row.optJSONObject("localSpeakers")
            val single = row.optJSONArray("speakers")?.objects()?.associateBy { it.getString("key") }.orEmpty()
            val seq = row.getJSONObject("seqmap")
            val people = JSONArray()
            val mentions = JSONArray()
            val names = HashMap<String, String>()
            val localKeys = (seq.keys().asSequence().map(seq::getString).toSet() - "N")
            for (key in localKeys) {
                val person = local?.optJSONObject(key) ?: single[key] ?: continue
                val model = entities[key] ?: person
                val updated = personCard(keyMap[key] ?: key, person, model)
                names[key] = updated.getString("name")
                people.put(updated)
            }
            row.optJSONArray("mentions")?.objects()?.forEach { person ->
                val key = person.getString("key")
                val updated = personCard(key, person, person)
                names[key] = updated.getString("name")
                mentions.put(updated)
            }
            val evidence = JSONArray()
            row.optJSONArray("evidence")?.objects()?.forEach { proof ->
                val quote = proof.getString("quote")
                val origin = proof.optInt("ch", display)
                val p = proof.optInt("p", 0)
                val at = if (origin != display) {
                    context.firstOrNull { it.chapter == origin && (p == 0 || it.para == p) && quote in it.text }?.key
                        ?: context.firstOrNull()?.key ?: "p1"
                } else {
                    val found = paragraphText.entries.firstOrNull { (place, text) ->
                        place.first == display && (p == 0 || p == place.second) && quote in text
                    }
                    "p${found?.key?.second ?: p.takeIf { it > 0 } ?: 1}"
                }
                val subject = proof.getString("subject")
                val other = proof.optString("object")
                evidence.put(JSONObject().put("type", proof.getString("type")).put("subject", keyMap[subject] ?: subject)
                    .put("object", keyMap[other] ?: other.ifBlank { "状态" })
                    .put("detail", proof.optString("relation").ifBlank { proof.optString("state").ifBlank { "身份" } })
                    .put("at", at).put("quote", quote))
            }
            val answers = JSONObject()
            seq.keys().forEach { number ->
                val line = textByChapter[display]?.get(number.toInt())
                val key = seq.getString(number)
                answers.put("s$number", JSONObject().put("name", if (key == "N") "旁白" else names[key] ?: "无效人物")
                    .put("ref", keyMap[key] ?: key).put("basis", if (key == "N") "narrator" else "context")
                    .put("at", line?.key ?: "p1").put("quote", line?.text ?: "无效引文"))
            }
            result.put("c$display", JSONObject().put("answers", answers).put("people", people)
                .put("mentions", mentions).put("evidence", evidence))
        }
        return result.toString()
    }

    private fun personCard(key: String, local: JSONObject, fallback: JSONObject) = JSONObject()
        .put("key", key).put("name", local.getString("name"))
        .put("aliases", local.optJSONArray("aliases") ?: JSONArray())
        .put("roleType", local.optString("roletype").ifBlank { fallback.optString("roletype", "核心") })
        .put("gender", fallback.optString("gender", "男"))
        .put("age", fallback.optString("age", "男青年"))
        .put("genderSource", fallback.optString("genderSource", "default"))
        .put("ageSource", fallback.optString("ageSource", "default"))

    private fun unquote(value: String) = JSONArray("[$value]").getString(0)
    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
}
