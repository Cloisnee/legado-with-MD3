package io.legado.app.help.readaloud.analysis

import io.legado.app.help.readaloud.cardfirst.CardJson
import io.legado.app.help.readaloud.audio.AudioPlan
import io.legado.app.help.readaloud.audio.AudioPlanItem
import io.legado.app.help.readaloud.audio.AudioPositions
import io.legado.app.help.readaloud.audio.AudioTagCodec
import io.legado.app.help.readaloud.cardfirst.CardContractJson
import kotlinx.serialization.json.*

/** v20 声画一体分镜；Room 仍保存派生 shotType、人物内部 ID 与展平声音轨。 */
object AudioVisualDirectorContract {
    private val cameras = setOf("static", "push_in", "pull_out", "pan_left", "pan_right", "shake_light", "shake_heavy", "flash")
    private val transitions = setOf("fade", "cut", "flash_white")
    private val aspects = setOf("9:16", "16:9")
    private val shotSizes = setOf("远景", "全景", "中景", "中近景", "近景", "特写")
    private val angles = setOf("平视", "俯拍", "仰拍", "侧拍", "过肩")

    data class StyleUpdate(
        val action: String,
        val styleCardId: String,
        val eraNote: String = "",
        val reason: String = "",
    )

    data class Shot(
        val shotNo: Int,
        val sceneName: String,
        val startLine: Int,
        val endLine: Int,
        val aspect: String,
        val shotSize: String,
        val angle: String,
        val camera: String,
        val transition: String,
        val moodColor: String,
        val presentCharacters: List<String>,
        val imagePrompt: String,
    ) {
        val shotType: String get() = if (presentCharacters.isEmpty()) "scene" else "cg"
    }

    data class Result(val styleUpdate: StyleUpdate?, val audio: AudioPlan, val storyboard: List<Shot>)

    private val decimal = Regex("""(?:\[\s*(-?[0-9]+)\s*]|(-?[0-9]+))""")
    private val colorHex = Regex("[a-fA-F0-9]{6}")
    private val tagJunk = Regex("[\\p{P}\\s]")

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty().trim()
    private fun JsonObject.number(key: String): Int? {
        val value = (get(key) as? JsonPrimitive)?.content?.trim() ?: return null
        val match = decimal.matchEntire(value) ?: return null
        return match.groupValues[1].ifEmpty { match.groupValues[2] }.toIntOrNull()
    }

    private fun aspect(value: String) = when (value.lowercase()) {
        "竖屏", "竖", "portrait", "9:16" -> "9:16"
        else -> "16:9"
    }

    private fun shotSize(value: String) = when (value) {
        in shotSizes -> value
        "大远景", "极远景" -> "远景"
        "大特写", "极特写", "局部特写" -> "特写"
        else -> "中景"
    }

    private fun angle(value: String) = when (value) {
        in angles -> value
        "微仰", "低角度", "低机位", "仰视" -> "仰拍"
        "微俯", "高角度", "鸟瞰", "俯视" -> "俯拍"
        "侧面", "侧身", "侧视" -> "侧拍"
        "过肩镜头" -> "过肩"
        else -> "平视"
    }

    private fun camera(value: String) = when (val key = value.lowercase()) {
        in cameras -> key
        "zoom_in", "拉近", "推进", "推镜", "dolly_in" -> "push_in"
        "zoom_out", "拉远", "拉镜", "dolly_out" -> "pull_out"
        "左摇", "左移", "left" -> "pan_left"
        "右摇", "右移", "right" -> "pan_right"
        "轻震", "微抖", "手持", "shake" -> "shake_light"
        "剧震", "猛震", "强震" -> "shake_heavy"
        "闪屏", "闪烁" -> "flash"
        else -> "static"
    }

    private fun transition(value: String) = when (val key = value.lowercase()) {
        in transitions -> key
        "硬切", "直切", "切换" -> "cut"
        "闪白", "白闪", "flash" -> "flash_white"
        else -> "fade"
    }

    private fun color(value: String): String {
        val raw = value.filterNot(Char::isWhitespace).removePrefix("#")
        val hex = if (raw.length == 3) raw.map { "$it$it" }.joinToString("") else raw
        return if (hex.matches(colorHex)) "#$hex" else "#2C3E50"
    }

    private fun position(value: String) = when (value.lowercase()) {
        "前", "段前", "句首", "开头", "before", "start" -> "前"
        "后", "段后", "句末", "结尾", "after", "end" -> "后"
        else -> "中"
    }

    private fun music(cue: JsonObject, line: Int): AudioPlanItem = with(AudioDirectorContract) {
        val theme = normEnum(cue.text("theme"), THEMES, THEME_ALIAS) ?: "通用"
        val scene = normEnum(cue.text("scene"), SCENES, SCENE_ALIAS) ?: "日常"
        val mood = normEnum(cue.text("mood"), MOODS, MOOD_ALIAS) ?: "平静"
        val speed = normEnum(cue.text("speed"), SPEEDS, SPEED_ALIAS) ?: "中速"
        AudioPlanItem(line, AudioTagCodec.TYPE_BGM, theme = theme, scene = scene, mood = mood, speed = speed,
            desc = cue.text("desc").ifBlank { "$theme·$scene·$mood·$speed 背景音乐" },
            hold = (cue.number("holdLines") ?: 8).coerceIn(4, 60))
    }

    private fun JsonObject.cues(name: String, type: String, start: Int, lineCount: Int): List<AudioPlanItem> {
        val values = when (val raw = get(name)) {
            is JsonObject -> listOf(raw)
            is JsonArray -> raw.filterIsInstance<JsonObject>()
            else -> return emptyList()
        }
        return values.mapNotNull { cue ->
            val line = (cue.number("line") ?: start).coerceIn(1, lineCount)
            if (type == AudioTagCodec.TYPE_BGM) return@mapNotNull music(cue, line)
            val tag = cue.text("tag").replace(tagJunk, "")
            if (tag.isBlank()) return@mapNotNull null
            val effect = type == AudioTagCodec.TYPE_SFX
            AudioPlanItem(line, type, tag, desc = cue.text("desc").ifBlank { if (effect) "$tag 拟音" else "$tag 环境声" },
                delayMs = if (effect) (cue.number("delayMs") ?: 0).coerceIn(0, 2000).toLong() else 0L,
                posRatio = if (effect) AudioPositions.ratioOf(position(cue.text("pos"))) else 0f,
                anchor = cue.text("anchor"))
        }
    }

    fun validate(
        raw: String, lineCount: Int, styleIds: Set<String>, characters: Map<String, String>,
        styleLocked: Boolean = false, preferredAspect: String = "auto", uniqueNameToOfficial: Map<String, String> = emptyMap(),
    ): ValidateOutcome<Result> = try {
        require(lineCount > 0) { "剧本为空" }
        val root = CardJson.parseToJsonElement(CardContractJson.decodeStrict(raw)).jsonObject
        val update = (root["styleUpdate"] as? JsonObject)?.takeIf {
            !styleLocked && it.text("action").equals("set", true) && it.text("styleCardId") in styleIds
        }?.let { StyleUpdate("set", it.text("styleCardId"), it.text("eraNote"), it.text("reason")) }
        val entries = (root["storyboard"] as? JsonArray).orEmpty().map { it.jsonObject }
        require(entries.isNotEmpty()) { "分镜为空" }
        val starts = entries.map { it.number("startLine") }
        val ends = entries.map { it.number("endLine") }
        require(starts.any { it != null } || ends.any { it != null }) { "镜头行号均不可解析" }
        var nextLine = 1
        val ambience = mutableListOf<AudioPlanItem>()
        val bgm = mutableListOf<AudioPlanItem>()
        val effects = mutableListOf<AudioPlanItem>()
        val shots = entries.mapIndexed { index, obj ->
            // 以出现顺序为准。错误、缺失或重号不得造成 Room 主键覆盖。
            val number = obj.number("shotNo")?.takeIf { it == index + 1 } ?: (index + 1)
            val start = nextLine
            val inferred = starts.getOrNull(index + 1)?.coerceIn(1, lineCount)?.minus(1)
            val end = if (index == entries.lastIndex) lineCount else
                (ends[index] ?: inferred ?: starts[index] ?: start).coerceIn(start, lineCount)
            nextLine = if (end == lineCount) end else end + 1
            val prompt = obj.text("imagePrompt")
            require(prompt.isNotBlank()) { "镜$number 缺少画面描述" }
            val title = obj.text("sceneName").ifBlank {
                prompt.substring(0, prompt.offsetByCodePoints(0, minOf(12, prompt.codePointCount(0, prompt.length))))
            }
            val size = shotSize(obj.text("shotSize"))
            val angle = angle(obj.text("angle"))
            val prefix = "【$size·$angle】"
            val cast = (obj["cast"] as? JsonArray).orEmpty().mapNotNull {
                val value = (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content ?: return@mapNotNull null
                CardContractJson.resolveOfficial(value, characters.keys, uniqueNameToOfficial)?.let(characters::get)
            }.distinct()
            (obj["audio"] as? JsonObject)?.let {
                ambience += it.cues("ambience", AudioTagCodec.TYPE_AMB, start, lineCount)
                bgm += it.cues("bgm", AudioTagCodec.TYPE_BGM, start, lineCount)
                effects += it.cues("sfx", AudioTagCodec.TYPE_SFX, start, lineCount)
            }
            Shot(number, title, start, end, preferredAspect.takeIf { it in aspects } ?: aspect(obj.text("aspect")),
                size, angle, camera(obj.text("camera")), transition(obj.text("transition")), color(obj.text("moodColor")),
                cast, prefix + prompt.removePrefix(prefix))
        }
        val framed = if (preferredAspect == "auto" && shots.zipWithNext().count { (a, b) -> a.aspect != b.aspect } > 1) {
            val main = shots.groupingBy { it.aspect }.eachCount().maxBy { it.value }.key
            val ends = listOf(shots.takeWhile { it.aspect != main }, shots.takeLastWhile { it.aspect != main })
            val keep = ends.maxBy { run -> (if (run.any { it.shotType == "cg" }) shots.size else 0) + run.size }
            shots.map { if (it in keep) it else it.copy(aspect = main) }
        } else shots
        val audio = AudioPlan(ambience = ambience.sortedBy { it.para }, bgm = bgm.sortedBy { it.para },
            sfx = effects.distinctBy { it.para }.sortedBy { it.para })
        ValidateOutcome(Result(update, audio, framed))
    } catch (e: Exception) {
        ValidateOutcome(null, e.message.orEmpty().take(240).ifBlank { "视听规划格式错误" })
    }
}
