package io.legado.app.data.repository

import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaCardVersionEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.help.readaloud.cardfirst.CardHistoryView
import io.legado.app.help.readaloud.cardfirst.HistoryCardSelector
import io.legado.app.help.readaloud.cardfirst.HistoryRank
import io.legado.app.help.readaloud.cardfirst.HistoryWindowSettings
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Durable inputs, including rejected ranks: replacing an earlier chapter can change a previously empty slot. */
@Serializable
internal data class PublicationInputs(
    @SerialName("settings") val settings: HistoryWindowSettings,
    @SerialName("seed") val seed: Long,
    @SerialName("ranks") val ranks: List<HistoryRank>,
    @SerialName("selected") val selected: Set<String>,
    @SerialName("consumed") val consumed: Map<String, String>,
    @SerialName("edges") val edges: List<List<String>>,
) {
    fun without(ids: Set<String>) = copy(ranks = ranks.filterNot { it.id in ids }, selected = selected - ids,
        consumed = consumed - ids, edges = edges.filterNot { it.any(ids::contains) })

    fun valid(ids: Set<String>, chapter: Int): Boolean = with(settings) {
        coreChapters in 0..30 && passerbyChapters in 0..30 && coreMaxCards in 0..100 && passerbyMaxCards in 0..100 &&
            ranks.distinctBy { it.id }.size == ranks.size && ranks.all { it.id in ids && it.last in 0 until chapter } &&
            selected.all { it in consumed } && consumed.all { (id, hash) -> id in ids && hash.length == 64 } &&
            edges.all { it.size == 2 && it[0] != it[1] && it.all(ids::contains) }
    }

    companion object {
        val empty = PublicationInputs(HistoryWindowSettings(0, 0, 0, 0), 0, emptyList(), emptySet(), emptyMap(), emptyList())

        fun capture(settings: HistoryWindowSettings, seed: Long, ranks: List<HistoryRank>, selected: Set<String>,
            compared: Set<String>, corpus: Map<String, CardHistoryView>, links: List<Pair<String, String>>): PublicationInputs {
            val used = selected + compared
            val edges = links.filter { it.first in used && it.second in used }.map { listOf(it.first, it.second) }
            val borrowed = used.mapNotNull { id -> corpus.getValue(id).document.voiceFrom?.takeIf { it in corpus && it != id }
                ?.let { listOf(id, it) } }
            val consumed = (used + borrowed.map { it.last() }).sorted().associateWith {
                PublicationDelta.semantic(RaJsonCodec.encode(corpus.getValue(it).document))
            }
            return PublicationInputs(settings, seed, ranks, selected, consumed, edges + borrowed)
        }
    }
}

@Serializable
internal data class ReviewReason(
    @SerialName("chapter") val chapter: Int,
    @SerialName("id") val id: String,
    @SerialName("kind") val kind: String,
    @SerialName("before") val before: String,
    @SerialName("after") val after: String,
)

/** Compare two paths through one source's active prefix. Only the affected people are replayed.
 * Runs outside the publication mutex. The writer rechecks the ordered root snapshot inside Room. */
internal object PublicationReview {
    private data class State(val number: String, val doc: CardDocument, val last: Int) {
        val digest by lazy { PublicationDelta.semantic(RaJsonCodec.encode(doc)) }
        fun view(id: String) = CardHistoryView(id, number, doc.base.name.value, doc.base.roleType.value,
            doc.base.gender.value, doc.base.age.value, doc.base.aliases.map { it.value }, doc,
            lastAppearanceChapter = last, hasOpenDoubts = doc.doubts.isNotEmpty(), detailCount = doc.details.effectiveCount)
    }

    private fun MutableMap<String, State>.applyChapter(versions: List<RaCardVersionEntity>, spoken: Set<String>, index: Int) {
        for (version in versions) {
            val id = version.internalCardId
            val current = get(id)
            val child = RaJsonCodec.decode<CardDocument>(version.cardDocumentJson)
            val parent = version.priorDocumentJson.takeIf { it.isNotBlank() }?.let { RaJsonCodec.decode<CardDocument>(it) }
            val doc = if (current == null || parent == null || current.doc == parent) child
                else PublicationDelta.replay(current.doc, parent, child)
            val seen = id in spoken || child.chapterPresence.any { p -> p.refs.any { it.ownerId == version.cardBuildId } }
            put(id, State(version.cardId, doc, if (seen) index else current?.last ?: -1))
        }
    }

    suspend fun calculate(db: AppDatabase, book: String, chapter: Int, roots: List<RaChapterBuildEntity>,
        candidate: FrozenCards?, script: ScriptPublication?): List<RaChapterBuildEntity> {
        val live = roots.filter { it.state == "CARDS_READY" || it.state == "SCRIPT_READY" }
        val target = live.singleOrNull { it.chapterIndex == chapter }
        val versions = db.chapterCardDao.inSource(book, live.firstOrNull()?.sourceKey,
            db.characterCardDao.versionsOfBook(book)).groupBy { it.cardBuildId }
        val owners = db.chapterCardDao.originals(book).associateBy { it.cardBuildId }
        val analyses = db.raBuildDao.allAnalysesOf(book).associateBy { it.id }
        fun speakers(build: RaChapterBuildEntity) = build.analysisId?.let { SpokenPresence.overlay(analyses.getValue(it)).keys }.orEmpty()
        val retired = versions[target?.cardBuildId].orEmpty()
        val oldGraph = owners[target?.cardBuildId]?.graphJson ?: "{}"
        val newGraph = candidate?.graph ?: oldGraph
        val ends = PublicationDelta.changedEnds(oldGraph, newGraph)
        val ids = retired.mapTo(mutableSetOf()) { it.internalCardId }
        candidate?.plan?.cards?.mapTo(ids) { it.internalId }
        ids.addAll(ends)
        if (ids.isEmpty()) return emptyList()
        val before = mutableMapOf<String, State>()
        fun affected(root: RaChapterBuildEntity) = versions[root.cardBuildId].orEmpty().filter { it.internalCardId in ids }
        for (root in live.takeWhile { it.chapterIndex < chapter }) {
            before.applyChapter(affected(root), speakers(root), root.chapterIndex)
        }
        val after = before.toMutableMap()
        if (target != null) before.applyChapter(retired, speakers(target), chapter)
        val spoken = script?.segments.orEmpty().mapNotNullTo(hashSetOf()) { it.characterId }
        if (candidate == null) after.applyChapter(retired, spoken, chapter)
        else for (card in candidate.plan.cards) {
            val id = card.internalId
            val seen = id in spoken || card.document.chapterPresence.any { p -> p.refs.any { it.ownerId == candidate.row.cardBuildId } }
            after[id] = State(card.cardId, card.document, if (seen) chapter else after[id]?.last ?: -1)
        }
        candidate?.plan?.redirects?.forEach { after.remove(it.fromInternalId) }
        val updated = mutableListOf<RaChapterBuildEntity>()
        for (root in live.filter { it.chapterIndex > chapter }) {
            val changed = ids.filterTo(sortedSetOf()) { before[it]?.digest != after[it]?.digest || before[it]?.last != after[it]?.last }
            if (changed.isEmpty() && ends.isEmpty()) break
            val inputs = RaJsonCodec.decode<PublicationInputs>(owners.getValue(root.cardBuildId).dependenciesJson)
            val reasons = RaJsonCodec.decode<List<ReviewReason>>(root.reviewReasons).toMutableList()
            val count = reasons.size
            fun note(id: String, kind: String, old: String, new: String) {
                val reason = ReviewReason(chapter, id, kind, old, new)
                if (reason !in reasons) reasons.add(reason)
            }
            for (id in changed.intersect(inputs.consumed.keys)) {
                note(id, "人物快照", before[id]?.digest.orEmpty(), after[id]?.digest.orEmpty())
            }
            for (id in ends.intersect(inputs.consumed.keys)) {
                note(id, "关联依赖", PublicationDelta.semantic(oldGraph), PublicationDelta.semantic(newGraph))
            }
            val scope = inputs.settings
            val inRange = changed.filter { id -> maxOf(before[id]?.last ?: -1, after[id]?.last ?: -1) >=
                root.chapterIndex - maxOf(scope.coreChapters, scope.passerbyChapters) }
            if (inRange.isNotEmpty()) {
                val text = db.chapterCardDao.slices(book, root.cardBuildId).groupBy { it.paragraphIndex }.values
                    .joinToString("\n") { parts -> parts.joinToString("") { it.text } }
                val fixed = inputs.ranks.filterNot { it.id in changed }
                fun select(path: Map<String, State>): Set<String> {
                    val views = inRange.mapNotNull { path[it]?.view(it) }
                    val ranks = HistoryCardSelector.ranks(views, text, root.chapterIndex, scope)
                    return HistoryCardSelector.choose(fixed + ranks, scope, inputs.seed).toSet()
                }
                val prior = select(before)
                val next = select(after)
                if (prior != next) {
                    val cause = ((next - prior) + (prior - next)).firstOrNull { it in changed } ?: inRange.first()
                    note(cause, "候选窗口", PublicationDelta.semantic(RaJsonCodec.encode(prior.sorted())),
                        PublicationDelta.semantic(RaJsonCodec.encode(next.sorted())))
                }
            }
            if (reasons.size != count) updated.add(root.copy(reviewReasons = RaJsonCodec.encode(reasons)))
            val edits = affected(root)
            if (edits.isNotEmpty()) {
                val seen = speakers(root)
                before.applyChapter(edits, seen, root.chapterIndex)
                after.applyChapter(edits, seen, root.chapterIndex)
            }
        }
        return updated
    }
}
