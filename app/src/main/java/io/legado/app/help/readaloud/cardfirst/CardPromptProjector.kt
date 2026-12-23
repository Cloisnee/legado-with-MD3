package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardEvent
import io.legado.app.domain.model.readaloud.cards.NewCard
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/** 关联卡摘要（不递归展开）。 */
data class PromptLinkedCard(
    val cardId: String,
    val name: String,
    val summary: String,
)

/** 进入提示词的一张历史卡：固定正式编号 + 当前有效文档 + 关联摘要。 */
data class PromptCard(
    val cardId: String,
    val document: CardDocument,
    val linkedCards: List<PromptLinkedCard> = emptyList(),
)

/**
 * 三阶段提示词投影：
 * - S1 historyCards / S2 candidates：纯业务值，不带 ev 与常规 reason；
 * - S2 tempCard 与 candidates 结构对称；仅 doubts 非空时拼 `值（理由）`；
 * - S3 cards 只含 id/name/roleType/aliases/gender/age。
 *
 * 内部 UUID 永不出现在提示词；关系 targetId 一律投影为正式编号。
 */
object CardPromptProjector {

    fun historyCard(
        card: PromptCard,
        beforeChapter: Int,
        officialOf: (String) -> String?,
        inWindowOfficialIds: Set<String>? = null,
    ): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(card.cardId))
        put("base", base(card.document))
        put("details", details(card.document))
        put("relations", relations(card.document, officialOf))
        put("events", events(card.document, beforeChapter))
        put("doubts", doubts(card.document, compactReason = false))
        card.document.portraitDesign.takeIf { it.isNotBlank() }?.let { put("portraitDesign", JsonPrimitive(it)) }
        put("summary", JsonPrimitive(card.document.summary.text))
        put("linkedCards", linkedCards(card.linkedCards, inWindowOfficialIds))
    }

    /** S2 候选：与 tempCard 完全对称。 */
    fun candidate(
        card: PromptCard,
        beforeChapter: Int,
        officialOf: (String) -> String?,
    ): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(card.cardId))
        put("base", base(card.document))
        put("details", details(card.document))
        put("relations", relations(card.document, officialOf))
        put("events", events(card.document, beforeChapter))
        put("doubts", doubts(card.document, compactReason = true))
        put("summary", JsonPrimitive(card.document.summary.text))
        put("linkedCards", linkedCards(card.linkedCards))
    }

    /** S2 临时卡：与 candidate 对称；S1 的 ev/reason 不发送。 */
    fun tempCard(card: NewCard): JsonObject = buildJsonObject {
        put("base", buildJsonObject {
            put("name", JsonPrimitive(card.base.name.value))
            put("roleType", JsonPrimitive(card.base.roleType.value))
            put("gender", JsonPrimitive(card.base.gender.value))
            put("age", JsonPrimitive(card.base.age.value))
            put("bodyForm", JsonPrimitive(card.base.bodyForm?.value?.ifBlank { "人形" } ?: "人形"))
            put("aliases", buildJsonArray {
                card.base.alias?.value?.takeIf { it.isNotBlank() }?.let { add(JsonPrimitive(it)) }
            })
        })
        put("details", buildJsonObject {
            card.details.fields().forEach { (key, facts) ->
                put(key, buildJsonArray {
                    facts.forEach { fact ->
                        fact.value.trim().takeIf { it.isNotEmpty() && it != "无" }?.let { add(JsonPrimitive(it)) }
                    }
                })
            }
        })
        put("relations", buildJsonArray {
            card.relations.forEach { relation ->
                add(buildJsonObject {
                    put("targetId", relation.targetId?.let(::JsonPrimitive) ?: JsonNull)
                    put("targetName", JsonPrimitive(relation.targetName))
                    put("relation", JsonPrimitive(relation.relation))
                })
            }
        })
        put("events", buildJsonArray {
            if (card.event.text.isNotBlank()) add(JsonPrimitive(card.event.text))
        })
        put("doubts", buildJsonArray {
            card.doubts.forEach { doubt ->
                val value = doubt.value.trim()
                if (value.isNotEmpty() && value != "无") {
                    val reason = doubt.reason.trim()
                    add(JsonPrimitive(if (reason.isEmpty()) value else "$value（$reason）"))
                }
            }
        })
        put("summary", JsonPrimitive(card.summary.text))
        put("linkedCards", buildJsonArray {
            card.linkedCards.forEach { link ->
                add(buildJsonObject {
                    put("id", JsonPrimitive(link.id))
                    put("label", JsonPrimitive(link.label))
                })
            }
        })
    }

    /** S3 名册：只发送宿主确认过的固定编号与基础展示信息。 */
    fun scriptCard(
        cardId: String,
        name: String,
        roleType: String,
        aliases: List<String>,
        gender: String,
        age: String,
    ): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(cardId))
        put("name", JsonPrimitive(name))
        put("roleType", JsonPrimitive(roleType))
        put("aliases", buildJsonArray { aliases.forEach { add(JsonPrimitive(it)) } })
        put("gender", JsonPrimitive(gender))
        put("age", JsonPrimitive(age))
    }

    // ---------------- 内部形状 ----------------

    private fun base(document: CardDocument): JsonObject = buildJsonObject {
        put("name", JsonPrimitive(document.base.name.value))
        put("roleType", JsonPrimitive(document.base.roleType.value))
        put("gender", JsonPrimitive(document.base.gender.value))
        put("age", JsonPrimitive(document.base.age.value))
        put("bodyForm", JsonPrimitive(document.base.bodyForm.value.ifBlank { "人形" }))
        put("aliases", buildJsonArray {
            document.base.aliases.forEach { alias ->
                alias.value.trim().takeIf { it.isNotEmpty() }?.let { add(JsonPrimitive(it)) }
            }
        })
    }

    private fun details(document: CardDocument): JsonObject = buildJsonObject {
        document.details.fields().forEach { (key, facts) ->
            put(key, buildJsonArray {
                facts.forEach { fact ->
                    fact.value.trim().takeIf { it.isNotEmpty() && it != "无" }?.let { add(JsonPrimitive(it)) }
                }
            })
        }
    }

    private fun relations(document: CardDocument, officialOf: (String) -> String?): JsonArray = buildJsonArray {
        document.relations.forEach { relation ->
            add(buildJsonObject {
                val target = relation.targetId?.let(officialOf)?.takeIf { it.isNotBlank() }
                put("targetId", target?.let(::JsonPrimitive) ?: JsonNull)
                put("targetName", JsonPrimitive(relation.targetName))
                put("relation", JsonPrimitive(relation.relation))
            })
        }
    }

    /** 只带当前章以前、最近 3 个相关章；不把未来章轨迹送回旧章。 */
    private fun events(document: CardDocument, beforeChapter: Int): JsonArray = buildJsonArray {
        document.events.asSequence()
            .filter { beforeChapter < 0 || it.chapterIndex < beforeChapter }
            .sortedByDescending { it.chapterIndex }
            .take(3)
            .forEach { event: CardEvent -> add(JsonPrimitive(event.text)) }
    }

    private fun doubts(document: CardDocument, compactReason: Boolean): JsonArray = buildJsonArray {
        document.doubts.forEach { doubt ->
            val value = doubt.value.trim()
            if (value.isNotEmpty() && value != "无") {
                val reason = doubt.reason.trim()
                add(JsonPrimitive(
                    if (compactReason && reason.isNotEmpty()) "$value（$reason）" else value,
                ))
            }
        }
    }

    private fun linkedCards(links: List<PromptLinkedCard>, inWindowOfficialIds: Set<String>? = null): JsonArray = buildJsonArray {
        links.forEach { link ->
            add(buildJsonObject {
                put("id", if (inWindowOfficialIds == null || link.cardId in inWindowOfficialIds) JsonPrimitive(link.cardId) else JsonNull)
                put("name", JsonPrimitive(link.name))
                put("summary", JsonPrimitive(link.summary))
            })
        }
    }
}
