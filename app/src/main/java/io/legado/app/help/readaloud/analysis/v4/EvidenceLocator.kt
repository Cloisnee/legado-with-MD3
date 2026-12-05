package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph

/**
 * 把 AI 的摘句回定位到原章 UTF-16 坐标。
 *
 * 顺序：原段精确匹配 → 本章 p±2 窗精确匹配 → 白名单归一（仅弯/直引号、全半角标点与空白）。
 * 不做同音、同义、删字或编辑距离匹配，尤其保留“不/未/非/别”。
 * 两级判定：请求段 pN 精确命中优先（同段 >1 才标歧义）；pN 零命中才回退 p±2 窗，
 * 窗内 >1 才标歧义。归一匹配同样两级，不能随手拿最近的一条当强证。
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
        val windowIndexes = paragraphs.asSequence().map { it.index }.filter {
            kotlin.math.abs(it.toLong() - atParagraph) <= window.coerceAtLeast(0)
        }.sortedWith(compareBy({ kotlin.math.abs(it.toLong() - atParagraph) }, { it })).toList()
        // 11 §4 两级：先看请求段 pN 精确命中（同段 >1 才歧义）；0 命中才退回 p±2 全窗。
        val atParagraphHits = byIndex[atParagraph]?.let { exactHits(it, wanted) }.orEmpty()
        if (atParagraphHits.isNotEmpty()) {
            return atParagraphHits.first().copy(method = "EXACT",
                ambiguous = atParagraphHits.size > 1)
        }
        val windowHits = ArrayList<Located>()
        windowIndexes.filter { it != atParagraph }.forEach { index ->
            val paragraph = byIndex[index] ?: return@forEach
            windowHits += exactHits(paragraph, wanted)
        }
        if (windowHits.isNotEmpty()) {
            return windowHits.first().copy(method = "REALIGNED", ambiguous = windowHits.size > 1)
        }
        // 归一匹配同样两级：先 pN，再 p±2；全窗命中 >1 才歧义。
        val atNormalized = byIndex[atParagraph]?.let { normalizedHits(it, wanted) }.orEmpty()
        if (atNormalized.isNotEmpty()) {
            return atNormalized.first().copy(method = "NORMALIZED",
                ambiguous = atNormalized.size > 1)
        }
        val windowNormalized = ArrayList<Located>()
        windowIndexes.filter { it != atParagraph }.forEach { index ->
            val paragraph = byIndex[index] ?: return@forEach
            windowNormalized += normalizedHits(paragraph, wanted)
        }
        if (windowNormalized.isEmpty()) return null
        return windowNormalized.first().copy(method = "NORMALIZED",
            ambiguous = windowNormalized.size > 1)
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
