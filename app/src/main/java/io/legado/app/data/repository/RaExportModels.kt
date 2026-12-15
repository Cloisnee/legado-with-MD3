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
import org.json.JSONArray
import org.json.JSONObject

/**
 * 新装口径资产包 v6：`@Serializable` + 显式 `@SerialName`，零 Gson 反射。
 * 只含书身份/人物卡与版本/当章名册/关联/重定向/声线/切片剧本/手动覆盖/寸照，
 * 不含 API Key、原著全文、音频缓存与在途票据。旧 v5 明确拒绝提示重建。
 */
@Serializable
data class ExportPackageV6(
    @SerialName("format") val format: String = "ra-book-assets",
    @SerialName("schemaVersion") val schemaVersion: Int = 6,
    @SerialName("exportedAt") val exportedAt: Long = System.currentTimeMillis(),
    @SerialName("books") val books: List<ExportBookV6> = emptyList(),
)

@Serializable
data class ExportBookV6(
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
    @SerialName("directionScenes") val directionScenes: List<io.legado.app.data.entities.readaloud.RaDirectionSceneEntity> = emptyList(),
    @SerialName("scenes") val scenes: List<io.legado.app.data.entities.readaloud.RaSceneEntity> = emptyList(),
    @SerialName("directionLines") val directionLines: List<RaDirectionLineEntity> = emptyList(),
    @SerialName("segmentOverrides") val segmentOverrides: List<RaSegmentOverrideEntity> = emptyList(),
    @SerialName("userOverrides") val userOverrides: List<RaUserOverrideEntity> = emptyList(),
    @SerialName("visualStyles") val visualStyles: List<RaBookVisualStyleEntity> = emptyList(),
    @SerialName("storyboardShots") val storyboardShots: List<RaStoryboardShotEntity> = emptyList(),
    @SerialName("visualAssets") val visualAssets: List<RaVisualAssetEntity> = emptyList(),
    @SerialName("portraits") val portraits: List<ExportPortraitV6> = emptyList(),
) {
    /** 全批拒绝：每一行归属、唯一键、文档与引用必须闭合，之后才允许替换数据。 */
    fun validateForImport(): String? = runCatching { validateContent() }.getOrElse {
        "文档或引用格式非法：${it.message.orEmpty()}"
    }

    private fun validateContent(): String? {
        if (!Regex("^[A-Za-z0-9_-]+$").matches(bookKey)) return "bookKey 非法"
        val ids = cards.map { it.internalId }.toSet()
        val cardMap = cards.associateBy { it.internalId }
        if (cardNumberHighWaterMark < 0 || cardNumberHighWaterMark == Int.MAX_VALUE) return "编号水位非法"
        if (ids.size != cards.size || ids.any { it.isBlank() }) return "内部ID重复或为空"
        if (cards.map { it.cardId }.toSet().size != cards.size || cards.any { !CardIds.isOfficial(it.cardId) || it.cardNumber <= 0 || it.cardId != CardIds.official(it.cardNumber) }) return "正式编号非法或重复"
        if ((identities.map { it.bookKey } + cards.map { it.bookKey } + cardVersions.map { it.bookKey } +
            chapterCards.map { it.bookKey } + cardLinks.map { it.bookKey } + cardRedirects.map { it.bookKey } +
            cardVoices.map { it.bookKey } + cardChanges.map { it.bookKey } + builds.map { it.bookKey } +
            analyses.map { it.bookKey } + slices.map { it.bookKey } + segments.map { it.bookKey } +
            directionPlans.map { it.bookKey } + segmentOverrides.map { it.bookKey } + userOverrides.map { it.bookKey } + scenes.map { it.bookKey }).any { it != bookKey }) return "资产行跨书"
        if (visualStyles.any { it.bookKey != bookKey } || storyboardShots.any { it.bookKey != bookKey } ||
            visualAssets.any { it.bookKey != bookKey }) return "视听资产跨书"
        val keys = listOf(visualStyles.map { it.id }, storyboardShots.map { it.id }, visualAssets.map { it.id },
            visualStyles.map { "${it.source}|${it.effectiveChapter}" }, storyboardShots.map { "${it.planId}|${it.shotNo}" },
            visualAssets.map { "${it.internalCardId}|${it.appearanceVersion}|${it.emotionBucket}" },
            identities.map { it.bookUrl },cardVersions.map { it.id },chapterCards.map { it.id },
            cardLinks.map { it.id },cardRedirects.map { it.fromCardId },cardVoices.map { it.internalCardId },
            cardChanges.map { it.id },analyses.map { it.id },segments.map { it.id },directionPlans.map { it.id },scenes.map { it.id },
            portraits.map { it.cardId },slices.map { "${it.analysisId}|${it.sliceNo}" })
        if (keys.any { it.size != it.toSet().size }) return "资产唯一键重复"
        if (cardVersions.any { it.internalCardId !in ids || cardMap[it.internalCardId]?.cardId != it.cardId }) return "版本引用悬空"
        if (cardLinks.any { it.lowCardId !in ids || it.highCardId !in ids || it.lowCardId >= it.highCardId }) return "关联边悬空或自指"
        if (cardVoices.any { it.internalCardId !in ids } || cardChanges.any { it.internalCardId !in ids }) return "声线或变更引用悬空"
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
            row.internalCardId !in ids || badPath(row.filePath) || row.effectiveChapter < 0 ||
                row.referenceAssetId?.let { ref -> ref == row.id || assets[ref]?.internalCardId != row.internalCardId ||
                    assets[ref]?.kind != "portrait_base" } == true
        }) return "外观资产引用非法"
        val segmentIds = segments.map { it.id }.toSet()
        val analysisMap = analyses.associateBy { it.id }
        if (segments.any { it.characterId != null && it.characterId !in ids || it.analysisId !in analysisMap }) return "台词引用悬空"
        if (slices.any { it.sliceNo <= 0 || it.start < 0 || it.end < it.start }) return "切片坐标非法"
        if (directionPlans.any { it.analysisId !in analysisMap } || directionLines.any { it.planId !in planIds || it.segmentId !in segmentIds }) return "演绎引用悬空"
        if (directionAudio.any { it.planId !in planIds } || directionScenes.any { it.planId !in planIds }) return "声景引用悬空"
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
        fun validateDocument(json:String):Boolean {
            val d=RaJsonCodec.decode<CardDocument>(json)
            if (d.base.name.value.isBlank() || d.base.roleType.value !in setOf("核心","路人","特殊") || d.base.gender.value !in setOf("男","女") || d.base.age.value !in setOf("幼年","少年","青年","中年","老年")) return false
            if (d.voiceFrom != null && d.voiceFrom !in ids || d.relations.any { it.targetId != null && it.targetId !in ids }) return false
            val refs = listOf(d.base.name,d.base.roleType,d.base.gender,d.base.age).flatMap { it.refs } +
                d.base.aliases.flatMap { it.refs } + d.details.fields().values.flatten().flatMap { it.refs } +
                d.relations.flatMap { it.refs } + d.events.flatMap { it.refs } + d.doubts.flatMap { it.refs } + d.summary.refs
            return refs.all { ref -> ref.bookKey == bookKey && slices.any { slice ->
                slice.chapterIndex == ref.chapterIndex && slice.contentHash == ref.contentHash && slice.sliceNo == ref.sliceNo
            } }
        }
        if (cards.any { !validateDocument(it.cardDocumentJson) } || cardVersions.any { !validateDocument(it.cardDocumentJson) }) return "人物卡文档/引用非法"
        fun hasCycle(edges:Map<String,String>):Boolean = edges.keys.any { start ->
            val seen=HashSet<String>();var cursor=start
            while (seen.add(cursor)) cursor=edges[cursor] ?: return@any false
            true
        }
        if (hasCycle(cardRedirects.associate { it.fromCardId to it.toCardId })) return "重定向环"
        if (hasCycle(cardVoices.mapNotNull { v -> v.voiceFromCardId?.let { v.internalCardId to it } }.toMap()) ||
            hasCycle(cards.mapNotNull { c -> RaJsonCodec.decode<CardDocument>(c.cardDocumentJson).voiceFrom?.let { c.internalId to it } }.toMap())) return "借声环"
        portraits.forEach { portrait ->
            if (portrait.cardId !in ids) return "寸照引用悬空"
            val bytes=java.util.Base64.getDecoder().decode(portrait.base64)
            val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            if (hash != portrait.sha256) return "寸照校验和错误"
        }
        return null
    }
}

@Serializable
data class ExportPortraitV6(
    @SerialName("cardId") val cardId: String,
    @SerialName("sha256") val sha256: String,
    @SerialName("base64") val base64: String,
)
