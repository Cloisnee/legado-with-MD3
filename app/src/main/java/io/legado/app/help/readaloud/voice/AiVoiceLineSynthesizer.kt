package io.legado.app.help.readaloud.voice

import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.repository.CharacterCardRepository
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.help.readaloud.voice.VoiceDesignRouteResolver.Route
import kotlinx.coroutines.*
import io.legado.app.help.readaloud.analysis.ModelAttempts
import io.legado.app.data.repository.VoiceSynthPlatforms
import java.security.MessageDigest
import java.io.File

class AiVoiceLineSynthesizer(private val routes: VoiceDesignRouteResolver, private val cards: CharacterCardRepository,
    private val refs: VoiceRefAudioProcessor, private val clients: VoiceSynthClients) {
    val enabled get() = routes.enabled
    fun preview(v: RaCardVoiceEntity) = refs.file(v.bookKey, v.localRefPath)?.takeIf { f ->
        v.refTranscript.isNotBlank() && runCatching { VoiceRefAudioProcessor.normalize(f.readBytes()).ext == f.extension }.getOrDefault(false)
    }
    suspend fun route() = routes.current()
    private fun target(v: RaCardVoiceEntity, route: Route) = when {
        route.clone != null -> route.clone.takeIf { preview(v) != null }
        v.voiceMode == "design_cloud" && v.cloudVoiceId.isNotBlank() -> route.design?.takeIf {
            it.provider.owner == v.designProviderId && it.model.modelId == v.designModelId &&
                VoiceSynthPlatforms.resolve(it.provider, it.model.modelId)?.cloud == true
        }
        else -> null
    }
    internal fun unavailable(v: RaCardVoiceEntity, route: Route?) = when {
        route?.clone != null -> when {
            v.localRefPath.isBlank() -> "需要本地参考音或重新设计"
            v.refTranscript.isBlank() -> "缺少参考音逐字稿"
            refs.file(v.bookKey, v.localRefPath)?.isFile != true -> "本地参考音文件缺失"
            else -> "本地参考音损坏或格式不支持"
        }
        v.voiceMode == "design_local" -> "未配置声音克隆模型"
        route?.design == null -> "未配置声音设计模型，无法使用原云端声线"
        v.cloudVoiceId.isBlank() -> "缺少云端声线编号"
        route.design.provider.owner != v.designProviderId -> "原设计账号或区域不匹配"
        else -> "原设计目标模型不匹配"
    }
    private fun digest(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).toHexString()
    /** A missing target is deliberately still an AI voice: it must not route to the pool. */
    fun voice(v: RaCardVoiceEntity, route: Route?): ReadAloudVoice? {
        if (v.voiceMode == "pool") return null
        val active = route?.let { target(v,it) }
        val traits = if (active == null) "unavailable" else {
            val protocol = VoiceSynthPlatforms.resolve(active.provider,active.model.modelId)
            val sample = if (route.clone == null) digest(v.cloudVoiceId.encodeToByteArray()) else
                preview(v)?.let { digest(it.readBytes()) + ":" + digest(v.refTranscript.encodeToByteArray()) }.orEmpty()
            json("book" to v.bookKey, "owner" to active.provider.owner, "model" to active.model.modelId,
                "protocol" to protocol?.id.orEmpty(), "revision" to active.provider.voiceTemplate?.revision.orEmpty(),
                "resource" to sample, "delivery" to "whole-line-v2", "binding" to v.voiceRevision).toString()
        }
        return ReadAloudVoice("ai_voice:${v.internalCardId}", ReadAloudVoice.ENGINE_AI_VOICE, v.voiceMode,
            v.internalCardId, "专属声线", traitsJson = traits, revision = v.voiceRevision)
    }
    suspend fun current(voice: ReadAloudVoice): Boolean {
        if (voice.engineType != ReadAloudVoice.ENGINE_AI_VOICE) return true
        val row = cards.voice(voice.speakerId) ?: return false
        val route = routes.current() ?: return false
        return target(row,route) != null && row.voiceRevision == voice.revision && voice(row,route)?.traitsJson == voice.traitsJson
    }
    class LineResult(val reason: String? = null, val retries: Int = 0, val bytes: Int = 0, val summary: String? = null) {
        val ok get() = reason == null
    }

    /** AI 逐句唯一重试与超时责任方；宿主仅记录最终结果。 */
    suspend fun synthesize(voice: ReadAloudVoice, text: String, emotion: String, instruction: String,
        outFile: File): LineResult = withContext(Dispatchers.IO) {
        var budget: ModelAttempts? = null
        try {
            val row = cards.voice(voice.speakerId) ?: throw VoiceFailure("原声线已失效")
            val route = routes.current() ?: throw VoiceFailure(unavailable(row, null))
            val model = target(row, route) ?: throw VoiceFailure(unavailable(row, route))
            val attempts = ModelAttempts(model.model)
            budget = attempts
            val bytes = attempts.run {
                if (!current(voice)) throw VoiceFailure("声线已变更，请重新播放")
                val sample = if (route.clone != null) preview(row)?.readBytes() ?: throw VoiceFailure("缺少本地参考音") else null
                clients.synthesize(model, text, emotion, instruction, sample, row.refTranscript,
                    if (route.clone == null) row.cloudVoiceId else "", model.model.timeoutMs)
            }
            if (!current(voice)) throw VoiceFailure("声线已变更，请重新播放")
            currentCoroutineContext().ensureActive()
            try { VoiceRefAudioProcessor.publish(outFile,bytes) }
            catch (_: java.io.IOException) { throw VoiceFailure("音频落盘失败，请检查可用空间") }
            catch (_: IllegalStateException) { throw VoiceFailure("音频落盘失败，请检查可用空间") }
            LineResult(retries = attempts.repeats, bytes = bytes.size, summary = attempts.summary())
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            LineResult("${e.voiceReason()}（${budget?.summary() ?: "未请求"}）", budget?.repeats ?: 0)
        }
    }
}
