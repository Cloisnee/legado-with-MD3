package io.legado.app.domain.model.readaloud.cards

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 永久引用只指本书、同源正文中的切片，不包含参考区。 */
@Serializable
data class CardRef(
    @SerialName("bookKey") val bookKey: String,
    @SerialName("sourceKey") val sourceKey: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("contentHash") val contentHash: String,
    @SerialName("sliceNo") val sliceNo: Int,
)

@Serializable
data class CardFact(
    @SerialName("value") val value: String,
    @SerialName("reason") val reason: String,
    @SerialName("refs") val refs: List<CardRef> = emptyList(),
)

@Serializable
data class CardBase(
    @SerialName("name") val name: CardFact,
    @SerialName("roleType") val roleType: CardFact,
    @SerialName("gender") val gender: CardFact,
    @SerialName("age") val age: CardFact,
    @SerialName("aliases") val aliases: List<CardFact> = emptyList(),
    @SerialName("bodyForm") val bodyForm: CardFact = CardFact("人形", "默认人形"),
)

@Serializable
data class CardDetails(
    @SerialName("identity") val identity: List<CardFact> = emptyList(),
    @SerialName("faction") val faction: List<CardFact> = emptyList(),
    @SerialName("ability") val ability: List<CardFact> = emptyList(),
    @SerialName("appearance") val appearance: List<CardFact> = emptyList(),
    @SerialName("personality") val personality: List<CardFact> = emptyList(),
    @SerialName("speech") val speech: List<CardFact> = emptyList(),
    @SerialName("behavior") val behavior: List<CardFact> = emptyList(),
) {
    fun fields(): Map<String, List<CardFact>> = linkedMapOf(
        "identity" to identity, "faction" to faction, "ability" to ability,
        "appearance" to appearance, "personality" to personality,
        "speech" to speech, "behavior" to behavior,
    )
    val effectiveCount: Int get() = fields().values.sumOf { facts ->
        facts.count { it.value.isNotBlank() && it.value != "无" }
    }
}

@Serializable
data class CardRelation(
    /** 内部卡 UUID；未知对象不编造外键。 */
    @SerialName("targetId") val targetId: String? = null,
    @SerialName("targetName") val targetName: String,
    @SerialName("relation") val relation: String,
    @SerialName("reason") val reason: String,
    @SerialName("refs") val refs: List<CardRef> = emptyList(),
)

@Serializable
data class CardText(
    @SerialName("text") val text: String,
    @SerialName("refs") val refs: List<CardRef> = emptyList(),
)

@Serializable
data class CardEvent(
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("text") val text: String,
    @SerialName("refs") val refs: List<CardRef> = emptyList(),
)

/** 单张卡的业务正文。关联边独立保存，不能复制一整族档案进此对象。 */
/** Only meaningful inside the corresponding chapter version. Never copied into prompts. */
@Serializable
data class ChapterPresence(
    @SerialName("kind") val kind: String,
    @SerialName("source") val source: String,
    @SerialName("refs") val refs: List<CardRef>,
    @SerialName("reason") val reason: String = "",
)

@Serializable
data class CardDocument(
    @SerialName("base") val base: CardBase,
    @SerialName("details") val details: CardDetails = CardDetails(),
    @SerialName("relations") val relations: List<CardRelation> = emptyList(),
    @SerialName("events") val events: List<CardEvent> = emptyList(),
    @SerialName("doubts") val doubts: List<CardFact> = emptyList(),
    @SerialName("summary") val summary: CardText,
    @SerialName("voiceFrom") val voiceFrom: String? = null,
    @SerialName("voiceDesign") val voiceDesign: String = "",
    @SerialName("portraitDesign") val portraitDesign: String = "",
    @SerialName("portraitSource") val portraitSource: String = "",
    @SerialName("voiceSource") val voiceSource: String = "",
    @SerialName("chapterPresence") val chapterPresence: List<ChapterPresence> = emptyList(),
)

/** 展示读最新 head，模型读冻结 snapshot，二者不得混用。 */
@Serializable
data class CardSnapshot(
    @SerialName("internalId") val internalId: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("cardId") val cardId: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("buildId") val buildId: String,
    @SerialName("revisionHash") val revisionHash: String,
    @SerialName("document") val document: CardDocument,
)

enum class ChapterCardState {
    NO_CONTENT, CACHED, CARDS_BUILDING, CARDS_READY,
    SCRIPT_BUILDING, SCRIPT_READY, FAILED, STALE,
}

object CardIds {
    private val official = Regex("正式编号_[1-9][0-9]*")
    private val temporary = Regex("临时编号_[1-9][0-9]*")
    fun isOfficial(value: String): Boolean = official.matches(value)
    fun isTemporary(value: String): Boolean = temporary.matches(value)
    fun official(number: Int): String {
        require(number > 0)
        return "正式编号_$number"
    }
}
