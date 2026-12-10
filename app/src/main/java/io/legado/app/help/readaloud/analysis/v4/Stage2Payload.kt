package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaNameUtils

/** S1 单句演绎结果：`ref` 是本章首发句号，不是跨章身份。 */
internal data class LineDirection(
    val seq: Int,
    val ref: String,
    val localKey: String,
    val name: String,
    val emotion: String,
    val instruction: String,
    val at: String,
    val narratorCorrection: Boolean = false,
    val narratorUnconfirmed: Boolean = false,
)

internal data class LineSpeaker(
    val localKey: String,
    val name: String,
    val surfaces: List<String>,
    val firstSeq: Int,
)

internal data class LineDirectionPayload(
    val lines: List<LineDirection>,
    val speakers: List<LineSpeaker>,
    val narratorCorrections: Int,
) {
    val seqMap: Map<Int, String>
        get() = lines.associate { it.seq to it.localKey }

    fun bySeq(seq: Int): LineDirection? = lines.firstOrNull { it.seq == seq }
}

/** 阶段2 输出：章内说话人（本地卡键）。 */
data class Stage2Speaker(
    val key: String,
    val name: String,
    val aliases: List<String> = emptyList(),
    val roleType: String = "",
    val gender: String = "",
    val ageBand: String = "",
    val genderSource: String = "inferred",
    val ageSource: String = "inferred",
) {
    val allNames: List<String>
        get() = (listOf(name) + aliases).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
}

/** 阶段2 输出：一条原文证据。 */
data class Stage2Evidence(
    val type: RaEvidenceType,
    /** 阶段 2 原始 kind（GENDER/AGE/OCCUPATION/…）：写属性观察时按真实种类落 key。 */
    val kind: String = "",
    val subjectKey: String,
    val objectKey: String?,
    val objectText: String,
    val chapter: Int,
    val paragraphIndex: Int,
    val start: Int,
    val end: Int,
    val quote: String,
    val detail: String = "",
    val scope: RaEvidenceScope = RaEvidenceScope.MAIN_TEXT,
    val verified: Boolean = true,
    val locator: String = "EXACT",
    val support: String = "DIRECT",
    val assertion: String = "AFFIRM",
    val anchorsJson: String = "",
    /** 02 §3.4：强动作四轴随证物保留，供 mergeSpeakers/CANNOT/别名快链统一复验。 */
    val mode: String = "叙述",
    val polarity: String = "肯定",
    val storyScope: String = "现场",
    val grade: String = "C",
    val state: String = "推定",
    val direction: String = "",
    val strength: String = "",
    /** 02 §3.4：原始闭区间编号，与 anchorsJson 的原文锚分开保存。 */
    val refsJson: String = "",
)

data class Stage2Payload(
    val seqMap: Map<Int, String>,
    val speakers: List<Stage2Speaker>,
    val mentions: List<Stage2Speaker>,
    val evidence: List<Stage2Evidence>,
)

internal fun Stage2Evidence.strongAction(): Boolean =
    type in setOf(RaEvidenceType.ALIAS_EQUAL, RaEvidenceType.CONTRADICTION) &&
        io.legado.app.help.readaloud.fourstage.isStrongGrade(grade) &&
        mode !in setOf("传闻", "推测", "模仿") && storyScope == "现场" &&
        quote.isNotBlank() && end > start && (type != RaEvidenceType.ALIAS_EQUAL || polarity == "肯定")

/** Apply only verified chapter evidence, with the identity constraints at the point of publication. */
internal fun Stage2Payload.mergeSpeakers(
    canMerge: (List<String>, List<String>) -> Boolean,
    log: (String) -> Unit = {},
): Stage2Payload {
    val verified = evidence.filter { it.verified && it.scope == RaEvidenceScope.MAIN_TEXT && it.strongAction() }
    val equalities = verified.filter { it.type == RaEvidenceType.ALIAS_EQUAL }
    if (speakers.size < 2) return this
    val denials = verified.filter { it.type == RaEvidenceType.CONTRADICTION }
    val splitRiskBlocks = evidence.filter { it.scope == RaEvidenceScope.MAIN_TEXT && it.kind == "分裂风险" }
    val keys = seqMap.toMutableMap()
    val groups = speakers.associateByTo(LinkedHashMap()) { it.key }
    val remap = speakers.associate { it.key to it.key }.toMutableMap()
    val firstLine = seqMap.entries.groupingBy { it.value }.fold(Int.MAX_VALUE) { first, entry ->
        minOf(first, entry.key)
    }
    fun crosses(proof: Stage2Evidence, from: Stage2Speaker, to: Stage2Speaker): Boolean {
        if (remap[proof.subjectKey] != from.key) return false
        return proof.objectKey?.let { remap[it] == to.key } ?: (proof.objectText in to.allNames)
    }

    fun splitBlocked(from: Stage2Speaker, to: Stage2Speaker): Boolean {
        fun hits(risk: Stage2Evidence, a: Stage2Speaker, b: Stage2Speaker): Boolean {
            if (remap[risk.subjectKey] != a.key) return false
            if (risk.objectKey != null && remap[risk.objectKey] == b.key) return true
            val target = risk.detail.ifBlank {
                runCatching { org.json.JSONArray(risk.anchorsJson).optJSONObject(0)?.optString("target").orEmpty() }.getOrDefault("")
            }
            val norm = RaNameUtils.normalize(target)
            return norm.isNotEmpty() && b.allNames.any { RaNameUtils.normalize(it) == norm }
        }
        return splitRiskBlocks.any { hits(it, from, to) || hits(it, to, from) }
    }
    fun genderConflict(a: Stage2Speaker, b: Stage2Speaker) =
        a.gender.isNotBlank() && b.gender.isNotBlank() && a.gender != b.gender &&
            a.genderSource == "explicit" && b.genderSource == "explicit"
    fun safe(from: Stage2Speaker, to: Stage2Speaker) =
        from.roleType != "路人" && to.roleType != "路人" && canMerge(from.allNames, to.allNames) &&
            !genderConflict(from, to) && !splitBlocked(from, to) &&
            denials.none { crosses(it, from, to) || crosses(it, to, from) }

    // Each successful pass eliminates a key. Retain every original key in the remap for
    // evidence and constraints on speakers that have already joined a group.
    var changed: Boolean
    do {
        changed = false
        val aliasPairs = equalities.mapNotNull { proof ->
            if (RaNameUtils.isBareClassName(proof.objectText) || RaNameUtils.normalize(proof.objectText).length < 2) return@mapNotNull null
            val from = groups[remap[proof.subjectKey]] ?: return@mapNotNull null
            val to = groups.values.singleOrNull { it.key != from.key && crosses(proof, from, it) } ?: return@mapNotNull null
            from to to
        }
        val people = groups.values.toList()
        val sameNamePairs = people.flatMapIndexed { index, from ->
            val name = RaNameUtils.normalize(from.name)
            if (name.length < 2 || RaNameUtils.isBareClassName(from.name)) emptyList()
            else people.drop(index + 1).filter { RaNameUtils.normalize(it.name) == name }.map { from to it }
        }
        for ((from, to) in aliasPairs + sameNamePairs) {
            if (!safe(from, to)) continue
            val (winner, loser) = if (firstLine.getValue(from.key) < firstLine.getValue(to.key)) {
                from to to
            } else to to from
            groups[winner.key] = winner.copy(aliases = (winner.aliases + loser.allNames).distinct() - winner.name)
            groups.remove(loser.key)
            remap.replaceAll { _, current -> if (current == loser.key) winner.key else current }
            changed = true
            log("本地归一：${loser.name} 并入 ${winner.name}")
            break // 下一轮按最新分组重算候选，避免使用刚被消除的键。
        }
    } while (changed)
    if (groups.size == speakers.size) return this
    keys.replaceAll { _, key -> remap[key] ?: key }
    return copy(
        seqMap = keys,
        speakers = groups.values.toList(),
        evidence = evidence.map { proof ->
            proof.copy(subjectKey = remap[proof.subjectKey] ?: proof.subjectKey,
                objectKey = proof.objectKey?.let { remap[it] ?: it })
        },
    )
}
