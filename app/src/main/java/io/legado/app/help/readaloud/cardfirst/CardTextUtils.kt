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
}
