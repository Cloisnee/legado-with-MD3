package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaAttributeObservation
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaLocalMention
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.domain.model.readaloud.v4.RaRelationObservation
import io.legado.app.domain.model.readaloud.v4.RaResolution
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.domain.model.readaloud.v4.observationKind
import io.legado.app.domain.model.readaloud.v4.attributeKey
import io.legado.app.domain.model.readaloud.v4.relationParts
import io.legado.app.help.readaloud.analysis.QuoteSpeechRules

/**
 * 单章与批量共用的观察包装配层（03 §2.2/§3）：
 * 段内片段切分、阶段1 选号校验与装配、编号渲染、前情/后文取文、
 * localSpeaker/mention/evidence 构造、属性/关系观察收集、seqmap 绑定。
 *
 * 这里只放纯逻辑；AI 调用、落库与身份裁决仍在 Pipeline/Resolver。
 */
object ObservationAssembly {

    data class TextUnit(val start: Int, val end: Int, val text: String)
    data class ParaUnits(val paraIndex: Int, val units: List<TextUnit>)
    data class SpRange(val para: Int, val start: Int, val end: Int)

    fun buildParaUnits(paragraphs: List<CanonicalSpeechParagraph>): List<ParaUnits> {
        return paragraphs.mapNotNull { p ->
            val units = QuoteSpeechRules.splitToUnits(p.text).map { u ->
                TextUnit(u.start, u.end, p.text.substring(u.start, u.end))
            }
            if (units.isEmpty()) null else ParaUnits(p.index, units)
        }
    }

    /** B28：第1阶段话语校验——仅由标点/符号构成（无任何汉字/数字/字母）的"话语"不成立 → 转旁白（原地剔除，静默不重试） */
    fun pruneSymbolOnly(
        paragraphs: List<CanonicalSpeechParagraph>,
        ranges: MutableList<SpRange>,
    ): Int {
        val byIdx = paragraphs.associateBy { it.index }
        val before = ranges.size
        ranges.removeAll { r ->
            val pr = byIdx[r.para] ?: return@removeAll true
            val s = pr.text
            val st = r.start.coerceIn(0, s.length)
            val en = r.end.coerceIn(st, s.length)
            !(st < en && s.substring(st, en).any { it.isLetterOrDigit() })
        }
        return before - ranges.size
    }

    fun assemble(
        paragraphs: List<CanonicalSpeechParagraph>,
        ranges: List<SpRange>,
    ): List<RaSegment> {
        val out = ArrayList<RaSegment>()
        val byPara = ranges.groupBy { it.para }
        paragraphs.forEach { p ->
            val rs = (byPara[p.index] ?: emptyList()).sortedBy { it.start }
            var cursor = 0
            rs.forEach { r ->
                if (cursor < r.start) {
                    val t = p.text.substring(cursor, r.start)
                    if (t.isNotBlank()) out.add(seg(p, cursor, r.start, t, SpeechRoleType.Narrator))
                }
                val rs2 = r.start.coerceIn(0, p.text.length)
                val re2 = r.end.coerceIn(rs2, p.text.length)
                val t = p.text.substring(rs2, re2)
                if (t.isNotBlank()) {
                    // B31：心理活动标签（Thought）注入已拔除（云链路待 B32 一并处置；枚举保留兼容老数据）
                    out.add(seg(p, rs2, re2, t, SpeechRoleType.Character))
                }
                cursor = re2
            }
            if (cursor < p.text.length) {
                val t = p.text.substring(cursor)
                if (t.isNotBlank()) out.add(seg(p, cursor, p.text.length, t, SpeechRoleType.Narrator))
            }
        }
        return out
    }

    private fun seg(
        p: CanonicalSpeechParagraph,
        start: Int,
        end: Int,
        text: String,
        role: SpeechRoleType,
    ): RaSegment = RaSegment(
        id = "",
        analysisId = "",
        bookKey = "",
        chapterIndex = 0,
        paragraphIndex = p.index,
        start = start,
        end = end,
        chapterPosition = p.chapterPosition + start,
        text = text,
        roleType = role,
        surfaceName = "",
        source = SpeechResolutionSource.Rule,
    )

    /** 前情/后续取文：按完整段落取，累计不超过 limit（0..3000），不截断段落 */
    fun takeContextByParagraphs(text: String, limit: Int, fromTail: Boolean): String {
        if (limit <= 0 || text.isBlank()) return ""
        val paras = text.split("\n").filter { it.isNotBlank() }
        if (paras.isEmpty()) return ""
        val out = ArrayList<String>()
        var total = 0
        var i = if (fromTail) paras.size - 1 else 0
        val step = if (fromTail) -1 else 1
        while (i in paras.indices) {
            val p = paras[i]
            if (total + p.length > limit) break
            out.add(p)
            total += p.length
            i += step
        }
        return (if (fromTail) out.reversed() else out).joinToString("\n")
    }

    fun buildLocalSpeakers(
        analysisId: String,
        entries: List<Stage2Speaker>,
    ): List<RaLocalSpeaker> = entries.map { entry ->
        RaLocalSpeaker(
            id = "$analysisId#${entry.key}",
            analysisId = analysisId,
            localKey = entry.key,
            surfaceNames = entry.allNames,
            primaryName = entry.name,
            roleType = entry.roleType,
            gender = entry.gender,
            ageBand = entry.ageBand,
                resolution = RaResolution.PENDING,
        )
    }

    fun buildLocalMentions(
        analysisId: String,
        entries: List<Stage2Speaker>,
    ): List<RaLocalMention> = entries.map { entry ->
        RaLocalMention(
            id = "$analysisId#${entry.key}",
            analysisId = analysisId,
            localKey = entry.key,
            surfaceNames = entry.allNames,
            primaryName = entry.name,
            roleType = entry.roleType,
            gender = entry.gender,
            ageBand = entry.ageBand,
            resolution = RaResolution.PENDING,
        )
    }

    fun buildEvidence(
        analysisId: String,
        bookKey: String,
        entries: List<Stage2Evidence>,
    ): List<RaEvidence> = entries.map { e ->
        val subjectLocalId = "$analysisId#${e.subjectKey}"
        val anchor = runCatching {
            org.json.JSONArray(e.anchorsJson).optJSONObject(0)
        }.getOrNull()
        val objectText = when (e.type) {
            RaEvidenceType.RELATION -> "${e.objectText}|${e.detail}|${e.objectKey.orEmpty()}"
            RaEvidenceType.VOICE_STATE -> "${e.objectText}|${e.detail}"
            else -> e.objectText
        }
        RaEvidence(
            id = SpeechIdentity.evidenceId(analysisId, e.chapter, e.paragraphIndex, e.start,
                e.type.storageValue, subjectLocalId, objectText, e.quote,
                assertion = e.assertion, objectLocalId = e.objectKey.orEmpty(), end = e.end,
                anchors = e.anchorsJson),
            bookKey = bookKey,
            analysisId = analysisId,
            sourceChapter = e.chapter,
            paragraphIndex = e.paragraphIndex,
            start = e.start,
            end = e.end,
            excerpt = e.quote,
            type = e.type,
            subjectLocalId = subjectLocalId,
            objectText = objectText,
            scope = e.scope,
            verified = e.verified,
            objectLocalId = e.objectKey?.let { "$analysisId#$it" }.orEmpty(),
            locator = e.locator,
            assertion = e.assertion.ifBlank { if (e.type == RaEvidenceType.CONTRADICTION) "DENY" else "AFFIRM" },
            support = e.support.ifBlank { if (e.verified) "DIRECT" else "REPORTED" },
            groupKey = anchor?.optString("group").orEmpty(),
            subKind = anchor?.optString("kind").orEmpty(),
            grade = anchor?.optString("grade").orEmpty().ifBlank { e.grade.ifBlank { "C" } },
            state = anchor?.optString("state").orEmpty().ifBlank { e.state.ifBlank { "推定" } },
            mode = anchor?.optString("mode").orEmpty().ifBlank { e.mode.ifBlank { "叙述" } },
            polarity = anchor?.optString("polarity").orEmpty().ifBlank { e.polarity.ifBlank { "肯定" } },
            storyScope = anchor?.optString("scope").orEmpty().ifBlank { e.storyScope.ifBlank { "现场" } },
            refsJson = e.refsJson.takeIf(String::isNotBlank) ?: e.anchorsJson.takeIf(String::isNotBlank) ?: "[]",
            anchorsJson = e.anchorsJson.ifBlank {
                org.json.JSONArray().put(org.json.JSONObject().apply {
                    put("at", "p${e.paragraphIndex + 1}")
                    put("quote", e.quote)
                }).toString()
            },
            direction = anchor?.optString("direction").orEmpty().ifBlank { e.direction },
            strength = anchor?.optString("strength").orEmpty().ifBlank { e.strength },
        )
    }.distinctBy { it.id }

    /** 给裁决的“本批相关原文”：每人取首句所在段 + 前后各 1 段，≤1200 字。 */
    fun buildContextBySpeaker(
        paragraphs: List<CanonicalSpeechParagraph>,
        segments: List<RaSegment>,
        seqMap: Map<Int, String>,
        speakers: List<RaLocalSpeaker>,
    ): Map<String, String> {
        val byKey = speakers.associateBy { it.localKey }
        val out = HashMap<String, String>()
        segments.filter { it.seq > 0 }.forEach { segment ->
            val key = seqMap[segment.seq] ?: return@forEach
            if (key == "N" || out.containsKey(key)) return@forEach
            if (byKey[key]?.primaryName.isNullOrEmpty()) return@forEach
            val index = paragraphs.indexOfFirst { it.index == segment.paragraphIndex }
            if (index < 0) return@forEach
            val from = (index - 1).coerceAtLeast(0)
            val to = (index + 1).coerceAtMost(paragraphs.lastIndex)
            out[key] = paragraphs.subList(from, to + 1)
                .joinToString("\n") { it.text }
                .take(1200)
        }
        return out
    }

    /** 属性/关系观察与章节分析同事务写入（casting_default 不写）。批内观察用 localSpeaker 键，修订归属时覆盖同一行。 */
    fun collectObservations(
        bookKey: String,
        chapterIndex: Int,
        speakers: List<Stage2Speaker>,
        keyToCharacter: Map<String, String>,
        evidence: List<RaEvidence>,
        batchAnalysisId: String? = null,
        mentions: List<Stage2Speaker> = emptyList(),
    ): Pair<List<RaAttributeObservation>, List<RaRelationObservation>> {
        val attributes = ArrayList<RaAttributeObservation>()
        val relations = ArrayList<RaRelationObservation>()
        (speakers + mentions).forEach { speaker ->
            val characterId = keyToCharacter[speaker.key] ?: return@forEach
            val subject = batchAnalysisId?.let { "$it#${speaker.key}" } ?: characterId
            if (speaker.genderSource == "inferred" && speaker.gender.isNotBlank()) {
                attributes.add(
                    RaAttributeObservation(
                        id = "att_${subject}_gender_$chapterIndex",
                        bookKey = bookKey,
                        characterId = characterId,
                        key = "gender",
                        value = speaker.gender,
                        fromChapter = chapterIndex,
                        source = speaker.genderSource,
                    ),
                )
            }
            if (speaker.ageSource == "inferred" && speaker.ageBand.isNotBlank()) {
                attributes.add(
                    RaAttributeObservation(
                        id = "att_${subject}_ageBand_$chapterIndex",
                        bookKey = bookKey,
                        characterId = characterId,
                        key = "ageBand",
                        value = speaker.ageBand,
                        fromChapter = chapterIndex,
                        source = speaker.ageSource,
                    ),
                )
            }
        }
        evidence.filter { it.scope == RaEvidenceScope.MAIN_TEXT }.forEach { e ->
            val localKey = e.subjectLocalId.substringAfterLast('#')
            val characterId = keyToCharacter[localKey] ?: return@forEach
            val key = e.observationKind
            when (e.type) {
                RaEvidenceType.RELATION -> {
                    val (targetText, relation) = e.relationParts()
                    val target = keyToCharacter[e.objectLocalId.substringAfterLast('#')]
                    if (target == characterId || relation.isBlank()) return@forEach
                    relations.add(RaRelationObservation(
                        id = "rel_${e.id}", bookKey = bookKey, characterId = characterId,
                        relation = relation,
                        targetCharacterId = target,
                        targetText = targetText.ifBlank {
                            e.objectText.substringBefore('|')
                        },
                        fromChapter = chapterIndex, evidenceId = e.id,
                        direction = e.direction.ifBlank { "单向" },
                        strength = e.strength,
                        grade = e.grade.ifBlank { "B" },
                    ))
                }
                RaEvidenceType.ATTRIBUTE, RaEvidenceType.APPEARANCE, RaEvidenceType.VOICE_STATE -> {
                    if (e.objectText.isBlank() || e.assertion == "DENY" && key in setOf("GENDER", "AGE", "gender", "年龄")) return@forEach
                    attributes.add(RaAttributeObservation(
                        id = "att_${e.id}", bookKey = bookKey, characterId = characterId,
                        key = key.attributeKey(), value = if (e.type == RaEvidenceType.VOICE_STATE) e.relationParts().second else e.objectText,
                        fromChapter = chapterIndex, evidenceId = e.id,
                        source = when (e.support) {
                            "DIRECT" -> "explicit"
                            else -> e.support.lowercase(java.util.Locale.ROOT)
                        },
                        grade = e.grade,
                        state = e.state,
                        refsJson = e.refsJson,
                    ))
                }
                else -> Unit
            }
        }
        return attributes to relations
    }

    internal fun applyStage2(
        segments: List<RaSegment>,
        seqMap: Map<Int, String>,
        directions: LineDirectionPayload? = null,
    ): List<RaSegment> {
        var n = 0
        val unconfirmed = directions?.lines.orEmpty().filter { it.narratorUnconfirmed }.mapTo(HashSet()) { it.seq }
        return segments.map { s ->
            if (s.roleType == SpeechRoleType.Narrator) {
                s
            } else {
                n++
                val reference = seqMap.getValue(n)
                if (reference == "N") {
                    s.copy(
                        roleType = SpeechRoleType.Narrator,
                        surfaceName = "",
                        characterId = null,
                        localSpeakerId = null,
                        source = SpeechResolutionSource.Ai,
                        seq = 0,
                    )
                } else {
                    s.copy(
                        surfaceName = "",
                        characterId = null,
                        source = if (n in unconfirmed) SpeechResolutionSource.NarratorUnconfirmed else SpeechResolutionSource.Ai,
                        confidence = if (reference.startsWith('U')) 0f else 0.9f,
                        seq = n,
                    )
                }
            }
        }
    }

}
