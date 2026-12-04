package io.legado.app.domain.model.readaloud.v4

import java.text.Normalizer

/** 称呼归一：去空白、全角转半角、小写；只用于索引，不改变原文。 */
object RaNameUtils {

    /** 匿名/泛化描述（“未报姓名的访客”“不知姓名的男子”）不是可建档的称呼。 */
    private val anonymousMarkers = listOf("未报姓名", "不知姓名", "未具名", "不具名", "无名氏", "某位", "某个", "某人")

    fun looksAnonymous(raw: String): Boolean {
        val text = raw.trim()
        return anonymousMarkers.any { it in text }
    }

    fun normalize(raw: String): String =
        Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
            .replace(Regex("\\s+"), "")
            .lowercase()

    fun normalizeAll(values: Collection<String>): List<String> =
        values.map(::normalize).filter { it.isNotEmpty() }.distinct()
}
