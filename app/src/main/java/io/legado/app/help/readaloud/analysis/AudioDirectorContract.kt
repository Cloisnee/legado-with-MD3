package io.legado.app.help.readaloud.analysis

/** 配乐与素材检索共用的四维词表。 */
object AudioDirectorContract {

    /** 题材值集（= 素材库 BGM 命名首段全集） */
    val THEMES = listOf(
        "通用", "历史", "都市", "恐怖", "科幻", "悬疑", "古风", "现代", "浪漫", "幻想",
        "武侠", "仙侠", "民国", "未来", "奇幻",
    )

    /** 场景值集（= 素材库 BGM 命名第二段全集 + 常用场景） */
    val SCENES = listOf(
        "战斗", "日常", "追逐", "调查", "过场", "转场", "古代", "梦境", "城市", "太空",
        "夜晚", "雨夜", "森林", "市集", "客栈", "山门", "古寺", "战场", "宫殿", "室内",
        "回忆", "弄堂", "邮局", "酒店", "酒吧", "咖啡馆", "派对", "婚礼", "约会", "地铁",
        "街头", "街道", "地下城", "夜城", "基地", "公寓", "客厅", "书房", "阳台", "码头",
        "山路", "旅途", "探险", "寻宝", "废墟", "垃圾场", "宫斗", "权谋", "对峙", "会战",
        "表白", "离别", "重逢", "刑侦", "探案", "推理", "案情", "赛车", "竞速", "飞行",
        "赛博朋克", "月夜", "竹林", "庭院", "山水", "丝绸之路", "钟楼", "教堂", "医院", "学校",
        "教室", "酒馆", "茶馆", "当铺", "渔村", "山村", "小镇", "霓虹", "人群", "信号",
        "照片", "电话", "磁带", "暗影", "鬼魅", "诅咒", "禁地", "心魔", "门扉", "床底",
        "天台", "安全屋", "荒野", "葬礼", "尸体", "壁画", "冲击", "利刃", "地下", "审判",
        // 批214：伪场景词（恐怖/悬疑/神秘/紧张/悲伤/温暖）剔除——云端已归 MOODS，避免生成查不到的 scene
    )

    /** 情绪值集（= 素材库 BGM 命名第三段全集 + 常用情绪） */
    val MOODS = listOf(
        "平静", "舒缓", "温馨", "悲情", "凄凉", "紧张", "压迫感", "热血", "史诗", "幽默",
        "轻快", "悲伤", "英勇", "压抑", "温暖", "空灵", "诡异", "神秘", "黑暗", "罗曼蒂克",
        "危险", "绝望", "喜剧", "俏皮", "深沉", "肃穆", "激烈", "不祥", "孤独", "悲痛",
        "沉重", "静谧", "震撼", "恢弘", "抒情", "清新", "温柔", "文雅", "伤感", "惆怅",
        "轻松", "轻缓", "孤寂", "安静", "诙谐", "搞笑", "怀旧", "感人", "空旷", "惊悚",
        "庄严", "和缓", "浪漫",
        // 批214：从 SCENES 归入（云端四维重建同步）
        "恐怖", "悬疑",
    )

    /** 速度值集（= 素材库 BGM 命名第四段） */
    val SPEEDS = listOf("慢速", "中速", "快速")

    internal val THEME_ALIAS: Map<String, String> = mapOf(
        "common" to "通用", "universal" to "通用", "普通" to "通用",
        "fantasy" to "幻想", "magical" to "奇幻",
        "history" to "历史", "ancient" to "历史", "古装" to "历史",
        "horror" to "恐怖",
        "romance" to "浪漫", "romantic" to "浪漫", "爱情" to "浪漫",
        "scifi" to "科幻", "sci-fi" to "科幻", "sciencefiction" to "科幻",
        "mystery" to "悬疑", "suspense" to "悬疑", "mysterious" to "悬疑",
        "urban" to "都市", "modern" to "现代",
        "wuxia" to "武侠", "xianxia" to "仙侠",
        "republic" to "民国", "future" to "未来",
    )

    internal val SCENE_ALIAS: Map<String, String> = mapOf(
        "battle" to "战斗", "combat" to "战斗", "fight" to "战斗", "打斗" to "战斗", "厮杀" to "战斗",
        "daily" to "日常", "dailylife" to "日常",
        "chase" to "追逐",
        "investigation" to "调查", "investigate" to "调查",
        "transition" to "过场",
        "dream" to "梦境",
        "city" to "城市",
        "space" to "太空",
        "night" to "夜晚",
        "forest" to "森林",
        "market" to "市集",
        "inn" to "客栈", "tavern" to "客栈",
        "temple" to "古寺",
        "war" to "战场", "battlefield" to "战场",
        "palace" to "宫殿",
        "indoor" to "室内",
        "memory" to "回忆",
        "subway" to "地铁", "metro" to "地铁",
        "street" to "街道", "cafe" to "咖啡馆", "café" to "咖啡馆", "bar" to "酒吧",
        "party" to "派对", "wedding" to "婚礼", "funeral" to "葬礼", "desert" to "荒野",
        "school" to "学校", "hospital" to "医院", "village" to "山村", "town" to "小镇",
        "侦探" to "探案", "悬案" to "案情",
    )

    internal val MOOD_ALIAS: Map<String, String> = mapOf(
        "calm" to "平静", "quiet" to "平静", "peaceful" to "平静",
        "gentle" to "舒缓", "轻缓" to "轻缓",
        "warm" to "温暖", "cozy" to "温馨",
        "sad" to "悲伤", "sadness" to "悲伤", "melancholic" to "悲情",
        "desolate" to "凄凉", "lonely" to "孤寂",
        "tense" to "紧张", "tension" to "紧张", "紧绷" to "紧张",
        "oppressive" to "压迫感",
        "mysterious" to "神秘", "eerie" to "诡异", "weird" to "诡异",
        "heroic" to "热血", "battle" to "热血", "激昂" to "热血",
        "epic" to "史诗", "宏大" to "恢弘", "grand" to "恢弘", "majestic" to "恢弘",
        "comic" to "喜剧", "comedic" to "喜剧", "funny" to "搞笑", "humorous" to "幽默",
        "light" to "轻快", "upbeat" to "轻快", "欢快" to "轻快",
        "dark" to "黑暗", "dangerous" to "危险", "danger" to "危险",
        "despair" to "绝望", "desperate" to "绝望", "solemn" to "肃穆",
        "ethereal" to "空灵", "ominous" to "不祥", "painful" to "悲痛", "heavy" to "沉重",
        "deep" to "深沉", "excited" to "激烈", "mournful" to "悲情", "romantic" to "浪漫",
    )

    internal val SPEED_ALIAS: Map<String, String> = mapOf(
        "low" to "慢速", "mid" to "中速", "medium" to "中速", "high" to "快速", "strong" to "快速",
        "慢" to "慢速", "中" to "中速", "快" to "快速", "低" to "慢速", "高" to "快速",
    )

    internal fun normEnum(raw: String, values: List<String>, alias: Map<String, String>): String? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        values.firstOrNull { it == v }?.let { return it }
        alias[v]?.let { return it }
        alias[v.lowercase()]?.let { return it }
        return null
    }

    /** 从任意名字/文本解析四维词（顺序 题材/场景/情绪/速度；同词不复用；缺省跳过）——建议标记等展示用 */
    fun dimsOf(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val used = HashSet<String>()
        val out = ArrayList<String>(4)
        listOf(THEMES, SCENES, MOODS, SPEEDS).forEach { vocab ->
            val hit = vocab.firstOrNull { it !in used && it in text } ?: return@forEach
            used.add(hit)
            out += hit
        }
        return out
    }
}
