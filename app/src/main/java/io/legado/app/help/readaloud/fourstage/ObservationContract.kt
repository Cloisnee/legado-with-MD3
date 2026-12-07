package io.legado.app.help.readaloud.fourstage

import org.json.JSONArray
import org.json.JSONObject

/** S2 七大主题大类（彻底替代 36 个英文细码）。 */
enum class ObsGroup(val storage: String) {
    IDENTITY("IDENTITY"),
    APPEARANCE("APPEARANCE"),
    BEHAVIOR("BEHAVIOR"),
    RELATION("RELATION"),
    TIMELINE("TIMELINE"),
    ABILITY("ABILITY"),
    PSYCHOLOGY("PSYCHOLOGY");

    companion object {
        fun of(raw: String): ObsGroup? = entries.firstOrNull { it.storage == raw.trim().uppercase() }
            ?: when (raw.trim().uppercase()) {
                "身份", "基本身份", "身份与阵营" -> IDENTITY
                "外貌", "体貌", "外貌体貌" -> APPEARANCE
                "语言", "行为", "语言行为" -> BEHAVIOR
                "关系", "社会关系" -> RELATION
                "事件", "轨迹", "事件轨迹" -> TIMELINE
                "能力", "资源", "能力资源", "能力与资源" -> ABILITY
                "心理", "动机", "心理动机" -> PSYCHOLOGY
                else -> null
            }
    }
}

data class GenderObs(
    val value: String = "未知",
    val state: String = "存疑",
    val grade: String? = null,
    val refs: List<IntRange> = emptyList(),
)

data class AgeObs(
    val value: String = "未知",
    val state: String = "存疑",
    val grade: String? = null,
    val refs: List<IntRange> = emptyList(),
)

data class AliasObs(
    val surface: String,
    val type: String = "其他",
    val refs: List<IntRange> = emptyList(),
    val grade: String = "C",
    val mode: String = "叙述",
    val polarity: String = "肯定",
)

data class PersonObs(
    val key: String,
    val name: String,
    val roleType: String,
    val says: List<Int> = emptyList(),
    val mentions: List<Int> = emptyList(),
    val aliases: List<AliasObs> = emptyList(),
    val gender: GenderObs = GenderObs(),
    val age: AgeObs = AgeObs(),
)

data class FactObs(
    val key: String,
    val sub: String,
    val group: ObsGroup,
    val subKind: String,
    val value: String,
    val other: String? = null,
    val direction: String? = null,
    val strength: String? = null,
    val storyTime: String? = null,
    val scope: String = "现场",
    val mode: String = "叙述",
    val polarity: String = "肯定",
    val grade: String = "C",
    val refs: List<IntRange> = emptyList(),
)

data class EdgeObs(
    val left: String,
    val right: String,
    val kind: String,
    val mode: String = "叙述",
    val polarity: String = "肯定",
    val grade: String = "C",
    val refs: List<IntRange> = emptyList(),
    /** 客体在本章无人物条目时只保留原文名称（不建角色）。 */
    val external: String? = null,
    val scope: String = "现场",
)

data class RiskObs(
    val left: String,
    val right: String?,
    val surface: String,
    val reason: String,
    val refs: List<IntRange> = emptyList(),
)

data class VoiceObs(
    val sub: String,
    val kind: String,
    val label: String,
    val targetGender: String,
    val targetAgeBand: String,
    val targetRoleType: String,
    val targetDesc: String = "",
    val apply: List<IntRange> = emptyList(),
    val refs: List<IntRange> = emptyList(),
    val continuity: String = "scene",
    val grade: String = "C",
    val mode: String = "叙述",
    val polarity: String = "肯定",
    val scope: String = "现场",
    /** 是否满足自动换声的 A/B 肯定门槛（由程序判定，不信任模型自报）。 */
    val eligibleForCasting: Boolean = false,
)

data class ObservationResult(
    val people: List<PersonObs>,
    val facts: List<FactObs>,
    val edges: List<EdgeObs>,
    val risks: List<RiskObs>,
    val voices: List<VoiceObs>,
    val issues: List<String> = emptyList(),
    val noUsableFacts: Boolean = false,
)

class ObservationRejected(message: String) : Exception(message)

object ObservationContract {

    private val KEY = Regex("^[LF][0-9]+$")
    private val PRONOUNS = setOf("他", "她", "它", "他们", "她们", "我", "你", "您", "我们", "你们", "众人", "有人", "某人")
    private val GENDERS = setOf("男", "女", "未知")
    private val AGES = setOf("幼年", "少年", "青年", "中年", "老年", "未知")
    private val ROLE_TYPES = setOf("核心", "路人", "特殊")
    private val GRADES = setOf("A", "B", "C", "D")
    private val MODES = setOf("叙述", "自述", "他述", "对话", "传闻", "推测", "模仿")
    private val POLARITIES = setOf("肯定", "否定", "存疑", "不确定")
    private val SCOPES = setOf("现场", "回忆", "原剧情", "想象", "仅提及", "传闻")
    private val ALIAS_TYPES = setOf("昵称", "排行称谓", "头衔", "绰号", "化名", "剧情身份", "自称", "其他")

    /**
     * 中文 subKind 同义词表：覆盖 06 表 61 项，并兼容模型误写的英文细码。
     * key 为规范化（小写、去空格/下划线）后的词。
     */
    private val SUBKIND_SYNONYMS: Map<String, Pair<ObsGroup, String>> = buildMap {
        fun add(group: ObsGroup, canonical: String, vararg aliases: String) {
            put(canonical.lowercase(), group to canonical)
            aliases.forEach { put(it.lowercase().replace("_", "").replace(" ", ""), group to canonical) }
        }
        // IDENTITY
        add(ObsGroup.IDENTITY, "剧情状态", "剧情实体状态", "IDENTITYSTATE", "STATUS", "PLOTSTATE")
        add(ObsGroup.IDENTITY, "性别", "GENDER", "SEX")
        add(ObsGroup.IDENTITY, "年龄", "AGE", "年龄细节", "AGEDETAIL", "AGE_RANGE")
        add(ObsGroup.IDENTITY, "籍贯出身", "籍贯", "出身", "ORIGIN", "HOMETOWN", "BIRTHPLACE")
        add(ObsGroup.IDENTITY, "职业", "身份职业", "身份", "OCCUPATION", "JOB", "ROLE", "PROFESSION")
        add(ObsGroup.IDENTITY, "势力组织", "组织", "势力", "FACTION", "ORGANIZATION", "AFFILIATION", "CAMP")
        add(ObsGroup.IDENTITY, "社会阶层", "阶层", "CLASS", "SOCIALCLASS", "SOCIAL_CLASS")
        add(ObsGroup.IDENTITY, "伪装身份", "化名伪装", "化名", "DISGUISE", "COVER", "FALSE_IDENTITY")
        // APPEARANCE
        add(ObsGroup.APPEARANCE, "身高体型", "身高", "体型", "HEIGHT", "BODY", "BUILD", "FIGURE")
        add(ObsGroup.APPEARANCE, "面部特征", "面容", "FACE", "FACIAL", "FACE_FEATURE")
        add(ObsGroup.APPEARANCE, "标志特征", "标志", "胎记", "疤痕", "MARK", "FEATURE", "SCAR", "BIRTHMARK")
        add(ObsGroup.APPEARANCE, "穿着配饰", "惯常穿着", "穿着", "服饰", "OUTFIT", "CLOTHING", "DRESS", "ACCESSORY")
        add(ObsGroup.APPEARANCE, "体貌矛盾", "矛盾", "CONTRADICTION", "BODY_CONTRADICTION")
        // BEHAVIOR
        add(ObsGroup.BEHAVIOR, "自称习惯", "自称", "SELF_REFERENCE", "SELFADDRESS")
        add(ObsGroup.BEHAVIOR, "口头禅", "口头语", "CATCHPHRASE", "PET_PHRASE")
        add(ObsGroup.BEHAVIOR, "称呼习惯", "称呼他人", "称呼", "ADDRESSING", "NAMING_HABIT")
        add(ObsGroup.BEHAVIOR, "说话方式", "语言风格", "SPEECH_STYLE", "WAY_OF_SPEAKING", "TONE")
        add(ObsGroup.BEHAVIOR, "习惯动作", "动作习惯", "HABIT", "HABITUAL_ACTION", "GESTURE")
        add(ObsGroup.BEHAVIOR, "行为模式", "行为", "BEHAVIOR_PATTERN", "PATTERN")
        add(ObsGroup.BEHAVIOR, "道具共现", "语言与道具共现", "PROP", "PROP_COOCCURRENCE")
        // RELATION
        add(ObsGroup.RELATION, "关系类型", "关系", "RELATION_TYPE", "RELATIONSHIP")
        add(ObsGroup.RELATION, "关系方向", "方向", "DIRECTION", "RELATION_DIRECTION")
        add(ObsGroup.RELATION, "关系强度", "强度", "STRENGTH", "RELATION_STRENGTH")
        add(ObsGroup.RELATION, "起止章节", "关系期间", "PERIOD", "RELATION_PERIOD")
        add(ObsGroup.RELATION, "关系依据", "依据", "PROOF", "RELATION_PROOF")
        add(ObsGroup.RELATION, "家族区分", "同姓家族", "FAMILY", "FAMILY_DISTINGUISH")
        // TIMELINE
        add(ObsGroup.TIMELINE, "关键事件", "事件", "EVENT", "KEY_EVENT")
        add(ObsGroup.TIMELINE, "状态变更", "身份变更", "STATE_CHANGE", "STATUS_CHANGE")
        add(ObsGroup.TIMELINE, "在场人物", "同场人物", "PEERS", "PRESENCE", "ON_SCENE")
        add(ObsGroup.TIMELINE, "首次登场", "初登场", "FIRST_APPEARANCE")
        add(ObsGroup.TIMELINE, "末次登场", "LAST_APPEARANCE")
        // ABILITY
        add(ObsGroup.ABILITY, "技能特长", "技能", "SKILL", "TALENT", "SPECIALTY")
        add(ObsGroup.ABILITY, "武器道具", "武器", "道具", "WEAPON", "ITEM", "TOOL", "PROPERTY")
        add(ObsGroup.ABILITY, "财物经济", "财物", "经济", "WEALTH", "MONEY", "ECONOMY")
        add(ObsGroup.ABILITY, "人脉资源", "人脉", "资源", "CONNECTION", "RESOURCE", "NETWORK")
        add(ObsGroup.ABILITY, "弱点把柄", "弱点", "把柄", "WEAKNESS", "LEVERAGE", "FLAW")
        // PSYCHOLOGY
        add(ObsGroup.PSYCHOLOGY, "核心目标", "目标", "欲望", "GOAL", "DESIRE", "MOTIVE")
        add(ObsGroup.PSYCHOLOGY, "恐惧顾忌", "恐惧", "顾忌", "FEAR", "CONCERN", "WORRY")
        add(ObsGroup.PSYCHOLOGY, "秘密", "SECRET")
        add(ObsGroup.PSYCHOLOGY, "立场倾向", "立场", "道德倾向", "STANCE", "MORAL", "ALLEGIANCE")
        add(ObsGroup.PSYCHOLOGY, "心理变化", "心理转变", "PSYCH_CHANGE", "MENTAL_CHANGE")
    }

    fun normalizeSubKind(raw: String): Pair<ObsGroup, String>? {
        val key = raw.trim().lowercase().replace("_", "").replace(" ", "")
        SUBKIND_SYNONYMS[raw.trim().lowercase()]?.let { return it }
        SUBKIND_SYNONYMS[key]?.let { return it }
        val group = ObsGroup.of(raw) ?: return null
        return group to raw.trim().ifBlank { "其他" }
    }

    fun decode(raw: String, slot: String, n: Int, s1Speakers: Map<Int, String>): ObservationResult {
        val (json, duplicates) = try {
            FourStageJson.decodeObject(raw)
        } catch (e: JsonShapeException) {
            throw ObservationRejected("OBS_JSON:${e.message}")
        }
        // 02 §1：等价重键（含 Unicode 转义）整章拒收，不能先让 JSONObject 覆盖再继续收叶。
        if (duplicates.isNotEmpty()) {
            throw ObservationRejected("OBS_DUPLICATE_KEY:${duplicates.first()}")
        }
        val root = try { JSONObject(json) } catch (e: Exception) {
            throw ObservationRejected("OBS_JSON_PARSE:${e.localizedMessage}")
        }
        val chapters = root.optJSONObject("chapters") ?: throw ObservationRejected("OBS_NO_CHAPTERS")
        val body = chapters.optJSONObject(slot) ?: throw ObservationRejected("OBS_WRONG_SLOT")
        val peopleArr = body.optJSONArray("people") ?: throw ObservationRejected("OBS_NO_PEOPLE")
        val factsArr = body.optJSONArray("facts") ?: throw ObservationRejected("OBS_NO_FACTS")
        val edgesArr = body.optJSONArray("edges") ?: throw ObservationRejected("OBS_NO_EDGES")
        val risksArr = body.optJSONArray("risks") ?: throw ObservationRejected("OBS_NO_RISKS")
        val voicesArr = body.optJSONArray("voices") ?: throw ObservationRejected("OBS_NO_VOICES")
        val issues = ArrayList<String>()

        val people = LinkedHashMap<String, PersonObs>()
        // 重复 L 键必须两侧都隔离，绝不保留第一个后继续用其 says 认领台词。
        val personKeyCounts = HashMap<String, Int>()
        for (i in 0 until peopleArr.length()) {
            val key = peopleArr.optJSONObject(i)?.optString("key")?.trim().orEmpty()
            if (key.isNotEmpty()) personKeyCounts[key] = (personKeyCounts[key] ?: 0) + 1
        }
        val duplicatePersonKeys = personKeyCounts.filterValues { it > 1 }.keys
        for (i in 0 until peopleArr.length()) {
            val o = peopleArr.optJSONObject(i) ?: continue
            val key = o.optString("key").trim()
            if (!KEY.matches(key) || !key.startsWith("L")) {
                issues.add("OBS_BAD_PERSON_KEY[$i]")
                continue
            }
            if (key in duplicatePersonKeys) {
                issues.add("OBS_DUP_PERSON:$key")
                continue
            }
            if (people.containsKey(key)) {
                issues.add("OBS_DUP_PERSON:$key")
                continue
            }
            val name = o.optString("name").trim()
            if (name.isEmpty() || name in PRONOUNS) {
                issues.add("OBS_BAD_NAME:$key")
                continue
            }
            var roleType = o.optString("roleType").trim()
            if (roleType !in ROLE_TYPES) {
                issues.add("OBS_ROLE_DEFAULT:$key")
                roleType = if (roleType.contains("特殊")) "特殊" else "路人"
            }
            val says = ints(o.optJSONArray("says"), n, issues, "says:$key")
            val mentions = ints(o.optJSONArray("mentions"), n, issues, "mentions:$key")
            val aliases = buildList {
                val arr = o.optJSONArray("aliases") ?: JSONArray()
                for (j in 0 until arr.length()) {
                    val a = arr.optJSONObject(j) ?: continue
                    val surface = a.optString("surface").trim()
                    if (surface.isEmpty()) continue
                    val type = a.optString("type", "其他").trim().takeIf { it in ALIAS_TYPES } ?: "其他"
                    val grade = normalizeGrade(a.optString("grade", "C"), issues, "alias")
                    add(AliasObs(surface, type, ranges(a.optJSONArray("refs"), n, issues, "alias:$surface"),
                        grade, mode(a.optString("mode", "叙述")), polarity(a.optString("polarity", "肯定"))))
                }
            }
            val gender = parseGender(o.optJSONObject("gender"), n, issues, key)
            val age = parseAge(o.optJSONObject("age"), n, issues, key)
            people[key] = PersonObs(key, name, roleType, says, mentions, aliases, gender, age)
        }
        // 全旁白章允许本章没有任何人物/提及；有台词时下面的 says 守卫会自动建 L_PENDING。

        // 3. says 守卫：只允许 S1 人物/待辨编号；同一发话号被两组同时认领 → 剔除冲突并转待辨。
        val dialogueNumbers = s1Speakers.filterValues { it != "旁白" }.keys
        val claims = HashMap<Int, MutableList<String>>()
        val guardedPeople = people.mapValues { (key, person) ->
            val accepted = person.says.filter { no ->
                if (no !in dialogueNumbers) {
                    issues.add("OBS_SAYS_NOT_DIALOGUE:$key#$no")
                    false
                } else {
                    claims.getOrPut(no) { ArrayList() }.add(key)
                    true
                }
            }
            person.copy(says = accepted)
        }.toMutableMap()
        claims.filterValues { it.size > 1 }.forEach { (no, keys) ->
            issues.add("OBS_SAYS_CONFLICT:$no:${keys.joinToString("+")}")
            keys.forEach { key ->
                guardedPeople[key]?.let { guardedPeople[key] = it.copy(says = it.says - no) }
            }
        }
        // S1 有合法台词号未被任何 L 覆盖 → 自动建本章临时待辨组保底。
        val covered = guardedPeople.values.flatMapTo(HashSet()) { it.says }
        val missing = dialogueNumbers.filter { it !in covered }
        if (missing.isNotEmpty()) {
            issues.add("OBS_UNCOVERED_DIALOGUE:${missing.size}")
            guardedPeople[PENDING_KEY] = PersonObs(
                key = PENDING_KEY,
                name = "待辨",
                roleType = "路人",
                says = missing,
            )
        }

        val facts = ArrayList<FactObs>()
        val factKeys = HashSet<String>()
        val factKeyCounts = HashMap<String, Int>()
        for (i in 0 until factsArr.length()) {
            val key = factsArr.optJSONObject(i)?.optString("key")?.trim().orEmpty()
            if (key.isNotEmpty()) factKeyCounts[key] = (factKeyCounts[key] ?: 0) + 1
        }
        val duplicateFactKeys = factKeyCounts.filterValues { it > 1 }.keys
        for (i in 0 until factsArr.length()) {
            val o = factsArr.optJSONObject(i) ?: continue
            val key = o.optString("key").trim()
            if (key in duplicateFactKeys) {
                issues.add("OBS_DUP_OR_BAD_FACT:$key")
                continue
            }
            if (!KEY.matches(key) || !key.startsWith("F") || !factKeys.add(key)) {
                issues.add("OBS_DUP_OR_BAD_FACT:${key.ifBlank { i.toString() }}")
                continue
            }
            val sub = o.optString("sub").trim()
            if (sub !in guardedPeople) {
                issues.add("OBS_FACT_SUB_MISSING:$key")
                continue
            }
            val groupRaw = o.optString("group").trim()
            val subKindRaw = o.optString("subKind").trim()
            val normalized = normalizeSubKind(subKindRaw)
                ?: ObsGroup.of(groupRaw)?.let { it to subKindRaw.ifBlank { "其他" } }
            if (normalized == null) {
                issues.add("OBS_BAD_GROUP:$key")
                continue
            }
            val (group, subKind) = normalized
            val value = o.optString("value").trim()
            if (value.isEmpty()) {
                issues.add("OBS_EMPTY_FACT:$key")
                continue
            }
            var other = o.optStringExt("other")
            if (group != ObsGroup.RELATION) other = null
            if (group == ObsGroup.RELATION && (other == null || other !in guardedPeople || other == sub)) {
                // RELATION 端点必须同槽存在且不能指向自己。
                issues.add("OBS_RELATION_ENDPOINT:$key")
                continue
            }
            val refs = ranges(o.optJSONArray("refs"), n, issues, "fact:$key")
            if (refs.isEmpty()) {
                issues.add("OBS_FACT_NO_REFS:$key")
                continue
            }
            facts.add(
                FactObs(
                    key, sub, group, subKind, value, other,
                    o.optStringExt("direction"), o.optStringExt("strength"), o.optStringExt("storyTime"),
                    scope(o.optString("scope", "现场")), mode(o.optString("mode", "叙述")),
                    polarity(o.optString("polarity", "肯定")),
                    normalizeGrade(o.optString("grade", "C"), issues, "fact:$key"), refs,
                ),
            )
        }

        val edges = ArrayList<EdgeObs>()
        for (i in 0 until edgesArr.length()) {
            val o = edgesArr.optJSONObject(i) ?: continue
            val left = o.optString("left").trim()
            val right = o.optString("right").trim()
            val kind = o.optString("kind").trim().uppercase()
            val external = if (right in guardedPeople) null else
                o.optString("rightName").trim().ifBlank { o.optString("value").trim() }
                    .takeIf { it.isNotEmpty() && kind in setOf("SAME", "DIFFERENT") }
            if (left !in guardedPeople || (right !in guardedPeople && external == null) ||
                (right == left && right.isNotEmpty()) ||
                kind !in setOf("SAME", "DIFFERENT", "SHARES_BODY", "IMPERSONATES")
            ) {
                issues.add("OBS_BAD_EDGE[$i]")
                continue
            }
            edges.add(
                EdgeObs(
                    left, right, kind, mode(o.optString("mode", "叙述")),
                    polarity(o.optString("polarity", "肯定")),
                    normalizeGrade(o.optString("grade", "C"), issues, "edge:$i"),
                    ranges(o.optJSONArray("refs"), n, issues, "edge:$i"),
                    external,
                    scope(o.optString("scope", "现场")),
                ),
            )
        }

        val risks = ArrayList<RiskObs>()
        for (i in 0 until risksArr.length()) {
            val o = risksArr.optJSONObject(i) ?: continue
            val left = o.optString("left").trim()
            if (left !in guardedPeople) { issues.add("OBS_BAD_RISK[$i]"); continue }
            val right = o.optStringExt("right")
            risks.add(RiskObs(left, right?.takeIf { it in guardedPeople }, o.optString("surface"),
                o.optString("reason"), ranges(o.optJSONArray("refs"), n, issues, "risk:$i")))
        }

        val voices = ArrayList<VoiceObs>()
        for (i in 0 until voicesArr.length()) {
            val o = voicesArr.optJSONObject(i) ?: continue
            val sub = o.optString("sub").trim()
            val person = guardedPeople[sub]
            if (person == null) { issues.add("OBS_VOICE_SUB_MISSING[$i]"); continue }
            val kind = o.optString("kind").trim().uppercase()
            if (kind !in setOf("AGE_PERIOD", "DISGUISE", "BODY")) { issues.add("OBS_VOICE_KIND[$i]"); continue }
            val targetGender = o.optString("targetGender").trim().takeIf { it in GENDERS }
                ?: person.gender.value.takeIf { it in GENDERS } ?: "未知"
            val targetAge = o.optString("targetAgeBand").trim().takeIf { it in AGES }
                ?: person.age.value.takeIf { it in AGES } ?: "未知"
            val targetRole = o.optString("targetRoleType").trim().takeIf { it in ROLE_TYPES } ?: person.roleType
            val applyRaw = ranges(o.optJSONArray("apply"), n, issues, "voice:$i")
            val saysSet = person.says.toSet()
            // 04 §B / 02 §3.4：apply 必须是本人 says 的子集，只做真实交集，绝不保留越权编号。
            val apply = mergeRanges(applyRaw.mapNotNull { range ->
                val hit = range.filter { it in saysSet }
                if (hit.isEmpty()) null else hit.first()..hit.last()
            })
            if (apply.isEmpty()) { issues.add("OBS_VOICE_APPLY_EMPTY[$i]"); continue }
            val grade = normalizeGrade(o.optString("grade", "C"), issues, "voice:$i")
            val modeValue = mode(o.optString("mode", "叙述"))
            val polarityValue = polarity(o.optString("polarity", "肯定"))
            val scopeValue = scope(o.optString("scope", "现场"))
            val refs = ranges(o.optJSONArray("refs"), n, issues, "voice:$i")
            voices.add(
                VoiceObs(
                    sub, kind, o.optString("label").ifBlank { "变声方案" }, targetGender, targetAge, targetRole,
                    o.optString("targetDesc"), apply, refs,
                    o.optString("continuity", "scene").takeIf { it in setOf("scene", "continues", "ends") } ?: "scene",
                    grade, modeValue, polarityValue, scopeValue,
                    eligibleForCasting = refs.isNotEmpty() && grade in setOf("A", "B") &&
                        polarityValue == "肯定" &&
                        modeValue !in setOf("传闻", "推测", "模仿") && scopeValue != "想象",
                ),
            )
        }
        return ObservationResult(
            guardedPeople.values.toList(), facts, edges, risks, voices, issues,
            noUsableFacts = facts.isEmpty(),
        )
    }

    private const val PENDING_KEY = "L_PENDING"

    private fun parseGender(o: JSONObject?, n: Int, issues: MutableList<String>, key: String): GenderObs {
        if (o == null) { issues.add("OBS_GENDER_MISSING:$key"); return GenderObs() }
        val value = o.optString("value").trim().takeIf { it in GENDERS } ?: "未知"
        if (value == "未知") return GenderObs("未知", "存疑", null, emptyList())
        return GenderObs(
            value,
            o.optString("state", "存疑").takeIf { it in setOf("已确认", "推定", "存疑", "冲突") } ?: "存疑",
            o.optString("grade").takeIf { it in GRADES },
            ranges(o.optJSONArray("refs"), n, issues, "gender:$key"),
        )
    }

    private fun parseAge(o: JSONObject?, n: Int, issues: MutableList<String>, key: String): AgeObs {
        if (o == null) { issues.add("OBS_AGE_MISSING:$key"); return AgeObs() }
        val value = o.optString("value").trim().takeIf { it in AGES } ?: "未知"
        if (value == "未知") return AgeObs("未知", "存疑", null, emptyList())
        return AgeObs(
            value,
            o.optString("state", "存疑").takeIf { it in setOf("已确认", "推定", "存疑", "冲突") } ?: "存疑",
            o.optString("grade").takeIf { it in GRADES },
            ranges(o.optJSONArray("refs"), n, issues, "age:$key"),
        )
    }

    private fun ints(arr: JSONArray?, n: Int, issues: MutableList<String>, label: String): List<Int> {
        if (arr == null) return emptyList()
        val out = ArrayList<Int>()
        for (i in 0 until arr.length()) {
            val value = arr.optInt(i, -1)
            if (value in 1..n) out.add(value) else issues.add("OBS_REF_OUT_OF_RANGE:$label#$i")
        }
        return out.distinct().sorted()
    }

    fun ranges(arr: JSONArray?, n: Int, issues: MutableList<String>, label: String): List<IntRange> {
        if (arr == null) return emptyList()
        val out = ArrayList<IntRange>()
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i)
            if (pair == null || pair.length() < 2) { issues.add("OBS_REF_SHAPE:$label#$i"); continue }
            val start = pair.optInt(0, -1)
            val end = pair.optInt(1, -1)
            if (start < 1 || end < start || end > n) {
                issues.add("OBS_REF_OUT_OF_RANGE:$label#$i")
                continue
            }
            out.add(start..end)
        }
        return mergeRanges(out)
    }

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) return ranges
        val sorted = ranges.sortedBy { it.first }
        val out = ArrayList<IntRange>()
        var current = sorted.first()
        for (range in sorted.drop(1)) {
            current = if (range.first <= current.last + 1) current.first..maxOf(current.last, range.last)
            else { out.add(current); range }
        }
        out.add(current)
        return out
    }

    private fun normalizeGrade(raw: String, issues: MutableList<String>, label: String): String {
        val grade = raw.trim().uppercase()
        if (grade in GRADES) return grade
        issues.add("OBS_BAD_GRADE:$label")
        return "C"
    }

    private fun mode(raw: String) = raw.trim().takeIf { it in MODES }
        ?: if (raw.isBlank()) "叙述" else "未知"
    private fun polarity(raw: String) = raw.trim().takeIf { it in POLARITIES }
        ?: if (raw.isBlank()) "肯定" else "存疑"
    private fun scope(raw: String) = raw.trim().takeIf { it in SCOPES }
        ?: if (raw.isBlank()) "现场" else "未知"

    private fun JSONObject.optStringExt(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }
    }
}
