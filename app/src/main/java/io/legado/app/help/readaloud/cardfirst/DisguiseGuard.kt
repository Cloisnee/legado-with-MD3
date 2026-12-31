package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.gateway.RoleWords
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardExtraction
import io.legado.app.domain.model.readaloud.cards.MatchDecision

/** Only parse the explicit state label. Neither prose, name substrings nor voice similarity prove identity. */
internal object DisguiseGuard {
    private val form = Regex("([^()]+)\\(伪装([^()]+)\\)")
    private fun invalid(id: String): Nothing = throw CardContractException("identity.$id", "伪装身份、行动者与关联不一致")
    private fun parse(value: String) = form.matchEntire(RoleWords.key(value))?.destructured?.let { (actor, mask) ->
        if (actor == mask) invalid(value)
        actor to mask
    }

    fun resolve(input: CardExtraction, matches: Map<String, MatchDecision>, history: Map<String, CardHistoryView>): Map<String, MatchDecision> {
        val names = history.mapValues { RoleWords.key(it.value.displayName) }.toMutableMap()
        input.newCards.forEach { names[it.tempId] = RoleWords.key(it.base.name.value) }
        val result = matches.toMutableMap()
        for (rev in input.revisions) {
            val old = names[rev.id] ?: continue
            val name = rev.baseUpdates?.name?.value?.let(RoleWords::key) ?: old
            if (name != old && (parse(name) != null || parse(old) != null)) invalid(rev.id)
            names[rev.id] = name
        }
        val present = input.newCards.map { it.tempId } + input.revisions.map { it.id }
        val edges = mutableMapOf<String, MutableSet<String>>()
        fun link(a: String,b: String) {
            edges.getOrPut(a) { mutableSetOf() }.add(b)
            edges.getOrPut(b) { mutableSetOf() }.add(a)
        }
        input.newCards.forEach { card -> card.linkedCards.forEach { link(card.tempId,it.id) } }
        input.revisions.forEach { rev -> rev.linkedCardAdds.forEach { link(rev.id,it.id) } }
        for (id in present) {
            val value = names[id] ?: continue
            val match = matches[id]
            val label = match?.linkedLabel?.takeIf { it.isNotBlank() }?.let(RoleWords::key) ?: value
            val parts = parse(value) ?: parse(label)
            if (parts == null) {
                if (match?.decision == "C" && parse(names[match.targetId].orEmpty()) != null) invalid(id)
                continue
            }
            val (actor, mask) = parts
            if (parse(label) != parts || value != label && value != actor) invalid(id)
            val explicit = edges[id].orEmpty()
            if (explicit.any { names[it] == mask || it == id }) invalid(id)
            val family = history[id]?.linkedCards.orEmpty().map { it.cardId }
            val candidates = (explicit + family).filter { names[it] == actor }.toMutableSet()
            if (match?.decision == "B") {
                val target = match.targetId ?: invalid(id)
                if (names[target] != actor) invalid(id)
                candidates.add(target)
            }
            val actors = candidates.map { ref ->
                val decision = matches[ref]
                if (decision?.decision == "B") invalid(ref)
                val target = if (decision?.decision == "C") decision.targetId ?: invalid(ref) else ref
                if (names[target] != actor) invalid(ref)
                target
            }.distinct()
            val main = actors.singleOrNull() ?: invalid(id)
            val relatives = history[main]?.linkedCards.orEmpty().filter { names[it.cardId] == label }.map { it.cardId }.distinct()
            if (match?.decision == "C") {
                if (names[match.targetId] != label || match.targetId !in relatives) invalid(id)
            } else if (id !in history && relatives.isNotEmpty()) {
                val same = relatives.singleOrNull() ?: invalid(id)
                result[id] = MatchDecision(id, "C", same, reason = "已确认本体的唯一同态关联")
            }
            for (ref in candidates + main + id) {
                if (edges[ref].orEmpty().any { names[it] == mask }) invalid(ref)
                val revision = input.revisions.firstOrNull { it.id == ref }
                if (revision?.mergeInto != null || revision?.baseUpdates?.addAliases.orEmpty().any { RoleWords.key(it.value) == mask }) invalid(ref)
                val fresh = input.newCards.firstOrNull { it.tempId == ref }
                if (RoleWords.key(fresh?.base?.alias?.value.orEmpty()) == mask || names[fresh?.voiceFrom] == mask) invalid(ref)
            }
            if (input.revisions.any { names[it.id] == mask && (it.mergeInto != null || it.baseUpdates?.name != null) }) invalid(id)
        }
        return result
    }

    fun verify(docs: Map<String, CardDocument>, history: Map<String,CardHistoryView>, edges: Collection<PlannedLink>,
        removed: Collection<Pair<String,String>>, constraints: Map<String,CardUserConstraint>) {
        fun name(id: String?) = RoleWords.key(docs[id]?.base?.name?.value ?: history[id]?.displayName.orEmpty())
        val byOfficial = history.values.associate { it.cardId to it.internalId }
        for ((id,doc) in docs) {
            val (actor, mask) = parse(doc.base.name.value) ?: continue
            val peers = history[id]?.linkedCards.orEmpty().mapNotNull { byOfficial[it.cardId] }.toMutableSet()
            edges.forEach { if (it.lowInternalId == id) peers += it.highInternalId else if (it.highInternalId == id) peers += it.lowInternalId }
            removed.forEach { (a,b) -> if (a == id) peers.remove(b) else if (b == id) peers.remove(a) }
            val main = peers.singleOrNull { name(it) == actor } ?: invalid(id)
            if (main == id || peers.any { name(it)==mask } || name(doc.voiceFrom) == mask ||
                main in constraints[id]?.cannotMergeWith.orEmpty() || id in constraints[main]?.cannotMergeWith.orEmpty()) invalid(id)
        }
    }
}
