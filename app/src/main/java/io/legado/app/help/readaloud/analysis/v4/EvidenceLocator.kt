package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph

/**
 * 把 AI 的摘句回定位到原章 UTF-16 坐标。
 *
 * 顺序：原段精确匹配 → 本章 p±2 窗精确匹配 → 白名单归一（仅弯/直引号、全半角标点与空白）。
 * 不做同音、同义、删字或编辑距离匹配，尤其保留“不/未/非/别”。
 * 候选必须在整个 p±2 窗内比较：窗内还有同名短语时一律标歧义，不能随手拿最近的一条当强证。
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
        val indexes = paragraphs.asSequence().map { it.index }.filter {
            kotlin.math.abs(it.toLong() - atParagraph) <= window.coerceAtLeast(0)
        }.sortedWith(compareBy({ kotlin.math.abs(it.toLong() - atParagraph) }, { it })).toList()
        // 精确匹配：先收集全窗候选再判唯一定位。
        val exact = ArrayList<Located>()
        indexes.forEach { index ->
            val paragraph = byIndex[index] ?: return@forEach
            exact += exactHits(paragraph, wanted)
        }
        if (exact.isNotEmpty()) {
            val preferred = exact.filter { it.paragraph == atParagraph }
            val chosen = preferred.firstOrNull() ?: exact.first()
            val ambiguous = exact.size > 1
            return chosen.copy(method = if (chosen.paragraph == atParagraph) "EXACT" else "REALIGNED",
                ambiguous = ambiguous)
        }
        // 归一匹配：仍限定本章 p±2；同样全窗比较。
        val normalized = ArrayList<Located>()
        indexes.forEach { index ->
            val paragraph = byIndex[index] ?: return@forEach
            normalized += normalizedHits(paragraph, wanted)
        }
        if (normalized.isEmpty()) return null
        val preferred = normalized.filter { it.paragraph == atParagraph }
        val chosen = preferred.firstOrNull() ?: normalized.first()
        return chosen.copy(method = "NORMALIZED",
            ambiguous = normalized.size > 1 || chosen.ambiguous)
    }

    private fun exactHits(paragraph: CanonicalSpeechParagraph, quote: String): List<Located> {
        val hits = ArrayList<Int>()
        var from = 0
        while (true) {
            val at = paragraph.text.indexOf(quote, from)
            if (at < 0) break
            if (at.isCodePointBoundary(paragraph.text) && (at + quote.length).isCodePointBoundary(paragraph.text)) hits.add(at)
            from = at + 1
        }
        return hits.map { start ->
            Located(paragraph.index, start, start + quote.length, quote, "EXACT", hits.size > 1)
        }
    }

    private fun normalizedHits(paragraph: CanonicalSpeechParagraph, quote: String): List<Located> {
        val text = paragraph.text
        val startMap = IntArray(text.length + 1) { -1 }
        val endMap = IntArray(text.length + 1) { -1 }
        val normalized = StringBuilder(text.length)
        text.forEachIndexed { index, char ->
            val mapped = normalizeChar(char)
            if (mapped != null) {
                val slot = normalized.length
                if (startMap[slot] < 0) startMap[slot] = index
                normalized.append(mapped)
                endMap[slot] = index + 1
            }
        }
        val needle = buildString {
            quote.forEach { char -> normalizeChar(char)?.let(::append) }
        }
        if (needle.isEmpty() || normalized.isEmpty()) return emptyList()
        val hits = ArrayList<Int>()
        var from = 0
        while (true) {
            val at = normalized.indexOf(needle, from)
            if (at < 0) break
            hits.add(at)
            from = at + 1
        }
        return hits.mapNotNull { at ->
            val start = startMap[at]
            val end = endMap[at + needle.length - 1]
            if (start < 0 || end <= start || end > text.length ||
                !start.isCodePointBoundary(text) || !end.isCodePointBoundary(text)
            ) return@mapNotNull null
            Located(paragraph.index, start, end, text.substring(start, end), "NORMALIZED",
                hits.size > 1)
        }
    }

    private fun Int.isCodePointBoundary(text: String): Boolean =
        this <= 0 || this >= text.length || !Character.isSurrogatePair(text[this - 1], text[this])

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
