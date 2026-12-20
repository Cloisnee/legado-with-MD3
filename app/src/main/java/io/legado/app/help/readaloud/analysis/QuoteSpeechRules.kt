package io.legado.app.help.readaloud.analysis

/** 只单切对白位置的引号；修饰引号、术语及书名留在旁白中。 */
object QuoteSpeechRules {

    /** 话语判定用包裹对："" '' 「」 『』 【】 */
    private val DIALOGUE_PAIRS: Map<Char, Char> = mapOf(
        '\u201C' to '\u201D',
        '\u2018' to '\u2019',
        '\u300C' to '\u300D',
        '\u300E' to '\u300F',
        '\u3010' to '\u3011',
    )

    /** 非对白括号只保护内部标点，从不独立成片。 */
    private val NON_DIALOGUE_PAIRS: Map<Char, Char> = mapOf(
        '《' to '》', '〈' to '〉', '（' to '）', '〔' to '〕',
        '｛' to '｝', '［' to '］', '〖' to '〗',
    )

    private val DIALOGUE_LEAD_PUNCTS = setOf(
        '：', '，', '。', '！', '？', '；', '—', '…', ':', ',', '.', '!', '?', ';',
        '”', '’', '」', '』', '】',
    )

    /** 切块断片符号：脚本 [，。！？；：…] 基础上补 —（破折号） */
    private val CHUNK_FLUSH: Set<Char> = setOf(
        '\uFF0C', '\u3002', '\uFF01', '\uFF1F', '\uFF1B', '\uFF1A', '\u2026', '\u2014',
    )

    /** 前导显著标点集（a 类判定用；含各成对符号与常见标点） */
    private val LEAD_PUNCTS: Set<Char> = setOf(
        '，', '。', '！', '？', '；', '：', '、', '—', '…', '·', '－', '-',
        ',', '.', '!', '?', ';', ':', '"',
        '“', '”', '‘', '’', '「', '」', '『', '』', '【', '】',
        '（', '）', '《', '》', '〈', '〉', '〔', '〕', '｛', '｝', '［', '］', '〖', '〗',
        '\u3000', ' ',
    )

    private val SENTENCE_ENDERS: Set<Char> = setOf('。', '！', '？', '…', '—')

    private val SPEECH_VERBS = listOf(
        "说道", "说", "问道", "问", "答道", "答", "喊道", "喊", "叫道", "叫", "喝道", "喝",
        "笑道", "笑", "哭道", "哭", "吼道", "吼", "骂道", "骂", "念道", "念", "念叨",
        "嘟囔", "嘀咕", "喃喃", "自语", "开口", "嘱咐", "吩咐", "低声道", "沉声道", "怒声道",
    )

    /** 俗语/引用框架：出现即否决 d 类判定 */
    private val IDIOM_FRAMES = listOf(
        "俗话说", "常言道", "古人云", "有道是", "所谓", "可以说", "也就是说", "换言之", "即是说", "就是说", "民谚", "老话",
    )

    /** 比喻/命名连接词：位置不低于说话动词时否决 */
    private val SIMILE_WORDS = listOf(
        "就像", "好像", "仿佛", "如同", "宛如", "恰似", "好比", "似的", "像", "似",
    )

    /** 定义类后接词（段首术语守卫） */
    private val DEFINITION_AFTER: Set<Char> = setOf('是', '的', '等', '即', '指', '称', '叫', '字', '词', '句', '话', '意')

    /** 切块单元 [start, end) */
    data class SplitUnit(val start: Int, val end: Int, val dialogue: Boolean = false)

    /** 段落 → 有序单元：仅对白位置的五组引号单切，其他包裹块融在原片；裸文字在 [，。！？；：…—] 处断片（标点随片尾）；纯标点片并入前片 */
    fun splitToUnits(text: String): List<SplitUnit> {
        val units = ArrayList<SplitUnit>()
        var bufStart = 0
        var i = 0
        fun flush(end: Int) {
            if (end <= bufStart) return
            val piece = text.substring(bufStart, end)
            if (!hasSubstantive(piece) && units.isNotEmpty()) {
                // 纯标点片并入上一片末尾
                val last = units.removeAt(units.size - 1)
                units.add(last.copy(end = end))
            } else {
                units.add(SplitUnit(bufStart, end))
            }
        }
        while (i < text.length) {
            val open = text[i]
            val close = DIALOGUE_PAIRS[open] ?: NON_DIALOGUE_PAIRS[open]
            if (close != null) {
                val end = matchEnd(text, i, open, close).takeIf { it >= 0 } ?: text.length
                if (open in DIALOGUE_PAIRS && shouldSplitDialogueBlock(text, i, end)) {
                    flush(i)
                    units.add(SplitUnit(i, end, dialogue = true))
                    bufStart = end
                }
                // 修饰引号、书名及括号整体融在缓冲片中；内部逗号不触发 flush。
                i = end
            } else {
                i++
                if (CHUNK_FLUSH.contains(text[i - 1])) {
                    flush(i)
                    bufStart = i
                }
            }
        }
        flush(text.length)
        // 2026-10-08 加固：段首纯标点片并入后片。原逻辑只把「非段首」的纯标点片并回前片，
        // 段首落单会产生独立标点单元（如 `”`），最终被判空静音，表现为「对话被割断 + 静音空洞」。
        // 整段皆为纯标点时不给单元，交由上层跳过（不产出语音）。
        if (units.isNotEmpty()) {
            val first = units[0]
            if (!hasSubstantive(text.substring(first.start, first.end))) {
                if (units.size > 1) {
                    units[0] = units[1].copy(start = first.start)
                    units.removeAt(1)
                } else {
                    units.clear()
                }
            }
        }
        return units
    }

    private fun shouldSplitDialogueBlock(text: String, openIdx: Int, closeEndExclusive: Int): Boolean {
        var p = openIdx - 1
        while (p >= 0 && (text[p].isWhitespace() || text[p] == '\u3000')) p--
        if (p < 0) {
            val closed = closeEndExclusive > openIdx + 1 &&
                text[closeEndExclusive - 1] == DIALOGUE_PAIRS[text[openIdx]]
            val inner = text.substring(openIdx + 1, closeEndExclusive - if (closed) 1 else 0)
            val after = nextSignificant(text, closeEndExclusive)?.first
            return !(after in DEFINITION_AFTER && inner.length <= 6 && inner.none { it in SENTENCE_ENDERS })
        }
        if (text[p] in DIALOGUE_LEAD_PUNCTS) return true
        val window = text.substring((p + 1 - 12).coerceAtLeast(0), p + 1)
        return SIMILE_WORDS.none { it in window } && IDIOM_FRAMES.none { it in window } &&
            SPEECH_VERBS.any { window.trimEnd().endsWith(it) }
    }

    private fun matchEnd(text: String, start: Int, open: Char, close: Char): Int {
        var depth = 1
        var j = start + 1
        while (j < text.length) {
            val c = text[j]
            if (c == open) {
                depth++
            } else if (c == close) {
                depth--
                if (depth == 0) return j + 1
            }
            j++
        }
        return -1
    }

    private fun hasSubstantive(s: String): Boolean = s.any { it.isLetterOrDigit() }

    private fun nextSignificant(text: String, from: Int): Pair<Char, Int>? {
        var i = from
        while (i < text.length) {
            val c = text[i]
            if (c != ' ' && c != '\u3000' && !LEAD_PUNCTS.contains(c)) return c to i
            i++
        }
        return null
    }
}
