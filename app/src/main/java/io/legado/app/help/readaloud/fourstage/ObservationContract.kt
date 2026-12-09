package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.v4.RaNameUtils
import org.json.JSONArray
import org.json.JSONObject

/** 全项目唯一的七组卷宗；基本属性与普通卷宗不共享自由文本键。 */
enum class ObsGroup(val storage: String) {
    IDENTITY("IDENTITY"), APPEARANCE("APPEARANCE"), BEHAVIOR("BEHAVIOR"), RELATION("RELATION"),
    TIMELINE("TIMELINE"), ABILITY("ABILITY"), PSYCHOLOGY("PSYCHOLOGY");
    companion object {
        fun of(raw: String): ObsGroup? = entries.firstOrNull { it.storage == raw.trim().uppercase() }
            ?: when (raw.trim()) {
                "职业身份", "身份" -> IDENTITY
                "外观特征", "外貌" -> APPEARANCE
                "行为语言", "行为" -> BEHAVIOR
                "社会关系", "关系" -> RELATION
                "本章动线", "事件" -> TIMELINE
                "个人能力", "能力" -> ABILITY
                "心理目标", "心理" -> PSYCHOLOGY
                else -> null
            }
    }
}

/** 平铺的剧本行号，不接受旧二维区间。 */
data class EvidenceMap(val byGrade: Map<String, List<Int>> = emptyMap()) {
    fun lines(grade: String): List<Int> = byGrade[grade].orEmpty()
    val lines: List<Int> get() = byGrade.values.flatten().distinct().sorted()
    val grade: String get() = GRADES.firstOrNull { lines(it).isNotEmpty() }.orEmpty()
    fun plus(other: EvidenceMap): EvidenceMap = EvidenceMap(GRADES.mapNotNull { grade ->
        (lines(grade) + other.lines(grade)).distinct().sorted().takeIf { it.isNotEmpty() }?.let { grade to it }
    }.toMap())
    fun toJson(): JSONObject = JSONObject().apply { byGrade.forEach { (grade, lines) -> put(grade, JSONArray(lines)) } }
    companion object { val GRADES = listOf("A", "B", "C", "D") }
}
fun highestGrade(ev: EvidenceMap): String = ev.grade
fun isStrongGrade(grade: String): Boolean = grade == "A" || grade == "B"
fun hasStrongEvidence(ev: EvidenceMap): Boolean = ev.lines("A").isNotEmpty() || ev.lines("B").isNotEmpty()

data class OptObs(val value: String, val ev: EvidenceMap)
data class AliasObs(val value: String, val type: String = "其他", val ev: EvidenceMap)
data class BaseObs(val name: OptObs, val aliases: List<AliasObs>, val gender: OptObs, val age: OptObs)
data class RelationObs(val target: String, val targetId: String?, val relation: String, val ev: EvidenceMap)
data class SplitRiskObs(val target: String, val targetId: String?, val kind: String, val reason: String, val ev: EvidenceMap)
data class VoiceChangeObs(
    val kind: String, val target: String, val targetId: String?, val targetGender: String,
    val targetAge: String, val targetRoleType: String, val lines: List<Int>, val continuity: String, val ev: EvidenceMap,
)
data class DetailsObs(
    val identity: List<OptObs> = emptyList(), val appearance: List<OptObs> = emptyList(),
    val behavior: List<OptObs> = emptyList(), val ability: List<OptObs> = emptyList(),
    val relations: List<RelationObs> = emptyList(), val psychology: List<OptObs> = emptyList(),
    val actions: List<OptObs> = emptyList(),
) {
    fun plus(other: DetailsObs) = DetailsObs(
        mergeOptions(identity + other.identity), mergeOptions(appearance + other.appearance),
        mergeOptions(behavior + other.behavior), mergeOptions(ability + other.ability),
        (relations + other.relations).groupBy { Triple(it.targetId, it.target, it.relation) }.values.map { rows ->
            rows.first().copy(ev = rows.map { it.ev }.reduce(EvidenceMap::plus))
        }, mergeOptions(psychology + other.psychology), mergeOptions(actions + other.actions),
    )
}
data class OtherObs(val splitRisks: List<SplitRiskObs> = emptyList(), val voiceChanges: List<VoiceChangeObs> = emptyList())
data class PersonObsV2(
    val id: String, val kind: String, val roleType: String, val says: List<Int>, val mentions: List<Int>,
    val base: BaseObs, val details: DetailsObs = DetailsObs(), val other: OtherObs = OtherObs(),
) {
    val key: String get() = id
    val name: String get() = base.name.value
}

/** 以下三个是本地发布/断点投影，不是第二套 AI 响应协议。 */
data class EdgeObs(val left: String, val right: String, val kind: String, val ev: EvidenceMap)
data class RiskObs(val left: String, val right: String?, val surface: String, val reason: String, val ev: EvidenceMap, val kind: String)
data class VoiceObs(
    val sub: String, val kind: String, val label: String, val targetGender: String, val targetAgeBand: String,
    val targetRoleType: String, val targetKey: String?, val apply: List<IntRange>, val ev: EvidenceMap,
    val continuity: String = "scene",
) {
    val refs: List<IntRange> get() = ev.lines.map { it..it }
    val grade: String get() = ev.grade
    val eligibleForCasting: Boolean get() = hasStrongEvidence(ev) && apply.isNotEmpty()
}
data class ObservationResult(
    val people: List<PersonObsV2>,
    val issues: List<String> = emptyList(),
    /** 本地快链预览不能毁掉提交前重验 CANNOT 所需的原始键；只在本地投影使用。 */
    val originalPeople: List<PersonObsV2> = people,
) {
    val edges: List<EdgeObs> get() = originalPeople.flatMap { person -> person.other.splitRisks.mapNotNull { risk ->
        val target = risk.targetId ?: return@mapNotNull null
        val kind = when (risk.kind) { "附身共体" -> "SHARES_BODY"; "冒名顶替" -> "IMPERSONATES"; "同名不同人" -> "DIFFERENT"; else -> return@mapNotNull null }
        EdgeObs(person.id, target, kind, risk.ev)
    } }
    val risks: List<RiskObs> get() = originalPeople.flatMap { person -> person.other.splitRisks.map {
        RiskObs(person.id, it.targetId, it.target, it.reason, it.ev, it.kind)
    } }
    val voices: List<VoiceObs> get() = originalPeople.flatMap { person -> person.other.voiceChanges.map {
        VoiceObs(person.id, when (it.kind) { "伪装" -> "DISGUISE"; "回忆", "成长" -> "AGE_PERIOD"; else -> "BODY" },
            if (it.kind == "回忆") "回忆：${it.target}" else it.target, it.targetGender, it.targetAge,
            it.targetRoleType, it.targetId, it.lines.map { no -> no..no }, it.ev, it.continuity)
    } }
    val noUsableFacts: Boolean get() = people.isEmpty()
}
class ObservationRejected(message: String) : Exception(message)

private fun mergeOptions(rows: List<OptObs>): List<OptObs> = rows.groupBy { it.value.trim() }.values.map {
    it.first().copy(ev = it.map(OptObs::ev).reduce(EvidenceMap::plus))
}

object ObservationContract {
    private val KEY = Regex("^L[1-9][0-9]*$")
    private val PRONOUNS = setOf("他", "她", "它", "他们", "她们", "我", "你", "您", "我们", "你们", "众人", "有人", "某人")
    private val GENDERS = setOf("男", "女")
    private val AGES = setOf("幼年", "少年", "青年", "中年", "老年")
    private val ROLES = setOf("核心", "路人", "特殊")
    private val RISK_KINDS = setOf("附身共体", "冒名顶替", "同名不同人", "疑似分裂")

    /** 固定七组，不再存在 61 项细码/年龄细节同义词回流。 */
    fun normalizeSubKind(raw: String): Pair<ObsGroup, String>? = ObsGroup.of(raw)?.let { it to raw.trim() }

    fun decode(raw: String, slot: String, n: Int, s1Speakers: Map<Int, String>, allowBaseFallback: Boolean = false): ObservationResult {
        val (json, duplicates) = FourStageJson.decodeObject(raw)
        if (duplicates.isNotEmpty()) throw ObservationRejected("OBS_DUPLICATE_KEY:${duplicates.first()}")
        val root = runCatching { JSONObject(json) }.getOrElse { throw ObservationRejected("OBS_JSON_PARSE") }
        val body = root.optJSONObject("chapters")?.optJSONObject(slot) ?: throw ObservationRejected("OBS_WRONG_SLOT")
        val arr = body.optJSONArray("people") ?: throw ObservationRejected("OBS_NO_PEOPLE")
        // 升级协议后拒绝旧五数组，不保留隐藏兼容解码路径。
        if (listOf("facts", "edges", "risks", "voices").any(body::has)) throw ObservationRejected("OBS_V12_SCHEMA_REQUIRED")
        val issues = ArrayList<String>()
        val rows = (0 until arr.length()).mapNotNull(arr::optJSONObject)
        val duplicatedIds = rows.groupingBy { it.text("id") }.eachCount().filterValues { it > 1 }.keys
        val validKeys = rows.map { it.text("id") }.filter { KEY.matches(it) && it !in duplicatedIds }.toSet()
        val people = rows.mapNotNull { row ->
            val id = row.text("id")
            if (id !in validKeys) { issues.add("OBS_DUPLICATE_OR_BAD_ID:$id"); return@mapNotNull null }
            val base = row.optJSONObject("base") ?: throw ObservationRejected("OBS_NO_BASE:$id")
            val name = opt(base.optJSONObject("name"), n, "$id.name")
                ?: throw ObservationRejected("OBS_NAME_MISSING:$id")
            if (name.value in PRONOUNS || name.value.isBlank()) { issues.add("OBS_INVALID_NAME:$id"); return@mapNotNull null }
            var gender = opt(base.optJSONObject("gender"), n, "$id.gender")
            var age = opt(base.optJSONObject("age"), n, "$id.age")
            val g = normalizeGender(gender?.value.orEmpty())
            val a = normalizeAge(age?.value.orEmpty())
            if (g !in GENDERS || a !in AGES) {
                if (!allowBaseFallback) throw ObservationRejected("OBS_UNKNOWN_GENDER_OR_AGE:$id")
                val first = (ints(row.optJSONArray("says"), n) + ints(row.optJSONArray("mentions"), n)).minOrNull()
                    ?: throw ObservationRejected("OBS_NO_BASE_FALLBACK_LINE:$id")
                val fallback = EvidenceMap(mapOf("D" to listOf(first)))
                gender = if (g in GENDERS) gender else OptObs("男", fallback)
                age = if (a in AGES) age else OptObs("青年", fallback)
                issues.add("OBS_BASE_FALLBACK_D:$id")
            }
            if (gender == null || age == null) throw ObservationRejected("OBS_NO_BASE_EVIDENCE:$id")
            val says = ints(row.optJSONArray("says"), n).filter { s1Speakers[it] != null && s1Speakers[it] != "旁白" }
            val kind = if (says.isEmpty()) "被提及人" else "说话人"
            if (row.text("kind") != kind) issues.add("OBS_KIND_REPAIRED:$id")
            val role = row.text("roleType").takeIf { it in ROLES } ?: throw ObservationRejected("OBS_ROLE_TYPE:$id")
            val aliases = objects(base.optJSONArray("aliases")).mapNotNull { alias ->
                val value = alias.text("value")
                if (value.isBlank() || normalize(value) == normalize(name.value)) return@mapNotNull null
                val ev = evidence(alias.optJSONObject("ev"), n)
                if (ev.lines.isEmpty()) { issues.add("OBS_ALIAS_NO_EVIDENCE:$id"); return@mapNotNull null }
                AliasObs(value, alias.text("type").ifBlank { "其他" }, ev)
            }
            val details = row.optJSONObject("details") ?: JSONObject()
            fun values(key: String) = mergeOptions(objects(details.optJSONArray(key)).mapNotNull {
                runCatching { opt(it, n, "$id.$key") }.getOrElse {
                    issues.add("OBS_DETAIL_NO_VALID_EVIDENCE:$id.$key"); null
                }
            })
            val relations = objects(details.optJSONArray("relations")).mapNotNull { rel ->
                val targetId = rel.text("targetId").takeIf { it in validKeys && it != id }
                if (rel.text("targetId") == id) { issues.add("OBS_RELATION_SELF:$id"); return@mapNotNull null }
                val ev = evidence(rel.optJSONObject("ev"), n)
                val target = rel.text("target")
                val relation = rel.text("relation")
                if (target.isBlank() || relation.isBlank() || ev.lines.isEmpty()) return@mapNotNull null
                RelationObs(target, targetId, relation, ev)
            }
            val other = row.optJSONObject("other") ?: JSONObject()
            val risks = objects(other.optJSONArray("splitRisks")).mapNotNull { risk ->
                val targetId = risk.text("targetId").takeIf { it in validKeys && it != id }
                val ev = evidence(risk.optJSONObject("ev"), n)
                val rk = risk.text("kind")
                if (rk !in RISK_KINDS || ev.lines.isEmpty() || risk.text("targetId") == id) return@mapNotNull null
                SplitRiskObs(risk.text("target"), targetId, rk, risk.text("reason"), ev)
            }
            val changes = objects(other.optJSONArray("voiceChanges")).mapNotNull { voice ->
                val vk = voice.text("kind")
                val ev = evidence(voice.optJSONObject("ev"), n)
                val vg = normalizeGender(voice.text("targetGender"))
                val va = normalizeAge(voice.text("targetAge"))
                if (vk !in setOf("伪装", "回忆", "成长", "换躯壳") || ev.lines.isEmpty() || vg !in GENDERS || va !in AGES) return@mapNotNull null
                VoiceChangeObs(vk, voice.text("target"), voice.text("targetId").takeIf { it in validKeys && it != id },
                    vg, va, voice.text("targetRoleType").takeIf { it in ROLES } ?: role,
                    ints(voice.optJSONArray("lines"), n).filter { it in says },
                    voice.text("continuity").takeIf { it in setOf("scene", "continues", "ends") } ?: "scene", ev)
            }
            PersonObsV2(id, kind, role, says, ints(row.optJSONArray("mentions"), n),
                BaseObs(name, mergeAliases(aliases, name.value), gender.copy(value = normalizeGender(gender.value)), age.copy(value = normalizeAge(age.value))),
                DetailsObs(values("identity"), values("appearance"), values("behavior"), values("ability"), relations, values("psychology"), values("actions")),
                OtherObs(risks, changes))
        }
        val claims = people.flatMap { p -> p.says.map { it to p.id } }.groupBy({ it.first }, { it.second })
        val disputed = claims.filterValues { it.size > 1 }.keys
        if (disputed.isNotEmpty()) issues.add("OBS_SAYS_CONFLICT:${disputed.sorted()}")
        val safe = people.map { p ->
            val says = p.says - disputed
            p.copy(says = says, kind = if (says.isEmpty()) "被提及人" else "说话人",
                other = p.other.copy(voiceChanges = p.other.voiceChanges.map { it.copy(lines = it.lines.filter(says::contains)) }))
        }.toMutableList()
        val covered = safe.flatMap { it.says }.toSet()
        val missing = s1Speakers.filter { (line, speaker) -> line in 1..n && speaker != "旁白" && line !in covered }.keys.sorted()
        if (missing.isNotEmpty()) {
            val ev = EvidenceMap(mapOf("D" to missing.take(1)))
            safe.add(PersonObsV2("L_PENDING", "说话人", "路人", missing, emptyList(),
                BaseObs(OptObs("待辨", ev), emptyList(), OptObs("男", ev), OptObs("青年", ev))))
        }
        return ObservationResult(mergeLocalAliasesSafe(safe), issues, safe.toList())
    }

    fun evidence(o: JSONObject?, n: Int): EvidenceMap {
        if (o == null) return EvidenceMap()
        return EvidenceMap(EvidenceMap.GRADES.mapNotNull { grade ->
            ints(o.optJSONArray(grade), n).takeIf { it.isNotEmpty() }?.let { grade to it }
        }.toMap())
    }

    private fun opt(o: JSONObject?, n: Int, label: String): OptObs? {
        if (o == null) return null
        val value = o.text("value")
        val ev = evidence(o.optJSONObject("ev"), n)
        if (value.isBlank()) return null
        if (ev.lines.isEmpty()) throw ObservationRejected("OBS_NO_EVIDENCE:$label")
        return OptObs(value, ev)
    }
    private fun ints(a: JSONArray?, n: Int): List<Int> = if (a == null) emptyList() else (0 until a.length())
        .mapNotNull { index -> (a.opt(index) as? Number)?.let { if (it.toDouble() == it.toInt().toDouble()) it.toInt() else null } }
        .filter { it in 1..n }.distinct().sorted()
    private fun objects(a: JSONArray?): List<JSONObject> = if (a == null) emptyList() else (0 until a.length()).mapNotNull(a::optJSONObject)
    private fun JSONObject.text(key: String): String = (opt(key) as? String)?.trim().orEmpty().takeUnless { it.equals("null", true) }.orEmpty()
    private fun normalize(value: String) = RaNameUtils.normalize(value)
    fun normalizeGender(raw: String): String = when (raw.trim()) { "男性", "男人", "男生" -> "男"; "女性", "女人", "女生" -> "女"; else -> raw.trim() }
    fun normalizeAge(raw: String): String = when (raw.trim()) {
        "男童", "女童", "儿童", "幼童" -> "幼年"; "少女", "少年男", "少年女" -> "少年"
        "男青年", "女青年" -> "青年"; "男中年", "女中年" -> "中年"; "男老年", "女老年", "老人" -> "老年"
        else -> raw.trim()
    }

    private fun mergeAliases(rows: List<AliasObs>, name: String): List<AliasObs> = rows.filter { normalize(it.value) != normalize(name) }
        .groupBy { normalize(it.value) }.values.map { it.first().copy(ev = it.map(AliasObs::ev).reduce(EvidenceMap::plus)) }

    /** 先检查整个已聚合组的身份边界，避免 A↔B↔C 链式链接绕过 A/C splitRisk。 */
    private fun mergeLocalAliasesSafe(input: List<PersonObsV2>): List<PersonObsV2> {
        val out = input.toMutableList()
        val origins = input.associate { it.id to mutableSetOf(it.id) }.toMutableMap()
        val remap = input.associate { it.id to it.id }.toMutableMap()
        fun root(id: String): String = remap[id]?.let { if (it == id) id else root(it) } ?: id
        fun boundary(a: PersonObsV2, b: PersonObsV2): Boolean {
            val aIds = origins.getValue(a.id); val bIds = origins.getValue(b.id)
            return (a.other.splitRisks.any { r -> r.targetId in bIds || normalize(r.target) == normalize(b.name) } ||
                b.other.splitRisks.any { r -> r.targetId in aIds || normalize(r.target) == normalize(a.name) })
        }
        fun intersects(a: PersonObsV2, b: PersonObsV2): Boolean {
            if (normalize(a.name) == normalize(b.name)) return true
            fun match(owner: PersonObsV2, other: PersonObsV2) = owner.base.aliases.any {
                hasStrongEvidence(it.ev) && normalize(it.value).length >= 2 &&
                    !RaNameUtils.isBareClassName(it.value) && normalize(it.value) == normalize(other.name) &&
                    other.roleType != "路人"
            }
            return match(a, b) || match(b, a)
        }
        var i = 0
        while (i < out.size) {
            var j = i + 1
            while (j < out.size) {
                val a = out[i]; val b = out[j]
                if (a.id == "L_PENDING" || b.id == "L_PENDING" || a.roleType == "路人" || b.roleType == "路人" ||
                    boundary(a, b) || !intersects(a, b) ||
                    (a.base.gender.value != b.base.gender.value && a.base.gender.ev.grade != "D" && b.base.gender.ev.grade != "D")) { j++; continue }
                val chooseB = (isStrongGrade(b.base.name.ev.grade) && !isStrongGrade(a.base.name.ev.grade)) ||
                    (isStrongGrade(b.base.name.ev.grade) == isStrongGrade(a.base.name.ev.grade) && b.name.length > a.name.length)
                val name = if (chooseB) b.base.name else a.base.name
                fun stronger(x: OptObs, y: OptObs) = if (EvidenceMap.GRADES.indexOf(y.ev.grade) in 0 until EvidenceMap.GRADES.indexOf(x.ev.grade)) y else x
                val aliases = a.base.aliases + b.base.aliases + listOf(a.base.name, b.base.name).filter { normalize(it.value) != normalize(name.value) }.map { AliasObs(it.value, "其他", it.ev) }
                out[i] = a.copy(kind = if (a.says.isNotEmpty() || b.says.isNotEmpty()) "说话人" else "被提及人",
                    says = (a.says + b.says).distinct().sorted(), mentions = (a.mentions + b.mentions).distinct().sorted(),
                    base = BaseObs(name, mergeAliases(aliases, name.value), stronger(a.base.gender, b.base.gender), stronger(a.base.age, b.base.age)),
                    details = a.details.plus(b.details), other = OtherObs(a.other.splitRisks + b.other.splitRisks, a.other.voiceChanges + b.other.voiceChanges))
                origins.getValue(a.id).addAll(origins.getValue(b.id)); remap[b.id] = a.id
                out.removeAt(j)
            }
            i++
        }
        return out.map { person ->
            person.copy(
                details = person.details.copy(relations = person.details.relations.map {
                    it.copy(targetId = it.targetId?.let(::root))
                }.filter { it.targetId != person.id }),
                other = person.other.copy(
                    splitRisks = person.other.splitRisks.map { it.copy(targetId = it.targetId?.let(::root)) },
                    voiceChanges = person.other.voiceChanges.map { it.copy(targetId = it.targetId?.let(::root)) },
                ),
            )
        }
    }
}
