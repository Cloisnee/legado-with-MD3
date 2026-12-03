package com.github.jing332.database.entities.systts.source

import androidx.annotation.Keep
import com.github.jing332.database.entities.plugin.Plugin
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Keep
@Serializable
@SerialName("plugin")
data class PluginTtsSource(
    override val locale: String = "",
    override val voice: String = "",
    val pluginId: String = "",
    val speed: Float = 1f,
    val volume: Float = 1f,
    val pitch: Float = 1f,
    val data: Map<String, String> = mutableMapOf(),

    @Transient
    @IgnoredOnParcel
    val plugin: Plugin? = null,

    /**
     * 阅读朗读情绪（阅读侧注入；插件经 `ttsrv.tts.emotion` 读取）。
     * 空串 = 无情绪（旁白/中性不下发）；不参与序列化与配置持久化。
     */
    @Transient
    @IgnoredOnParcel
    val emotion: String = "",

    /**
     * 阅读朗读演绎词（阅读侧注入；插件经 `ttsrv.tts.instruction` 读取）。
     * 空串 = 无演绎词；不参与序列化与配置持久化。
     */
    @Transient
    @IgnoredOnParcel
    val instruction: String = "",
) : TextToSpeechSource() {
    companion object{
        const val SPEED_FOLLOW = 0f
        const val PITCH_FOLLOW = 0f
        const val VOLUME_FOLLOW = 0f
    }



    override fun getKey(): String {
        // 防止 CachedEngineManager 创建单例 Engine
        return pluginId
    }
}