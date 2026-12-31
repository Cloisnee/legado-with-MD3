package io.legado.app.data.repository

import io.legado.app.help.readaloud.cardfirst.ChapterSlicer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class BookLedger(
    @SerialName("key") val key: String,
    @SerialName("root") val root: String,
    @SerialName("components") val components: Map<String,String>,
    @SerialName("chapters") val chapters: List<ChapterLedger>,
)

@Serializable
data class ChapterLedger(
    @SerialName("source") val source: String,
    @SerialName("index") val index: Int,
    @SerialName("publication") val publication: String,
    @SerialName("cards") val cards: String,
    @SerialName("script") val script: String?,
    @SerialName("expectedN") val expectedN: Int,
    @SerialName("segments") val segments: Int,
    @SerialName("digest") val digest: String,
)

/** Top level lists are unordered Room relations. Nested arrays, especially original evidence, retain their order. */
private fun canonical(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.toSortedMap().mapValues { canonical(it.value) })
    is JsonArray -> JsonArray(element.map(::canonical))
    else -> element
}

internal fun ExportBookV8.ledger(): BookLedger {
    val hash = PublicationProof("asset-root-8")
    val fields = RaJsonCodec.json.encodeToJsonElement(this).jsonObject.toSortedMap()
    val components = fields.mapValues { (key, value) ->
        val proof = PublicationProof(key)
        if (value is JsonArray) {
            proof.add(value.size)
            value.map { canonical(it).toString() }.sorted().forEach { proof.add(it) }
        } else proof.add(canonical(value).toString())
        proof.finish().also { hash.add(key, it) }
    }
    val origins = originals.associateBy { it.cardBuildId }
    val scripts = analyses.associateBy { it.id }
    val rows = segments.groupingBy { it.analysisId }.eachCount()
    val chapters = builds.sortedWith(compareBy({ it.sourceKey }, { it.chapterIndex })).map { root ->
        val cards = origins[root.cardBuildId]
        val script = scripts[root.analysisId]
        val proof = PublicationProof("chapter")
        proof.add(bookKey,root.sourceKey,root.chapterIndex,root.contentHash,root.publicationId,root.reviewReasons,root.state,
            root.cardBuildId,root.analysisId,cards?.cardIdsJson,cards?.tempMapJson,cards?.expectedN,cards?.sliceDigest,cards?.dependenciesJson,cards?.graphJson,
            script?.sliceDigest,script?.scriptDigest,script?.presenceJson)
        ChapterLedger(root.sourceKey,root.chapterIndex,root.publicationId,root.cardBuildId,root.analysisId,
            cards?.expectedN ?: -1,rows[root.analysisId] ?: 0,proof.finish())
    }
    return BookLedger(bookKey, hash.finish(), components, chapters)
}

internal fun BookLedger.requireMatches(actual: BookLedger) {
    require(key == actual.key) { "书键不同" }
    require(chapters.size == actual.chapters.size) { "$key：发布章数不符" }
    chapters.zip(actual.chapters).forEach { (a,b) -> require(a == b) { "$key 第${a.index+1}章：发布凭据不符" } }
    val differences = (components.keys + actual.components.keys).filter { components[it] != actual.components[it] }
    require(differences.isEmpty() && root == actual.root) { "$key：账本不符 ${differences.joinToString()}" }
}

/** Verify the independent publication-time evidence BEFORE portable projection and again after reading back. */
internal fun ExportBookV8.checkCoverage() {
    val owners = originals.associateBy { it.cardBuildId }
    val scripts = analyses.associateBy { it.id }
    val cuts = slices.groupBy { it.analysisId }
    val rows = segments.groupBy { it.analysisId }
    val perf = directionPlans.filter { it.module == "LINE_PERFORMANCE" }.associateBy { it.analysisId }
    val lines = directionLines.groupBy { it.planId }
    val byChapter = chapterCards.associateBy { it.sourceKey to it.chapterIndex }
    val versions = cardVersions.groupBy { it.cardBuildId }
    val active = builds.mapTo(hashSetOf()) { it.cardBuildId }
    require(owners.size == originals.size && scripts.size == analyses.size && owners.keys.intersect(scripts.keys).isEmpty()) { "原件 ID 冲突" }
    require(cuts.keys.all { it in owners || it in scripts }) { "孤立切片" }
    require(byChapter.size == chapterCards.size && byChapter.size == builds.size && builds.map { it.publicationId }.distinct().size == builds.size) { "就绪指针与名册不匹配" }
    fun original(id: String, chapter: Int, hash: String, count: Int, splitter: String, digest: String, empty: String) =
        PublicationProof.read(cuts[id].orEmpty()).also { input ->
            require(hash.isNotBlank() && splitter == ChapterSlicer.VERSION && count == input.size &&
                empty == (if (count == 0) PublicationProof.EMPTY else "") && PublicationProof.original(input) == digest &&
                cuts[id].orEmpty().all { it.bookKey == bookKey && it.chapterIndex == chapter && it.contentHash == hash &&
                    it.splitterVersion == splitter && it.publishGen == id.substringAfter('_') }) { "第${chapter+1}章：原片、空因或代次不符" }
        }
    val cardIds = cards.mapTo(hashSetOf()) { it.internalId }
    for (o in originals) {
        require(o.bookKey == bookKey && o.cardBuildId.startsWith("cards_") && o.sourceKey.isNotBlank()) { "建卡来源无效" }
        original(o.cardBuildId,o.chapterIndex,o.contentHash,o.expectedN,o.splitterVersion,o.sliceDigest,o.emptyReason)
        val dependencies = RaJsonCodec.decode<PublicationInputs>(o.dependenciesJson)
        require(dependencies.valid(cardIds, o.chapterIndex)) { "第${o.chapterIndex+1}章：历史窗凭据无效" }
        val graph = RaJsonCodec.decode<Map<String, List<List<String>>>>(o.graphJson)
        require(graph.all { (kind, edges) -> kind in setOf("links", "removed", "redirects") && edges.all { pair ->
            pair.size == 2 && pair[0] != pair[1] && pair.all(cardIds::contains)
        } }) { "第${o.chapterIndex+1}章：原件关系边非法" }
        val roster = RaJsonCodec.decode<List<String>>(o.cardIdsJson)
        val keys = versions[o.cardBuildId].orEmpty().mapTo(hashSetOf()) { it.internalCardId }
        require(roster.distinct() == roster && roster.all { it in cardIds && it in keys }) { "第${o.chapterIndex+1}章：原始名册缺版本" }
    }
    for (v in cardVersions) require(owners[v.cardBuildId]?.chapterIndex == v.chapterIndex && v.isCurrent == (v.cardBuildId in active)) { "第${v.chapterIndex+1}章：版本归属错误" }
    for (a in analyses) {
        val o = requireNotNull(owners[a.cardBuildId]) { "剧本缺建卡原件" }
        require(a.id.startsWith("script_") && a.status == "RESOLVED" && a.batchId == o.cardBuildId && a.chapterIndex == o.chapterIndex &&
            a.contentHash == o.contentHash && a.sliceDigest == o.sliceDigest && a.sourceKey.isNotBlank()) { "第${a.chapterIndex+1}章：剧本错版" }
        val input = original(a.id,a.chapterIndex,a.contentHash,a.expectedN,a.splitterVersion,a.sliceDigest,a.emptyReason)
        val plan = perf[a.id]
        require(plan?.id == "line_${a.id}" && plan.status == "READY") { "第${a.chapterIndex+1}章：缺演绎计划" }
        val script = rows[a.id].orEmpty()
        val digest = PublicationProof.script(a.id,input,script,lines[requireNotNull(plan).id].orEmpty())
        require(a.scriptDigest == digest && SpokenPresence.overlay(a) == SpokenPresence.derive(a,script)) { "第${a.chapterIndex+1}章：台词归属或演绎不符" }
    }
    for (b in builds) {
        require(RaJsonCodec.decode<List<ReviewReason>>(b.reviewReasons).all { reason ->
            reason.chapter in 0 until b.chapterIndex && reason.id in cardIds && reason.kind in setOf("人物快照", "关联依赖", "候选窗口")
        }) { "第${b.chapterIndex+1}章：待复核原因无效" }
        val c = requireNotNull(byChapter[b.sourceKey to b.chapterIndex]) { "第${b.chapterIndex+1}章缺名册" }
        val o = requireNotNull(owners[b.cardBuildId]) { "第${b.chapterIndex+1}章缺卡原件" }
        require(b.publicationId.isNotBlank() && b.cardBuildId == c.cardBuildId && b.chapterIndex == o.chapterIndex &&
            b.contentHash == c.contentHash && c.contentHash == o.contentHash && c.status == "CARDS_READY" && c.tempMapJson == o.tempMapJson) { "第${b.chapterIndex+1}章：名册与发布不符" }
        val ids = RaJsonCodec.decode<List<String>>(c.cardIdsJson)
        val eligible = versions[c.cardBuildId].orEmpty().mapTo(hashSetOf()) { it.internalCardId }
        require(ids.distinct() == ids && ids.all { it in eligible } && ids.containsAll(RaJsonCodec.decode<List<String>>(o.cardIdsJson))) { "名册版本不完整" }
        require(when (b.state) {
            "CARDS_READY" -> b.analysisId == null
            "SCRIPT_READY" -> scripts[b.analysisId]?.let { it.cardBuildId == o.cardBuildId && ids.containsAll(SpokenPresence.overlay(it).keys) } == true
            else -> false
        }) { "第${b.chapterIndex+1}章：就绪状态与内容不符" }
    }
}
