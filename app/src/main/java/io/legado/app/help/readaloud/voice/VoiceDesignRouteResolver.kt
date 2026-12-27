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
    data class CloneOnly(val cloneName: String) : VoiceDesignRouteState
    data object MissingDesignModel : VoiceDesignRouteState
    data class MissingCloneModel(val designName: String) : VoiceDesignRouteState
    data class LocalRefAndClone(val designName: String, val cloneName: String) : VoiceDesignRouteState
    data class CloudIdDirect(val designName: String) : VoiceDesignRouteState
}

/** UI 与执行侧对同一份配置作同一次判定；界面状态不携带凭据。 */
class VoiceDesignRouteResolver(private val settings: ReadAloudSettingsGateway, private val models: AiModelRepository) {
    val states = combine(settings.settings, AiModelRepository.changes) { st, _ -> resolve(st, models.load()) }
    data class Route(val design: ModelRef?, val clone: ModelRef?) {
        val stamp = design?.let { "${it.provider.owner}:${it.model.modelId}:${it.provider.voiceTemplate?.revision.orEmpty()}:${clone?.let { c -> c.provider.owner + ":" + c.model.modelId }.orEmpty()}" }.orEmpty()
    }
    val enabled get() = settings.currentSettings.run { useMultiSpeaker && enableCoreVoiceDesign }
    suspend fun current(): Route? {
        val st = settings.currentSettings
        if (!st.useMultiSpeaker || !st.enableCoreVoiceDesign) return null
        val cfg = models.load()
        return when (resolve(st, cfg)) {
            is VoiceDesignRouteState.CloneOnly -> Route(null, cfg.queueRefs("synthVoiceClone").firstOrNull())
            is VoiceDesignRouteState.LocalRefAndClone, is VoiceDesignRouteState.CloudIdDirect ->
                Route(cfg.queueRefs("synthVoiceDesign").firstOrNull(), cfg.queueRefs("synthVoiceClone").firstOrNull())
            else -> null
        }
    }
    companion object {
        fun resolve(st: ReadAloudSettings, cfg: AiModelsConfig): VoiceDesignRouteState {
            if (!st.useMultiSpeaker || !st.enableCoreVoiceDesign) return VoiceDesignRouteState.Disabled
            fun AiProvider.shortName() = name.substringBefore('·').trim()
            fun invalid(stage: String) = stage in cfg.invalidVoiceStages || cfg.stages.queue(stage).size != cfg.queueRefs(stage).size
            if (invalid("synthVoiceClone")) return VoiceDesignRouteState.Invalid
            val clone = cfg.queueRefs("synthVoiceClone").firstOrNull()?.provider
            val design = cfg.queueRefs("synthVoiceDesign").firstOrNull()?.provider
            if (design == null || invalid("synthVoiceDesign")) return when {
                clone != null -> VoiceDesignRouteState.CloneOnly(clone.shortName())
                invalid("synthVoiceDesign") -> VoiceDesignRouteState.Invalid
                else -> VoiceDesignRouteState.MissingDesignModel
            }
            val name = design.shortName()
            return when {
                clone != null -> VoiceDesignRouteState.LocalRefAndClone(name, clone.shortName())
                VoiceSynthPlatforms.resolve(design)?.cloud == true -> VoiceDesignRouteState.CloudIdDirect(name)
                else -> VoiceDesignRouteState.MissingCloneModel(name)
            }
        }
    }
}
