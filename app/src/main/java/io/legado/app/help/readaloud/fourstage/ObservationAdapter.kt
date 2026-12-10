package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.help.readaloud.analysis.v4.Stage2Evidence
import io.legado.app.help.readaloud.analysis.v4.Stage2Payload
import io.legado.app.help.readaloud.analysis.v4.Stage2Speaker
import org.json.JSONArray
import org.json.JSONObject

/** 一人一卡只在此投影为发布层证物；全部等级与平铺行号原样保留。 */
internal object ObservationAdapter {
    fun toStage2Payload(result: ObservationResult, assembly: ScriptAssemblyResult,
        slices: List<ChapterSlice>, chapterIndex: Int): Stage2Payload {
        // 快链结果是同章预览；发布/断点保存保留原始主体，S3 事务按最新 CANNOT 重验后合流。
        val people = result.originalPeople
        val byNo = slices.associateBy(ChapterSlice::sliceNo)
        val evidence = ArrayList<Stage2Evidence>()
        fun emit(person: PersonObsV2, kind: String, value: String, ev: EvidenceMap,
            group: ObsGroup = ObsGroup.IDENTITY, type: RaEvidenceType = RaEvidenceType.ATTRIBUTE,
            targetId: String? = null, detail: String = "", verifiedIdentity: Boolean = false,
        ) {
            val factKey = SpeechIdentity.cachedBodyHash("${person.id}|${group.storage}|$kind|$value|$targetId|$detail")
            ev.byGrade.forEach { (grade, nos) -> nos.forEach { no ->
                val slice = byNo[no] ?: return@forEach
                val strong = isStrongGrade(grade)
                val state = if (grade == "A") "已确认" else if (grade == "B") "推定" else "存疑"
                val anchor = JSONObject().apply {
                    put("at", "p${slice.paragraphIndex + 1}"); put("quote", slice.text)
                    put("sliceNo", no); put("kind", kind); put("group", group.storage)
                    put("grade", grade); put("state", state); put("factKey", factKey)
                    put("ev", ev.toJson()); put("subject", person.name)
                    if (kind == "分裂风险" && detail.isNotBlank()) put("target", detail)
                }
                evidence.add(Stage2Evidence(
                    type = type, kind = kind, subjectKey = person.id, objectKey = targetId,
                    objectText = value, detail = detail, chapter = chapterIndex + 1,
                    paragraphIndex = slice.paragraphIndex, start = slice.start, end = slice.end, quote = slice.text,
                    verified = verifiedIdentity && strong, support = if (strong) "DIRECT" else "INFERRED",
                    assertion = if (type == RaEvidenceType.CONTRADICTION) "DENY" else "AFFIRM",
                    anchorsJson = JSONArray().put(anchor).toString(), grade = grade, state = state,
                    refsJson = JSONArray(ev.lines).toString(),
                ))
            } }
        }
        for (p in people) {
            emit(p, "NAME", p.name, p.base.name.ev)
            emit(p, "GENDER", p.base.gender.value, p.base.gender.ev, verifiedIdentity = true)
            emit(p, "AGE", p.base.age.value, p.base.age.ev, verifiedIdentity = true)
            p.base.aliases.forEach { alias ->
                emit(p, "别名", alias.value, alias.ev)
                // 有身份边界的两端称呼只作线索，绝不能经别名索引反向合流。
                val protected = p.other.splitRisks.any { normalize(it.target) == normalize(alias.value) } ||
                    people.any { other -> other.id != p.id && normalize(other.name) == normalize(alias.value) &&
                        (p.other.splitRisks.any { it.targetId == other.id } || other.other.splitRisks.any { it.targetId == p.id }) }
                if (!protected && !RaNameUtils.isBareClassName(alias.value) && normalize(alias.value).length >= 2 &&
                    hasStrongEvidence(alias.ev)) emit(p, "ALIAS_EQUAL", alias.value, alias.ev,
                    type = RaEvidenceType.ALIAS_EQUAL, verifiedIdentity = true)
            }
            listOf(Triple(p.details.identity, ObsGroup.IDENTITY, "职业身份"),
                Triple(p.details.appearance, ObsGroup.APPEARANCE, "外观特征"),
                Triple(p.details.behavior, ObsGroup.BEHAVIOR, "行为语言"),
                Triple(p.details.ability, ObsGroup.ABILITY, "个人能力"),
                Triple(p.details.psychology, ObsGroup.PSYCHOLOGY, "心理目标"),
                Triple(p.details.actions, ObsGroup.TIMELINE, "本章动线")).forEach { (rows, group, kind) ->
                rows.forEach { emit(p, kind, it.value, it.ev, group) }
            }
            p.details.relations.forEach { rel -> emit(p, "社会关系", rel.target, rel.ev, ObsGroup.RELATION,
                RaEvidenceType.RELATION, rel.targetId, rel.relation) }
            p.other.splitRisks.forEach { risk ->
                val safeTargetId = risk.targetId?.takeIf { tid -> people.any { it.id == tid } }
                emit(p, "分裂风险", "${risk.kind}：${risk.reason}", risk.ev, targetId = safeTargetId, detail = risk.target)
                if (risk.kind == "同名不同人" && risk.targetId != null && hasStrongEvidence(risk.ev)) {
                    emit(p, "CONTRADICTION", risk.target, risk.ev, type = RaEvidenceType.CONTRADICTION,
                        targetId = risk.targetId, verifiedIdentity = true)
                }
            }
            p.other.voiceChanges.forEach { voice -> emit(p, "VOICE_STATE", voice.target, voice.ev,
                type = RaEvidenceType.VOICE_STATE, detail = "${voice.kind}|${voice.continuity}") }
        }
        fun PersonObsV2.speaker() = Stage2Speaker(id, name,
            base.aliases.filter { alias -> hasStrongEvidence(alias.ev) &&
                !RaNameUtils.isBareClassName(alias.value) && normalize(alias.value).length >= 2 &&
                other.splitRisks.none { risk -> normalize(risk.target) == normalize(alias.value) } &&
                people.none { peer -> peer.id != id && normalize(peer.name) == normalize(alias.value) &&
                    (other.splitRisks.any { it.targetId == peer.id } || peer.other.splitRisks.any { it.targetId == id }) } }
                .map(AliasObs::value).filter { it != name },
            roleType, base.gender.value, base.age.value,
            if (hasStrongEvidence(base.gender.ev)) "explicit" else "inferred",
            if (hasStrongEvidence(base.age.ev)) "explicit" else "inferred")
        return Stage2Payload(
            assembly.seqToSlice.mapValues { (_, sliceNo) -> people.firstOrNull { sliceNo in it.says }?.id ?: "L_PENDING" },
            people.filter { it.says.isNotEmpty() }.map { it.speaker() },
            people.filter { it.says.isEmpty() }.map { it.speaker() }, evidence,
        )
    }

    private fun normalize(value: String) = RaNameUtils.normalize(value)

    suspend fun persistEdgesAndRisks(bookKey: String, edges: List<EdgeObs>, risks: List<RiskObs>,
        keyToCharacter: Map<String, String>, characters: RaCharacterGateway,
        evidence: List<RaEvidence> = emptyList(),
    ) {
        for (edge in edges) {
            if (edge.kind !in setOf("SHARES_BODY", "IMPERSONATES") || !hasStrongEvidence(edge.ev)) continue
            val left = keyToCharacter[edge.left] ?: continue
            val right = keyToCharacter[edge.right] ?: continue
            if (left == right) continue
            val (a, b) = if (left <= right) left to right else right to left
            characters.saveLink(RaIdentityLink("lnk_${edge.kind.lowercase()}_${a}_$b", bookKey, a, b,
                RaLinkKind.fromStorage(edge.kind), "ai"))
        }
        for (risk in risks) {
            val left = keyToCharacter[risk.left] ?: continue
            characters.saveSplitRisk(bookKey, left, risk.right?.let(keyToCharacter::get), risk.surface,
                "${risk.kind}：${risk.reason}", evidence.filter { it.subjectLocalId.substringAfterLast('#') == risk.left &&
                    it.anchorsMetadata()?.optString("kind") == "分裂风险" }.map(RaEvidence::id))
        }
    }
}
