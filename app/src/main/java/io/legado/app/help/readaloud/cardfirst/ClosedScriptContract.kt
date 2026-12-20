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

/** S3：编号归一后必须完整唯一；不认识的人绝不猜成旁白。 */
object ClosedScriptContract {

    private val EMOTION = Regex("^[\\u4e00-\\u9fa5]{2}$")
    private val lineKey = Regex("""(?:\[\s*#?\s*([0-9]+)\s*]|#?\s*([0-9]+))""")
    private val punctuation = Regex("[\\p{P}\\s]")

    fun decode(raw: String, sliceCount: Int, cardIds: Set<String>,
        uniqueNameToCardId: Map<String, String> = emptyMap()): ValidatedScript {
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
        val rows = HashMap<Int, JsonArray>()
        for ((key, value) in linesObject) {
            val match = lineKey.matchEntire(key.trim())
            val n = match?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toIntOrNull()
            if (n == null || n !in 1..sliceCount || n in rows) throw CardContractException("lines.$key", "非法或重复编号")
            rows[n] = value as? JsonArray ?: throw CardContractException("lines.$key", "必须是数组")
        }
        val out = ArrayList<ClosedScriptLine>(sliceCount)
        var softEmotion = 0
        var softInstruction = 0
        var droppedExtras = 0
        for (number in 1..sliceCount) {
            val path = "lines.$number"
            val array = rows[number] ?: throw CardContractException(path, "缺少编号")
            fun text(index: Int) = (array.getOrNull(index) as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty().trim()
            val first = text(0)
            if (first in setOf("旁白", "叙述", "叙述者", "画外音")) {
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
            val id = CardContractJson.resolveOfficial(first, cardIds, uniqueNameToCardId)
                ?: throw CardContractException("$path[0]", "人物项无法唯一对应本次 cards 中的正式编号：$first")
            var soft = 0
            var emotion = text(1).replace(punctuation, "")
            if (!EMOTION.matches(emotion)) {
                emotion = "平静"
                soft = soft or 1
                softEmotion++
            }
            var instruction = text(2).filterNot { it.isISOControl() }.trim()
            if (instruction.isEmpty()) {
                instruction = "自然朗读"
                soft = soft or 2
                softInstruction++
            }
            if (array.size > 3) {
                droppedExtras += array.size - 3
                soft = soft or 4
            }
            out.add(
                ClosedScriptLine(
                    sliceNo = number,
                    cardId = id,
                    emotion = emotion,
                    instruction = instruction,
                    softFixed = soft,
                ),
            )
        }
        return ValidatedScript(out, softEmotion, softInstruction, droppedExtras)
    }
}
