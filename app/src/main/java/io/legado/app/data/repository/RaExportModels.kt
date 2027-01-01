package io.legado.app.data.repository

import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.data.entities.readaloud.RaCardChangeEntity
import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.data.entities.readaloud.RaCardLinkEntity
import io.legado.app.data.entities.readaloud.RaCardRedirectEntity
import io.legado.app.data.entities.readaloud.RaCardVersionEntity
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaChapterCardsEntity
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity
import io.legado.app.data.entities.readaloud.RaUserOverrideEntity
import io.legado.app.data.entities.readaloud.RaBookVisualStyleEntity
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import io.legado.app.domain.model.readaloud.cards.*
import io.legado.app.help.readaloud.cardfirst.ChapterEvidence
import org.json.JSONArray
import org.json.JSONObject

/** ZIP v8：清单只含结构化分析和相对路径，媒体逐文件流式传输。 */
@Serializable
data class ExportPackageV8(
    @kotlinx.serialization.Required @SerialName("format") val format: String = "ra-book-assets-zip",
    @kotlinx.serialization.Required @SerialName("schemaVersion") val schemaVersion: Int = 8,
    @SerialName("exportedAt") val exportedAt: Long = System.currentTimeMillis(),
    @kotlinx.serialization.Required @SerialName("books") val books: List<ExportBookV8> = emptyList(),
    @kotlinx.serialization.Required @SerialName("ledger") val ledger: List<BookLedger> = books.map { it.ledger() },
)

@Serializable
data class ExportBookV8(
    @SerialName("bookKey") val bookKey: String,
    @SerialName("cardNumberHighWaterMark") val cardNumberHighWaterMark: Int = 0,
    @SerialName("identities") val identities: List<RaBookIdentityEntity> = emptyList(),
    @SerialName("cards") val cards: List<RaCardEntity> = emptyList(),
    @SerialName("cardVersions") val cardVersions: List<RaCardVersionEntity> = emptyList(),
    @SerialName("chapterCards") val chapterCards: List<RaChapterCardsEntity> = emptyList(),
    @SerialName("cardLinks") val cardLinks: List<RaCardLinkEntity> = emptyList(),
    @SerialName("cardRedirects") val cardRedirects: List<RaCardRedirectEntity> = emptyList(),
    @SerialName("cardVoices") val cardVoices: List<RaCardVoiceEntity> = emptyList(),
    @SerialName("cardChanges") val cardChanges: List<RaCardChangeEntity> = emptyList(),
    @SerialName("builds") val builds: List<RaChapterBuildEntity> = emptyList(),
    @SerialName("analyses") val analyses: List<io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity> = emptyList(),
    @SerialName("slices") val slices: List<RaChapterSliceEntity> = emptyList(),
    @SerialName("segments") val segments: List<RaSegmentEntity> = emptyList(),
    @SerialName("directionPlans") val directionPlans: List<RaDirectionPlanEntity> = emptyList(),
    @SerialName("directionAudio") val directionAudio: List<io.legado.app.data.entities.readaloud.RaDirectionAudioEntity> = emptyList(),
    @SerialName("directionLines") val directionLines: List<RaDirectionLineEntity> = emptyList(),
    @SerialName("segmentOverrides") val segmentOverrides: List<RaSegmentOverrideEntity> = emptyList(),
    @SerialName("userOverrides") val userOverrides: List<RaUserOverrideEntity> = emptyList(),
    @SerialName("visualStyles") val visualStyles: List<RaBookVisualStyleEntity> = emptyList(),
    @SerialName("storyboardShots") val storyboardShots: List<RaStoryboardShotEntity> = emptyList(),
    @SerialName("visualAssets") val visualAssets: List<RaVisualAssetEntity> = emptyList(),
    @kotlinx.serialization.Required @SerialName("originals") val originals: List<io.legado.app.data.entities.readaloud.RaCardPublicationEntity> = emptyList(),
    @kotlinx.serialization.Required @SerialName("mediaBytes") val mediaBytes: Map<String,Long> = emptyMap(),
    @kotlinx.serialization.Required @SerialName("mediaSha256") val mediaSha256: Map<String, String> = emptyMap(),
) {
    /** 全批拒绝：每一行归属、唯一键、文档与引用必须闭合，之后才允许替换数据。 */
    fun validateForImport(): String? = runCatching { validateContent() }.getOrElse {
        "文档或引用格式非法：${it.message.orEmpty()}"
    }

    internal fun checkRuntime() {
        validateContent(portable = false)?.let { error("资产关系未闭合：$it") }
    }

    private fun validateContent(portable: Boolean = true): String? {
        if (!BookMedia.validBook(bookKey)) return "bookKey 非法"
        checkCoverage()
        val ids = cards.map { it.internalId }.toSet()
        val cardMap = cards.associateBy { it.internalId }
        if (cardNumberHighWaterMark < 0 || cardNumberHighWaterMark == Int.MAX_VALUE) return "编号水位非法"
        if (ids.size != cards.size || ids.any { !it.matches(Regex("[A-Za-z0-9_-]{1,180}")) }) return "内部ID重复或为空"
        if (cards.map { it.cardId }.toSet().size != cards.size || cards.any { !CardIds.isOfficial(it.cardId) || it.cardNumber <= 0 || it.cardId != CardIds.official(it.cardNumber) }) return "正式编号非法或重复"
        if ((identities.map { it.bookKey } + cards.map { it.bookKey } + cardVersions.map { it.bookKey } +
            chapterCards.map { it.bookKey } + cardLinks.map { it.bookKey } + cardRedirects.map { it.bookKey } +
            cardVoices.map { it.bookKey } + cardChanges.map { it.bookKey } + builds.map { it.bookKey } +
            analyses.map { it.bookKey } + slices.map { it.bookKey } + segments.map { it.bookKey } +
            directionPlans.map { it.bookKey } + segmentOverrides.map { it.bookKey } + userOverrides.map { it.bookKey }).any { it != bookKey }) return "资产行跨书"
        if (visualStyles.any { it.bookKey != bookKey } || storyboardShots.any { it.bookKey != bookKey } ||
            visualAssets.any { it.bookKey != bookKey }) return "视听资产跨书"
        val keys = listOf(visualStyles.map { it.id }, storyboardShots.map { it.id }, visualAssets.map { it.id },
            visualStyles.map { "${it.source}|${it.effectiveChapter}" }, storyboardShots.map { "${it.planId}|${it.shotNo}" },
            visualAssets.map { "${it.internalCardId}|${it.appearanceVersion}|${it.emotionBucket}" },
            identities.map { it.bookUrl },cardVersions.map { it.id },chapterCards.map { it.id },
            cardLinks.map { it.id },cardRedirects.map { it.fromCardId },cardVoices.map { it.internalCardId },
            cardChanges.map { it.id },analyses.map { it.id },segments.map { it.id },directionPlans.map { it.id },
            builds.map { "${it.sourceKey}|${it.chapterIndex}" },
            chapterCards.map { "${it.sourceKey}|${it.chapterIndex}|${it.contentHash}" },
            cardVersions.map { "${it.internalCardId}|${it.chapterIndex}|${it.cardBuildId}" },
            cardLinks.map { "${it.lowCardId}|${it.highCardId}" },
            directionPlans.map { "${it.analysisId}|${it.module}" },
            directionLines.map { "${it.planId}|${it.segmentId}" }, directionAudio.map { "${it.planId}|${it.idx}" },
            segmentOverrides.map { RaJsonCodec.encode(it.copy(characterId=null,narrator=false,createdAt=0,updatedAt=0)) },
            userOverrides.map { "${it.subjectKey}|${it.fieldKey}" }, slices.map { "${it.analysisId}|${it.sliceNo}" })
        if (keys.any { it.size != it.toSet().size }) return "资产唯一键重复"
        if (cardVersions.any { it.internalCardId !in ids || cardMap[it.internalCardId]?.cardId != it.cardId }) return "版本引用悬空"
        if (cardLinks.any { it.lowCardId !in ids || it.highCardId !in ids || it.lowCardId >= it.highCardId }) return "关联边悬空或自指"
        if (cardVoices.any { it.internalCardId !in ids || it.voiceFromCardId != null && it.voiceFromCardId !in ids ||
            it.voiceMode !in setOf("pool", "design_local", "design_cloud") ||
            (portable || it.voiceMode != "design_cloud") && it.cloudVoiceId.isNotEmpty() ||
            it.voiceMode == "design_cloud" && (portable || it.cloudVoiceId.isBlank()) ||
            it.voiceMode == "design_local" && (!io.legado.app.help.readaloud.voice.VoiceRefAudioProcessor.matches(bookKey,it.localRefPath) || it.refTranscript.isBlank()) } || cardChanges.any { it.internalCardId !in ids }) return "声线或变更引用悬空"
        if (cardRedirects.any { it.fromCardId !in ids || it.toCardId !in ids }) return "重定向引用悬空"
        val planIds = directionPlans.map { it.id }.toSet()
        val plans = directionPlans.associateBy { it.id }
        val assets = visualAssets.associateBy { it.id }
        fun badPath(path: String) = path.isNotEmpty() && (!path.startsWith("data/visual/$bookKey/") || ".." in path.split('/'))
        if (visualStyles.any {
            it.source == "user" && it.effectiveChapter != -1 || it.source == "ai" && (it.effectiveChapter < 0 || it.locked) ||
                it.source !in setOf("user", "ai") || it.aspectMode !in setOf("", "auto", "9:16", "16:9")
        }) return "画风时间轴非法"
        if (storyboardShots.any { shot ->
            val plan = plans[shot.planId]
            plan?.analysisId != shot.analysisId || plan.chapterIndex != shot.chapterIndex || plan.module != "PLAYBACK_BASE" ||
                badPath(shot.imagePath) || RaJsonCodec.decode<List<String>>(shot.presentCardIdsJson).any { it !in ids }
        }) return "分镜引用非法"
        if (visualAssets.any { row ->
            val parent = assets[row.referenceAssetId]
            when (row.kind) {
                "portrait_base" -> row.referenceAssetId != null || row.appearanceVersion != 0
                "portrait_appearance" -> parent?.kind != "portrait_base" || row.appearanceVersion <= 0
                "portrait_emotion" -> parent == null || parent.appearanceVersion != row.appearanceVersion
                else -> true
            } || parent != null && parent.source != "user" && parent.effectiveChapter > row.effectiveChapter ||
                row.internalCardId !in ids || badPath(row.filePath) || row.effectiveChapter < 0 ||
                row.referenceAssetId?.let { ref -> ref == row.id || assets[ref]?.internalCardId != row.internalCardId ||
                    (assets[ref]?.kind != "portrait_base" && !(row.kind == "portrait_emotion" &&
                        assets[ref]?.kind == "portrait_appearance" && assets[ref]?.appearanceVersion == row.appearanceVersion)) } == true
        }) return "外观资产引用非法"
        val segmentIds = segments.map { it.id }.toSet()
        val analysisMap = analyses.associateBy { it.id }
        if (segments.any { it.characterId != null && it.characterId !in ids || it.analysisId !in analysisMap }) return "台词引用悬空"
        if (slices.any { it.sliceNo <= 0 || it.start < 0 || it.end < it.start }) return "切片坐标非法"
        if (directionPlans.any { it.analysisId !in analysisMap } || directionLines.any { it.planId !in planIds || it.segmentId !in segmentIds }) return "演绎引用悬空"
        if (directionAudio.any { it.planId !in planIds }) return "声景引用悬空"
        if (segmentOverrides.any { it.characterId != null && it.characterId !in ids } || userOverrides.any { it.subjectKey !in ids }) return "手动覆盖引用悬空"
        if (builds.any { it.state == "SCRIPT_READY" && it.analysisId !in analysisMap }) return "就绪剧本缺少分析行"
        fun jsonIds(json: String): List<String> = JSONArray(json).let { a -> (0 until a.length()).map { a.getString(it) } }
        chapterCards.forEach { chapter ->
            if (jsonIds(chapter.cardIdsJson).any { it !in ids }) return "当章名册悬空"
            val mapping = JSONObject(chapter.tempMapJson)
            mapping.keys().forEach { key ->
                if (!CardIds.isTemporary(key)) return "临时号映射非法"
                val row = mapping.getJSONObject(key)
                if (row.getString("internalId") !in ids) return "临时号映射悬空"
            }
        }
        if (segments.any { analysisMap[it.analysisId]?.chapterIndex != it.chapterIndex } ||
            directionPlans.any { analysisMap[it.analysisId]?.chapterIndex != it.chapterIndex } ||
            builds.any { it.state == "SCRIPT_READY" && (analysisMap[it.analysisId]?.chapterIndex != it.chapterIndex ||
                analysisMap[it.analysisId]?.contentHash != it.contentHash) }) return "分析时点或正文不符"
        val segmentMap = segments.associateBy { it.id }
        if (directionLines.any { segmentMap[it.segmentId]?.analysisId != plans[it.planId]?.analysisId }) return "演绎引用错版"
        val origins = originals.associateBy { it.cardBuildId }
        val sourceSlices = slices.associateBy { it.analysisId to it.sliceNo }
        fun valid(ref: CardRef): Boolean {
            if (ref.bookKey != bookKey || ref.sliceNo <= 0 || ref.contentHash.isBlank()) return false
            val matched = when (ref.ownerKind) {
                "cards" -> origins[ref.ownerId]?.let { it.sourceKey == ref.sourceKey && it.chapterIndex == ref.chapterIndex && it.contentHash == ref.contentHash }
                "script" -> analysisMap[ref.ownerId]?.let { it.sourceKey == ref.sourceKey && it.chapterIndex == ref.chapterIndex && it.contentHash == ref.contentHash }
                else -> false
            }
            return matched == true && sourceSlices[ref.ownerId to ref.sliceNo]?.let { s -> s.contentHash == ref.contentHash &&
                s.chapterIndex == ref.chapterIndex && s.text.isNotBlank() && s.end > s.start } == true
        }
        val batchChanges = cardChanges.filter { it.source == "ai" && it.requestKey.isNotBlank() }
            .groupBy { Triple(it.requestKey, it.chapterIndex, it.internalCardId) }
        if (cardChanges.any { change ->
            for (json in listOf(change.beforeJson,change.afterJson)) {
                val obj = runCatching { JSONObject(json) }.getOrNull() ?: return "第${change.chapterIndex+1}章 ${change.op} 快照不是对象"
                if (change.op in setOf("ALIAS_ADD", "ALIAS_RENAME", "ALIAS_REMOVE")) {
                    val array = obj.optJSONArray("aliases") ?: return "别名快照缺少 aliases"
                    if ((0 until array.length()).any { array.get(it) !is String }) return "别名快照格式非法"
                }
            }
            val refs = RaJsonCodec.decode<List<io.legado.app.domain.model.readaloud.cards.CardRef>>(change.refsJson)
            val presenceOp = change.op in setOf("APPEAR", "MENTION")
            if (refs.any { !valid(it) }) return@any true
            if (!presenceOp) return@any false
            if (change.source != "ai" || change.reason.isBlank() || change.requestKey.isBlank()) return@any true
            val kind = if (change.op == "APPEAR") "出场" else "提及"
            val row = origins[change.requestKey]?.takeIf { it.chapterIndex == change.chapterIndex } ?: return@any true
            val version = cardVersions.singleOrNull { it.cardBuildId == row.cardBuildId && it.internalCardId == change.internalCardId &&
                it.chapterIndex == row.chapterIndex } ?: return@any true
            val document = runCatching { RaJsonCodec.decode<CardDocument>(version.cardDocumentJson) }.getOrNull()
                ?: return@any true
            if (document.chapterPresence.isEmpty()) return@any true
            val selected = ChapterEvidence.selected(document.chapterPresence)
            if (selected.kind != kind || ChapterEvidence.describe(selected) != change.reason) return@any true
            if (refs.isEmpty()) return@any selected.source != "S1" || selected.refs.isNotEmpty() ||
                !ChapterEvidence.specific(selected.reason)
            if (refs.any { it.bookKey != bookKey || it.sourceKey != row.sourceKey || it.chapterIndex != row.chapterIndex ||
                    it.contentHash != row.contentHash }) return@any true
            selected.refs.distinct() != refs.distinct()
        }) return "变更引用非法"
        if (userOverrides.any { (it.fieldKey.startsWith("different") || it.fieldKey.startsWith("cannot") || it.fieldKey=="voiceFrom") &&
            !it.deleted && it.value.isNotBlank() && it.value !in ids && cards.none { c -> c.cardId == it.value } }) return "手工关系悬空"
        // A manual roster attachment does not publish a new head. Several sources can also
        // have live versions of the same person at the same chapter. Never guess by max(index).
        val liveByPerson = cardVersions.filter { it.isCurrent }.groupBy { it.internalCardId to it.chapterIndex }
        fun validateDocument(json: String, ownerId: String, ownerVersion: RaCardVersionEntity?): Boolean {
            val d = RaJsonCodec.decode<CardDocument>(json)
            if (d.base.name.value.isBlank() || d.base.roleType.value !in setOf("核心", "路人", "特殊") ||
                d.base.gender.value !in setOf("男", "女") || d.base.age.value !in setOf("幼年", "少年", "青年", "中年", "老年")) return false
            if (d.voiceFrom != null && d.voiceFrom !in ids || d.relations.any { it.targetId != null && it.targetId !in ids }) return false
            val refs = listOf(d.base.name, d.base.roleType, d.base.gender, d.base.age, d.base.bodyForm).flatMap { it.refs } +
                d.base.aliases.flatMap { it.refs } + d.details.fields().values.flatten().flatMap { it.refs } +
                d.relations.flatMap { it.refs } + d.events.flatMap { it.refs } + d.doubts.flatMap { it.refs } + d.summary.refs
            val version = ownerVersion ?: if (d.chapterPresence.isEmpty()) null else {
                val chapter = cardMap.getValue(ownerId).currentChapter
                liveByPerson[ownerId to chapter].orEmpty().firstOrNull { candidate ->
                    RaJsonCodec.decode<CardDocument>(candidate.cardDocumentJson).chapterPresence == d.chapterPresence
                } ?: return false
            }
            val chapterRow = version?.let { origins[it.cardBuildId] }
            val ownPresence = d.chapterPresence.all { p ->
                if (p.kind !in setOf("出场", "提及") || p.reason.isBlank() || p.source !in setOf("S1", "S3")) return@all false
                val row = chapterRow ?: return@all false
                if (p.source == "S3") return@all false
                if (p.source == "S1" && p.refs.isEmpty()) {
                    if (!ChapterEvidence.specific(p.reason)) return@all false
                    // One change per person and batch. CREATE/MERGE/UPDATE take precedence, then
                    // the selected APPEAR/MENTION (checked against the version above, not every secondary reason).
                    val change = batchChanges[Triple(row.cardBuildId, row.chapterIndex, ownerId)]?.singleOrNull()
                    return@all change?.op in setOf("CREATE", "MERGE", "UPDATE", "APPEAR", "MENTION")
                }
                p.refs.isNotEmpty() && p.refs.all(::valid) && p.refs.all { ref -> ref.ownerId == row.cardBuildId && ref.sourceKey == row.sourceKey &&
                    ref.chapterIndex == row.chapterIndex && ref.contentHash == row.contentHash }
            }
            return refs.all(::valid) && ownPresence
        }
        for (card in cards) if (!validateDocument(card.cardDocumentJson, card.internalId, null))
            return "人物卡文档/引用非法：${card.cardId} · 当前档案（第${card.currentChapter + 1}章）"
        for (v in cardVersions) if (!validateDocument(v.cardDocumentJson, v.internalCardId, v))
            return "人物卡文档/引用非法：${v.cardId} · 第${v.chapterIndex + 1}章 · ${v.cardBuildId.takeLast(8)}"
        fun hasCycle(edges:Map<String,String>):Boolean = edges.keys.any { start ->
            val seen=HashSet<String>();var cursor=start
            while (seen.add(cursor)) cursor=edges[cursor] ?: return@any false
            true
        }
        if (hasCycle(cardRedirects.associate { it.fromCardId to it.toCardId })) return "重定向环"
        if (hasCycle(cardVoices.mapNotNull { v -> v.voiceFromCardId?.let { v.internalCardId to it } }.toMap()) ||
            hasCycle(cards.mapNotNull { c -> RaJsonCodec.decode<CardDocument>(c.cardDocumentJson).voiceFrom?.let { c.internalId to it } }.toMap())) return "借声环"
        return null
    }
}
