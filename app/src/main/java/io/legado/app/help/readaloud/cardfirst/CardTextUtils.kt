package io.legado.app.help.readaloud.cardfirst

import io.legado.app.utils.ChapterLabels
import java.text.Normalizer

/** 名称/短标签的规范比对与中文 2-gram 纯件，供历史窗排序与五通道召回共用。 */
object CardTextUtils {

    /** NFKC + trim + 规范空白（不按子串误删“张三”与“张三丰”）。 */
    fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC)
            .replace(Regex("[\\s\\u00A0]+"), " ")
            .trim()

    fun baseName(value: String): String = ChapterLabels.stripPasserbySuffix(normalize(value))

    /** 裸属词/泛称：降权召回，但绝不据此过滤合法旧ID。 */
    val GENERIC_NAMES: Set<String> = setOf(
        "男人", "女人", "男子", "女子", "老人", "老者", "老妇", "老汉", "老太",
        "少年", "少女", "青年", "孩子", "孩童", "小孩", "姑娘", "公子", "小姐",
        "夫人", "老爷", "少爷", "婆婆", "爷爷", "奶奶", "大叔", "大娘", "大婶",
        "侍卫", "护卫", "暗卫", "士兵", "将军", "丫鬟", "仆人", "管家", "伙计",
        "掌柜", "小二", "大夫", "郎中", "道人", "和尚", "尼姑", "书生", "商贩",
        "路人", "村民", "众人", "声音", "黑衣人", "白衣人", "灰衣人", "中年人",
        "员工", "职员", "保安", "服务员", "店员", "司机", "医生", "护士", "警察", "记者", "同学", "同事",
        "邻居", "顾客", "客人", "市民", "群众", "老师", "学生", "经理", "秘书", "助理", "前台", "保镖",
        "外卖员", "快递员", "保姆", "围观者", "网友", "粉丝",
    )

    private val genericNumberSuffix = Regex("(?:[A-Za-z0-9]+|[甲乙丙丁])$")

    fun genericBaseName(name: String): String =
        genericNumberSuffix.replace(baseName(name), "")

    fun isGeneric(name: String): Boolean {
        val base = genericBaseName(name)
        return base.length > 1 && base in GENERIC_NAMES
    }

    /** 中文 2-gram；非中文断开；单字连续段保留单字。 */
    fun cjkBigrams(text: String): List<String> {
        val out = ArrayList<String>()
        val run = StringBuilder()
        fun flush() {
            if (run.isEmpty()) return
            if (run.length == 1) {
                out.add(run.toString())
            } else {
                for (i in 0 until run.length - 1) out.add(run.substring(i, i + 2))
            }
            run.setLength(0)
        }
        text.forEach { ch ->
            if (isCjk(ch)) run.append(ch) else flush()
        }
        flush()
        return out
    }

    /** 检索 token：2-gram + 整段，供 BM25 使用。 */
    fun cjkTokens(text: String): List<String> {
        val out = ArrayList<String>()
        val run = StringBuilder()
        fun flush() {
            if (run.isEmpty()) return
            if (run.length == 1) {
                out.add(run.toString())
            } else {
                for (i in 0 until run.length - 1) out.add(run.substring(i, i + 2))
                out.add(run.toString())
            }
            run.setLength(0)
        }
        text.forEach { ch ->
            if (isCjk(ch)) run.append(ch) else flush()
        }
        flush()
        return out
    }

    fun isCjk(ch: Char): Boolean {
        val block = Character.UnicodeBlock.of(ch)
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
    }

    fun takeCodePoints(value: String, max: Int): String {
        if (max <= 0) return ""
        if (value.codePointCount(0, value.length) <= max) return value
        return value.substring(0, value.offsetByCodePoints(0, max))
    }
}
