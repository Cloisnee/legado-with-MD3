package io.legado.app.help.readaloud.voice

import io.legado.app.data.repository.*
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.readaloud.analysis.AiSpeechClient.ModelRef
import io.legado.app.help.readaloud.analysis.queueRefs
import kotlinx.coroutines.flow.combine

sealed interface VoiceDesignRouteState {
    data object Invalid : VoiceDesignRouteState
    data object Disabled : VoiceDesignRouteState
    data object MissingDesignModel : VoiceDesignRouteState
    data class MissingCloneModel(val designName: String) : VoiceDesignRouteState
    data class LocalRefAndClone(val designName: String, val cloneName: String) : VoiceDesignRouteState
    data class CloudIdDirect(val designName: String) : VoiceDesignRouteState
}

/** UI 与执行侧对同一份配置作同一次判定；界面状态不携带凭据。 */
class VoiceDesignRouteResolver(private val settings: ReadAloudSettingsGateway, private val models: AiModelRepository) {
    val states = combine(settings.settings, AiModelRepository.changes) { st, _ -> resolve(st, models.load()) }
    data class Route(val design: ModelRef, val clone: ModelRef?) {
        val stamp = listOfNotNull(design, clone).joinToString("|") { "${it.provider.owner}:${it.model.modelId}:${it.provider.voiceTemplate?.revision.orEmpty()}" }
    }
    val enabled get() = settings.currentSettings.run { useMultiSpeaker && enableCoreVoiceDesign }
    suspend fun current(): Route? {
        val st = settings.currentSettings
        if (!st.useMultiSpeaker || !st.enableCoreVoiceDesign) return null
        val cfg = models.load()
        return when (resolve(st, cfg)) {
            is VoiceDesignRouteState.LocalRefAndClone, is VoiceDesignRouteState.CloudIdDirect ->
                Route(cfg.queueRefs("synthVoiceDesign").first(), cfg.queueRefs("synthVoiceClone").firstOrNull())
            else -> null
        }
    }
    companion object {
        fun resolve(st: ReadAloudSettings, cfg: AiModelsConfig): VoiceDesignRouteState {
            if (!st.useMultiSpeaker || !st.enableCoreVoiceDesign) return VoiceDesignRouteState.Disabled
            if (cfg.invalidVoiceStages.isNotEmpty() || listOf("synthVoiceDesign", "synthVoiceClone").any {
                    cfg.stages.queue(it).size != cfg.queueRefs(it).size }) return VoiceDesignRouteState.Invalid
            val design = cfg.queueRefs("synthVoiceDesign").firstOrNull()?.provider ?: return VoiceDesignRouteState.MissingDesignModel
            val clone = cfg.queueRefs("synthVoiceClone").firstOrNull()?.provider
            fun AiProvider.shortName() = name.substringBefore('·').trim()
            val name = design.shortName()
            return when {
                clone != null -> VoiceDesignRouteState.LocalRefAndClone(name, clone.shortName())
                VoiceSynthPlatforms.resolve(design)?.cloud == true -> VoiceDesignRouteState.CloudIdDirect(name)
                else -> VoiceDesignRouteState.MissingCloneModel(name)
            }
        }
    }
}
