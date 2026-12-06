package io.legado.app.help.readaloud.fourstage

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.analysis.v4.LineDirection
import io.legado.app.help.readaloud.analysis.v4.LineDirectionPayload
import io.legado.app.help.readaloud.analysis.v4.LineSpeaker

internal data class ScriptAssemblyResult(
    val segments: List<RaSegment>,
    val directions: LineDirectionPayload,
    /** 对白序号（1..D）→ 切片号。 */
    val seqToSlice: Map<Int, Int>,
)

internal object ScriptAssembly {

    /**
     * S1 结果装配为逐号 RaSegment（1:1，永不拆/并不合并），
     * 同时生成逐句演绎载荷；S2/S3 之后才允许在最终组装层合并。
     */
    fun assemble(
        paragraphs: List<CanonicalSpeechParagraph>,
        slices: List<ChapterSlice>,
        lines: List<ScriptLine>,
    ): ScriptAssemblyResult {
        val byParagraph = paragraphs.associateBy { it.index }
        val sliceByNo = slices.associateBy { it.sliceNo }
        val segments = ArrayList<RaSegment>(lines.size)
        val directions = ArrayList<LineDirection>(lines.size)
        val speakers = LinkedHashMap<String, LineSpeaker>()
        val seqToSlice = LinkedHashMap<Int, Int>()
        var seq = 0
        lines.forEach { line ->
            val slice = sliceByNo[line.sliceNo] ?: return@forEach
            val paragraph = byParagraph[slice.paragraphIndex] ?: return@forEach
            val narrator = line.narrator
            if (!narrator) seq++
            segments.add(
                RaSegment(
                    id = "",
                    analysisId = "",
                    bookKey = "",
                    chapterIndex = 0,
                    paragraphIndex = slice.paragraphIndex,
                    start = slice.start,
                    end = slice.end,
                    chapterPosition = paragraph.chapterPosition + slice.start,
                    text = slice.text,
                    roleType = if (narrator) SpeechRoleType.Narrator else SpeechRoleType.Character,
                    seq = if (narrator) 0 else seq,
                    surfaceName = if (narrator) "" else line.speaker,
                    source = SpeechResolutionSource.Ai,
                    sliceNoStart = slice.sliceNo,
                    sliceNoEnd = slice.sliceNo,
                    sliceNosJson = "[${slice.sliceNo}]",
                ),
            )
            if (!narrator) {
                seqToSlice[seq] = slice.sliceNo
                directions.add(
                    LineDirection(
                        seq = seq,
                        ref = line.sliceNo.toString(),
                        localKey = "",
                        name = line.speaker,
                        emotion = line.emotion,
                        instruction = line.instruction,
                        at = "p${slice.paragraphIndex + 1}u${slice.fragIndex}",
                    ),
                )
                val existing = speakers[line.speaker]
                speakers[line.speaker] = if (existing == null) {
                    LineSpeaker(localKey = "", name = line.speaker, surfaces = listOf(line.speaker), firstSeq = seq)
                } else {
                    existing.copy(surfaces = (existing.surfaces + line.speaker).distinct())
                }
            }
        }
        return ScriptAssemblyResult(
            segments = segments,
            directions = LineDirectionPayload(directions, speakers.values.toList(), 0),
            seqToSlice = seqToSlice,
        )
    }
}
