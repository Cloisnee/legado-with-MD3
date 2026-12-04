package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.v4.*

/** Question-specific presentation. Evidence ids and context live on the question, not in a truncated biography. */
class CharacterCardProjector {
    internal fun build(character: RaCharacter, index: RaCharacterRecall): RaCharacterCard {
        val aliases = index.names.filter { it.characterId == character.id && !it.isGeneric && it.source != RaCharacterAlias.BATCH_LINK_SOURCE }
            .map { it.surface }.distinct()
        val attributes = index.attributes.filter { it.characterId == character.id }
        val timeline = attributes.map { RaCardTimelineFact(it.key, it.value, it.fromChapter, it.source) }
        val relations = index.relations.filter { it.characterId == character.id }.map {
            RaCardRelationFact(it.relation, it.targetText, it.fromChapter)
        }
        return RaCharacterCard(character.id, character.displayName, aliases, character.roleType,
            attributes.lastOrNull { it.key == "gender" && it.source in foregroundSources }?.value.orEmpty(),
            attributes.lastOrNull { it.key == "ageBand" && it.source in foregroundSources }?.value.orEmpty(),
            character.firstChapter, character.lastChapter, timeline, relations, emptyList(), emptyList())
    }

    internal fun toResolverText(card: RaCharacterCard, evidence: List<RaEvidence>): String {
        val facts = evidence.filter { it.type == RaEvidenceType.ATTRIBUTE || it.type == RaEvidenceType.APPEARANCE }
            .map { it.observationKind.attributeKey() to RaNameUtils.normalize(it.objectText) }.toSet()
        val relations = evidence.filter { it.type == RaEvidenceType.RELATION }.map { it.relationParts() }.toSet()
        return buildString {
            append(card.displayName)
            if (card.aliases.isNotEmpty()) append("（称呼：${card.aliases.joinToString("、")}）")
            for (fact in card.timeline.asSequence().filter { (it.key to RaNameUtils.normalize(it.value)) in facts }.distinct()) {
                append("｜第${fact.fromChapter + 1}章 ${fact.key}=${fact.value} (${fact.source})")
            }
            for (relation in card.relations.asSequence().filter { (it.targetText to it.relation) in relations }.distinct()) {
                append("｜第${relation.fromChapter + 1}章 ${relation.relation}→${relation.targetText}")
            }
        }
    }

    private companion object {
        val foregroundSources = setOf("explicit", "user")
    }
}
