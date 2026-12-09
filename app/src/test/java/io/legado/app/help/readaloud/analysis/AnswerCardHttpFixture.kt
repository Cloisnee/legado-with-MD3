package io.legado.app.help.readaloud.analysis

import com.sun.net.httpserver.HttpExchange
import io.legado.app.constant.AppLog
import org.json.JSONArray
import org.json.JSONObject

/** Translates only historical fixed replies. The real client still sends and validates the new protocol. */
object AnswerCardHttpFixture {
    /** 流式/情绪用例可在新 S1 回包里指定情绪；默认平静。 */
    var defaultEmotion: String = "平静"
    private val request = ThreadLocal<JSONObject>()
    private val chapter = Regex("""^=== ch=(\d+) ===(?: \[c\d+])?$""")
    private val paragraph = Regex("""^\[p(\d+)] (.*)$""")
    private val unitInline = Regex("""\[(p\d+u\d+) □]""")
    private val speechInline = Regex("""\[s(\d+) □]""")

    fun schema(request: JSONObject): JSONObject? = request.optJSONObject("response_format")
        ?.getJSONObject("json_schema")?.getJSONObject("schema")

    fun isSelection(request: JSONObject) = schema(request)?.optJSONObject("\$defs")?.has("flag") == true

    fun isLines(request: JSONObject): Boolean = schema(request)?.optJSONObject("\$defs")
        ?.keys()?.asSequence()?.any { it.startsWith("line_c") } == true

    /** v1.1 普通 JSON S2 请求：章槽 rows 为 `[编号, 发话人, 正文]`。 */
    fun isPlainObservation(request: JSONObject): Boolean {
        val chapters = newChapters(request) ?: return false
        val slot = chapters.keys().asSequence().firstOrNull() ?: return false
        val rows = chapters.optJSONObject(slot)?.optJSONArray("rows") ?: return false
        return (rows.optJSONArray(0)?.length() ?: 0) >= 3
    }

    fun isObservation(request: JSONObject): Boolean = schema(request)?.optJSONObject("properties")?.let { props ->
        props.optJSONObject(props.keys().asSequence().firstOrNull().orEmpty())?.optJSONObject("properties")?.has("facts")
    } == true

    fun chapters(request: JSONObject): List<Int> {
        schema(request)?.getJSONArray("required")?.let { keys ->
            return (0 until keys.length()).map { keys.getString(it).removePrefix("c").toInt() }
        }
        val new = newChapters(request) ?: return emptyList()
        return new.keys().asSequence().sortedBy { it.removePrefix("c").toIntOrNull() ?: Int.MAX_VALUE }
            .mapIndexed { index, slot ->
                new.getJSONObject(slot).optInt("chapter", index) + 1
            }.toList()
    }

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

    fun compatContent(value: JSONObject, payload: String): String {
        if (schema(value) == null) runCatching { newProtocolReply(value, payload) }
            .onFailure { it.printStackTrace() }
            .getOrNull()?.let { return it }
        return when {
        isSelection(value) -> selection(value)
        isLines(value) -> if (runCatching { JSONObject(payload) }.getOrNull()?.let { root ->
            root.keys().asSequence().any { root.optJSONObject(it)?.has("lines") == true }
        } == true) payload else lineReply(value, listOf(payload))
        isObservation(value) -> observationReply(value, payload)
        else -> payload
    }
    }

    fun reply(exchange: HttpExchange, payload: String, finish: String = "stop") {
        val value = checkNotNull(request.get())
        if (schema(value) == null) {
            val content = runCatching { newProtocolReply(value, payload) }
                .onFailure { it.printStackTrace() }
                .getOrNull() ?: payload
            if (finish != "stop") {
                // 需要模拟 length 截断等流终止原因时走 SSE，普通 JSON 分支无 finish_reason 字段。
                sse(exchange, content, finish)
                return
            }
            val bytes = JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
                JSONObject().put("content", content)))).toString().toByteArray()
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

    fun prefix(payload: String): String {
        val current = checkNotNull(request.get())
        val text = compatContent(current, payload)
        val body = runCatching { JSONObject(text).optJSONObject("chapters") }.getOrNull()
            ?: return text.dropLast(1) + ","
        val source = newChapters(current) ?: return text.dropLast(1) + ","
        val emitted = slotKeys(body)
        val next = slotKeys(source).firstOrNull { it !in emitted } ?: return text.dropLast(1) + ","
        // 此帮助函数只造合法前缀；请求末槽绝不抢先发布。
        return "{\"chapters\":{" + emitted.joinToString(",") { "\"$it\":${body.getJSONObject(it)}" } + ",\"$next\":"
    }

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

    /** 每个章槽（展示章号 1-based）对应的正文文本；剧本槽取第 2 列，观察槽取第 3 列。 */
    fun chapterTexts(request: JSONObject): Map<Int, String> {
        val chapters = newChapters(request) ?: return emptyMap()
        return chapters.keys().asSequence().sortedBy { it.removePrefix("c").toIntOrNull() ?: Int.MAX_VALUE }
            .associate { slot ->
                val entry = chapters.getJSONObject(slot)
                val ch = entry.optInt("chapter", slot.removePrefix("c").toIntOrNull()?.minus(1) ?: 0) + 1
                val rows = entry.optJSONArray("rows") ?: JSONArray()
                val text = (0 until rows.length()).joinToString("\n") { i ->
                    val row = rows.optJSONArray(i) ?: return@joinToString ""
                    if (row.length() >= 3) row.optString(2) else row.optString(1)
                }
                ch to text
            }
    }

    /** 从正文提取第一个「某某说」引导名；夹具用来替代旧 1B 的显式 selectName。 */
    fun cueSpeaker(text: String): String? =
        Regex("([\\u4e00-\\u9fa5]{1,4})说").find(text)?.groupValues?.get(1)

    fun body(request: JSONObject): String {
        val chapters = newChapters(request)
        if (chapters != null) {
            return chapters.keys().asSequence().sortedBy { it.removePrefix("c").toIntOrNull() ?: Int.MAX_VALUE }
                .joinToString("\n") { slot ->
                    val entry = chapters.getJSONObject(slot)
                    val ch = entry.optInt("chapter", slot.removePrefix("c").toIntOrNull()?.minus(1) ?: 0) + 1
                    val rows = entry.optJSONArray("rows") ?: JSONArray()
                    val text = (0 until rows.length()).joinToString("\n") { i ->
                        rows.optJSONArray(i)?.optString(2).orEmpty()
                    }
                    "=== ch=$ch ===\n$text"
                }
        }
        return chapters(request).joinToString("\n") { ch ->
            "=== ch=$ch ===\n" + promptParagraphs(request, ch).values.joinToString("\n")
        }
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

    // ---------------- 四阶段普通 JSON 测试回包 ----------------

    private fun newChapters(value: JSONObject): JSONObject? = runCatching {
        JSONObject(prompt(value)).optJSONObject("chapters")
    }.getOrNull()

    private fun newProtocolReply(value: JSONObject, payload: String): String? {
        val chapters = newChapters(value) ?: return null
        val slot = chapters.keys().asSequence().firstOrNull() ?: return null
        val body = chapters.optJSONObject(slot) ?: return null
        body.optJSONArray("questions")?.let { questions ->
            val old = runCatching { JSONObject(payload) }.getOrNull()?.optJSONArray("decisions") ?: return payload
            val decisions = JSONArray()
            for (i in 0 until old.length()) {
                val row = old.optJSONObject(i) ?: continue
                decisions.put(JSONObject().apply {
                    put("questionId", row.optString("q")); put("verdict", row.optString("verdict"))
                    put("candidateKey", row.optString("target").lowercase())
                    put("confidence", row.optDouble("confidence")); put("reason", row.optString("reason"))
                    put("proofKeys", row.optJSONArray("evidence") ?: JSONArray())
                })
            }
            return JSONObject().put("chapters", JSONObject().put(slot, JSONObject().put("decisions", decisions))).toString()
        }
        val rows = body.optJSONArray("rows") ?: return null
        if (rows.length() == 0) return null
        val first = rows.optJSONArray(0) ?: return null
        return if (first.length() >= 3) observationNew(value, chapters, payload)
        else scriptNew(chapters, payload)
    }

    private data class LegacyChapterData(
        val names: Map<String, String>,
        val aliases: Map<String, List<String>>,
        val seqKeys: Map<Int, String>,
        val seqNames: Map<Int, String>,
        val mentions: List<Pair<String, String>>,
        val evidence: List<JSONObject>,
        val entities: Map<String, JSONObject>,
        /** 单个无 ch/type 的旧对象：对本次请求的所有章槽生效（旧单章夹具口径）。 */
        val broadcast: Boolean = false,
        /** 旧回包章号（1-based）；-1 表示未标注。 */
        val chapterNumber: Int = -1,
    )

    private class PersonDraft(val name: String) {
        val says = ArrayList<Int>()
        val aliases = LinkedHashSet<String>()
        var roleType = "核心"
        var gender = "未知"
        var age = "未知"
        var meta: JSONObject? = null
    }

    private fun slotKeys(chapters: JSONObject): List<String> = chapters.keys().asSequence()
        .sortedBy { it.removePrefix("c").toIntOrNull() ?: Int.MAX_VALUE }.toList()

    private fun scriptNew(chapters: JSONObject, payload: String): String {
        if (runCatching { JSONObject(payload) }.getOrNull()?.let { root ->
                root.optJSONObject("chapters")?.keys()?.asSequence()
                    ?.any { root.getJSONObject("chapters").getJSONObject(it).has("lines") } == true
            } == true) return payload
        val legacies = legacyChapters(payload)
        val root = JSONObject()
        val out = JSONObject()
        val broadcast = legacies.singleOrNull()?.takeIf { it.broadcast }
        slotKeys(chapters).forEachIndexed { index, slot ->
            val legacy = broadcast ?: legacies.getOrNull(index)
            if (legacies.isNotEmpty() && legacy == null) return@forEachIndexed
            val rows = chapters.getJSONObject(slot).getJSONArray("rows")
            val lines = JSONObject()
            var pendingName: String? = null
            var dialogue = 0
            for (i in 0 until rows.length()) {
                val row = rows.getJSONArray(i)
                val no = row.getString(0).removePrefix("[").removeSuffix("]")
                val text = row.getString(1)
                newCueName(text)?.let { pendingName = it }
                if (hasDialogue(text)) {
                    dialogue++
                    val key = legacy?.seqKeys?.get(dialogue)
                    val legacyName = legacy?.seqNames?.get(dialogue)
                        ?: key?.let { legacy?.names?.get(it) }
                    // 说话人优先取旧回包 answers（真实 1B 归属），其次引导语，再次 localSpeakers 名称。
                    val name = when {
                        key == "N" -> "旁白"
                        key != null && key.startsWith("U") -> "待辨"
                        !legacyName.isNullOrBlank() -> legacyName
                        !pendingName.isNullOrBlank() -> pendingName
                        else -> "待辨"
                    }
                    if (name == "旁白") lines.put(no, JSONArray().put("旁白"))
                    else lines.put(no, JSONArray().put(name).put(defaultEmotion).put("自然朗读"))
                } else {
                    lines.put(no, JSONArray().put("旁白"))
                }
            }
            out.put(slot, JSONObject().put("lines", lines))
        }
        return root.put("chapters", out).toString()
    }

    private fun observationNew(value: JSONObject, chapters: JSONObject, payload: String): String {
        return io.legado.app.help.readaloud.fourstage.FourStageV12Fixture.upgrade(
            historicalObservation(value, chapters, payload))
    }

    private fun historicalObservation(value: JSONObject, chapters: JSONObject, payload: String): String {
        val raw = runCatching { JSONObject(payload) }.getOrNull()
        if (raw != null && raw.optJSONObject("chapters")?.keys()?.asSequence()?.any { slot ->
                val body = raw.getJSONObject("chapters").getJSONObject(slot)
                body.has("people") || body.has("facts")
            } == true) return payload
        oldCardBodies(payload)?.let { cards ->
            val root = JSONObject()
            val out = JSONObject()
            slotKeys(chapters).forEachIndexed { index, slot ->
                out.put(slot, observationCardBody(chapters.getJSONObject(slot).getJSONArray("rows"),
                    cards.getOrNull(index)))
            }
            return root.put("chapters", out).toString()
        }
        val legacies = legacyChapters(payload)
        val root = JSONObject()
        val out = JSONObject()
        val broadcast = legacies.singleOrNull()?.takeIf { it.broadcast }
        slotKeys(chapters).forEachIndexed { index, slot ->
            val legacy = broadcast ?: legacies.getOrNull(index)
            if (legacies.isNotEmpty() && legacy == null) return@forEachIndexed
            val rows = chapters.getJSONObject(slot).getJSONArray("rows")
            out.put(slot, observationBody(rows, legacy))
        }
        return root.put("chapters", out).toString()
    }

    /** 旧严格答题卡回包 → v1.1 普通 JSON S2 章体；仅测试回放用，不改生产解析。 */
    private fun observationBody(rows: JSONArray, legacy: LegacyChapterData?): JSONObject {
        val sliceNos = ArrayList<Int>()
        val speakerByNo = HashMap<Int, String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONArray(i) ?: continue
            val no = row.optString(0).removePrefix("[").removeSuffix("]").toIntOrNull() ?: continue
            sliceNos.add(no)
            speakerByNo[no] = row.optString(1)
        }
        val dialogueNos = sliceNos.filter { speakerByNo[it] != "旁白" }
        val drafts = LinkedHashMap<String, PersonDraft>()
        fun draft(name: String): PersonDraft = drafts.getOrPut(name) { PersonDraft(name) }
        // 发话人沿用 S1 已确认的行归属；旧回包只补提及、证据与别名。
        dialogueNos.forEach { sliceNo ->
            val name = speakerByNo[sliceNo].orEmpty().ifBlank { "待辨" }
            draft(name).says.add(sliceNo)
        }
        legacy?.mentions?.forEach { (key, rawName) ->
            val name = legacy?.names?.get(key) ?: rawName
            if (name.isNotBlank() && drafts.keys.none { it == name }) draft(name)
        }
        legacy?.names?.forEach { (key, name) ->
            if (name.isBlank()) return@forEach
            val person = drafts[name] ?: return@forEach
            legacy?.aliases?.get(key).orEmpty().forEach { alias -> if (alias != name) person.aliases.add(alias) }
        }
        // v1.1反证边必须同槽：旧仅文本object改成原文中实际出现的仅提及端点。
        legacy?.evidence?.filter { it.optString("type").uppercase() == "CONTRADICTION" }?.forEach { proof ->
            val rawName = proof.optString("object")
            val name = legacy.names?.get(rawName) ?: rawName
            if (name.isNotBlank()) draft(name)
        }
        val keyByName = LinkedHashMap<String, String>()
        drafts.keys.forEach { name -> keyByName[name] = "L${keyByName.size + 1}" }
        val facts = JSONArray()
        val edges = JSONArray()
        var factNo = 0
        legacy?.evidence?.forEach { proof ->
            val proofChapter = proof.optInt("ch", legacy.chapterNumber)
            if (legacy.chapterNumber > 0 && proofChapter > 0 && proofChapter != legacy.chapterNumber) {
                return@forEach // 批边界引文：旧观察卡按 outside 拒收
            }
            val type = proof.optString("type").uppercase()
            val subjectName = legacy.names?.get(proof.optString("subject")).orEmpty()
            val subjectKey = keyByName[subjectName] ?: keyByName.values.firstOrNull() ?: return@forEach
            val rawObject = proof.optString("object")
            val objectName = legacy?.names?.get(rawObject) ?: rawObject
            val refs = proofRefs(proof, rows)
            when (type) {
                "ALIAS_EQUAL" -> {
                    val objectKey = keyByName[objectName]
                    if (objectKey == null && objectName.isNotBlank() && objectName != subjectName) {
                        // 客体在本章没有人物条目：记强别名，交给 S3 证物链升级。
                        drafts[subjectName]?.aliases?.add(objectName)
                    } else if (objectKey != null && objectKey != subjectKey) {
                        edges.put(JSONObject().apply {
                            put("left", subjectKey); put("right", objectKey); put("kind", "SAME")
                            put("mode", "叙述"); put("polarity", "肯定"); put("grade", "A"); put("refs", refs)
                        })
                    }
                }
                "CONTRADICTION" -> {
                    val objectKey = keyByName[objectName]
                    if (objectKey != null && objectKey != subjectKey) {
                        edges.put(JSONObject().apply {
                            put("left", subjectKey); put("right", objectKey); put("kind", "DIFFERENT")
                            put("mode", "叙述"); put("polarity", "肯定"); put("grade", "A"); put("refs", refs)
                        })
                    }
                }
                else -> {
                    val (group, subKind) = when (type) {
                        "GENDER" -> "IDENTITY" to "性别"
                        "AGE" -> "IDENTITY" to "年龄"
                        "OCCUPATION", "ROLE" -> "IDENTITY" to "职业"
                        "APPEARANCE" -> "APPEARANCE" to "体征"
                        "RELATION" -> "RELATION" to "关系类型"
                        "EVENT" -> "TIMELINE" to "关键事件"
                        else -> "IDENTITY" to "其他"
                    }
                    factNo++
                    facts.put(JSONObject().apply {
                        put("key", "F$factNo"); put("sub", subjectKey)
                        put("group", group); put("subKind", subKind)
                        put("value", objectName.ifBlank { "状态" })
                        put("other", JSONObject.NULL)
                        put("scope", "现场"); put("mode", "叙述"); put("polarity", "肯定")
                        put("grade", "A"); put("refs", refs)
                    })
                }
            }
        }
        drafts.forEach { (name, person) ->
            person.meta = metaOf(legacy, name)
            person.meta?.let { meta ->
                val role = meta.optString("roletype").ifBlank { meta.optString("roleType") }
                if (role in setOf("核心", "路人", "特殊")) person.roleType = role
                person.gender = normalizeGender(meta.optString("gender"))
                person.age = normalizeAge(meta.optString("age"))
            }
        }
        val peopleArr = JSONArray()
        drafts.forEach { (name, person) ->
            peopleArr.put(JSONObject().apply {
                put("key", keyByName.getValue(name)); put("name", name); put("roleType", person.roleType)
                put("says", JSONArray(person.says)); put("mentions", JSONArray())
                put("aliases", JSONArray().apply {
                    person.aliases.forEach { alias ->
                        put(JSONObject().apply {
                            put("surface", alias); put("type", "其他")
                            put("refs", sliceRefsOf(alias, rows))
                            put("grade", "A"); put("mode", "叙述"); put("polarity", "肯定")
                        })
                    }
                })
                put("gender", JSONObject().put("value", person.gender)
                    .put("state", if (person.gender == "未知") "存疑" else "已确认")
                    .put("grade", if (person.gender == "未知") JSONObject.NULL else "A").put("refs", JSONArray()))
                put("age", JSONObject().put("value", person.age)
                    .put("state", if (person.age == "未知") "存疑" else "已确认")
                    .put("grade", if (person.age == "未知") JSONObject.NULL else "A").put("refs", JSONArray()))
            })
        }
        return JSONObject().put("people", peopleArr).put("facts", facts).put("edges", edges)
            .put("risks", JSONArray()).put("voices", JSONArray())
    }

    /** 旧答题卡观察回包：`{"c1":{"mentions":[],"facts":[]}}` 或直接章体。 */
    private fun oldCardBodies(payload: String): List<JSONObject>? {
        val root = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        if (root.has("chapters")) return null
        if (root.has("mentions") || root.has("facts")) return listOf(root)
        val entries = root.keys().asSequence().mapNotNull { key ->
            val body = root.optJSONObject(key) ?: return@mapNotNull null
            if (!body.has("mentions") && !body.has("facts")) return@mapNotNull null
            val index = key.removePrefix("c").toIntOrNull() ?: return@mapNotNull null
            index to body
        }.toList()
        if (entries.isEmpty()) return null
        return entries.sortedBy { it.first }.map { it.second }
    }

    private fun observationCardBody(rows: JSONArray, card: JSONObject?): JSONObject {
        val drafts = LinkedHashMap<String, PersonDraft>()
        fun draft(name: String): PersonDraft = drafts.getOrPut(name) { PersonDraft(name) }
        val cardPeople = LinkedHashMap<String, JSONObject>()
        card?.optJSONArray("people")?.objects()?.forEach { person ->
            val key = person.optString("key")
            if (key.isNotBlank()) cardPeople[key] = person
        }
        val answerNames = LinkedHashMap<Int, String>()
        card?.optJSONObject("answers")?.let { answers ->
            answers.keys().asSequence().forEach { key ->
                val seq = key.removePrefix("s").toIntOrNull() ?: return@forEach
                val answer = answers.optJSONObject(key) ?: return@forEach
                val name = answer.optString("name").ifBlank { answer.optString("surface") }
                if (name.isNotBlank()) answerNames[seq] = name
            }
        }
        val dialogueNames = ArrayList<String>()
        var dialogue = 0
        for (i in 0 until rows.length()) {
            val row = rows.optJSONArray(i) ?: continue
            val speaker = row.optString(1)
            if (speaker == "旁白") continue
            val sliceNo = row.optString(0).removePrefix("[").removeSuffix("]").toIntOrNull() ?: continue
            dialogue++
            val name = answerNames[dialogue]?.takeIf { it.isNotBlank() } ?: speaker.ifBlank { "待辨" }
            draft(name).says.add(sliceNo)
            dialogueNames.add(name)
        }
        val mentionByKey = LinkedHashMap<String, String>()
        card?.optJSONArray("mentions")?.objects()?.forEach { mention ->
            val key = mention.optString("key")
            val name = mention.optString("surface").ifBlank { mention.optString("name") }
            if (key.isNotBlank() && name.isNotBlank()) {
                mentionByKey[key] = name
                if (drafts.keys.none { it == name }) draft(name)
            }
        }
        cardPeople.forEach { (_, person) ->
            val name = person.optString("name")
            if (name.isNotBlank() && drafts.keys.none { it == name }) draft(name)
        }
        fun refName(ref: String): String? = when {
            cardPeople[ref]?.optString("name")?.isNotBlank() == true -> cardPeople.getValue(ref).optString("name")
            mentionByKey.containsKey(ref) -> mentionByKey[ref]
            ref.matches(Regex("s[0-9]+")) -> ref.removePrefix("s").toIntOrNull()
                ?.minus(1)?.let { dialogueNames.getOrNull(it) }
            else -> ref.takeIf { it in drafts }
        }
        card?.optJSONArray("facts")?.objects()?.filter {
            it.optString("kind").uppercase() in setOf("NOT_SAME", "CONTRADICTION")
        }?.forEach { fact ->
            val name = refName(fact.optString("other")) ?: fact.optString("value")
            if (name.isNotBlank()) draft(name)
        }
        card?.optJSONArray("evidence")?.objects()?.filter {
            it.optString("type").uppercase() == "CONTRADICTION"
        }?.forEach { proof ->
            val name = refName(proof.optString("object")) ?: proof.optString("object")
            if (name.isNotBlank()) draft(name)
        }
        val keyByName = LinkedHashMap<String, String>()
        drafts.keys.forEach { name -> keyByName[name] = "L${keyByName.size + 1}" }
        val facts = JSONArray()
        val edges = JSONArray()
        var factNo = 0
        fun addIdentity(kind: String, subjectName: String, otherName: String, refs: JSONArray) {
            val subjectKey = keyByName[subjectName] ?: keyByName.values.firstOrNull() ?: return
            when (kind) {
                "ALIAS_EQUAL" -> {
                    val objectKey = keyByName[otherName]
                    if (objectKey != null && objectKey != subjectKey) {
                        edges.put(JSONObject().apply {
                            put("left", subjectKey); put("right", objectKey); put("kind", "SAME")
                            put("mode", "叙述"); put("polarity", "肯定"); put("grade", "A"); put("refs", refs)
                        })
                    } else if (otherName.isNotBlank() && otherName != subjectName) {
                        drafts[subjectName]?.aliases?.add(otherName)
                    }
                }
                "NOT_SAME", "CONTRADICTION" -> {
                    val objectKey = keyByName[otherName]
                    if (objectKey != null && objectKey != subjectKey) {
                        edges.put(JSONObject().apply {
                            put("left", subjectKey); put("right", objectKey); put("kind", "DIFFERENT")
                            put("mode", "叙述"); put("polarity", "肯定"); put("grade", "A"); put("refs", refs)
                        })
                    }
                }
                else -> {
                    val (group, subKind) = when (kind) {
                        "GENDER" -> "IDENTITY" to "性别"
                        "AGE" -> "IDENTITY" to "年龄"
                        "OCCUPATION", "ROLE" -> "IDENTITY" to "职业"
                        "APPEARANCE" -> "APPEARANCE" to "体征"
                        "RELATION" -> "RELATION" to "关系类型"
                        "EVENT" -> "TIMELINE" to "关键事件"
                        else -> "IDENTITY" to "其他"
                    }
                    factNo++
                    facts.put(JSONObject().apply {
                        put("key", "F$factNo"); put("sub", subjectKey)
                        put("group", group); put("subKind", subKind)
                        put("value", otherName.ifBlank { "状态" })
                        put("other", JSONObject.NULL)
                        put("scope", "现场"); put("mode", "叙述"); put("polarity", "肯定")
                        put("grade", "A"); put("refs", refs)
                    })
                }
            }
        }
        val factsArray = card?.optJSONArray("facts")
        factsArray?.objects()?.forEach { fact ->
            val subjectName = refName(fact.optString("sub")).orEmpty()
            val kind = fact.optString("kind").uppercase()
            val otherName = refName(fact.optString("other")) ?: fact.optString("value")
            addIdentity(kind, subjectName, otherName, cardRefs(fact, rows))
        }
        val evidenceArray = card?.optJSONArray("evidence")
        evidenceArray?.objects()?.forEach { proof ->
            val subjectName = refName(proof.optString("subject")).orEmpty()
            val kind = proof.optString("type").uppercase()
            val otherName = refName(proof.optString("object")) ?: proof.optString("object")
            addIdentity(kind, subjectName, otherName, cardRefs(proof, rows))
        }
        // 旧卡可能把人物属性放在 people[] 上。
        cardPeople.forEach { (_, info) ->
            val name = info.optString("name")
            val person = drafts[name] ?: return@forEach
            val role = info.optString("roleType").ifBlank { info.optString("roletype") }
            if (role in setOf("核心", "路人", "特殊")) person.roleType = role
            person.gender = normalizeGender(info.optString("gender"))
            person.age = normalizeAge(info.optString("age"))
        }
        val peopleArr = JSONArray()
        drafts.forEach { (name, person) ->
            peopleArr.put(JSONObject().apply {
                put("key", keyByName.getValue(name)); put("name", name); put("roleType", person.roleType)
                put("says", JSONArray(person.says)); put("mentions", JSONArray())
                put("aliases", JSONArray().apply {
                    person.aliases.forEach { alias ->
                        put(JSONObject().apply {
                            put("surface", alias); put("type", "其他")
                            put("refs", sliceRefsOf(alias, rows))
                            put("grade", "A"); put("mode", "叙述"); put("polarity", "肯定")
                        })
                    }
                })
                put("gender", JSONObject().put("value", person.gender)
                    .put("state", if (person.gender == "未知") "存疑" else "已确认")
                    .put("grade", if (person.gender == "未知") JSONObject.NULL else "A").put("refs", JSONArray()))
                put("age", JSONObject().put("value", person.age)
                    .put("state", if (person.age == "未知") "存疑" else "已确认")
                    .put("grade", if (person.age == "未知") JSONObject.NULL else "A").put("refs", JSONArray()))
            })
        }
        val body = JSONObject().put("people", peopleArr).put("edges", edges)
            .put("risks", JSONArray()).put("voices", JSONArray())
        // 只有 mentions、既无 facts/evidence/answers 的章体按坏卡保留缺 facts。
        if (factsArray != null || evidenceArray != null || card?.has("answers") == true) body.put("facts", facts)
        return body
    }

    private fun cardRefs(fact: JSONObject, rows: JSONArray): JSONArray {
        val anchor = fact.optJSONArray("anchors")?.optJSONObject(0)
        val quote = anchor?.optString("quote").orEmpty().ifBlank { fact.optString("quote") }
        val at = anchor?.optString("at").orEmpty().ifBlank {
            fact.optString("at").ifBlank { "p${fact.optInt("p", 1).coerceAtLeast(1)}" }
        }
        var no = 1
        for (i in 0 until rows.length()) {
            val row = rows.getJSONArray(i)
            if (quote.isNotBlank() && row.optString(2).contains(quote.take(6))) {
                no = row.getString(0).removePrefix("[").removeSuffix("]").toIntOrNull() ?: no
                break
            }
            val p = at.removePrefix("p").toIntOrNull()
            if (quote.isBlank() && p != null && i + 1 == p) {
                no = row.getString(0).removePrefix("[").removeSuffix("]").toIntOrNull() ?: no
                break
            }
        }
        return JSONArray().put(JSONArray().put(no).put(no))
    }

    private fun legacyChapters(payload: String): List<LegacyChapterData> {
        val objects = payload.lineSequence().mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }.toList()
        val entities = LinkedHashMap<String, JSONObject>()
        objects.forEach { obj ->
            val arr = obj.optJSONArray("entities") ?: return@forEach
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                entities[entry.optString("bkey")] = entry
            }
        }
        val chapterObjects = objects.filter { obj ->
            obj.optString("type") == "chapter" || (obj.optString("type").isEmpty() && obj.has("seqmap"))
        }
        val single = if (chapterObjects.isEmpty()) runCatching { JSONObject(payload) }.getOrNull() else null
        val list = chapterObjects.ifEmpty {
            listOfNotNull(single?.takeIf { it.has("seqmap") || it.has("speakers") || it.has("people") })
        }
        val broadcast = chapterObjects.isEmpty() && list.isNotEmpty()
        return list.map { obj -> legacyChapter(obj, entities, broadcast) }
    }

    private fun legacyChapter(obj: JSONObject, entities: Map<String, JSONObject>, broadcast: Boolean = false): LegacyChapterData {
        val names = LinkedHashMap<String, String>()
        val aliases = LinkedHashMap<String, List<String>>()
        entities.forEach { (key, entry) -> names[key] = entry.optString("name") }
        obj.optJSONObject("localSpeakers")?.let { locals ->
            locals.keys().asSequence().forEach { key ->
                val item = locals.optJSONObject(key) ?: return@forEach
                names[key] = item.optString("name")
                item.optJSONArray("aliases")?.let { aliases[key] = it.strings() }
            }
        }
        obj.optJSONArray("speakers")?.objects()?.forEach { item ->
            val key = item.optString("key")
            names[key] = item.optString("name")
            item.optJSONArray("aliases")?.let { aliases[key] = it.strings() }
        }
        obj.optJSONArray("people")?.objects()?.forEach { item ->
            val key = item.optString("key")
            names[key] = item.optString("name")
            item.optJSONArray("aliases")?.let { aliases[key] = it.strings() }
        }
        val seqKeys = LinkedHashMap<Int, String>()
        obj.optJSONObject("seqmap")?.let { map ->
            map.keys().asSequence().forEach { raw ->
                val seq = raw.toIntOrNull() ?: return@forEach
                seqKeys[seq] = map.optString(raw)
            }
        }
        val mentions = obj.optJSONArray("mentions")?.objects()?.mapNotNull { m ->
            val key = m.optString("key")
            val name = m.optString("name").ifBlank { m.optString("surface") }
            if (key.isBlank() || name.isBlank()) null else key to name
        }.orEmpty()
        mentions.forEach { (key, name) -> names.putIfAbsent(key, name) }
        val seqNames = LinkedHashMap<Int, String>()
        obj.optJSONObject("answers")?.let { answers ->
            answers.keys().asSequence().forEach { key ->
                val seq = key.removePrefix("s").toIntOrNull() ?: return@forEach
                val answer = answers.optJSONObject(key) ?: return@forEach
                val name = answer.optString("name").ifBlank { answer.optString("surface") }
                if (name.isNotBlank()) seqNames[seq] = name
            }
        }
        val evidence = obj.optJSONArray("evidence")?.objects().orEmpty()
        return LegacyChapterData(
            names, aliases, seqKeys, seqNames, mentions, evidence, entities, broadcast,
            obj.optInt("ch", -1),
        )
    }

    private fun metaOf(legacy: LegacyChapterData?, name: String): JSONObject? {
        if (legacy == null) return null
        return legacy.names.filterValues { it == name }.keys.asSequence()
            .mapNotNull { legacy.entities[it] }.firstOrNull()
    }

    private fun normalizeGender(raw: String): String = when {
        raw.contains("男") -> "男"
        raw.contains("女") -> "女"
        else -> "未知"
    }

    private fun normalizeAge(raw: String): String = when {
        raw.contains("幼") || raw.contains("童") -> "幼年"
        raw.contains("少年") -> "少年"
        raw.contains("青年") -> "青年"
        raw.contains("中年") -> "中年"
        raw.contains("老年") || raw.contains("老") -> "老年"
        else -> "未知"
    }

    private fun sliceRefsOf(name: String, rows: JSONArray): JSONArray {
        for (i in 0 until rows.length()) {
            val row = rows.getJSONArray(i)
            if (row.optString(2).contains(name)) {
                val no = row.getString(0).removePrefix("[").removeSuffix("]").toIntOrNull() ?: 1
                return JSONArray().put(JSONArray().put(no).put(no))
            }
        }
        val no = rows.optJSONArray(0)?.optString(0)?.removePrefix("[")?.removeSuffix("]")?.toIntOrNull() ?: 1
        return JSONArray().put(JSONArray().put(no).put(no))
    }

    private fun person(name: String, key: String) = JSONObject().apply {
        put("key", key); put("name", name); put("roleType", "核心")
        put("aliases", JSONArray())
        put("gender", JSONObject().put("value", "未知").put("state", "存疑")
            .put("grade", JSONObject.NULL).put("refs", JSONArray()))
        put("age", JSONObject().put("value", "未知").put("state", "存疑")
            .put("grade", JSONObject.NULL).put("refs", JSONArray()))
    }

    private fun entityNames(payload: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        payload.lineSequence().forEach { line ->
            val obj = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
            val arr = obj.optJSONArray("entities") ?: return@forEach
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                out[e.optString("bkey")] = e.optString("name")
            }
        }
        return out
    }

    private fun evidenceSubjectName(evidence: JSONObject, entities: Map<String, String>): String? {
        val seqmap = evidence.optJSONObject("seqmap")
        val ref = seqmap?.keys()?.asSequence()?.minByOrNull { it.toIntOrNull() ?: Int.MAX_VALUE }
            ?.let(seqmap::optString)
        return ref?.let(entities::get)
    }

    private fun proofRefs(proof: JSONObject, rows: JSONArray): JSONArray {
        val p = proof.optInt("p", 1).coerceAtLeast(1)
        var no = 1
        for (i in 0 until rows.length()) {
            val row = rows.getJSONArray(i)
            val text = row.getString(2)
            if (i + 1 == p || text.contains(proof.optString("quote").take(6))) {
                no = row.getString(0).removePrefix("[").removeSuffix("]").toIntOrNull() ?: no
                break
            }
        }
        return JSONArray().put(JSONArray().put(no).put(no))
    }

    private fun sliceRefs(evidence: JSONObject, proof: JSONObject, rows: JSONArray): JSONArray {
        val p = proof.optInt("p", 1).coerceAtLeast(1)
        var no = 1
        for (i in 0 until rows.length()) {
            val row = rows.getJSONArray(i)
            val text = row.getString(2)
            if (i + 1 == p || text.contains(proof.optString("quote").take(6))) {
                no = row.getString(0).removePrefix("[").removeSuffix("]").toIntOrNull() ?: no
                break
            }
        }
        return JSONArray().put(JSONArray().put(no).put(no))
    }

    private fun hasDialogue(text: String) = text.contains('“') || text.contains('「') || text.contains('『')

    private fun newCueName(text: String): String? {
        val cue = text.substringAfterLast('。').substringAfterLast('！').substringAfterLast('？')
            .substringBefore('“').substringBefore('「').trim().trimEnd('：', ':', '，', ',')
        if (cue.isEmpty()) return null
        return Regex("^([\\u3400-\\u9fff]{1,7}?)(?:推开门|推门|低声|冷笑|沉声|缓缓|轻声|抬头|走进|站起)?(?:说道|说|问|喊|道|开口|答道|应道|叫道)$")
            .matchEntire(cue)?.groupValues?.get(1)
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

    private fun JSONArray.strings(): List<String> = (0 until length()).mapNotNull { opt(it) as? String }
}
