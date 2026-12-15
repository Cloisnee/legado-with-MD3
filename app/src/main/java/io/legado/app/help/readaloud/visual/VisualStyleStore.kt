package io.legado.app.help.readaloud.visual

import android.app.Application
import android.util.AtomicFile
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.data.repository.RaJsonCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import java.util.UUID

@Serializable
data class VisualStyleCard(
    @SerialName("id") val id: String = UUID.randomUUID().toString(),
    @SerialName("name") val name: String,
    @SerialName("desc") val desc: String,
    @SerialName("artPrompt") val artPrompt: String,
    @SerialName("negativePrompt") val negativePrompt: String = "文字，水印，畸形，模糊",
    @SerialName("dialogSkinId") val dialogSkinId: String = "skin_glass",
    @SerialName("accentColor") val accentColor: String = "#4A8FE7",
    @SerialName("builtin") val builtin: Boolean = false,
)

@Serializable
data class VisualStyleConfig(
    @SerialName("defaultAspectMode") val defaultAspectMode: String = "auto",
    @SerialName("passerbyPortraitMode") val passerbyPortraitMode: String = "dialogue",
    @SerialName("cards") val cards: List<VisualStyleCard> = emptyList(),
)

class VisualStyleStore(private val app: Application) {
    companion object {
        const val DEFAULT = "urban_modern"
        val aspects = listOf("auto", "9:16", "16:9")
        val portraitModes = listOf("dialogue", "single", "off")
        val defaults = listOf(
            VisualStyleCard("guofeng_ink", "水墨古风", "国风厚涂、工笔水墨光影、留白意境",
                "国风厚涂、工笔水墨光影、留白意境，光影统一，构图清晰", dialogSkinId = "skin_scroll", accentColor = "#B8863B", builtin = true),
            VisualStyleCard("urban_modern", "现代都市", "现代日漫电影感、细腻都市自然光影",
                "现代日漫电影感、细腻都市自然光影，光影统一，构图清晰", dialogSkinId = "skin_glass", accentColor = "#4A8FE7", builtin = true),
            VisualStyleCard("cyber_neon", "赛博霓虹", "赛博朋克、霓虹反射、冷峻科技质感",
                "赛博朋克、霓虹反射、冷峻科技质感，光影统一，构图清晰", dialogSkinId = "skin_cyber", accentColor = "#00E5FF", builtin = true),
            VisualStyleCard("fantasy_epic", "奇幻史诗", "史诗奇幻厚涂、魔法微粒、史诗光影",
                "史诗奇幻厚涂、魔法微粒、史诗光影，光影统一，构图清晰", dialogSkinId = "skin_parchment", accentColor = "#D4AF37", builtin = true),
            VisualStyleCard("noir_mystery", "暗黑悬疑", "胶片悬疑电影质感、高对比阴影、低饱和冷调",
                "胶片悬疑电影质感、高对比阴影、低饱和冷调，光影统一，构图清晰", dialogSkinId = "skin_noir", accentColor = "#8D99AE", builtin = true),
            VisualStyleCard("anime_light", "日系轻漫", "精致日系赛璐璐立绘、清透明亮色彩",
                "精致日系赛璐璐立绘、清透明亮色彩，光影统一，构图清晰", dialogSkinId = "skin_galgame", accentColor = "#FF7EB3", builtin = true),
        )
    }

    private val mutex = Mutex()
    private val state = MutableStateFlow(VisualStyleConfig(cards = defaults))
    val config = state.asStateFlow()
    private var initialized = false
    private val file by lazy { AtomicFile(File(TtsDirProvider.baseDir(app), "_store/visual_styles.json")) }

    suspend fun load() = update { it }

    suspend fun update(change: (VisualStyleConfig) -> VisualStyleConfig) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val previous = if (initialized) state.value else try {
                RaJsonCodec.decode<VisualStyleConfig>(file.readFully().decodeToString())
            } catch (_: java.io.FileNotFoundException) {
                VisualStyleConfig()
            }
            val saved = previous.cards.associateBy { it.id }
            val seeded = defaults.map { saved[it.id]?.copy(builtin = true) ?: it } +
                saved.values.filter { card -> defaults.none { it.id == card.id } }.map { it.copy(builtin = false) }
            val next = change(previous.copy(cards = seeded))
            require(next.defaultAspectMode in aspects && next.passerbyPortraitMode in portraitModes)
            require(next.cards.distinctBy { it.id }.size == next.cards.size)
            require(next.cards.filter { it.builtin }.map { it.id } == defaults.map { it.id })
            require(next.cards.all { it.id.isNotBlank() && it.name.isNotBlank() && it.accentColor.matches(Regex("#[0-9a-fA-F]{6}")) })
            if (previous != next) {
                file.baseFile.parentFile?.mkdirs()
                val output = file.startWrite()
                try {
                    output.write(RaJsonCodec.encode(next).encodeToByteArray())
                    file.finishWrite(output)
                } catch (error: Throwable) {
                    file.failWrite(output)
                    throw error
                }
            }
            initialized = true
            state.value = next
            next
        }
    }

    suspend fun save(card: VisualStyleCard) = update { old ->
        val existing = old.cards.any { it.id == card.id }
        old.copy(cards = if (existing) old.cards.map { if (it.id == card.id) card else it } else old.cards + card)
    }

    suspend fun restore(id: String) = save(defaults.first { it.id == id })
    suspend fun delete(id: String) = update { old -> old.copy(cards = old.cards.filterNot { it.id == id && !it.builtin }) }
}
