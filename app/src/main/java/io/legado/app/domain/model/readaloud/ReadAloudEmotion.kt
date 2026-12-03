package io.legado.app.domain.model.readaloud

/**
 * 朗读情绪 → 插件桥字段（`ttsrv.tts.emotion`）的下发口径。
 *
 * 1B 返回的自由二字情绪原样下发，包含「平静」；旁白/标题/无上下文时为空。
 * 插件是否按该词演出由插件自身决定，阅读侧不做十词映射、不把演绎词拼进台词。
 */
object ReadAloudEmotion {

    /** 送给插件的情绪值：空（旁白/标题）→ 空串；其余（含「平静」）原样。 */
    fun forPlugin(emotion: String?): String = emotion?.trim().orEmpty()
}
