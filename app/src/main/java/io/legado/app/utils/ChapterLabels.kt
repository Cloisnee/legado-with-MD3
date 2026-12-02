package io.legado.app.utils

/**
 * 自建朗读体系的章节显示名（唯一真源）：
 *  - [resolveBook] 按整书目录解析：卷名页、序章/楔子/番外等非正章不消耗章号，
 *    无编号正文顺次补全为「第N章 原标题」；
 *  - [Resolved.fullTitle] 目录展示（第1章 盛夏），[Resolved.shortLabel] 日志与路人后缀（第1章 / 序章 / 番外1）；
 *  - [of] 无整书上下文时的单章短号兜底。
 *
 * 注意：内部匹配一律使用 chapter index（0 基：[chapter:index]/缓存键/analyze_state），本对象只负责显示；
 * 阅读器原版目录与 [io.legado.app.data.entities.BookChapter.getDisplayTitle] 不经过这里。
 */
object ChapterLabels {
    data class ChapterInput(
        val index: Int,
        val title: String?,
        val isVolume: Boolean = false,
    )

    data class Resolved(
        val index: Int,
        val fullTitle: String,
        val shortLabel: String,
    )

    /** 非正章关键词：短号与路人后缀共用同一份，避免两处漏配导致后缀无法剥离。 */
    private const val SPECIAL_PAGES =
        "内容简介|作品相关|作者的话|感言|简介|序章|序言|序幕|前言|引子|楔子|终章|尾声|后记|番外|外传|特别篇"

    private const val BLANK = "[\\s\\u3000]"
    private const val NUMERAL = "[0-9零〇一二三四五六七八九十百千万两]"
    /** 序号后的分隔符：只有这些字符（或空白/行尾）才把序号并入短号。 */
    private const val NUMBER_END = "、，。,.：:;；-—"

    private val blanks = Regex("$BLANK+")
    private val chineseNumbered = Regex("^第$BLANK*([0-9]+|$NUMERAL+)$BLANK*([章回节篇集幕])")
    private val decimalNumbered = Regex("^0*([1-9][0-9]*)(?:$BLANK*[.、:：\\-—]+$BLANK*|$BLANK+)(.*)$")
    private val nonChapterHead = Regex("^($SPECIAL_PAGES)")
    private val leadingNumber = Regex("^$BLANK*($NUMERAL+)")
    private val volumeNumber = Regex("^第$BLANK*($NUMERAL+)$BLANK*[卷部]")
    private val notAnIssue = Regex("^(年|月|日|时|分|秒|岁)")
    private val passerbySuffix = Regex(
        "【(第[^】]+[章回节篇集幕卷]|($SPECIAL_PAGES)[^】]*)】$",
    )

    fun resolveBook(chapters: List<ChapterInput>): Map<Int, Resolved> {
        var nextChapterNo = 1
        val result = LinkedHashMap<Int, Resolved>()
        for (chapter in chapters.sortedBy { it.index }) {
            val title = chapter.title?.trim().orEmpty()
            if (chapter.isVolume) {
                val full = title.ifEmpty { "第${chapter.index + 1}卷" }
                val label = volumeNumber.find(title)?.value?.replace(blanks, "") ?: full
                result[chapter.index] = Resolved(chapter.index, full, label)
                continue
            }
            nonChapterHead.find(title)?.let { head ->
                val label = head.value + numberedSuffix(title.substring(head.range.last + 1)).orEmpty()
                result[chapter.index] = Resolved(chapter.index, title, label)
                continue
            }
            chineseNumbered.find(title)?.let { match ->
                val label = "第${match.groupValues[1]}${match.groupValues[2]}".replace(blanks, "")
                result[chapter.index] = Resolved(chapter.index, title, label)
                parseNumber(match.groupValues[1])?.let { nextChapterNo = it + 1 }
                continue
            }
            decimalNumbered.matchEntire(title)?.let { match ->
                val number = match.groupValues[1].toIntOrNull()
                val rest = match.groupValues[2].trim()
                if (number != null && !notAnIssue.containsMatchIn(rest)) {
                    val label = "第${number}章"
                    result[chapter.index] = Resolved(
                        chapter.index,
                        if (rest.isEmpty()) label else "$label $rest",
                        label,
                    )
                    nextChapterNo = number + 1
                    continue
                }
            }
            val number = nextChapterNo++
            val label = "第${number}章"
            result[chapter.index] = Resolved(
                chapter.index,
                if (title.isEmpty()) label else "$label $title",
                label,
            )
        }
        return result
    }

    fun of(title: String?, chapterIndex: Int): String {
        val text = title?.trim().orEmpty()
        if (text.isEmpty()) return "第${chapterIndex + 1}章"
        chineseNumbered.find(text)?.let { match ->
            return "第${match.groupValues[1]}${match.groupValues[2]}".replace(blanks, "")
        }
        nonChapterHead.find(text)?.let { head ->
            return head.value + numberedSuffix(text.substring(head.range.last + 1)).orEmpty()
        }
        return "第${chapterIndex + 1}章"
    }

    /** 章节 UI 尚未加载时的短号兜底，避免字符串插值出 "null"。 */
    fun shortLabelOf(shortLabel: String?, chapterIndex: Int): String =
        shortLabel.orEmpty().ifBlank { of(null, chapterIndex) }

    fun passerbyName(baseName: String, shortLabel: String): String =
        if (hasPasserbySuffix(baseName)) baseName else "$baseName【$shortLabel】"

    fun stripPasserbySuffix(name: String): String = name.replace(passerbySuffix, "")

    fun hasPasserbySuffix(name: String): Boolean = passerbySuffix.containsMatchIn(name)

    /**
     * 序号后接行尾或空白/标点分隔符时才并入短号：
     * 「番外1 后日谈」「番外一」保留序号；「序章 一切开始的地方」「番外 三日游」不吞副标题。
     */
    private fun numberedSuffix(rest: String): String? {
        val match = leadingNumber.find(rest) ?: return null
        val after = rest.getOrNull(match.range.last + 1) ?: return match.groupValues[1]
        return match.groupValues[1].takeIf { after.isWhitespace() || after in NUMBER_END }
    }

    /** 只解析中文数字章号；无法解析时返回 null，不消耗自动补号。 */
    private fun parseNumber(raw: String): Int? {
        raw.toIntOrNull()?.let { return it.takeIf { value -> value > 0 } }
        var total = 0
        var section = 0
        var digit = 0
        for (char in raw) {
            when (char) {
                '零', '〇' -> digit = 0
                '一' -> digit = 1
                '二', '两' -> digit = 2
                '三' -> digit = 3
                '四' -> digit = 4
                '五' -> digit = 5
                '六' -> digit = 6
                '七' -> digit = 7
                '八' -> digit = 8
                '九' -> digit = 9
                '十' -> { section += (if (digit == 0) 1 else digit) * 10; digit = 0 }
                '百' -> { section += (if (digit == 0) 1 else digit) * 100; digit = 0 }
                '千' -> { section += (if (digit == 0) 1 else digit) * 1000; digit = 0 }
                '万' -> { total += (section + digit) * 10_000; section = 0; digit = 0 }
                else -> return null
            }
        }
        return (total + section + digit).takeIf { it > 0 }
    }
}
