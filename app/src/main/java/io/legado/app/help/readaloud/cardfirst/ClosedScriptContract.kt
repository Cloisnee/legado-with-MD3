package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.ClosedScriptLine
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class ValidatedScript(
    val lines: List<ClosedScriptLine>,
    val softEmotion: Int = 0,
    val softInstruction: Int = 0,
    val droppedExtras: Int = 0,
)

/**
 * S3 闭集校验：
 * - 1..N 全量规范十进制键，不缺不重不多，拒绝 01/区间；
 * - 人物项第一位必须是本章 cards 中正式编号；旁白显式写旁白；
 * - 坏情绪软修为平静、空指导软修为自然朗读、指导截 40 码点；旁白多余元素统计丢弃；
 * - 不补卡、不造待辨、不把结构错误静默成旁白。
 */
object ClosedScriptContract {

    private val EMOTION = Regex("^[\\u4e00-\\u9fa5]{2}$")
    private const val MAX_INSTRUCTION_CODE_POINTS = 40

    fun decode(raw: String, sliceCount: Int, cardIds: Set<String>): ValidatedScript {
        val json = CardContractJson.decodeStrict(raw)
        val root = CardJson.parseToJsonElement(json) as? JsonObject
            ?: throw CardContractException("$", "响应不是 JSON 对象")
        val linesObject = root["lines"] as? JsonObject
            ?: throw CardContractException("lines", "缺少 lines 对象")
        if (linesObject.size != sliceCount) {
            throw CardContractException(
                "lines", "键数 ${linesObject.size} 与 sliceCount=$sliceCount 不一致",
            )
        }
        val out = ArrayList<ClosedScriptLine>(sliceCount)
        var softEmotion = 0
        var softInstruction = 0
        var droppedExtras = 0
        for (number in 1..sliceCount) {
            val key = number.toString()
            val path = "lines.$key"
            val element = linesObject[key]
                ?: throw CardContractException(path, "缺少编号（不得使用 01/区间键）")
            val array = element as? JsonArray
                ?: throw CardContractException(path, "必须是数组")
            val first = (array.firstOrNull() as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw CardContractException(path, "首元素必须是字符串")
            if (first == "旁白") {
                if (array.size > 1) droppedExtras += array.size - 1
                out.add(
                    ClosedScriptLine(
                        sliceNo = number,
                        cardId = null,
                        emotion = "",
                        instruction = "",
                        softFixed = if (array.size > 1) 4 else 0,
                    ),
                )
                continue
            }
            if (first !in cardIds) {
                throw CardContractException("$path[0]", "人物项不是本次 cards 中的正式编号：$first")
            }
            if (array.size < 3) {
                throw CardContractException(path, "人物项必须是 [编号,情绪,指导] 三元素")
            }
            val emotionRaw = (array[1] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw CardContractException("$path[1]", "情绪必须是字符串")
            val instructionRaw = (array[2] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw CardContractException("$path[2]", "指导必须是字符串")
            var soft = 0
            var emotion = emotionRaw.trim()
            if (!EMOTION.matches(emotion)) {
                emotion = "平静"
                soft = soft or 1
                softEmotion++
            }
            var instruction = instructionRaw.filterNot { it.isISOControl() }.trim()
            if (instruction.isEmpty()) {
                instruction = "自然朗读"
                soft = soft or 2
                softInstruction++
            } else {
                val truncated = CardContractJson.truncateCodePoints(instruction, MAX_INSTRUCTION_CODE_POINTS)
                if (truncated != instruction) {
                    instruction = truncated
                    soft = soft or 2
                    softInstruction++
                }
            }
            if (array.size > 3) {
                droppedExtras += array.size - 3
                soft = soft or 4
            }
            out.add(
                ClosedScriptLine(
                    sliceNo = number,
                    cardId = first,
                    emotion = emotion,
                    instruction = instruction,
                    softFixed = soft,
                ),
            )
        }
        return ValidatedScript(out, softEmotion, softInstruction, droppedExtras)
    }
}
