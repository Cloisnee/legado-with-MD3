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
    val enabled get() = routes.enabled
    fun preview(v: RaCardVoiceEntity) = refs.file(v.bookKey, v.localRefPath)?.takeIf { f ->
        v.refTranscript.isNotBlank() && runCatching { VoiceRefAudioProcessor.normalize(f.readBytes()).ext == f.extension }.getOrDefault(false)
    }
    suspend fun route() = routes.current()
    private fun target(v: RaCardVoiceEntity, route: Route) = when {
        route.clone != null && v.voiceMode == "design_local" && preview(v) != null -> route.clone
        route.clone == null && v.voiceMode == "design_cloud" && v.cloudVoiceId.isNotBlank() &&
            route.design.provider.owner == v.designProviderId && route.design.model.modelId == v.designModelId -> route.design
        else -> null
    }
    /** A missing target is deliberately still an AI voice: it must not route to the pool. */
    fun voice(v: RaCardVoiceEntity, route: Route?): ReadAloudVoice? {
        if (v.voiceMode == "pool") return null
        val active = route?.takeIf { target(v,it) != null }
        val traits = json("book" to v.bookKey, "route" to (active?.stamp ?: "unavailable"),
            "resource" to v.localRefPath.substringAfterLast('/'), "design" to v.designModelId, "mode" to v.voiceMode).toString()
        return ReadAloudVoice("ai_voice:${v.internalCardId}", ReadAloudVoice.ENGINE_AI_VOICE, v.voiceMode,
            v.internalCardId, "专属声线", traitsJson = traits, revision = v.voiceRevision)
    }
    suspend fun current(voice: ReadAloudVoice): Boolean {
        if (voice.engineType != ReadAloudVoice.ENGINE_AI_VOICE) return true
        val row = cards.voice(voice.speakerId) ?: return false
        val route = routes.current() ?: return false
        return target(row,route) != null && row.voiceRevision == voice.revision && voice(row,route)?.traitsJson == voice.traitsJson
    }
    suspend fun synthesize(voice: ReadAloudVoice, text: String, emotion: String, instruction: String,
        outFile: File, retries: Int): SynthOutcome = withContext(Dispatchers.IO) {
        var tried = 0
        while (true) {
            try {
                val row = cards.voice(voice.speakerId) ?: throw VoiceFailure("原声线已失效")
                val route = routes.current() ?: throw VoiceFailure("模型分配已改变，请重新选择")
                val model = target(row, route) ?: throw VoiceFailure("参考音损坏或原设计账号不可用")
                if (!current(voice)) throw VoiceFailure("声线已变更，请重新播放")
                val bytes = clients.synthesize(model, text, emotion, instruction,
                    if (route.clone != null) preview(row)?.readBytes() else null, row.refTranscript,
                    if (route.clone == null) row.cloudVoiceId else "", model.model.timeoutMs)
                if (!current(voice)) throw VoiceFailure("声线已变更，请重新播放")
                currentCoroutineContext().ensureActive()
                VoiceRefAudioProcessor.publish(outFile,bytes)
                return@withContext SynthOutcome(true, bytes = bytes.size)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (e !is VoiceFailure || !e.retry || tried >= retries.coerceIn(0,10))
                    return@withContext SynthOutcome(false, "${e.voiceReason()}（重试 $tried 次）")
                tried++; delay(500)
            }
        }
        error("unreachable")
    }
}
