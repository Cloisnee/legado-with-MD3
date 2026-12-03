package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph

/**
 * 把 AI 的摘句回定位到原章 UTF-16 坐标。
 *
 * 顺序：原段精确匹配 → 本章 p±2 窗精确匹配 → 白名单归一（仅弯/直引号、全半角标点与空白）。
 * 不做同音、同义、删字或编辑距离匹配，尤其保留“不/未/非/别”。
 */
object EvidenceLocator {

    data class Located(
        val paragraph: Int,
        val start: Int,
        val end: Int,
        val raw: String,
        /** EXACT / REALIGNED / NORMALIZED */
        val method: String,
        val ambiguous: Boolean,
    )

    fun locate(
        paragraphs: List<CanonicalSpeechParagraph>,
        atParagraph: Int,
        quote: String,
        window: Int = 2,
    ): Located? {
        val wanted = quote.trim()
        if (wanted.isEmpty()) return null
        val byIndex = paragraphs.associateBy { it.index }
        fromParagraph(byIndex, atParagraph, wanted)?.let { return it }
        for (distance in 1..window.coerceAtLeast(0)) {
            for (index in intArrayOf(atParagraph - distance, atParagraph + distance)) {
                fromParagraph(byIndex, index, wanted)?.let { hit ->
                    return hit.copy(method = "REALIGNED")
                }
            }
        }
        // 窗内归一匹配：仍限定本章 p±2。
        for (distance in 0..window.coerceAtLeast(0)) {
            val indexes = if (distance == 0) intArrayOf(atParagraph) else intArrayOf(atParagraph - distance, atParagraph + distance)
            for (index in indexes) {
                val paragraph = byIndex[index] ?: continue
                normalizedLocated(paragraph, wanted)?.let { hit ->
                    return hit.copy(method = "NORMALIZED")
                }
            }
        }
        return null
    }

    private fun fromParagraph(
        byIndex: Map<Int, CanonicalSpeechParagraph>,
        index: Int,
        quote: String,
    ): Located? {
        val paragraph = byIndex[index] ?: return null
        val hits = ArrayList<Int>()
        var from = 0
        while (true) {
            val at = paragraph.text.indexOf(quote, from)
            if (at < 0) break
            hits.add(at)
            from = at + 1
        }
        if (hits.isEmpty()) return null
        val start = hits.first()
        return Located(index, start, start + quote.length, quote, "EXACT", hits.size > 1)
    }

    private fun normalizedLocated(
        paragraph: CanonicalSpeechParagraph,
        quote: String,
    ): Located? {
        val map = IntArray(paragraph.text.length + 1) { -1 }
        val normalized = StringBuilder(paragraph.text.length)
        paragraph.text.forEachIndexed { index, char ->
            val mapped = normalizeChar(char)
            if (mapped != null) {
                map[normalized.length] = index
                normalized.append(mapped)
            }
            map[normalized.length] = index
        }
        map[normalized.length] = paragraph.text.length
        val needle = buildString {
            quote.forEach { char -> normalizeChar(char)?.let(::append) }
        }
        if (needle.isEmpty()) return null
        val hits = ArrayList<Int>()
        var from = 0
        while (true) {
            val at = normalized.indexOf(needle, from)
            if (at < 0) break
            hits.add(at)
            from = at + 1
        }
        if (hits.isEmpty()) return null
        val at = hits.first()
        val start = map[at]
        val end = map[at + needle.length]
        if (start < 0 || end < start || end > paragraph.text.length) return null
        return Located(paragraph.index, start, end, paragraph.text.substring(start, end), "NORMALIZED", hits.size > 1)
    }

    /** 仅空白与等价标点；返回 null 表示该字符不参与匹配。 */
    private fun normalizeChar(char: Char): Char? = when (char) {
        ' ', '\t', '\n', '\r', '\u00A0', '\u3000' -> null
        '“', '”', '„', '‟', '「', '」', '『', '』', '＂' -> '"'
        '‘', '’', '‚', '‛' -> '\''
        '，' -> ','
        '。' -> '.'
        '！' -> '!'
        '？' -> '?'
        '；' -> ';'
        '：' -> ':'
        '（' -> '('
        '）' -> ')'
        '【' -> '['
        '】' -> ']'
        '、' -> ','
        else -> char
    }
}
