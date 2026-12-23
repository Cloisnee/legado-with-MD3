package io.legado.app.help.readaloud.voice

import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.domain.model.readaloud.cards.CardDocument

object VoiceDesignPromptBuilder {
    fun build(card: RaCardEntity, doc: CardDocument?): String {
        doc?.voiceDesign?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val traits = doc?.run {
            listOfNotNull(details.identity.firstOrNull()?.value, details.personality.firstOrNull()?.value,
                details.speech.firstOrNull()?.value, summary.text.take(12)).filter(String::isNotBlank)
                .joinToString("，").take(30)
        }.orEmpty()
        val form = if (doc?.base?.bodyForm?.value == "非人形") "拟人化" else "自然"
        return "${card.ageBand}${card.gender}声，${form}中文对白。音色清晰有辨识度，语速适中，气口平稳，咬字自然，常态语气克制从容。" +
            if (traits.isBlank()) "" else "气质参考：$traits。"
    }
}
