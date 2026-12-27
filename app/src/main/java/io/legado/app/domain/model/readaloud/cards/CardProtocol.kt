package io.legado.app.domain.model.readaloud.cards

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** 网络证据只有本章切片号；发布时转换为带来源的 CardRef。 */
@Serializable
data class ExtractionFact(
    @SerialName("value") val value: String = "",
    @SerialName("reason") val reason: String = "",
    @SerialName("ev") val ev: List<Int> = emptyList(),
)

@Serializable
data class ExtractionText(
    @SerialName("text") val text: String = "",
    @SerialName("ev") val ev: List<Int> = emptyList(),
)

@Serializable
data class ExtractionBase(
    @SerialName("name") val name: ExtractionFact,
    @SerialName("roleType") val roleType: ExtractionFact = ExtractionFact(),
    @SerialName("gender") val gender: ExtractionFact = ExtractionFact(),
    @SerialName("age") val age: ExtractionFact = ExtractionFact(),
    @SerialName("alias") val alias: ExtractionFact? = null,
    @SerialName("bodyForm") val bodyForm: ExtractionFact? = null,
)

@Serializable
data class ExtractionDetails(
    @SerialName("identity") val identity: List<ExtractionFact> = emptyList(),
    @SerialName("faction") val faction: List<ExtractionFact> = emptyList(),
    @SerialName("ability") val ability: List<ExtractionFact> = emptyList(),
    @SerialName("appearance") val appearance: List<ExtractionFact> = emptyList(),
    @SerialName("personality") val personality: List<ExtractionFact> = emptyList(),
    @SerialName("speech") val speech: List<ExtractionFact> = emptyList(),
    @SerialName("behavior") val behavior: List<ExtractionFact> = emptyList(),
) {
    fun fields(): Map<String, List<ExtractionFact>> = linkedMapOf(
        "identity" to identity, "faction" to faction, "ability" to ability,
        "appearance" to appearance, "personality" to personality,
        "speech" to speech, "behavior" to behavior,
    )
    val effectiveCount: Int get() = fields().values.sumOf { facts ->
        facts.count { it.value.isNotBlank() && it.value != "无" }
    }
}

@Serializable
data class ExtractionRelation(
    @SerialName("targetId") val targetId: String? = null,
    @SerialName("targetName") val targetName: String = "",
    @SerialName("relation") val relation: String = "",
    @SerialName("reason") val reason: String = "",
    @SerialName("ev") val ev: List<Int> = emptyList(),
)

@Serializable
data class ExtractionLink(
    @SerialName("id") val id: String = "",
    @SerialName("label") val label: String = "",
    @SerialName("reason") val reason: String = "",
    @SerialName("ev") val ev: List<Int> = emptyList(),
)

@Serializable
data class AppearanceEvidence(
    @SerialName("kind") val kind: String,
    @SerialName("slices") val slices: List<Int> = emptyList(),
    @SerialName("reason") val reason: String,
)

@Serializable
data class NewCard(
    @SerialName("tempId") val tempId: String,
    @SerialName("base") val base: ExtractionBase,
    @SerialName("details") val details: ExtractionDetails = ExtractionDetails(),
    @SerialName("relations") val relations: List<ExtractionRelation> = emptyList(),
    @SerialName("event") val event: ExtractionText = ExtractionText(),
    @SerialName("doubts") val doubts: List<ExtractionFact> = emptyList(),
    @SerialName("summary") val summary: ExtractionText = ExtractionText(),
    @SerialName("linkedCards") val linkedCards: List<ExtractionLink> = emptyList(),
    @SerialName("voiceFrom") val voiceFrom: String? = null,
    @SerialName("voiceDesign") val voiceDesign: String = "",
    @SerialName("portraitDesign") val portraitDesign: String? = null,
    @SerialName("appearanceEv") val appearanceEv: List<AppearanceEvidence> = emptyList(),
)

@Serializable
data class BaseUpdates(
    @SerialName("name") val name: ExtractionFact? = null,
    @SerialName("roleType") val roleType: ExtractionFact? = null,
    @SerialName("gender") val gender: ExtractionFact? = null,
    @SerialName("age") val age: ExtractionFact? = null,
    @SerialName("addAliases") val addAliases: List<ExtractionFact> = emptyList(),
    @SerialName("removeAliases") val removeAliases: List<ExtractionFact> = emptyList(),
    @SerialName("bodyForm") val bodyForm: ExtractionFact? = null,
)

@Serializable
data class FactUpdate(
    @SerialName("action") val action: String = "",
    @SerialName("target") val target: String = "",
    @SerialName("value") val value: String = "",
    @SerialName("reason") val reason: String = "",
    @SerialName("ev") val ev: List<Int> = emptyList(),
)

@Serializable
data class DetailUpdates(
    @SerialName("identity") val identity: List<FactUpdate> = emptyList(),
    @SerialName("faction") val faction: List<FactUpdate> = emptyList(),
    @SerialName("ability") val ability: List<FactUpdate> = emptyList(),
    @SerialName("appearance") val appearance: List<FactUpdate> = emptyList(),
    @SerialName("personality") val personality: List<FactUpdate> = emptyList(),
    @SerialName("speech") val speech: List<FactUpdate> = emptyList(),
    @SerialName("behavior") val behavior: List<FactUpdate> = emptyList(),
) {
    fun fields(): Map<String, List<FactUpdate>> = linkedMapOf(
        "identity" to identity, "faction" to faction, "ability" to ability,
        "appearance" to appearance, "personality" to personality,
        "speech" to speech, "behavior" to behavior,
    )
    val totalCount: Int get() = fields().values.sumOf { it.size }
}

@Serializable
data class CardMerge(
    @SerialName("id") val id: String,
    @SerialName("reason") val reason: String = "",
    @SerialName("ev") val ev: List<Int> = emptyList(),
)

@Serializable
data class CardRevision(
    @SerialName("id") val id: String,
    @SerialName("baseUpdates") val baseUpdates: BaseUpdates? = null,
    @SerialName("detailUpdates") val detailUpdates: DetailUpdates = DetailUpdates(),
    @SerialName("relationAdds") val relationAdds: List<ExtractionRelation> = emptyList(),
    @SerialName("relationRemoves") val relationRemoves: List<ExtractionRelation> = emptyList(),
    @SerialName("event") val event: ExtractionText? = null,
    @SerialName("summary") val summary: ExtractionText? = null,
    @SerialName("doubtUpdates") val doubtUpdates: List<FactUpdate> = emptyList(),
    @SerialName("linkedCardAdds") val linkedCardAdds: List<ExtractionLink> = emptyList(),
    @SerialName("linkedCardRemoves") val linkedCardRemoves: List<ExtractionLink> = emptyList(),
    /** null reference = absent; JsonNull = explicit clear. */
    @SerialName("voiceFrom") val voiceFrom: JsonElement? = null,
    @SerialName("mergeInto") val mergeInto: CardMerge? = null,
    @SerialName("portraitDesign") val portraitDesign: String? = null,
    @SerialName("appearanceEv") val appearanceEv: List<AppearanceEvidence> = emptyList(),
)

@Serializable
data class CardExtraction(
    @SerialName("revisions") val revisions: List<CardRevision> = emptyList(),
    @SerialName("newCards") val newCards: List<NewCard> = emptyList(),
)

@Serializable
data class MatchDecision(
    @SerialName("tempId") val tempId: String,
    @SerialName("decision") val decision: String,
    @SerialName("targetId") val targetId: String? = null,
    @SerialName("linkedLabel") val linkedLabel: String = "",
    @SerialName("reason") val reason: String = "",
)

@Serializable
data class HistoryMatch(
    @SerialName("results") val results: List<MatchDecision>,
)

@Serializable
data class ClosedScriptLine(
    @SerialName("sliceNo") val sliceNo: Int,
    @SerialName("cardId") val cardId: String? = null,
    @SerialName("emotion") val emotion: String = "",
    @SerialName("instruction") val instruction: String = "",
    /** bit0 emotion, bit1 instruction, bit2 extra elements. */
    @SerialName("softFixed") val softFixed: Int = 0,
)

@Serializable
data class ClosedScript(
    @SerialName("lines") val lines: List<ClosedScriptLine>,
)
