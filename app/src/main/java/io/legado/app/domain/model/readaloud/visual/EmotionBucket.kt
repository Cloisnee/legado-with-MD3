package io.legado.app.domain.model.readaloud.visual

enum class EmotionBucket(private val phrases: String) {
    平静("平静/淡然/冷淡/从容/平淡/自然/无波/麻木/敷衍/随口"),
    开心("愉快/开心/高兴/欣喜/得意/笑/轻快/雀跃/兴奋/戏谑/调侃/俏皮/幽默/爽朗/自豪/狂喜"),
    愤怒("愤怒/暴怒/恼怒/怒斥/冷厉/狠厉/暴躁/憎恶/厌恶/嫌弃/鄙夷/不耐/斥责/咬牙/凶狠"),
    难过("悲伤/难过/委屈/哭/哽咽/失落/惆怅/痛苦/绝望/凄凉/自嘲/无奈/叹息/愧疚/伤感/苦涩"),
    惊讶("惊讶/错愕/震惊/惊愕/疑惑/困惑/惊恐/惊叹/茫然/呆愣/不可置信/好奇/试探"),
    温柔("温柔/温和/宠溺/深情/害羞/腼腆/关切/体贴/欣慰/感激/亲切/撒娇/软糯/哄劝"),
    严肃("严肃/认真/凝重/沉重/阴冷/阴森/警惕/恐惧/慌张/焦急/紧张/压迫/嘲讽/冷笑/威严/肃穆");

    companion object {
        // 冷笑等具体词优先于“笑”。
        private val tokens = entries.flatMap { bucket ->
            bucket.phrases.split('/').map { it to bucket }
        }.sortedByDescending { it.first.length }

        fun classify(rawEmotion: String): EmotionBucket =
            tokens.firstOrNull { it.first in rawEmotion }?.second ?: 平静
    }
}
