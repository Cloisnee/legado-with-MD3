package io.legado.app.help.readaloud.voice

import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.domain.model.readaloud.cards.CardBase
import io.legado.app.domain.model.readaloud.cards.CardDocument

object VoiceDesignPromptBuilder {
    fun build(card: RaCardEntity, doc: CardDocument?): String = doc?.voiceDesign?.trim()?.takeIf { it.isNotEmpty() }
        ?: doc?.let { fallback(it.base) } ?: neutral(card.ageBand, card.gender, false)

    fun fallback(base: CardBase) = neutral(base.age.value, base.gender.value, base.bodyForm.value == "非人形")

    private fun neutral(age: String, gender: String, nonhuman: Boolean): String {
        val form = if (nonhuman) "拟人化" else "自然"
        return "${age}${gender}声，${form}中文对白。音色清晰有辨识度，语速适中，气口平稳，咬字自然，常态语气克制从容。"
    }
}
