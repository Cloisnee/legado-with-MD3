package io.legado.app.domain.model.readaloud.v4

import java.text.Normalizer

/** 称呼归一：去空白、全角转半角、小写；只用于索引，不改变原文。 */
object RaNameUtils {

    private val BARE_CLASS_NAMES = setOf(
            "你", "我", "他", "她", "祂", "它", "有人", "一人", "众人", "大家", "路人", "陌生人",
            "男人", "女人", "男孩", "女孩", "少年", "少女", "青年", "老人", "孩子", "大人", "姑娘",
            "小伙子", "老太太", "老先生", "先生", "女士", "大哥", "大姐", "大嫂", "老板", "掌柜的",
            "店小二", "师父", "师傅", "师兄", "师弟", "师姐", "师妹", "小姐", "公子", "夫人", "老爷",
            "少爷", "丫鬟", "侍卫", "士兵", "捕快", "书生", "郎中", "车夫", "猎人", "樵夫", "将军",
            "王爷", "公主", "太子", "陛下", "太监", "宫女", "嬷嬷", "道长", "和尚", "尼姑", "掌柜", "小二",
            "员工", "职员", "保安", "服务员", "店员", "司机", "医生", "护士", "警察", "记者", "同学", "同事",
            "邻居", "顾客", "客人", "市民", "群众", "老师", "学生", "经理", "秘书", "助理", "前台", "保镖",
            "外卖员", "快递员", "保姆", "围观者", "网友", "粉丝",
        )
    val bareClassNames: Set<String> get() = BARE_CLASS_NAMES
    private val chapterSuffix = Regex("【第[^】]+[章回节篇集幕卷]】$")
    private val numberedSuffix = Regex("(?:[A-Za-z0-9]+|[甲乙丙丁])$")
    fun isBareClassName(value: String): Boolean {
        val base = numberedSuffix.replace(chapterSuffix.replace(normalize(value), ""), "")
        return base.length > 1 && base in BARE_CLASS_NAMES
    }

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
