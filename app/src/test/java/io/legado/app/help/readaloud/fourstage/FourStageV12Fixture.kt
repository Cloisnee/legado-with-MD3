package io.legado.app.help.readaloud.fourstage

import org.json.JSONArray
import org.json.JSONObject

/**
 * Historical HTTP/audit fixtures only. Production always validates the actual v1.2 card.
 * Legacy assertion axes are projected conservatively: only affirmative, main-scene A/B
 * identity assertions retain A/B; rumors, negation and unknown modes cannot become strong.
 */
object FourStageV12Fixture {
    fun upgrade(raw: String): String {
        if (runCatching { FourStageJson.decodeObject(raw).second.isNotEmpty() }.getOrDefault(false)) return raw
        val root = JSONObject(raw)
        root.optJSONObject("chapters")?.let { chapters ->
            chapters.keys().asSequence().toList().forEach { slot ->
                chapters.optJSONObject(slot)?.let { chapters.put(slot, body(it)) }
            }
        }
        return root.toString()
    }

    fun body(old: JSONObject): JSONObject {
        val people = old.optJSONArray("people") ?: return old
        if (people.objects().all { it.has("base") } && listOf("facts", "edges", "risks", "voices").none(old::has)) return old
        // A deliberately incomplete old card remains invalid, never repaired into a good response.
        if (!old.has("facts")) return old
        val source = people.objects()
        val names = source.associate { it.optString("key") to it.optString("name") }
        fun flat(refs: JSONArray?): List<Int> = refs?.let { array ->
            (0 until array.length()).flatMap { index ->
                when (val item = array.opt(index)) {
                    is Number -> listOf(item.toInt())
                    is JSONArray -> {
                        val from = item.optInt(0, 0)
                        val to = item.optInt(1, from)
                        if (from > 0 && to >= from && to - from < 100_000) (from..to).toList() else emptyList()
                    }
                    else -> emptyList()
                }
            }.filter { it > 0 }.distinct().sorted()
        }.orEmpty()
        fun ev(row: JSONObject, fallback: List<Int> = emptyList(), identity: Boolean = false): JSONObject {
            if (row.optJSONObject("ev") != null) return row.getJSONObject("ev")
            val refs = flat(row.optJSONArray("refs")).ifEmpty { fallback }
            val grade = row.optString("grade").takeIf { it in EvidenceMap.GRADES } ?: "D"
            val safe = row.optString("mode", "叙述") in setOf("叙述", "自述", "他述", "对话") &&
                row.optString("scope", "现场") in setOf("现场", "回忆", "原剧情") &&
                (!identity || row.optString("polarity", "肯定") == "肯定")
            return JSONObject().put(if (safe) grade else "D", JSONArray(refs))
        }
        fun option(value: String, evidence: JSONObject) = JSONObject().put("value", value).put("ev", evidence)
        val cardRows = source.map { person ->
            val says = person.optJSONArray("says") ?: JSONArray()
            val mentions = person.optJSONArray("mentions") ?: JSONArray()
            val fallback = (flat(says) + flat(mentions)).distinct().sorted().take(1).ifEmpty { listOf(1) }
            fun basic(key: String, default: String, normalize: (String) -> String, valid: Set<String>): JSONObject {
                val raw = person.optJSONObject(key) ?: JSONObject()
                val value = normalize(raw.optString("value"))
                return if (value in valid) option(value, ev(raw, fallback))
                else option(default, JSONObject().put("D", JSONArray(fallback)))
            }
            val aliases = JSONArray()
            person.optJSONArray("aliases")?.objects()?.forEach { alias ->
                val value = alias.optString("surface").ifBlank { alias.optString("value") }
                aliases.put(option(value, ev(alias, identity = true)).put("type", alias.optString("type", "其他")))
            }
            val details = JSONObject()
            listOf("identity", "appearance", "behavior", "ability", "relations", "psychology", "actions")
                .forEach { details.put(it, JSONArray()) }
            person.optString("key") to JSONObject().put("id", person.optString("key"))
                .put("kind", if (says.length() > 0) "说话人" else "被提及人")
                .put("roleType", person.optString("roleType", "核心"))
                .put("says", says).put("mentions", mentions)
                .put("base", JSONObject()
                    .put("name", option(person.optString("name"), JSONObject().put("A", JSONArray(fallback))))
                    .put("aliases", aliases)
                    .put("gender", basic("gender", "男", ObservationContract::normalizeGender, setOf("男", "女")))
                    .put("age", basic("age", "青年", ObservationContract::normalizeAge, setOf("幼年", "少年", "青年", "中年", "老年"))))
                .put("details", details)
                .put("other", JSONObject().put("splitRisks", JSONArray()).put("voiceChanges", JSONArray()))
        }
        val cards = cardRows.toMap()
        old.optJSONArray("facts")?.objects()?.forEach { fact ->
            val card = cards[fact.optString("sub")] ?: return@forEach
            val key = when (fact.optString("subKind")) { "性别", "GENDER" -> "gender"; "年龄", "AGE" -> "age"; else -> null }
            if (key != null) {
                card.getJSONObject("base").put(key, option(fact.optString("value"), ev(fact)))
                return@forEach
            }
            val group = when (fact.optString("group")) {
                "APPEARANCE" -> "appearance"; "BEHAVIOR" -> "behavior"; "ABILITY" -> "ability"
                "RELATION" -> "relations"; "PSYCHOLOGY" -> "psychology"; "TIMELINE" -> "actions"; else -> "identity"
            }
            val value = fact.optString("value")
            val row = if (group == "relations") JSONObject()
                .put("target", names[fact.optString("other")] ?: value)
                .put("targetId", fact.opt("other") ?: JSONObject.NULL)
                .put("relation", value).put("ev", ev(fact)) else option(value, ev(fact))
            card.getJSONObject("details").getJSONArray(group).put(row)
        }
        old.optJSONArray("edges")?.objects()?.forEach { edge ->
            val a = cards[edge.optString("left")] ?: return@forEach
            val b = cards[edge.optString("right")] ?: return@forEach
            val target = b.getJSONObject("base").getJSONObject("name").getString("value")
            if (edge.optString("kind") == "SAME") {
                a.getJSONObject("base").getJSONArray("aliases")
                    .put(option(target, ev(edge, identity = true)).put("type", "其他"))
            } else {
                val kind = when (edge.optString("kind")) {
                    "DIFFERENT" -> "同名不同人"; "SHARES_BODY" -> "附身共体"; "IMPERSONATES" -> "冒名顶替"; else -> return@forEach
                }
                a.getJSONObject("other").getJSONArray("splitRisks").put(JSONObject()
                    .put("target", target).put("targetId", b.getString("id")).put("kind", kind)
                    .put("reason", edge.optString("reason", kind)).put("ev", ev(edge, identity = true)))
            }
        }
        old.optJSONArray("risks")?.objects()?.forEach { risk ->
            val card = cards[risk.optString("left")] ?: return@forEach
            card.getJSONObject("other").getJSONArray("splitRisks").put(JSONObject()
                .put("target", risk.optString("surface")).put("targetId", risk.opt("right") ?: JSONObject.NULL)
                .put("kind", "疑似分裂").put("reason", risk.optString("reason"))
                .put("ev", ev(risk)))
        }
        old.optJSONArray("voices")?.objects()?.forEach { voice ->
            val card = cards[voice.optString("sub")] ?: return@forEach
            val kind = when (voice.optString("kind")) { "DISGUISE" -> "伪装"; "AGE_PERIOD" -> "成长"; else -> "换躯壳" }
            card.getJSONObject("other").getJSONArray("voiceChanges").put(JSONObject()
                .put("kind", kind).put("target", voice.optString("label"))
                .put("targetId", voice.opt("targetKey") ?: JSONObject.NULL)
                .put("targetGender", voice.optString("targetGender"))
                .put("targetAge", voice.optString("targetAgeBand"))
                .put("targetRoleType", voice.optString("targetRoleType", "核心"))
                .put("lines", JSONArray(flat(voice.optJSONArray("apply"))))
                .put("continuity", voice.optString("continuity", "scene"))
                .put("ev", ev(voice, identity = true)))
        }
        return JSONObject().put("people", JSONArray(cardRows.map { it.second }))
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull(::optJSONObject)
}
