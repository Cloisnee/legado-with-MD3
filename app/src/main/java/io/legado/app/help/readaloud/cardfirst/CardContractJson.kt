package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.CardIds
import kotlinx.serialization.json.*

/** 结构/引用校验失败：带准确字段路径，供一次重答与最终一行日志。 */
class CardContractException(val path: String, val detail: String) :
    Exception("$path: $detail")

/** 零反射编解码；未知字段放弃但不放弃重复键检测。 */
internal val CardJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    coerceInputValues = true
    isLenient = false
}

internal object CardContractJson {

    /** 剥围栏 + JSON 根校验 + 重复键检测；返回规范片段。 */
    fun decodeStrict(raw: String): String {
        val (json, duplicates) = try {
            CardJsonShape.decodeObject(raw)
        } catch (e: JsonShapeException) {
            throw CardContractException("$", e.message ?: "JSON 结构非法")
        }
        if (duplicates.isNotEmpty()) {
            throw CardContractException(
                duplicates.first(),
                "重复 JSON 键（不允许最后键覆盖首键）：${duplicates.joinToString("、")}",
            )
        }
        return json
    }

    /** Run only after strict duplicate/root validation. A malformed optional item is not a bad chapter. */
    fun cleanEvidence(json: String, count: Int, dropped: () -> Unit): String {
        val root = CardJson.parseToJsonElement(json).jsonObject.toMutableMap()
        val collections = listOf("newCards", "revisions")
        if (collections.none { root[it] is JsonArray }) throw CardContractException("$", "缺少人物数组")
        fun JsonElement?.text() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        fun numbers(raw: JsonElement?): JsonArray {
            if (raw != null && raw !is JsonArray) dropped()
            return JsonArray((raw as? JsonArray).orEmpty().mapNotNull { elem ->
                val s = (elem as? JsonPrimitive)?.content
                val n = s?.toIntOrNull()
                if (n != null && n in 1..count && n.toString() == s) JsonPrimitive(n) else { dropped(); null }
            }.distinct())
        }
        fun fact(raw: JsonElement): JsonObject? {
            if (raw !is JsonObject) { dropped(); return null }
            val clean = raw.toMutableMap()
            for (field in listOf("text","value","action","target","label","relation","targetName","targetId","reason")) {
                val value = raw[field] ?: continue
                if (value.text() == null) { clean.remove(field); if (value != JsonNull) dropped() }
            }
            if ("ev" in raw) clean["ev"] = numbers(raw["ev"])
            return JsonObject(clean)
        }
        fun clean(raw: JsonObject, scope: String): JsonObject {
            val out = raw.toMutableMap()
            for ((key, value) in raw) {
                if (value == JsonNull && key !in setOf("voiceFrom", "portraitDesign", "id", "tempId", "base", "name")) {
                    out.remove(key); continue
                }
                val replacement = when (key) {
                    "base", "baseUpdates", "details", "detailUpdates" -> if (value is JsonObject) clean(value, key)
                        else if (key == "base") throw CardContractException(key,"缺少身份") else null
                    "name", "age", "gender", "roleType", "bodyForm", "alias", "event", "summary", "mergeInto" -> {
                        if (key == "mergeInto" && value !is JsonObject) throw CardContractException(key,"合并项非法")
                        if (value is JsonObject) fact(value) else null
                    }
                    "appearanceEv" -> (value as? JsonArray)?.let { list -> JsonArray(list.mapNotNull { entry ->
                        val obj = entry as? JsonObject
                        val kind = obj?.get("kind").text()
                        val reason = obj?.get("reason").text()
                        if (kind !in setOf("出场","提及") || reason.isNullOrBlank()) { dropped(); null }
                        else buildJsonObject { put("kind", kind); put("reason", reason); put("slices", numbers(obj?.get("slices"))) }
                    }.distinct()) }
                    "identity","faction","ability","appearance","personality","speech","behavior","addAliases","removeAliases",
                    "relations","relationAdds","relationRemoves","doubts","doubtUpdates","linkedCards","linkedCardAdds","linkedCardRemoves" ->
                        (value as? JsonArray)?.let { arr -> JsonArray(arr.mapNotNull { item ->
                            if (item is JsonObject && "id" in item && item["id"].text()==null) { dropped(); null } else fact(item)
                        }) }
                    "portraitDesign","voiceFrom","voiceDesign" -> value.takeIf { it == JsonNull || it.text() != null }
                    else -> continue
                }
                if (replacement != null) out[key] = replacement else {
                    if (key == "name" && scope == "base") throw CardContractException(key, "主名非法")
                    out.remove(key); dropped()
                }
            }
            return JsonObject(out)
        }
        for (key in collections) {
            val array = root[key] ?: continue
            if (array == JsonNull) { root.remove(key); continue }
            if (array !is JsonArray) throw CardContractException(key, "必须为数组")
            root[key] = JsonArray(array.map { clean(it as? JsonObject ?: throw CardContractException(key, "人物项非法"), key) })
        }
        return JsonObject(root).toString()
    }

    fun ev(ev: List<Int>, sliceCount: Int): List<Int> =
        ev.filter { it in 1..sliceCount }.distinct().sorted()

    private val official = Regex("正式编号_[0-9]+")

    // 仅从本次实际发给模型的名单匹配；不拿别名、同名或多个编号猜人。
    fun uniqueNames(roster: Collection<Pair<String, String>>): Map<String, String> =
        roster.distinct().groupBy({ it.first.trim() }, { it.second }).mapNotNull { (name, ids) ->
            ids.distinct().singleOrNull()?.takeIf { name.isNotBlank() }?.let { name to it }
        }.toMap()

    fun resolveOfficial(raw: String, allowed: Set<String>, names: Map<String, String>): String? {
        val value = raw.trim()
        val id = when {
            official.matches(value) -> value
            !official.containsMatchIn(value) -> names[value]
            else -> {
                val wrapped = Regex("""(?:\[(正式编号_\d+)]|【(正式编号_\d+)】|(正式编号_\d+)(?:（([^()（）]+)）|\(([^()（）]+)\)))""")
                    .matchEntire(value)?.groupValues ?: return null
                val number = wrapped.slice(1..3).single { it.isNotEmpty() }
                val note = (wrapped[4] + wrapped[5]).trim()
                if (wrapped[3].isNotEmpty() && (note.isEmpty() || official.containsMatchIn(note) ||
                        Regex("不是|并非|绝非|不对|不选|否定|排除|^非|^不|[或与、/]").containsMatchIn(note) ||
                        names.any { (name, other) -> other != number && name in note && names[note] != number })) return null
                number
            }
        }
        return id?.takeIf { it in allowed && CardIds.isOfficial(it) }
    }
}
