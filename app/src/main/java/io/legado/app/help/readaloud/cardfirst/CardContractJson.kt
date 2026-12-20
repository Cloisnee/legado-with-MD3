package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.CardIds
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

    fun ev(ev: List<Int>, sliceCount: Int): List<Int> =
        ev.filter { it in 1..sliceCount }.distinct().sorted()

    private val official = Regex("正式编号_[0-9]+")

    // 仅从本次实际发给模型的名单匹配；不拿别名、同名或多个编号猜人。
    fun uniqueNames(roster: Collection<Pair<String, String>>): Map<String, String> =
        roster.distinct().groupBy({ it.first.trim() }, { it.second }).mapNotNull { (name, ids) ->
            ids.distinct().singleOrNull()?.takeIf { name.isNotBlank() }?.let { name to it }
        }.toMap()

    fun resolveOfficial(raw: String, allowed: Set<String>, names: Map<String, String>): String? {
        val value = raw.trim()
        val ids = official.findAll(value).map { it.value }.distinct().take(2).toList()
        val id = if (ids.isEmpty()) names[value] else ids.singleOrNull()
        return id?.takeIf { it in allowed && CardIds.isOfficial(it) }
    }
}
