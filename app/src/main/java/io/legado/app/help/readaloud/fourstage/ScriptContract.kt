package io.legado.app.help.readaloud.fourstage

import org.json.JSONArray
import org.json.JSONObject

/**
 * S1 逐号剧本解码（02 §2.3）：
 *  - 1..N 必须全量显式输出，缺号/多号/重键/非规范键 = 硬拒（整槽重答），绝不用旁白填洞；
 *  - 旁白必须显式 `["旁白"]`；
 *  - 人物行情绪非 2 汉字、指导超 40 码点 = 按行软修并计数，绝不连坐整章。
 */
data class ScriptLine(
    val sliceNo: Int,
    val speaker: String,
    val emotion: String,
    val instruction: String,
    val softEmotionFixed: Boolean = false,
    val softInstructionFixed: Boolean = false,
) {
    val narrator: Boolean get() = speaker == ScriptContract.NARRATOR
}

data class ScriptDecodeResult(
    val lines: List<ScriptLine>,
    val softEmotionCount: Int,
    val softInstructionCount: Int,
    val extraDropped: Int,
)

class ScriptRejected(message: String) : Exception(message)

object ScriptContract {

    const val NARRATOR = "旁白"
    const val PENDING = "待辨"
    const val MAX_INSTRUCTION_CODEPOINTS = 40
    private val EMOTION = Regex("^[\\u4e00-\\u9fff]{2}$")
    private val CANONICAL_KEY = Regex("^(0|[1-9][0-9]*)$")

    fun decode(raw: String, slot: String, expectedN: Int): ScriptDecodeResult {
        val (json, duplicates) = try {
            FourStageJson.decodeObject(raw)
        } catch (e: JsonShapeException) {
            throw ScriptRejected("SCRIPT_JSON:${e.message}")
        }
        if (duplicates.isNotEmpty()) throw ScriptRejected("SCRIPT_DUPLICATE_KEY:${duplicates.first()}")
        val root = try { JSONObject(json) } catch (e: Exception) {
            throw ScriptRejected("SCRIPT_JSON_PARSE:${e.localizedMessage}")
        }
        val chapters = root.optJSONObject("chapters") ?: throw ScriptRejected("SCRIPT_NO_CHAPTERS")
        if (chapters.has(slot).not()) throw ScriptRejected("SCRIPT_WRONG_SLOT")
        val body = chapters.optJSONObject(slot) ?: throw ScriptRejected("SCRIPT_SLOT_NOT_OBJECT")
        val lineObj = body.optJSONObject("lines") ?: throw ScriptRejected("SCRIPT_NO_LINES")
        val keys = lineObj.keys().asSequence().toList()
        val nums = ArrayList<Int>(keys.size)
        for (key in keys) {
            if (!CANONICAL_KEY.matches(key)) throw ScriptRejected("SCRIPT_BAD_KEY:$key")
            nums.add(key.toInt())
        }
        nums.sort()
        if (nums.size < expectedN) {
            val firstMissing = (1..expectedN).firstOrNull { it !in nums } ?: (nums.size + 1)
            throw ScriptRejected(
                "SCRIPT_MISSING_ID(first=$firstMissing,expected=$expectedN,unique=${nums.size})",
            )
        }
        if (nums.size > expectedN) {
            throw ScriptRejected("SCRIPT_EXTRA_ID(expected=$expectedN,actual=${nums.size})")
        }
        for ((index, value) in nums.withIndex()) {
            val expected = index + 1
            if (value != expected) {
                throw ScriptRejected("SCRIPT_MISSING_ID(first=$expected,expected=$expectedN,actual=${nums.size})")
            }
        }
        var softEmotion = 0
        var softInstruction = 0
        var extraDropped = 0
        val lines = ArrayList<ScriptLine>(expectedN)
        for (n in 1..expectedN) {
            val arr = lineObj.optJSONArray(n.toString())
                ?: throw ScriptRejected("SCRIPT_LINE_NOT_ARRAY:$n")
            if (arr.length() == 0) throw ScriptRejected("SCRIPT_EMPTY_LINE:$n")
            val speaker = arr.optString(0, "").trim()
            if (speaker.isEmpty()) throw ScriptRejected("SCRIPT_EMPTY_SPEAKER:$n")
            if (arr.length() > 3) extraDropped++
            if (speaker == NARRATOR) {
                lines.add(ScriptLine(n, NARRATOR, "", "", arr.length() > 3))
                continue
            }
            var emotion = if (arr.length() >= 2) arr.optString(1, "").trim() else ""
            var emotionFixed = false
            if (!EMOTION.matches(emotion) || emotion.any { it.isISOControl() }) {
                emotion = "平静"
                emotionFixed = true
                softEmotion++
            }
            var instruction = if (arr.length() >= 3) arr.optString(2, "") else ""
            val (sanitizedInst, instTruncated) = sanitizeInstruction(instruction)
            var instructionFixed = instTruncated
            if (instTruncated) softInstruction++
            if (sanitizedInst.isBlank()) {
                instruction = "自然朗读"
                if (!instructionFixed) {
                    instructionFixed = true
                    softInstruction++
                }
            } else {
                instruction = sanitizedInst
            }
            lines.add(ScriptLine(n, speaker, emotion, instruction, emotionFixed, instructionFixed))
        }
        return ScriptDecodeResult(lines, softEmotion, softInstruction, extraDropped)
    }

    fun encodeRows(slices: List<ChapterSlice>): JSONObject = JSONObject().apply {
        put("chapters", JSONObject().apply {
            put("c1", JSONObject().apply {
                put("rows", JSONArray().apply {
                    slices.forEach { slice ->
                        put(JSONArray().apply {
                            put("[${slice.sliceNo}]")
                            put(slice.text)
                        })
                    }
                })
            })
        })
    }

    private fun sanitizeInstruction(raw: String): Pair<String, Boolean> {
        val cleaned = buildString {
            raw.forEach { ch -> if (!ch.isISOControl() || ch == '\n' || ch == '\t') append(if (ch == '\n' || ch == '\t') ' ' else ch) }
        }.trim()
        if (cleaned.isEmpty()) return "" to false
        val codePoints = cleaned.codePoints().toArray()
        if (codePoints.size <= MAX_INSTRUCTION_CODEPOINTS) return cleaned to false
        return String(codePoints, 0, MAX_INSTRUCTION_CODEPOINTS) to true
    }
}
