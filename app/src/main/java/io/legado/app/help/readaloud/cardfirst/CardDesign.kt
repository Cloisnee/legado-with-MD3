package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.*
import io.legado.app.help.readaloud.voice.VoiceDesignPromptBuilder

/** Cleans individual phrases, not the user's saved design. Shared by publication and rendering. */
internal object CardDesign {
    const val MODEL = "模型"
    const val FALLBACK = "保守兜底"
    const val USER = "手动"
    const val NONE = "不适用"
    private val boundary = Regex("[，。！？；、,;.!?\\n\\r]+")
    private val conflicting = Regex("针织衫|长衫|劲装|甲油|指甲|竹杖|衣着|服装|衣饰|服饰|腰带|背景|场景|上衣|衬衫|武器|全身|半身|多人|手持|身穿|身着|穿着|衣袍|斗篷|披风|盔甲|长袍|衣裙|睡裙|裙子|礼服|西装|外套|头戴|手上|手拿|手执|道具|饰品|肩膀|肩部|项链|配饰|铠甲|穿.+[衣衫裙裤袍服]")
    private val garment = Regex("(?:身穿|穿着|穿|身着|着)?[^，。；、]{0,10}?(?:针织衫|长衫|劲装|甲油|竹杖|长袍|衣服|上衣|外套|衬衫|西装|斗篷|裙子)的")
    private val edge = " ，。！？；、,;.!?：:\t\n\r".toCharArray()
    internal fun clean(value: String, nonhuman: Boolean = false): String = value.split(boundary).mapNotNull { raw ->
        val part = raw.trim(*edge).replace(garment, "").substringBefore("身穿").substringBefore("手持").trim(*edge)
        part.takeUnless { it.isBlank() || it in setOf("无", "未知", "不详", "暂无", "null", "气质") ||
            '�' in it || conflicting.containsMatchIn(it) || !nonhuman && ("甲壳" in it || "皮毛" in it) }
    }.distinct().joinToString("，")

    fun joinPromptSegments(vararg segments: String): String = segments.mapNotNull { raw ->
        raw.trim(*edge).replace(Regex("[，。；,;]\\s*[，。；,;]+"), "，").takeIf(String::isNotBlank)
    }.joinToString("。", postfix = "。")

    fun fallback(doc: CardDocument): String {
        val animal = doc.base.bodyForm.value == "非人形"
        val body = if (animal) doc.details.identity.firstOrNull { it.refs.isNotEmpty() }?.value ?: "非人形主体" else "人形面容"
        val features = doc.details.appearance.filter { it.refs.isNotEmpty() }.joinToString("，") { it.value }
        val traits = clean(features, animal)
        return listOf(body, traits, if (animal) "保持原有形态" else "保留自然中性神态", "不添加未经确认的显著标记")
            .filter { it.isNotBlank() }.joinToString("，", postfix = "。")
    }

    fun complete(doc: CardDocument): CardDocument = with(doc) {
        val independent = base.roleType.value == "核心" && voiceFrom == null
        val keep = portraitSource == USER || portraitSource != FALLBACK && clean(portraitDesign, base.bodyForm.value == "非人形").isNotEmpty()
        val actual = voiceDesign.isNotBlank() && voiceSource != FALLBACK
        val manual = voiceSource == USER
        copy(portraitDesign = if (keep) portraitDesign else fallback(doc),
            portraitSource = if (keep) portraitSource.ifBlank { MODEL } else FALLBACK,
            voiceDesign = when { !independent -> ""; actual || manual -> voiceDesign; else -> VoiceDesignPromptBuilder.fallback(base) },
            voiceSource = when { !independent -> NONE; manual -> USER; actual -> MODEL; else -> FALLBACK })
    }

    private val punctuation = Regex("[\\p{P}\\s]")
    fun key(value: String) = CardTextUtils.normalize(value).replace(punctuation, "")
    fun delta(old: CardDocument, new: CardDocument): List<String> = buildList {
        fun value(label: String, before: String, after: String) {
            if (key(before) != key(after)) add("$label：${before.ifBlank { "无" }} → ${after.ifBlank { "无" }}")
        }
        fun changes(label: String, before: List<String>, after: List<String>) {
            val a = before.associateBy(::key); val b = after.associateBy(::key)
            (a.keys - b.keys).forEach { add("移除$label：${a[it]}") }
            (b.keys - a.keys).forEach { add("新增$label：${b[it]}") }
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
        if (new.portraitSource != FALLBACK) value("画像设计", old.portraitDesign, new.portraitDesign)
        if (new.voiceFrom != old.voiceFrom) add(if (new.voiceFrom != null) "沿用关联角色声线" else "解除声线沿用")
    }
}
