package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.help.readaloud.analysis.QuoteSpeechRules

/** 声景导演片段：与 S1 切片共用同一套本地切块器，但保留段内坐标。 */
object CardParagraphUnits {

    data class TextUnit(val start: Int, val end: Int, val text: String)

    data class ParaUnits(val paraIndex: Int, val units: List<TextUnit>)

    fun build(paragraphs: List<CanonicalSpeechParagraph>): List<ParaUnits> =
        paragraphs.mapNotNull { paragraph ->
            val units = QuoteSpeechRules.splitToUnits(paragraph.text).map { unit ->
                TextUnit(unit.start, unit.end, paragraph.text.substring(unit.start, unit.end))
            }
            if (units.isEmpty()) null else ParaUnits(paragraph.index, units)
        }
}
