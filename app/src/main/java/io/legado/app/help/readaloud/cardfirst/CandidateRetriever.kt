package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.NewCard
import io.legado.app.domain.gateway.GenericNameClassifier
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * 五通道本地召回（02 §4）：
 * 名称 / 关系势力 / 七项细节 / 综述轨迹 / 性别年龄；
 * 关联家族只占一个候选槽，代表卡附其他成员摘要，不做 union-find 合人。
 */
object CandidateRetriever {

    private const val FIELD_WEIGHT_TOTAL = 14.0
    private val FIELD_WEIGHTS = linkedMapOf(
        "identity" to 2.0,
        "faction" to 3.0,
        "ability" to 3.0,
        "appearance" to 3.0,
        "personality" to 1.0,
        "speech" to 1.0,
        "behavior" to 1.0,
    )

    suspend fun shouldSkip(card: NewCard, classifier: GenericNameClassifier): Boolean =
        card.base.roleType.value == "路人" &&
            classifier.isGeneric(card.base.name.value) &&
            card.details.effectiveCount < 2 &&
            card.doubts.isEmpty()

    suspend fun retrieve(
        tempCards: List<NewCard>,
        corpus: List<CardHistoryView>,
        links: List<Pair<String, String>>,
        excludedIds: Set<String>,
        limit: Int,
        genericNameClassifier: GenericNameClassifier,
    ): Map<String, CandidateGroup> {
        val genericNames = HashSet<String>()
        tempCards.forEach { card ->
            if (genericNameClassifier.isGeneric(card.base.name.value)) {
                genericNames += CardTextUtils.baseName(card.base.name.value)
            }
            card.base.alias?.value?.takeIf { it.isNotBlank() }?.let { alias ->
                if (genericNameClassifier.isGeneric(alias)) genericNames += CardTextUtils.baseName(alias)
            }
        }
        corpus.forEach { card ->
            if (genericNameClassifier.isGeneric(card.displayName)) {
                genericNames += CardTextUtils.baseName(card.displayName)
            }
            card.aliases.forEach { alias ->
                if (genericNameClassifier.isGeneric(alias)) genericNames += CardTextUtils.baseName(alias)
            }
        }
        return retrieveInternal(tempCards, corpus, links, excludedIds, limit, genericNames)
    }

    private fun retrieveInternal(
        tempCards: List<NewCard>,
        corpus: List<CardHistoryView>,
        links: List<Pair<String, String>>,
        excludedIds: Set<String>,
        limit: Int,
        genericNames: Set<String>,
    ): Map<String, CandidateGroup> {
        if (tempCards.isEmpty()) return emptyMap()
        val eligible = corpus.filter { it.internalId !in excludedIds }
        if (eligible.isEmpty()) {
            return tempCards.associate { card ->
                card.tempId to CandidateGroup(card.tempId, emptyList(), emptySet(), 0)
            }
        }
        val dsu = FamilyDsu(eligible.map { it.internalId })
        val eligibleIds = eligible.mapTo(HashSet()) { it.internalId }
        links.forEach { (left, right) ->
            if (left in eligibleIds && right in eligibleIds) dsu.union(left, right)
        }
        val components = LinkedHashMap<String, MutableList<CardHistoryView>>()
        eligible.forEach { view ->
            components.getOrPut(dsu.find(view.internalId)) { ArrayList() }.add(view)
        }
        val detailIndex = DetailIndex(corpus)
        val profileIndex = ProfileIndex(corpus)
        return tempCards.associate { card ->
            val scored = eligible.map { view -> view to score(card, view, detailIndex, profileIndex, genericNames) }
            val meaningfulMax = scored.maxOfOrNull { it.second.meaningful } ?: 0
            val byComponent = LinkedHashMap<String, Pair<CardHistoryView, Score>>()
            scored.forEach { (view, score) ->
                val root = dsu.find(view.internalId)
                val current = byComponent[root]
                if (current == null || betterCandidate(view, score, current.first, current.second)) {
                    byComponent[root] = view to score
                }
            }
            val chosen = byComponent.values.sortedWith(
                compareByDescending<Pair<CardHistoryView, Score>> { it.second.total }
                    .thenBy { cardNumberOf(it.first.cardId) },
            ).take(limit)
            val candidates = chosen.map { (representative, _) ->
                val members = components[dsu.find(representative.internalId)].orEmpty()
                    .filter { it.internalId != representative.internalId }
                    .map { PromptLinkedCard(it.cardId, it.displayName, it.document.summary.text) }
                representative.copy(linkedCards = (representative.linkedCards + members).distinctBy { it.cardId })
            }
            card.tempId to CandidateGroup(
                tempId = card.tempId,
                candidates = candidates,
                candidateIds = candidates.mapTo(LinkedHashSet()) { it.cardId },
                meaningfulMax = meaningfulMax,
            )
        }
    }

    private fun betterCandidate(
        view: CardHistoryView,
        score: Score,
        currentView: CardHistoryView,
        currentScore: Score,
    ): Boolean {
        if (score.total != currentScore.total) return score.total > currentScore.total
        return cardNumberOf(view.cardId) < cardNumberOf(currentView.cardId)
    }

    private fun cardNumberOf(cardId: String): Int =
        cardId.substringAfterLast('_').toIntOrNull() ?: Int.MAX_VALUE

    // ---------------- 五通道评分 ----------------

    private data class Score(
        val name: Int,
        val relations: Int,
        val details: Int,
        val profile: Int,
        val genderAge: Int,
    ) {
        val meaningful: Int get() = name + relations + details + profile
        val total: Int get() = meaningful + genderAge
    }

    private fun score(
        card: NewCard,
        view: CardHistoryView,
        detailIndex: DetailIndex,
        profileIndex: ProfileIndex,
        genericNames: Set<String>,
    ): Score = Score(
        name = nameScore(card, view, genericNames),
        relations = relationScore(card, view),
        details = detailIndex.score(card, view),
        profile = profileIndex.score(card, view),
        genderAge = (if (card.base.gender.value == view.gender) 4 else 0) +
            (if (card.base.age.value == view.ageBand) 4 else 0),
    )

    private fun nameScore(card: NewCard, view: CardHistoryView, genericNames: Set<String>): Int {
        val tempNames = buildList {
            add(CardTextUtils.baseName(card.base.name.value))
            card.base.alias?.value?.let { add(CardTextUtils.baseName(it)) }
        }.filter { it.isNotEmpty() }
        val cardNames = buildList {
            add(CardTextUtils.baseName(view.displayName))
            view.aliases.forEach { add(CardTextUtils.baseName(it)) }
        }.filter { it.isNotEmpty() }
        var best = 0
        tempNames.forEach { temp ->
            cardNames.forEach { history ->
                val generic = CardTextUtils.isGeneric(temp) || CardTextUtils.isGeneric(history) || temp in genericNames || history in genericNames
                if (!generic && temp == history) {
                    best = maxOf(best, 100)
                } else if (!generic && temp.length >= 2 && history.length >= 2 &&
                    (temp.contains(history) || history.contains(temp) || commonRun(temp, history) >= 2)
                ) {
                    best = maxOf(best, 40)
                } else if (!generic && temp.length >= 2 && history.length >= 2 &&
                    temp.first() == history.first()
                ) {
                    best = maxOf(best, 10)
                }
            }
        }
        return best
    }

    private fun commonRun(left: String, right: String): Int {
        var best = 0
        for (i in left.indices) {
            for (j in right.indices) {
                var k = 0
                while (i + k < left.length && j + k < right.length && left[i + k] == right[j + k]) k++
                if (k > best) best = k
            }
        }
        return best
    }

    private fun relationScore(card: NewCard, view: CardHistoryView): Int {
        val idKeys = card.relations.mapNotNull { relation ->
            relation.targetId?.let { "$it|${CardTextUtils.normalize(relation.relation)}" }
        }.toSet()
        val nameKeys = card.relations.map {
            "${CardTextUtils.baseName(it.targetName)}|${CardTextUtils.normalize(it.relation)}"
        }.toSet()
        val idHits = idKeys.count { it in view.relationIdKeys }
        val nameHits = nameKeys.count { it in view.relationNameKeys }
        var score = minOf(70, idHits * 35) + minOf(40, nameHits * 20)
        val tempFactions = card.details.faction
            .map { CardTextUtils.normalize(it.value) }
            .filter { it.isNotEmpty() }
            .toSet()
        if (tempFactions.any { it in view.factions }) score += 20
        return score
    }

    private class DetailIndex(corpus: List<CardHistoryView>) {
        private val df = HashMap<String, Int>()
        private val size = corpus.size

        init {
            corpus.forEach { view ->
                view.detailsByField.values.flatten().toSet().forEach { token ->
                    df[token] = (df[token] ?: 0) + 1
                }
            }
        }

        private fun idf(token: String): Double {
            val frequency = df[token] ?: 0
            return ln(1.0 + (size - frequency + 0.5) / (frequency + 0.5))
        }

        fun score(card: NewCard, view: CardHistoryView): Int {
            var weighted = 0.0
            FIELD_WEIGHTS.forEach { (field, weight) ->
                val tempTokens = card.details.fields()[field].orEmpty()
                    .map { CardTextUtils.normalize(it.value) }
                    .filter { it.isNotEmpty() }
                    .flatMap { CardTextUtils.cjkBigrams(it) }
                    .toSet()
                val historyTokens = view.detailsByField[field].orEmpty()
                if (tempTokens.isEmpty() || historyTokens.isEmpty()) return@forEach
                val intersection = tempTokens.intersect(historyTokens).sumOf { idf(it) }
                val union = tempTokens.union(historyTokens).sumOf { idf(it) }
                if (union > 0.0) weighted += weight * (intersection / union)
            }
            return ((weighted / FIELD_WEIGHT_TOTAL) * 60.0).roundToInt().coerceIn(0, 60)
        }
    }

    private class ProfileIndex(private val corpus: List<CardHistoryView>) {
        private val documents = corpus.map { CardTextUtils.cjkTokens(it.profileText) }
        private val averageLength = documents.map { it.size }.average().takeIf { it > 0.0 } ?: 1.0
        private val df = HashMap<String, Int>()
        private val size = corpus.size

        init {
            documents.forEach { tokens ->
                tokens.toSet().forEach { token -> df[token] = (df[token] ?: 0) + 1 }
            }
        }

        fun score(card: NewCard, view: CardHistoryView): Int {
            val query = CardTextUtils.cjkTokens(card.summary.text + " " + card.event.text)
                .distinct()
            if (query.isEmpty()) return 0
            val index = corpus.indexOf(view).takeIf { it >= 0 } ?: return 0
            val tokens = documents[index]
            if (tokens.isEmpty()) return 0
            val termFrequency = HashMap<String, Int>()
            tokens.forEach { termFrequency[it] = (termFrequency[it] ?: 0) + 1 }
            val k1 = 1.2
            val b = 0.75
            var sum = 0.0
            query.forEach { token ->
                val tf = termFrequency[token] ?: return@forEach
                val frequency = df[token] ?: 0
                val idf = ln(1.0 + (size - frequency + 0.5) / (frequency + 0.5))
                val denominator = tf + k1 * (1 - b + b * tokens.size / averageLength)
                sum += idf * (tf * (k1 + 1)) / denominator
            }
            return (30.0 * sum / (sum + 1.0)).roundToInt().coerceIn(0, 30)
        }
    }

    /** 只用于候选槽分配的连通家族，不参与身份裁决。 */
    private class FamilyDsu(ids: Collection<String>) {
        private val parent = HashMap<String, String>()

        init {
            ids.forEach { parent[it] = it }
        }

        fun find(id: String): String {
            var cursor = id
            while (parent[cursor] != cursor) {
                val next = parent[cursor] ?: return cursor
                parent[cursor] = parent[next] ?: next
                cursor = next
            }
            return cursor
        }

        fun union(left: String, right: String) {
            val a = find(left)
            val b = find(right)
            if (a == b) return
            if (a < b) parent[b] = a else parent[a] = b
        }
    }
}
