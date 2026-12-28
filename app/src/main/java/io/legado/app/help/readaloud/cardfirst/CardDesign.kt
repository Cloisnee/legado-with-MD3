package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.*
import io.legado.app.help.readaloud.voice.VoiceDesignPromptBuilder

/** Cleans individual phrases, not the user's saved design. Shared by publication and rendering. */
internal object CardDesign {
    const val MODEL = "模型"
    const val FALLBACK = "保守兜底"
    const val USER = "手动"
    const val LOCAL_AGG = "本地聚合"
    const val NONE = "不适用"
    private val boundary = Regex("[，。！？；、,;.!?\\n\\r]+")
    private val conflicting = Regex("针织衫|长衫|劲装|甲油|指甲|竹杖|衣着|服装|衣饰|服饰|腰带|背景|场景|上衣|衬衫|武器|全身|半身|多人|手持|身穿|身着|穿着|衣袍|斗篷|披风|盔甲|长袍|衣裙|睡裙|裙子|礼服|西装|外套|头戴|手上|手拿|手执|道具|饰品|肩膀|肩部|项链|配饰|铠甲|穿.+[衣衫裙裤袍服]")
    // Era and world context may legitimately contain “背景/场景”; only remove portrait-only details.
    private val contextConflicting = Regex("针织衫|长衫|劲装|甲油|指甲|竹杖|衣着|服装|衣饰|服饰|腰带|上衣|衬衫|武器|全身|半身|多人|手持|身穿|身着|穿着|衣袍|斗篷|披风|盔甲|长袍|衣裙|睡裙|裙子|礼服|西装|外套|头戴|手上|手拿|手执|道具|饰品|肩膀|肩部|项链|配饰|铠甲|穿.+[衣衫裙裤袍服]")
    private val garment = Regex("(?:身穿|穿着|穿|身着|着)?[^，。；、]{0,10}?(?:针织衫|长衫|劲装|甲油|竹杖|长袍|衣服|上衣|外套|衬衫|西装|斗篷|裙子)的")
    private val edge = " ，。！？；、,;.!?：:\t\n\r".toCharArray()
    internal val manualReasons = setOf("用户手动修改", "用户手动添加", "用户锁定")
    // Remove a complete note before tokenizing: it can itself contain punctuation or face words.
    private val annotation = Regex("""[（(]\s*(?:注(?:意|释)?|备注|说明)\s*[:：][^）)]*[）)]""")
    private val directionOnly = Regex("""^(?:不(?:要|应|可)?(?:添加|虚构|编造|补充|擅自)|禁止|请勿|勿加|避免添加|注[:：]|注释|备注|喜欢美妆|爱好美妆|热爱美妆)""")
    private val invalidDesign = setOf(
        "无", "未知", "不详", "暂无", "null", "气质", "神态气质", "神态", "性格", "身份", "物种", "外貌", "资料不足", "信息不足", "无法生成", "无法判断",
        "人形面容", "保留自然中性神态", "不添加未经确认的显著标记", "保持自然中性神态",
    )
    private val nonFacialDesign = Regex("纯\\s*(?:本名|姓名|角色名)|仅(?:写|用于|说明)?(?:外貌|身份|注释)|仅有?衣物|衣物|服装|衣饰|服饰|背景|场景|吊坠|项链|腰带|鞋子?|裙子?|长袍|衬衫|外套|手持|武器|(?:括注|注释|备注)[:：]?")

    internal fun withoutAnnotations(value: String) = value.replace(annotation, "")

    /** Separate card storage validity from display rendering: never write fallback/local aggregation here. */
    internal fun validPortrait(value: String, nonhuman: Boolean = false): String = withoutAnnotations(value).split(boundary).mapNotNull { raw ->
        val part = raw.trim(*edge).replace(garment, "").substringBefore("身穿").substringBefore("手持").trim(*edge)
        part.takeUnless { it.isBlank() || it.lowercase() in invalidDesign || '�' in it ||
            directionOnly.containsMatchIn(it) || conflicting.containsMatchIn(it) || nonFacialDesign.containsMatchIn(it) ||
            !nonhuman && ("甲壳" in it || "皮毛" in it) }
    }.distinct().joinToString("，")

    private val contextLabel = Regex("""^(?:(?:时代背景|画风要求)\s*[:：]\s*)+""")

    /** Keep era/style prose intact; portrait-only exclusions must not erase world or art direction. */
    internal fun cleanContext(value: String): String = value.split(boundary).map { contextLabel.replace(it.trim(), "").trim(*edge) }
        .filter { it.isNotBlank() && it.lowercase() !in invalidDesign && '�' !in it && !contextConflicting.containsMatchIn(it) }
        .distinct().joinToString("，")

    fun joinPromptSegments(vararg segments: String): String = segments.mapNotNull { raw ->
        raw.trim(*edge).replace(Regex("[，。；,;]\\s*[，。；,;]+"), "，").takeIf(String::isNotBlank)
    }.joinToString("。", postfix = "。")

    private val changeJoiner = Regex("[；;]+")
    internal fun joinChanges(parts: List<String>) = parts.map(::displayPhrase).filter(String::isNotBlank)
        .joinToString("；").replace(changeJoiner, "；")


    fun complete(doc: CardDocument): CardDocument = with(doc) {
        val independent = base.roleType.value == "核心" && voiceFrom == null
        val hand = portraitSource == USER
        val cleanedImage = validPortrait(portraitDesign, base.bodyForm.value == "非人形")
        val validImage = cleanedImage.isNotBlank() && portraitSource != FALLBACK
        val actual = voiceDesign.isNotBlank() && voiceSource != FALLBACK
        val manual = voiceSource == USER
        copy(portraitDesign = if (hand) portraitDesign else cleanedImage.takeIf { validImage }.orEmpty(),
            portraitSource = if (hand) USER else if (validImage) MODEL else "",
            voiceDesign = when { !independent -> ""; actual || manual -> voiceDesign; else -> VoiceDesignPromptBuilder.fallback(base) },
            voiceSource = when { !independent -> NONE; manual -> USER; actual -> MODEL; else -> FALLBACK })
    }

    private val punctuation = Regex("[\\p{P}\\s]")
    fun key(value: String) = CardTextUtils.normalize(value).replace(punctuation, "")
    private val displayEdge = " ，。！？；、,;.!?：:".toCharArray()
    private fun displayPhrase(value: String) = value.trim(*displayEdge).trim()
    fun delta(old: CardDocument, new: CardDocument): List<String> = buildList {
        fun value(label: String, before: String, after: String) {
            if (key(before) != key(after)) add("$label：${displayPhrase(before).ifBlank { "无" }} → ${displayPhrase(after).ifBlank { "无" }}")
        }
        fun changes(label: String, before: List<String>, after: List<String>) {
            val a = before.associateBy(::key); val b = after.associateBy(::key)
            (a.keys - b.keys).forEach { add("移除$label：${displayPhrase(a[it].orEmpty())}") }
            (b.keys - a.keys).forEach { add("新增$label：${displayPhrase(b[it].orEmpty())}") }
        }
        val a = old.base; val b = new.base
        value("主名", a.name.value, b.name.value); value("类型", a.roleType.value, b.roleType.value)
        value("形态", a.bodyForm.value, b.bodyForm.value); value("年龄", a.age.value, b.age.value)
        value("性别", a.gender.value, b.gender.value)
        changes("别名", a.aliases.map { it.value }, b.aliases.map { it.value })
        val fields = listOf("身份", "势力", "能力", "外貌", "性格", "语言", "行为")
        old.details.fields().entries.forEachIndexed { index, (field, facts) ->
            changes(fields[index], facts.map { it.value }, new.details.fields().getValue(field).map { it.value })
        }
        changes("关系", old.relations.map { it.targetName + "·" + it.relation }, new.relations.map { it.targetName + "·" + it.relation })
        changes("疑点", old.doubts.map { it.value }, new.doubts.map { it.value })
        changes("事件", old.events.map { it.text }, new.events.map { it.text })
        value("综述", old.summary.text, new.summary.text)
        value("画像设计", old.portraitDesign, new.portraitDesign)
        if (new.voiceFrom != old.voiceFrom) add(if (new.voiceFrom != null) "沿用关联角色声线" else "解除声线沿用")
    }
}
