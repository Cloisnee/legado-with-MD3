package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.analysis.v4.VoiceCastingService
import org.json.JSONArray

/** S2 `voices[]` → 逐句声线方案；前后台共用同一映射与段级绑定。 */
internal object VoiceStateBinder {

    fun specs(
        voices: List<VoiceObs>,
        speakerToCharacter: Map<String, String>,
        slices: List<ChapterSlice>,
        evidence: List<io.legado.app.domain.model.readaloud.v4.RaEvidence> = emptyList(),
    ): List<VoiceCastingService.VoiceStateSpec> {
        if (voices.isEmpty()) return emptyList()
        val paragraphBySlice = slices.associate { it.sliceNo to it.paragraphIndex }
        return voices.mapNotNull { voice ->
            if (!voice.eligibleForCasting || voice.apply.isEmpty()) return@mapNotNull null
            val characterId = speakerToCharacter[voice.sub] ?: return@mapNotNull null
            val paragraphs = voice.apply.flatMap { range -> range.mapNotNull(paragraphBySlice::get) }
            if (paragraphs.isEmpty()) return@mapNotNull null
            VoiceCastingService.VoiceStateSpec(
                characterId = characterId,
                kind = voice.kind,
                label = voice.label,
                targetGender = voice.targetGender,
                targetAgeBand = voice.targetAgeBand,
                targetRoleType = voice.targetRoleType,
                applyParagraphFrom = paragraphs.min(),
                applyParagraphTo = paragraphs.max(),
                applySlices = voice.apply,
                evidenceIds = evidence.filter { e ->
                    e.type == io.legado.app.domain.model.readaloud.v4.RaEvidenceType.VOICE_STATE &&
                        e.subjectLocalId.substringAfterLast('#') == voice.sub &&
                        e.objectText.substringBefore('|') == voice.label &&
                        slices.any { slice -> voice.refs.any { slice.sliceNo in it } &&
                            slice.paragraphIndex == e.paragraphIndex && slice.start == e.start }
                }.map { it.id }.distinct().ifEmpty {
                    // 无 Room 上下文的纯协议调用仍可追溯到稳定切片；生产传入本章已构建证物。
                    voice.refs.flatMap { range -> range.mapNotNull { no ->
                        slices.firstOrNull { it.sliceNo == no }?.let {
                            "slice_" + io.legado.app.domain.model.readaloud.SpeechIdentity.cachedBodyHash(
                                "$characterId|${it.sliceNo}|${it.paragraphIndex}|${it.start}|${it.text}",
                            ).take(32)
                        }
                    } }
                },
                targetCharacterId = voice.targetKey?.let(speakerToCharacter::get),
                targetName = voice.label,
                continuity = voice.continuity,
                narrativeScope = if (voice.label.startsWith("回忆：")) "回忆" else "现场",
            )
        }
    }

    fun bind(
        segments: List<RaSegment>,
        profiles: Map<VoiceCastingService.VoiceStateSpec, String>,
    ): List<RaSegment> {
        if (profiles.isEmpty()) return segments
        val ranges = profiles.entries.map { it.key to it.value }
        return segments.map { segment ->
            val characterId = segment.characterId ?: return@map segment
            val sliceNos = runCatching {
                val arr = JSONArray(segment.sliceNosJson)
                buildList { for (i in 0 until arr.length()) add(arr.optInt(i)) }
            }.getOrDefault(
                if (segment.sliceNoStart > 0) (segment.sliceNoStart..segment.sliceNoEnd).toList() else emptyList(),
            )
            if (sliceNos.isEmpty()) return@map segment
            val match = ranges.firstOrNull { (spec, _) ->
                spec.characterId == characterId && sliceNos.any { no -> spec.applies(no) }
            } ?: return@map segment
            segment.copy(voiceProfileId = match.second)
        }
    }
}
