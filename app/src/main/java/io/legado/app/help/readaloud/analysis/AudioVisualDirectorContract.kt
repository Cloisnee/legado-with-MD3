package io.legado.app.help.readaloud.analysis

import io.legado.app.help.readaloud.cardfirst.CardJson
import io.legado.app.help.readaloud.audio.AudioPlan
import io.legado.app.help.readaloud.audio.AudioPlanItem
import io.legado.app.help.readaloud.audio.AudioPositions
import io.legado.app.help.readaloud.audio.AudioTagCodec
import io.legado.app.help.readaloud.cardfirst.CardContractJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.math.abs

/** 模型只见正式编号。结果中的在场人物、外观变化均已映射成内部 ID。 */
object AudioVisualDirectorContract {
    private val cameras = setOf("static", "push_in", "pull_out", "pan_left", "pan_right", "shake_light", "shake_heavy", "flash")
    private val transitions = setOf("fade", "cut", "flash_white")
    private val aspects = setOf("9:16", "16:9")
    private val negativeFigure = Regex("(?:无|没有|不含|不描绘|不出现|避免|非)(?:任何|具体)?(?:人物特写|人物近景|人物|人脸|黑影|一袭黑衣|手部|手指|袖口|手套|翻动|扯下|身影|背影|剪影|人影|行人|人群)")
    private val portrait = Regex(
        "(?<!无)(?<!非)(?<!避免)(?<!不含)(人物特写|正脸特写|人物近景|脸部特写|正面特写|人脸特写|黑影|一袭黑衣|手部|手指|袖口|手套|翻动|扯下|身影|背影|剪影|人影|尸体|" +
            "女子|男子|男人|女人|少年|少女|老者|神父|拾荒者|劫匪|干员|行人|人群|坐在驾驶|坐在副驾|站在阴影|在风中祈祷|" +
            "手持.*正|托腮|侧目观看|司机|队长|路人|主角|站立|坐着|开车|奔跑|祈祷|手持|侧目)",
    )

    @Serializable
    data class StyleUpdate(
        @SerialName("action") val action: String,
        @SerialName("styleCardId") val styleCardId: String,
        @SerialName("eraNote") val eraNote: String = "",
        @SerialName("customArtSuffix") val customArtSuffix: String = "",
        @SerialName("reason") val reason: String = "",
    )

    @Serializable
    data class Shot(
        @SerialName("shotNo") val shotNo: Int,
        @SerialName("startLine") val startLine: Int,
        @SerialName("endLine") val endLine: Int,
        @SerialName("shotType") val shotType: String,
        @SerialName("aspect") val aspect: String,
        @SerialName("sceneName") val sceneName: String,
        @SerialName("camera") val camera: String = "static",
        @SerialName("transition") val transition: String = "fade",
        @SerialName("moodColor") val moodColor: String = "#2C3E50",
        @SerialName("presentCharacters") val presentCharacters: List<String> = emptyList(),
        @SerialName("imagePrompt") val imagePrompt: String,
    )

    data class Result(val styleUpdate: StyleUpdate?, val audio: AudioPlan, val storyboard: List<Shot>,
        val characterVisualUpdates: Map<String, String>)

    fun validate(raw: String, lineCount: Int, styleIds: Set<String>, characters: Map<String, String>,
        eligible: Set<String>, styleLocked: Boolean = false, preferredAspect: String = "auto",
        characterNames: Set<String> = emptySet()): ValidateOutcome<Result> = try {
        require(lineCount > 0) { "请返回纯 JSON 对象" }
        val root = CardJson.parseToJsonElement(CardContractJson.decodeStrict(raw)).jsonObject
        require(root.keys == setOf("styleUpdate", "audio", "storyboard", "characterVisualUpdates")) { "顶层必须包含且仅包含四项" }
        val update = root.getValue("styleUpdate").takeUnless { styleLocked || it == JsonNull }?.let {
            CardJson.decodeFromJsonElement<StyleUpdate>(it).also { style ->
                require(style.action == "set" && style.styleCardId in styleIds) { "画风卡不在目录中" }
            }
        }
        val audio = audio(root.getValue("audio").jsonObject, lineCount)
        val shots = storyboard(root.getValue("storyboard").jsonArray, lineCount, characters, preferredAspect, characterNames)
        val changes = buildMap {
            for (entry in root.getValue("characterVisualUpdates").jsonArray) {
                val card = entry.jsonObject.text("cardId")
                val summary = entry.jsonObject.text("changeSummary")
                if (card in eligible && summary.isNotBlank()) characters[card]?.let { put(it, summary) }
            }
        }
        ValidateOutcome(Result(update, audio, shots, changes))
    } catch (e: Exception) {
        ValidateOutcome(null, e.message.orEmpty().take(200).ifBlank { "视听规划格式错误" })
    }

    private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.takeIf { it.isString }?.content?.trim().orEmpty()

    private fun JsonObject.number(key: String, default: Int? = null): Int {
        if (key !in this && default != null) return default
        return getValue(key).jsonPrimitive.takeUnless { it.isString }?.intOrNull ?: error("$key 必须是整数")
    }

    private fun audio(audio: JsonObject, count: Int): AudioPlan {
        require(audio.keys == setOf("ambience", "bgm", "sfx")) { "缺少声音设计轨" }
        fun lane(name: String, type: String) = audio.getValue(name).jsonArray.mapNotNull { raw ->
            val obj = raw.jsonObject
            val line = obj.number(if ("line" in obj) "line" else "slice")
            require(line in 1..count && obj.number("slice", line) == line) { "$name 行号越界或冲突" }
            val item = AudioPlanItem(line, type, desc = obj.text("desc"), anchor = obj.text("anchor"))
            if (name == "bgm") with(AudioDirectorContract) {
                item.copy(
                    theme = normEnum(obj.text("theme"), THEMES, THEME_ALIAS) ?: "通用",
                    scene = normEnum(obj.text("scene"), SCENES, SCENE_ALIAS) ?: "日常",
                    mood = normEnum(obj.text("mood"), MOODS, MOOD_ALIAS) ?: "平静",
                    speed = normEnum(obj.text("speed"), SPEEDS, SPEED_ALIAS) ?: "中速",
                    hold = obj.number("holdLines").coerceIn(4, 60),
                )
            } else {
                val clean = obj.text("tag").replace(Regex("[\\p{P}\\s]"), "")
                val length = clean.codePointCount(0, clean.length)
                if (length == 0) return@mapNotNull null
                require(length <= 12) { "$name 标签过长" }
                val tag = clean.substring(0, clean.offsetByCodePoints(0, minOf(length, 6)))
                if (name == "sfx") {
                    val pos = obj.text("pos")
                    require(pos in setOf("前", "中", "后")) { "音效 pos 只能填前、中、后" }
                    item.copy(tag = tag, posRatio = AudioPositions.ratioOf(pos),
                        delayMs = obj.number("delayMs", 0).coerceIn(0, 2000).toLong())
                } else item.copy(tag = tag)
            }
        }.sortedBy { it.para }.distinctBy { it.para }
        val ambience = lane("ambience", AudioTagCodec.TYPE_AMB)
        val music = lane("bgm", AudioTagCodec.TYPE_BGM)
        return AudioPlan(ambience = ambience.take(5), bgm = music.take(2), sfx = lane("sfx", AudioTagCodec.TYPE_SFX))
    }

    private fun storyboard(entries: JsonArray, count: Int, cards: Map<String, String>, aspect: String,
        characterNames: Set<String>): List<Shot> {
        require(entries.size in 1..minOf(8, count)) { "分镜为空或数量超限" }
        var next = 1
        var cg = 0
        val shots = entries.mapIndexed { index, element ->
            val shot = CardJson.decodeFromJsonElement<Shot>(element)
            val start = next
            val end = if (index == entries.lastIndex) count else shot.endLine
            require(shot.shotNo == index + 1 && shot.startLine in 1..count && shot.endLine in shot.startLine..count &&
                abs(shot.startLine - start) <= 1 && abs(shot.endLine - end) <= 1 && end >= start) {
                "镜${index + 1}覆盖错误，应从第 $start 行开始并连续覆盖到 $count"
            }
            next = end + 1
            require(shot.shotType in setOf("scene", "cg") && (aspect in aspects || shot.aspect in aspects)) { "镜头类型或画幅非法" }
            require(shot.sceneName.isNotBlank() && shot.moodColor.matches(Regex("#[0-9a-fA-F]{6}")) &&
                shot.imagePrompt.isNotBlank()) { "场景名称、氛围色或画面描述非法" }
            val extra = shot.shotType == "cg" && ++cg > 2
            val type = if (extra) "scene" else shot.shotType
            val prompt = if (extra) "${shot.sceneName}，场景空镜，保留环境和光影，无人物。" else shot.imagePrompt
            if (type == "scene") {
                val scene = prompt.replace(negativeFigure, " ")
                require(characterNames.none { it.length >= 2 && it in scene } && !portrait.containsMatchIn(scene)) {
                    "镜${index + 1} 为 scene 空镜，严禁出现角色名、身影/背影/人物描写。纯环境请改写为无人物的场景物件，若必须画人物请改为 cg（全章最多2镜）"
                }
            }
            shot.copy(sceneName = shot.sceneName.take(16), startLine = start, endLine = end, shotType = type, imagePrompt = prompt,
                aspect = aspect.takeIf { it in aspects } ?: shot.aspect,
                camera = shot.camera.takeIf { it in cameras } ?: "static",
                transition = shot.transition.takeIf { it in transitions } ?: "fade",
                presentCharacters = shot.presentCharacters.mapNotNull(cards::get).distinct())
        }
        if (aspect != "auto" || shots.zipWithNext().count { (a, b) -> a.aspect != b.aspect } <= 1) return shots
        // 平手随首镜。异画幅只可出现在一端，否则必然切换两次。
        val main = shots.groupingBy { it.aspect }.eachCount().maxBy { it.value }.key
        val edge = listOf(shots.takeWhile { it.aspect != main }, shots.takeLastWhile { it.aspect != main })
            .maxWith(compareBy<List<Shot>> { run -> run.any { it.shotType == "cg" } }.thenBy { it.size })
        return shots.map { if (it in edge) it else it.copy(aspect = main) }
    }
}
