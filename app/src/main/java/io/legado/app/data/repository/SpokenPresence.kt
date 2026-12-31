package io.legado.app.data.repository

import io.legado.app.data.entities.readaloud.*
import io.legado.app.domain.model.readaloud.cards.*
import io.legado.app.help.readaloud.cardfirst.CardSegmentMerger
import io.legado.app.help.readaloud.cardfirst.ChapterEvidence

/** Speech is an overlay owned by a script, never by the (possibly shared) card version. */
internal object SpokenPresence {
    fun derive(analysis: RaChapterAnalysisEntity, segments: List<RaSegmentEntity>): Map<String, ChapterPresence> =
        segments.filter { it.characterId != null }.sortedBy { it.sliceNoStart }.groupBy { requireNotNull(it.characterId) }
            .mapValues { (_, lines) ->
                val refs = lines.flatMap(CardSegmentMerger::sliceNos).distinct().map {
                    CardRef(analysis.bookKey, analysis.sourceKey, analysis.chapterIndex, analysis.contentHash, it, analysis.id, "script")
                }
                ChapterPresence("出场", "S3", refs, "本章已校验的台词归属")
            }

    fun overlay(analysis: RaChapterAnalysisEntity) = RaJsonCodec.decode<Map<String, ChapterPresence>>(analysis.presenceJson)

    fun project(version: RaCardVersionEntity, speaking: ChapterPresence?): RaCardVersionEntity {
        if (speaking == null) return version
        val doc = RaJsonCodec.decode<CardDocument>(version.cardDocumentJson)
        val combined = doc.chapterPresence + speaking
        return version.copy(cardDocumentJson = RaJsonCodec.encode(doc.copy(chapterPresence = combined)))
    }

    fun change(version: RaCardVersionEntity, speaking: ChapterPresence, original: RaCardChangeEntity?): RaCardChangeEntity? {
        if (original != null && original.op !in setOf("MENTION", "APPEAR")) return original
        val selected = ChapterEvidence.selected(RaJsonCodec.decode<CardDocument>(version.cardDocumentJson).chapterPresence + speaking)
        if (selected.source == "S1") return original
        return RaCardChangeEntity(id = "speech_${speaking.refs.first().ownerId}_${version.id}", bookKey = version.bookKey,
            internalCardId = version.internalCardId, chapterIndex = version.chapterIndex, op = "APPEAR",
            reason = ChapterEvidence.describe(selected), refsJson = RaJsonCodec.encode(selected.refs),
            requestKey = version.cardBuildId, createdAt = version.createdAt)
    }
}
