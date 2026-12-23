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
    @SerialName("negativePrompt") val negativePrompt: String = "文字，水印，签名，边框，UI界面，畸形手指，肢体错位，多余人物，画面模糊",
    @SerialName("dialogSkinId") val dialogSkinId: String = "skin_glass",
    @SerialName("accentColor") val accentColor: String = "#4A8FE7",
    @SerialName("previewPath") val previewPath: String = "",
    @SerialName("builtin") val builtin: Boolean = false,
)

@Serializable
data class VisualStyleConfig(
    @SerialName("autoPortraitGenEnabled") val autoPortraitGenEnabled: Boolean = false,
    @SerialName("autoPortraitMode") val autoPortraitMode: String = "base_and_emotion",
    @SerialName("autoStoryboardGenEnabled") val autoStoryboardGenEnabled: Boolean = false,
    @SerialName("defaultAspectMode") val defaultAspectMode: String = "auto",
    @SerialName("passerbyPortraitMode") val passerbyPortraitMode: String = "dialogue",
    @SerialName("theaterDialogAnimStyle") val theaterDialogAnimStyle: String = "scale",
    @SerialName("theaterDialogAnimMs") val theaterDialogAnimMs: Int = 220,
    @SerialName("cards") val cards: List<VisualStyleCard> = emptyList(),
)

class VisualStyleStore(private val app: Application) {
    companion object {
        const val DEFAULT = "urban_modern"
        val animations = linkedMapOf("scale" to "轻弹缩放", "fade" to "淡入淡出", "slide" to "底部滑入", "none" to "瞬切无动画")
        val speeds = linkedMapOf(120 to "极快", 220 to "标准", 360 to "舒缓")
        val aspects = listOf("auto", "9:16", "16:9")
        val portraitModes = listOf("dialogue", "single", "off")
        val defaults = listOf(
            VisualStyleCard("guofeng_ink", "水墨古风", "国风厚涂、工笔水墨光影、留白意境",
                "中国传统工笔重彩融合写意水墨厚涂插画，起收分明的焦墨实边线稿，宣纸温润留白与局部水墨晕染，主色雅致青黛赭石配暖朱砂点睛，柔和漫射天光与层次分明的墨色阴影，细腻绢本纸纹肌理", dialogSkinId = "skin_scroll", accentColor = "#B8863B", builtin = true),
            VisualStyleCard("urban_modern", "现代都市", "现代日漫电影感、细腻都市自然光影",
                "高品质现代剧场版动画电影厚涂，精致细腻的柔边线稿，清透自然的都市色温与丰富环境反射，真实的窗光与丁达尔斜射光线，浅景深空气透视与柔和虚化散景，细腻生活材质表现", dialogSkinId = "skin_glass", accentColor = "#4A8FE7", builtin = true),
            VisualStyleCard("cyber_neon", "赛博霓虹", "赛博朋克、霓虹反射、冷峻科技质感",
                "赛博朋克科幻电影概念厚涂，冷峻硬朗的金属与霓虹高光，深蓝暗夜底色配青蓝与品红双色霓虹湿面反射，锐利边缘轮廓光与深沉高反差阴影，潮湿雨雾空气感与精密机械质感", dialogSkinId = "skin_cyber", accentColor = "#00E5FF", builtin = true),
            VisualStyleCard("fantasy_epic", "奇幻史诗", "史诗奇幻厚涂、魔法微粒、史诗光影",
                "西方史诗奇幻数字油画厚涂，厚重有雕塑感的笔触肌理，宏大层次的冷暖互补色板配琥珀金晖与微光魔法粒子，戏剧性主光与清晰体块明暗交界，华丽甲胄织物与古石雕细节", dialogSkinId = "skin_parchment", accentColor = "#D4AF37", builtin = true),
            VisualStyleCard("noir_mystery", "暗黑悬疑", "胶片悬疑电影质感、高对比阴影、低饱和冷调",
                "黑色电影银盐胶片质感插画，低饱和冷灰蓝绿与深炭黑影调，硬朗高对比明暗切割与百叶窗式长投影，克制细腻的皮肤与织物质感，微细胶片颗粒感与强悬疑氛围", dialogSkinId = "skin_noir", accentColor = "#8D99AE", builtin = true),
            VisualStyleCard("anime_light", "日系轻漫", "精致日系赛璐璐立绘、清透明亮色彩",
                "精致日系轻小说赛璐璐插画，干净纤细的彩色闭合线稿，清透明亮的马卡龙暖色调与通透瞳孔高光，明快清晰的二分赛璐璐阴影配柔和边缘逆光，轻盈通透画面感", dialogSkinId = "skin_galgame", accentColor = "#FF7EB3", builtin = true),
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
            val seeded = defaults.map { preset ->
                val card = saved[preset.id] ?: return@map preset
                card.copy(
                    builtin = true,
                    artPrompt = if (!initialized && card.artPrompt == "${preset.desc}，光影统一，构图清晰") preset.artPrompt else card.artPrompt,
                    negativePrompt = if (!initialized && card.negativePrompt == "文字，水印，畸形，模糊") preset.negativePrompt else card.negativePrompt,
                )
            } +
                saved.values.filter { card -> defaults.none { it.id == card.id } }.map { it.copy(builtin = false) }
            val next = change(previous.copy(cards = seeded))
            require(next.theaterDialogAnimStyle in animations && next.theaterDialogAnimMs in speeds)
            require(next.autoPortraitMode in setOf("base_only", "base_and_emotion"))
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

    private val storage = io.legado.app.data.repository.VisualAssetStorage(app)
    private fun cover(id: String): File {
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,180}")))
        return File(TtsDirProvider.baseDir(app), "data/visual/_styles/$id.webp")
    }

    suspend fun readPreview(uri: android.net.Uri) = withContext(Dispatchers.IO) {
        val bytes = app.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16384)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(out.size() + count <= 32 * 1024 * 1024) { "图片过大" }
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        } ?: error("无法读取相册图片")
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outWidth.toLong() * bounds.outHeight <= 40_000_000) { "图片无效或过大" }
        bytes
    }

    suspend fun savePreview(card: VisualStyleCard, bytes: ByteArray?) = withContext(Dispatchers.IO) {
        val persistedPath = cover(card.id).absolutePath
        val previous = config.value.cards.firstOrNull { it.id == card.id }
        val sourceCover = previous ?: config.value.cards.firstOrNull { it.previewPath == card.previewPath && it.previewPath.isNotBlank() }
        val image = bytes ?: sourceCover?.previewPath
            ?.takeIf { it.isNotEmpty() && it != persistedPath }
            ?.let { cover(sourceCover.id).takeIf(File::isFile)?.readBytes() }
        val path = if (image == null) {
            persistedPath.takeIf { card.previewPath == it && File(it).isFile }.orEmpty()
        } else {
            storage.saveImage("_styles", "", card.id, image, 1280)
            persistedPath
        }
        save(card.copy(previewPath = path))
    }

    suspend fun restore(id: String) = withContext(Dispatchers.IO) {
        save(defaults.first { it.id == id }).also { cover(id).delete() }
    }
    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        // 内置画风不可删除，连用户替换的封面也要保留。
        if (defaults.any { it.id == id }) return@withContext load()
        update { old -> old.copy(cards = old.cards.filterNot { it.id == id && !it.builtin }) }.also { cover(id).delete() }
    }
}
