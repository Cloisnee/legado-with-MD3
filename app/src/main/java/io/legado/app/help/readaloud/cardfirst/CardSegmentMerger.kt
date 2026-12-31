package io.legado.app.help.readaloud.cardfirst

import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.spanOverrideKey
import org.json.JSONArray

/**
 * 最终段合并（沿用 v1.2 规则）：
 * 原始切片永久 1..N；只有同段、相邻、同人物/旁白、同声线、同情绪/指导才合并；
 * 角色对白保留引号边界；手动逐句覆盖不被合并吞掉。sliceNosJson 保留双向映射。
 */
object CardSegmentMerger {

    private val DIALOGUE_QUOTE_CHARS = setOf('“', '”', '‘', '’', '「', '」', '『', '』', '【', '】')

    fun merge(
        segments: List<RaSegmentEntity>,
        emotionBySeq: Map<Int, String>,
        instructionBySeq: Map<Int, String>,
        overrides: List<RaSegmentOverrideEntity>,
    ): List<RaSegmentEntity> {
        fun emotion(segment: RaSegmentEntity): String =
            if (segment.roleType == SpeechRoleType.Narrator.storageValue) "" else emotionBySeq[segment.seq].orEmpty()

        fun instruction(segment: RaSegmentEntity): String =
            if (segment.roleType == SpeechRoleType.Narrator.storageValue) "" else instructionBySeq[segment.seq].orEmpty()

        val protected = overrides.groupBy { it.paragraphIndex to it.textHash }
        val effective = segments.map { segment ->
            val override = protected[segment.paragraphIndex to spanOverrideKey(segment.text, segment.start, segment.end)]
                ?.singleOrNull { it.bookKey == segment.bookKey && it.chapterIndex == segment.chapterIndex &&
                    it.start == segment.start && it.end == segment.end }
                ?: return@map segment
            when {
                override.narrator -> segment.copy(
                    roleType = SpeechRoleType.Narrator.storageValue,
                    characterId = null,
                    surfaceName = "",
                    seq = 0,
                    source = SpeechResolutionSource.User.storageValue,
                )
                else -> segment.copy(
                    characterId = override.characterId,
                    surfaceName = if (override.characterId == null) "未指定角色" else segment.surfaceName.takeUnless { it == "未指定角色" }.orEmpty(),
                    roleType = SpeechRoleType.Character.storageValue,
                    voiceEffect = "",
                    source = SpeechResolutionSource.User.storageValue,
                )
            }
        }
        val out = ArrayList<RaSegmentEntity>(effective.size)
        for (segment in effective) {
            val prev = out.lastOrNull()
            if (prev != null && canMerge(
                    prev, segment, emotion(prev), emotion(segment), instruction(prev), instruction(segment),
                )
            ) {
                out[out.lastIndex] = merged(prev, segment)
            } else {
                out.add(segment)
            }
        }
        return out
    }

    private fun canMerge(
        prev: RaSegmentEntity,
        next: RaSegmentEntity,
        prevEmotion: String,
        nextEmotion: String,
        prevInstruction: String,
        nextInstruction: String,
    ): Boolean {
        if (prev.source == SpeechResolutionSource.User.storageValue ||
            next.source == SpeechResolutionSource.User.storageValue
        ) return false
        if (prev.paragraphIndex != next.paragraphIndex) return false
        if (prev.roleType != next.roleType) return false
        if (prev.characterId != next.characterId) return false
        if (prev.sliceNoEnd <= 0 || next.sliceNoStart != prev.sliceNoEnd + 1) return false
        if (prevEmotion != nextEmotion || prevInstruction != nextInstruction) return false
        if (prev.roleType != SpeechRoleType.Narrator.storageValue &&
            (prev.text.any { it in DIALOGUE_QUOTE_CHARS } || next.text.any { it in DIALOGUE_QUOTE_CHARS })
        ) return false
        if (prev.text.isBlank() || next.text.isBlank()) return false
        return true
    }

    private fun merged(prev: RaSegmentEntity, next: RaSegmentEntity): RaSegmentEntity {
        val start = prev.start
        val end = next.end
        val sliceNos = (sliceNos(prev) + sliceNos(next)).distinct().sorted()
        return prev.copy(
            id = SpeechIdentity.segmentId(prev.analysisId, prev.paragraphIndex, start, end),
            start = start,
            end = end,
            text = prev.text + next.text,
            sliceNoStart = prev.sliceNoStart,
            sliceNoEnd = next.sliceNoEnd,
            sliceNosJson = JSONArray(sliceNos).toString(),
            updatedAt = System.currentTimeMillis(),
        )
    }

    fun sliceNos(segment: RaSegmentEntity): List<Int> {
        val array = runCatching { JSONArray(segment.sliceNosJson) }.getOrNull()
        if (array != null && array.length() > 0) {
            return buildList { for (i in 0 until array.length()) array.optInt(i).takeIf { it > 0 }?.let(::add) }
        }
        return if (segment.sliceNoStart > 0) (segment.sliceNoStart..segment.sliceNoEnd).toList() else emptyList()
    }
}
