package io.legado.app.help.readaloud.voice

import com.github.jing332.tts.readaloud.TtsServerSynthesizer.Outcome as SynthOutcome
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.repository.CharacterCardRepository
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.help.readaloud.voice.VoiceDesignRouteResolver.Route
import kotlinx.coroutines.*
import java.io.File

class AiVoiceLineSynthesizer(private val routes: VoiceDesignRouteResolver, private val cards: CharacterCardRepository,
    private val refs: VoiceRefAudioProcessor, private val clients: VoiceSynthClients) {
    fun preview(v: RaCardVoiceEntity) = refs.file(v.bookKey, v.localRefPath)
    suspend fun route() = routes.current()
    private fun target(v: RaCardVoiceEntity, route: Route) = when {
        route.clone != null && v.voiceMode != "pool" && preview(v) != null -> route.clone
        route.clone == null && v.cloudVoiceId.isNotBlank() && route.design.provider.id == v.designProviderId ->
            route.design.copy(model = route.design.model.copy(modelId = v.designModelId))
        else -> null
    }
    fun voice(v: RaCardVoiceEntity, route: Route): ReadAloudVoice? {
        val model = target(v, route) ?: return null
        val traits = json("provider" to model.provider.id, "model" to model.model.modelId,
            "design" to v.designModelId, "mode" to if (route.clone == null) "cloud" else "local").toString()
        return ReadAloudVoice("ai_voice:${v.internalCardId}", ReadAloudVoice.ENGINE_AI_VOICE, v.voiceMode,
            v.internalCardId, "专属声线", traitsJson = traits, revision = v.voiceRevision)
    }
    suspend fun synthesize(voice: ReadAloudVoice, text: String, emotion: String, instruction: String,
        outFile: File, timeoutMs: Long): SynthOutcome = withContext(Dispatchers.IO) {
        try {
            val row = requireNotNull(cards.voice(voice.speakerId))
            val route = requireNotNull(routes.current())
            check(row.voiceRevision == voice.revision && voice(row, route)?.traitsJson == voice.traitsJson)
            val model = requireNotNull(target(row, route))
            val bytes = withTimeoutOrNull(timeoutMs) {
                clients.synthesize(model, text, emotion, instruction,
                    if (route.clone != null) preview(row)?.readBytes() else null, row.refTranscript,
                    if (route.clone == null) row.cloudVoiceId else "", timeoutMs)
            } ?: return@withContext SynthOutcome(false, "专属声线合成超时")
            outFile.parentFile?.mkdirs()
            outFile.writeBytes(bytes)
            SynthOutcome(true, bytes = bytes.size)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { SynthOutcome(false, "专属声线不可用：${e.javaClass.simpleName}") }
    }
}
