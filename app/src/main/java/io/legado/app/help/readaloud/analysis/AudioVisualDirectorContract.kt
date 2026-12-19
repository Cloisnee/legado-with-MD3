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

/** v20 声画一体分镜；Room 仍保存派生 shotType、人物内部 ID 与展平声音轨。 */
object AudioVisualDirectorContract {
    private val cameras = setOf("static", "push_in", "pull_out", "pan_left", "pan_right", "shake_light", "shake_heavy", "flash")
    private val transitions = setOf("fade", "cut", "flash_white")
    private val aspects = setOf("9:16", "16:9")
    private val shotSizes = setOf("远景", "全景", "中景", "中近景", "近景", "特写")
    private val angles = setOf("平视", "俯拍", "仰拍", "侧拍", "过肩")

    @Serializable
    data class StyleUpdate(
        @SerialName("action") val action: String,
        @SerialName("styleCardId") val styleCardId: String,
        @SerialName("eraNote") val eraNote: String = "",
        @SerialName("reason") val reason: String = "",
    )

    @Serializable
    data class Shot(
        @SerialName("shotNo") val shotNo: Int,
        @SerialName("sceneName") val sceneName: String,
        @SerialName("startLine") val startLine: Int,
        @SerialName("endLine") val endLine: Int,
        @SerialName("aspect") val aspect: String,
        @SerialName("shotSize") val shotSize: String,
        @SerialName("angle") val angle: String,
        @SerialName("camera") val camera: String,
        @SerialName("transition") val transition: String,
        @SerialName("moodColor") val moodColor: String,
        @SerialName("cast") val presentCharacters: List<String>,
        @SerialName("imagePrompt") val imagePrompt: String,
        @SerialName("audio") val audio: JsonObject,
    ) {
        val shotType: String get() = if (presentCharacters.isEmpty()) "scene" else "cg"
    }

    data class Result(val styleUpdate: StyleUpdate?, val audio: AudioPlan, val storyboard: List<Shot>)

    fun validate(raw: String, lineCount: Int, styleIds: Set<String>, characters: Map<String, String>,
        styleLocked: Boolean = false, preferredAspect: String = "auto"): ValidateOutcome<Result> = try {
        require(lineCount > 0) { "请返回纯 JSON 对象" }
        val root = CardJson.parseToJsonElement(CardContractJson.decodeStrict(raw)).jsonObject
        require(root.keys == setOf("styleUpdate", "storyboard")) { "顶层必须且只能包含 styleUpdate 与 storyboard" }
        val update = root.getValue("styleUpdate").takeUnless { styleLocked || it == JsonNull }?.let {
            require(it.jsonObject.keys == setOf("action", "styleCardId", "eraNote", "reason")) { "画风字段不符合 v20 协议" }
            CardJson.decodeFromJsonElement<StyleUpdate>(it).also { style ->
                require(style.action == "set" && style.styleCardId in styleIds) { "画风卡不在目录中" }
                require(style.eraNote.codePointCount(0, style.eraNote.length) <= 10) { "eraNote 不能超过 10 字" }
            }
        }
        val entries = root.getValue("storyboard").jsonArray
        require(entries.size in 1..minOf(8, lineCount)) { "分镜为空或数量超限" }
        var nextLine = 1
        val allAudio = mutableListOf<AudioPlanItem>()
        val shots = entries.mapIndexed { index, rawShot ->
            val obj = rawShot.jsonObject
            require(obj.keys == setOf("shotNo", "sceneName", "startLine", "endLine", "aspect", "shotSize", "angle", "camera", "transition", "moodColor", "cast", "imagePrompt", "audio")) {
                "镜${index + 1} 字段不符合 v20 协议（不得输出 shotType）"
            }
            require(listOf("shotNo", "startLine", "endLine").all { key ->
                obj.getValue(key).jsonPrimitive.let { !it.isString && it.intOrNull != null }
            }) { "镜${index + 1} 编号和起止行必须为整数" }
            val shot = CardJson.decodeFromJsonElement<Shot>(obj)
            val start = shot.startLine
            val end = shot.endLine
            require(shot.shotNo == index + 1 && start == nextLine && end in start..lineCount) { "镜${index + 1} 行号未从第 $nextLine 行连续覆盖" }
            nextLine = end + 1
            val aspect = preferredAspect.takeIf { it in aspects } ?: shot.aspect
            require(aspect in aspects) { "镜${index + 1} 画幅不合法" }
            val size = shot.shotSize; val angle = shot.angle
            require(size in shotSizes && angle in angles) { "镜${index + 1} 景别或角度不合法" }
            val camera = shot.camera; val transition = shot.transition
            require(camera in cameras && transition in transitions) { "镜${index + 1} 运镜或转场不合法" }
            val scene = shot.sceneName.trim().take(16)
            val color = shot.moodColor; val rawPrompt = shot.imagePrompt.trim()
            require(scene.isNotBlank() && color.matches(Regex("#[0-9a-fA-F]{6}")) && rawPrompt.isNotBlank()) { "镜${index + 1} 场景、氛围色或画面描述非法" }
            val castJson = obj.getValue("cast").jsonArray
            require(castJson.all { it is JsonPrimitive && it.jsonPrimitive.isString }) { "镜${index + 1} cast 必须是角色编号数组" }
            val castOfficial = castJson.map { it.jsonPrimitive.content }.distinct().filter { it in characters }
            val audioObject = shot.audio
            require(audioObject.keys == setOf("ambience", "bgm", "sfx")) { "镜${index + 1} audio 必须含 ambience/bgm/sfx" }
            fun lane(name: String, type: String): List<AudioPlanItem> {
                val values = when (name) {
                    "bgm" -> if (audioObject[name] == JsonNull) emptyList() else listOf(audioObject.getValue(name))
                    else -> audioObject.getValue(name).jsonArray.toList()
                }
                return values.map { element ->
                    val cue = element.jsonObject
                    val keys = when (name) {
                        "ambience" -> setOf("line", "tag", "desc", "anchor")
                        "sfx" -> setOf("line", "pos", "delayMs", "tag", "desc", "anchor")
                        else -> setOf("line", "theme", "scene", "mood", "speed", "holdLines", "desc")
                    }
                    require(cue.keys == keys) { "$name 声音字段不符合 v20 协议" }
                    val line = cue.getValue("line").jsonPrimitive.takeUnless { it.isString }?.intOrNull ?: error("$name 行号必须是整数")
                    require(line in start..end) { "$name 行号必须落在镜${index + 1} 的 $start..$end 行内" }
                    val desc = cue.getValue("desc").jsonPrimitive.takeIf { it.isString }?.content.orEmpty()
                    require(desc.isNotBlank()) { "$name 缺少拟音描述" }
                    val anchor = cue["anchor"]?.jsonPrimitive?.takeIf { it.isString }?.content.orEmpty()
                    if (name == "bgm") {
                        fun value(key: String) = cue[key]?.jsonPrimitive?.content.orEmpty()
                        val hold = cue["holdLines"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull ?: error("BGM holdLines 必须是整数")
                        require(hold in 4..60) { "BGM holdLines 必须在 4..60" }
                        val theme = AudioDirectorContract.normEnum(value("theme"), AudioDirectorContract.THEMES, AudioDirectorContract.THEME_ALIAS)
                            ?: error("BGM theme 不合法")
                        val sceneTag = AudioDirectorContract.normEnum(value("scene"), AudioDirectorContract.SCENES, AudioDirectorContract.SCENE_ALIAS)
                            ?: error("BGM scene 不合法")
                        val mood = AudioDirectorContract.normEnum(value("mood"), AudioDirectorContract.MOODS, AudioDirectorContract.MOOD_ALIAS)
                            ?: error("BGM mood 不合法")
                        val speed = AudioDirectorContract.normEnum(value("speed"), AudioDirectorContract.SPEEDS, AudioDirectorContract.SPEED_ALIAS)
                            ?: error("BGM speed 不合法")
                        AudioPlanItem(line, type, desc = desc, anchor = anchor, theme = theme, scene = sceneTag, mood = mood, speed = speed, hold = hold)
                    } else {
                        require(anchor.isNotBlank()) { "$name 须提供原文锚点" }
                        val tag = cue["tag"]?.jsonPrimitive?.takeIf { it.isString }?.content.orEmpty().replace(Regex("[\\p{P}\\s]"), "")
                        val length = tag.codePointCount(0, tag.length)
                        require(length in 2..6) { "$name 标签须为 2～6 字" }
                        if (name == "sfx") {
                            val pos = cue["pos"]?.jsonPrimitive?.content.orEmpty()
                            require(pos in setOf("前", "中", "后")) { "音效 pos 只能填前、中、后" }
                            val delay = cue["delayMs"]?.jsonPrimitive?.takeUnless { it.isString }?.intOrNull ?: error("音效 delayMs 必须是整数")
                            require(delay in 0..2000) { "音效 delayMs 超出范围" }
                            AudioPlanItem(line, type, tag, desc, delay.toLong(), AudioPositions.ratioOf(pos), anchor = anchor)
                        } else AudioPlanItem(line, type, tag, desc, anchor = anchor)
                    }
                }
            }
            val ambience = lane("ambience", AudioTagCodec.TYPE_AMB)
            require(ambience.size <= 2) { "镜${index + 1} 环境声不能超过 2 条" }
            val bgm = lane("bgm", AudioTagCodec.TYPE_BGM)
            val sfx = lane("sfx", AudioTagCodec.TYPE_SFX)
            allAudio += ambience + bgm + sfx
            val promptPrefix = "【${size}·${angle}】"
            val prompt = promptPrefix + rawPrompt.removePrefix(promptPrefix)
            shot.copy(sceneName = scene, aspect = aspect, presentCharacters = castOfficial.mapNotNull(characters::get).distinct(),
                imagePrompt = prompt)
        }
        require(nextLine == lineCount + 1) { "分镜必须无缝覆盖到第 $lineCount 行" }
        val framed = if (preferredAspect == "auto" && shots.zipWithNext().count { (a, b) -> a.aspect != b.aspect } > 1) {
            val main = shots.groupingBy { it.aspect }.eachCount().maxBy { it.value }.key
            val ends = listOf(shots.takeWhile { it.aspect != main }, shots.takeLastWhile { it.aspect != main })
            val keep = ends.maxBy { run -> (if (run.any { it.shotType == "cg" }) shots.size else 0) + run.size }
            shots.map { if (it in keep) it else it.copy(aspect = main) }
        } else shots
        require(allAudio.count { it.type == AudioTagCodec.TYPE_AMB } <= 5) { "全章环境声不能超过 5 条" }
        require(allAudio.count { it.type == AudioTagCodec.TYPE_BGM } <= 2) { "全章 BGM 不能超过 2 条" }
        val effects = allAudio.filter { it.type == AudioTagCodec.TYPE_SFX }
        require(effects.groupBy { it.para }.values.all { it.size <= 1 }) { "同一剧本行最多 1 条音效" }
        val audio = AudioPlan(ambience = allAudio.filter { it.type == AudioTagCodec.TYPE_AMB }.sortedBy { it.para },
            bgm = allAudio.filter { it.type == AudioTagCodec.TYPE_BGM }.sortedBy { it.para }, sfx = effects.sortedBy { it.para })
        ValidateOutcome(Result(update, audio, framed))
    } catch (e: Exception) {
        ValidateOutcome(null, e.message.orEmpty().take(240).ifBlank { "视听规划格式错误" })
    }
}
