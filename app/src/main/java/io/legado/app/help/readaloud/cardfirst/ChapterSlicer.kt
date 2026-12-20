package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.help.readaloud.analysis.QuoteSpeechRules

/**
 * S1 全章切片：直接复用 QuoteSpeechRules.splitToUnits()，仅对白位置的五组引号单切，非对白括号保护内部标点但不单切，
 * 裸文字按 [，。！？；：…—] 断片；全章连续编号 1..N，永久保存
 * (paragraphIndex, fragIndex, start, end)，与声景导演 (para, frag) 1:1 对齐。
 */
data class ChapterSlice(
    val sliceNo: Int,
    val paragraphIndex: Int,
    val fragIndex: Int,
    val start: Int,
    val end: Int,
    val text: String,
    val dialogue: Boolean = false,
)

object ChapterSlicer {

    const val VERSION = "slicer_v3"

    fun slice(paragraphs: List<CanonicalSpeechParagraph>): List<ChapterSlice> {
        val out = ArrayList<ChapterSlice>()
        var no = 0
        paragraphs.forEach { paragraph ->
            val units = QuoteSpeechRules.splitToUnits(paragraph.text)
            units.forEachIndexed { index, unit ->
                val start = unit.start.coerceIn(0, paragraph.text.length)
                val end = unit.end.coerceIn(start, paragraph.text.length)
                val text = paragraph.text.substring(start, end)
                if (text.isBlank()) return@forEachIndexed
                out.add(
                    ChapterSlice(
                        sliceNo = ++no,
                        paragraphIndex = paragraph.index,
                        fragIndex = index + 1,
                        start = start,
                        end = end,
                        text = text,
                        dialogue = unit.dialogue,
                    ),
                )
            }
        }
        return out
    }

    /** 请求 rows：`[["[1]","..."], ...]`，不发〖第x段〗标签。 */
    fun rows(slices: List<ChapterSlice>): List<List<String>> =
        slices.map { listOf("[${it.sliceNo}]", it.text) }
}
