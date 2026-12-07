package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.analysis.v4.LineDirectionPayload
import org.json.JSONArray

/**
 * 02 §2.4：原始切片永久 1..N 不合并；只有经过 S2 归一 + S3 实体 + 声线方案 + 用户覆盖后，
 * 才在最终组装层把“同段、相邻、无引号、同人物/旁白、同声线、同情绪/指导”的切片合并成
 * 一条可播段，并在 sliceNosJson 保留完整双向映射。
 *
 * 该合并绝不改动 ra_chapter_slice；任何证据仍可按原始 sliceNo 100% 回取原文。
 */
internal object FinalSegmentMerger {

    private val QUOTE_CHARS = setOf(
        '“', '”', '‘', '’', '「', '」', '『', '』', '（', '）', '【', '】',
        '｛', '｝', '〔', '〕', '［', '］', '《', '》', '〈', '〉', '〖', '〗',
    )

    fun merge(
        segments: List<RaSegment>,
        directions: LineDirectionPayload? = null,
    ): List<RaSegment> {
        if (segments.size < 2) return segments
        val bySeq = directions?.lines?.associateBy { it.seq }.orEmpty()
        fun emotion(s: RaSegment) = if (s.roleType == SpeechRoleType.Narrator) "" else bySeq[s.seq]?.emotion.orEmpty()
        fun instruction(s: RaSegment) = if (s.roleType == SpeechRoleType.Narrator) "" else bySeq[s.seq]?.instruction.orEmpty()

        val out = ArrayList<RaSegment>(segments.size)
        for (segment in segments) {
            val prev = out.lastOrNull()
            if (prev != null && canMerge(prev, segment, emotion(prev), emotion(segment),
                    instruction(prev), instruction(segment))) {
                out[out.lastIndex] = merged(prev, segment)
            } else {
                out.add(segment)
            }
        }
        return out
    }

    private fun canMerge(
        prev: RaSegment,
        next: RaSegment,
        prevEmotion: String,
        nextEmotion: String,
        prevInstruction: String,
        nextInstruction: String,
    ): Boolean {
        if (prev.paragraphIndex != next.paragraphIndex) return false
        if (prev.roleType != next.roleType) return false
        if (prev.characterId != next.characterId) return false
        if (prev.voiceProfileId != next.voiceProfileId) return false
        if (prev.sliceNoEnd <= 0 || next.sliceNoStart != prev.sliceNoEnd + 1) return false
        if (prevEmotion != nextEmotion || prevInstruction != nextInstruction) return false
        // 引号对白本身是完整一句，独立成段；只合并同段连续无引号切片。
        if (prev.text.any { it in QUOTE_CHARS } || next.text.any { it in QUOTE_CHARS }) return false
        if (prev.text.isBlank() || next.text.isBlank()) return false
        return true
    }

    private fun merged(prev: RaSegment, next: RaSegment): RaSegment {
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

    private fun sliceNos(segment: RaSegment): List<Int> {
        val arr = runCatching { JSONArray(segment.sliceNosJson) }.getOrNull()
        if (arr != null && arr.length() > 0) {
            return buildList { for (i in 0 until arr.length()) arr.optInt(i).takeIf { it > 0 }?.let(::add) }
        }
        return if (segment.sliceNoStart > 0) (segment.sliceNoStart..segment.sliceNoEnd).toList() else emptyList()
    }
}
