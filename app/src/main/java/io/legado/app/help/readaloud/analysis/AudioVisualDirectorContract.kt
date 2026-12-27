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

    private fun music(cue: JsonObject, line: Int): AudioPlanItem? = with(AudioDirectorContract) {
        val theme = normEnum(cue.text("theme"), THEMES, THEME_ALIAS)
        val scene = normEnum(cue.text("scene"), SCENES, SCENE_ALIAS)
        val mood = normEnum(cue.text("mood"), MOODS, MOOD_ALIAS)
        val speed = normEnum(cue.text("speed"), SPEEDS, SPEED_ALIAS)
        val desc = cue.text("desc").takeUnless { it.lowercase() in setOf("null", "无", "无音乐", "无背景音乐") ||
            it.none(Char::isLetterOrDigit) }.orEmpty()
        if (desc.isEmpty() && theme == null && scene == null && mood == null && speed == null) return@with null
        val track = AudioPlanItem(line, AudioTagCodec.TYPE_BGM, theme = theme ?: "通用", scene = scene ?: "日常",
            mood = mood ?: "平静", speed = speed ?: "中速", hold = (cue.number("holdLines") ?: 8).coerceIn(4, 60))
        track.copy(desc = desc.ifBlank { "${track.displayName} 背景音乐" })
    }

    private fun JsonObject.cues(name: String, type: String, start: Int, end: Int): List<AudioPlanItem> {
        val raw = get(name)
        val values = when (raw) {
            is JsonObject -> listOf(raw)
            is JsonArray -> raw.filterIsInstance<JsonObject>()
            null, JsonNull -> return emptyList()
            else -> return emptyList()
        }
        return values.mapNotNull { cue ->
            val suppliedLine = cue["line"]
            val parsedLine = cue.number("line")
            require(suppliedLine == null || parsedLine != null) { "$name 音轨行号无效" }
            val line = parsedLine ?: start.takeIf { start == end } ?: return@mapNotNull null
            require(line in start..end) { "$name 音轨行号超出镜头范围" }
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
        val ambience = mutableListOf<AudioPlanItem>()
        val bgm = mutableListOf<AudioPlanItem>()
        val effects = mutableListOf<AudioPlanItem>()
        val ranges = mutableListOf<IntRange>()
        val shots = entries.mapIndexed { index, obj ->
            val number = obj.number("shotNo")?.takeIf { it == index + 1 } ?: (index + 1)
            val suppliedStart = obj["startLine"]
            val suppliedEnd = obj["endLine"]
            val rawStart = obj.number("startLine")
            val rawEnd = obj.number("endLine")
            require(suppliedStart == null || rawStart != null) { "镜$number 起始行无效" }
            require(suppliedEnd == null || rawEnd != null) { "镜$number 结束行无效" }
            val start = rawStart ?: (ranges.lastOrNull()?.last?.plus(1) ?: 1)
            require(start in 1..lineCount) { "镜$number 起始行越界" }
            val nextStart = entries.getOrNull(index + 1)?.number("startLine")
            if (entries.getOrNull(index + 1)?.get("startLine") != null) require(nextStart != null) { "下一镜起始行无效" }
            val inferredEnd = when {
                rawEnd != null -> rawEnd
                nextStart != null -> nextStart - 1
                index == entries.lastIndex -> lineCount
                else -> null
            }
            val end = requireNotNull(inferredEnd) { "镜$number 缺少可唯一推断的结束行" }
            require(end in start..lineCount) { "镜$number 结束行越界或早于起始行" }
            require(start == (ranges.lastOrNull()?.last?.plus(1) ?: 1)) { "镜$number 与前镜边界不连续" }
            if (nextStart != null) require(end + 1 == nextStart) { "镜$number 与下一镜边界矛盾" }
            ranges += start..end
            val prompt = obj.text("imagePrompt")
            require(prompt.isNotBlank()) { "镜$number 缺少画面描述" }
            val title = obj.text("sceneName").ifBlank {
                prompt.substring(0, prompt.offsetByCodePoints(0, minOf(12, prompt.codePointCount(0, prompt.length))))
            }
            val size = shotSize(obj.text("shotSize"))
            val angle = angle(obj.text("angle"))
            val prefix = "【$size·$angle】"
            val castValue = obj["cast"] ?: JsonArray(emptyList())
            require(castValue is JsonArray) { "镜$number 演员表格式无效" }
            val rawCast = castValue
            val cast = rawCast.mapNotNull {
                val value = (it as? JsonPrimitive)?.takeIf { item -> item.isString }?.content ?: return@mapNotNull null
                CardContractJson.resolveOfficial(value, characters.keys, uniqueNameToOfficial)?.let(characters::get)
            }.distinct()
            require(rawCast.isEmpty() || cast.isNotEmpty()) { "镜$number 演员表全部无效" }
            (obj["audio"] as? JsonObject)?.let {
                ambience += it.cues("ambience", AudioTagCodec.TYPE_AMB, start, end)
                bgm += it.cues("bgm", AudioTagCodec.TYPE_BGM, start, end)
                effects += it.cues("sfx", AudioTagCodec.TYPE_SFX, start, end)
            }
            Shot(number, title, start, end, preferredAspect.takeIf { it in aspects } ?: aspect(obj.text("aspect")),
                size, angle, camera(obj.text("camera")), transition(obj.text("transition")), color(obj.text("moodColor")),
                cast, prefix + prompt.removePrefix(prefix))
        }
        require(ranges.first().first == 1 && ranges.last().last == lineCount && ranges.sumOf { it.last - it.first + 1 } == lineCount) {
            "分镜必须连续且唯一覆盖 1..$lineCount"
        }
        val framed = if (preferredAspect == "auto" && shots.zipWithNext().count { (a, b) -> a.aspect != b.aspect } > 1) {
            val main = shots.groupingBy { it.aspect }.eachCount().maxBy { it.value }.key
            val ends = listOf(shots.takeWhile { it.aspect != main }, shots.takeLastWhile { it.aspect != main })
            val keep = ends.maxBy { run -> (if (run.any { it.shotType == "cg" }) shots.size else 0) + run.size }
            shots.map { if (it in keep) it else it.copy(aspect = main) }
        } else shots
        val audio = AudioPlan(ambience = ambience.sortedBy { it.para }, bgm = bgm.sortedBy { it.para },
            sfx = effects.sortedBy { it.para })
        ValidateOutcome(Result(update, audio, framed))
    } catch (e: Exception) {
        ValidateOutcome(null, e.message.orEmpty().take(240).ifBlank { "视听规划格式错误" })
    }
}
