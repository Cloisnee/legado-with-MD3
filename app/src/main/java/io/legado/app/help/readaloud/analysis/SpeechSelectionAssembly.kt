package io.legado.app.help.readaloud.analysis

/**
 * 把严格答题卡已收齐的 T/F 结果组装为原文区间。
 *
 * 组装规则（甲方定稿 2026-09-26）：
 *  - F 串 → 旁白（不产生话语）；
 *  - T 且为成对符号块（引号包裹）→ 独立成一条话语，不与相邻合并；
 *  - 其他 T → 按完整句子收：以 。！？ 结尾即收；否则到段尾也收；，、…— 继续接续；
 *  - 保险丝：以「：」结尾的 T → 丢弃（转旁白）；纯符号 T → 丢弃（转旁白）。
 */
internal object SpeechSelectionAssembly {

    data class Unit(val start: Int, val end: Int, val text: String)
    data class ParaUnits(val index: Int, val units: List<Unit>)
    data class Span(val para: Int, val start: Int, val end: Int)
    data class Result(
        val spans: List<Span>,
        val narratorUnits: Int,
        val fusedColon: Int,
        val fusedSymbol: Int,
    )

    private val COLON_ENDERS = setOf('：', ':')
    private val SENTENCE_ENDERS = setOf('。', '！', '？', '!', '?')

    private fun endsWith(c: Char?, set: Set<Char>): Boolean = c != null && c in set

    /** 组装：段落+片段+判定 → 话语区间（顺序=段落顺序、片段顺序） */
    fun assemble(paragraphs: List<ParaUnits>, flagsByPara: Map<Int, BooleanArray>): Result {
        val spans = ArrayList<Span>()
        var narrator = 0
        var fusedColon = 0
        var fusedSymbol = 0
        paragraphs.forEach { p ->
            val units = p.units
            val flags = flagsByPara.getValue(p.index)
            var i = 0
            while (i < units.size) {
                val unit = units[i]
                if (!flags[i]) {
                    narrator++
                    i++
                    continue
                }
                // 保险丝：：结尾 / 纯符号 → 转旁白
                if (endsWith(unit.text.lastOrNull(), COLON_ENDERS)) {
                    fusedColon++
                    narrator++
                    i++
                    continue
                }
                if (unit.text.none { it.isLetterOrDigit() }) {
                    fusedSymbol++
                    narrator++
                    i++
                    continue
                }
                if (QuoteSpeechRules.isWrappedBlock(unit.text)) {
                    // 成对符号块：独立成条（不与任何相邻合并）
                    spans.add(Span(p.index, unit.start, unit.end))
                    i++
                    continue
                }
                // 普通片段：按完整句子收（。！？ 或段尾收；否则接续）
                var j = i
                while (true) {
                    val cur = units[j]
                    if (endsWith(cur.text.lastOrNull(), SENTENCE_ENDERS)) break
                    if (j == units.size - 1) break
                    val nxt = j + 1
                    val nxtOk = flags[nxt] &&
                        !endsWith(units[nxt].text.lastOrNull(), COLON_ENDERS) &&
                        units[nxt].text.any { it.isLetterOrDigit() } &&
                        !QuoteSpeechRules.isWrappedBlock(units[nxt].text)
                    if (!nxtOk) break
                    j++
                }
                spans.add(Span(p.index, units[i].start, units[j].end))
                i = j + 1
            }
        }
        return Result(spans, narrator, fusedColon, fusedSymbol)
    }

}
