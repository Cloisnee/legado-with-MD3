package io.legado.app.help.readaloud.cardfirst

import io.legado.app.help.readaloud.cardfirst.CardJsonShape
import io.legado.app.help.readaloud.cardfirst.JsonShapeException
import kotlinx.serialization.json.Json

/** 结构/引用校验失败：带准确字段路径，供一次重答与最终一行日志。 */
class CardContractException(val path: String, val detail: String) :
    Exception("$path: $detail")

/** 零反射编解码；未知字段放弃但不放弃重复键检测。 */
internal val CardJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    coerceInputValues = true
    isLenient = false
}

internal object CardContractJson {

    /** 剥围栏 + JSON 根校验 + 重复键检测；返回规范片段。 */
    fun decodeStrict(raw: String): String {
        val (json, duplicates) = try {
            CardJsonShape.decodeObject(raw)
        } catch (e: JsonShapeException) {
            throw CardContractException("$", e.message ?: "JSON 结构非法")
        }
        if (duplicates.isNotEmpty()) {
            throw CardContractException(
                duplicates.first(),
                "重复 JSON 键（不允许最后键覆盖首键）：${duplicates.joinToString("、")}",
            )
        }
        return json
    }

    fun requireNonBlank(value: String, path: String) {
        if (value.isBlank()) throw CardContractException(path, "不能为空")
    }

    /** 短值宽松硬上限 20 Unicode 码点；提示词引导 8 字，9 字必须通过。 */
    fun requireShort(value: String, path: String) {
        if (value.codePointCount(0, value.length) > MAX_SHORT_CODE_POINTS) {
            throw CardContractException(path, "超过 ${MAX_SHORT_CODE_POINTS} 码点")
        }
    }

    /** Unicode 码点截取（用于 S3 指导 40 码点软修）。 */
    fun truncateCodePoints(value: String, max: Int): String {
        if (value.codePointCount(0, value.length) <= max) return value
        val end = value.offsetByCodePoints(0, max)
        return value.substring(0, end)
    }

    fun ev(ev: List<Int>, sliceCount: Int, path: String): List<Int> {
        ev.forEach { number ->
            if (number !in 1..sliceCount) {
                throw CardContractException(path, "ev=$number 越界（合法范围 1..$sliceCount）")
            }
        }
        return ev.distinct().sorted()
    }

    const val MAX_SHORT_CODE_POINTS = 20
}
