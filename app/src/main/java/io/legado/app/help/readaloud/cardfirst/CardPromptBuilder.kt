package io.legado.app.help.readaloud.cardfirst

import io.legado.app.help.readaloud.cardfirst.ChapterSlicer
import io.legado.app.help.readaloud.cardfirst.ChapterSlice
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * S1/S2/S3 实际请求身份：
 * - S1/S3 `text` 必须由同一函数生成，固定顺序 前情→本章→后续；
 * - 前后参考按 Unicode 码点截取（0=空串），不从另一书沿用；
 * - S2 不传正文 rows/sliceCount，只传同章多组。
 */
object CardPromptBuilder {

    data class S2Group(
        val tempId: String,
        val tempCard: JsonObject,
        val candidates: List<JsonObject>,
    )

    /** S1 技术约束：只用于保护用户锁与手动不同人，不是新采集字段。 */
    data class Constraint(
        val cardId: String,
        val lockedFields: List<String>,
        val cannotMergeWith: List<String> = emptyList(),
    )

    fun orderedText(prev: String, slices: List<ChapterSlice>, next: String): JsonArray =
        buildJsonArray {
            add(buildJsonObject {
                put("section", JsonPrimitive("前情"))
                put("content", JsonPrimitive(prev))
            })
            add(buildJsonObject {
                put("section", JsonPrimitive("本章"))
                put("rows", buildJsonArray {
                    ChapterSlicer.rows(slices).forEach { row ->
                        add(buildJsonArray { row.forEach { cell -> add(JsonPrimitive(cell)) } })
                    }
                })
            })
            add(buildJsonObject {
                put("section", JsonPrimitive("后续"))
                put("content", JsonPrimitive(next))
            })
        }

    fun s1User(
        chapter: String,
        sliceCount: Int,
        historyCards: JsonArray,
        constraints: List<Constraint>,
        slices: List<ChapterSlice>,
        prev: String,
        next: String,
    ): String = buildJsonObject {
        put("chapter", JsonPrimitive(chapter))
        put("sliceCount", JsonPrimitive(sliceCount))
        put("historyCards", historyCards)
        if (constraints.isNotEmpty()) {
            put("constraints", buildJsonArray {
                constraints.forEach { constraint ->
                    add(buildJsonObject {
                        put("cardId", JsonPrimitive(constraint.cardId))
                        put("lockedFields", buildJsonArray {
                            constraint.lockedFields.forEach { add(JsonPrimitive(it)) }
                        })
                        if (constraint.cannotMergeWith.isNotEmpty()) {
                            put("cannotMergeWith", buildJsonArray {
                                constraint.cannotMergeWith.forEach { add(JsonPrimitive(it)) }
                            })
                        }
                    })
                }
            })
        }
        put("text", orderedText(prev, slices, next))
    }.toString()

    fun s2User(chapter: String, groups: List<S2Group>): String = buildJsonObject {
        put("chapter", JsonPrimitive(chapter))
        put("groups", buildJsonArray {
            groups.forEach { group ->
                add(buildJsonObject {
                    put("tempId", JsonPrimitive(group.tempId))
                    put("tempCard", group.tempCard)
                    put("candidates", buildJsonArray {
                        group.candidates.forEach { add(it) }
                    })
                })
            }
        })
    }.toString()

    fun s3User(
        chapter: String,
        sliceCount: Int,
        cards: JsonArray,
        slices: List<ChapterSlice>,
        prev: String,
        next: String,
    ): String = buildJsonObject {
        put("chapter", JsonPrimitive(chapter))
        put("sliceCount", JsonPrimitive(sliceCount))
        put("cards", cards)
        put("text", orderedText(prev, slices, next))
    }.toString()

    /** 前情取末尾、后续取开头；统一按 Unicode 码点，绝不截坏代理对。 */
    fun freezeContext(text: String, limit: Int, fromTail: Boolean): String {
        if (limit <= 0) return ""
        val clean = text.replace("\uFEFF", "").trim()
        if (clean.isEmpty()) return ""
        val count = clean.codePointCount(0, clean.length)
        if (count <= limit) return clean
        return if (fromTail) {
            val start = clean.offsetByCodePoints(0, count - limit)
            clean.substring(start)
        } else {
            val end = clean.offsetByCodePoints(0, limit)
            clean.substring(0, end)
        }
    }
}
