package io.legado.app.data.repository

import io.legado.app.data.entities.readaloud.RaArchiveCorrectionTaskEntity
import io.legado.app.data.entities.readaloud.RaArchiveProposalEntity
import io.legado.app.data.entities.readaloud.RaArchiveEntryEntity
import io.legado.app.data.entities.readaloud.RaArchiveTaskEntity
import io.legado.app.data.entities.readaloud.RaAttributeObsEntity
import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import io.legado.app.data.entities.readaloud.RaCharacterAliasEntity
import io.legado.app.data.entities.readaloud.RaCharacterEntity
import io.legado.app.data.entities.readaloud.RaCharacterRedirectEntity
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaEvidenceEntity
import io.legado.app.data.entities.readaloud.RaIdentityDecisionEntity
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.entities.readaloud.RaIdentityLinkEntity
import io.legado.app.data.entities.readaloud.RaLocalMentionEntity
import io.legado.app.data.entities.readaloud.RaLocalSpeakerEntity
import io.legado.app.data.entities.readaloud.RaRelationObsEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity
import io.legado.app.data.entities.readaloud.RaSplitRiskEntity
import io.legado.app.data.entities.readaloud.RaUserOverrideEntity
import io.legado.app.data.entities.readaloud.RaVoiceProfileEntity
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 新装口径资产包 v5：`@Serializable` + 显式 `@SerialName`，零 Gson 反射。
 * 只含角色/剧本/档案/寸照元数据，不含 API Key、原著正文、音频缓存与在途票据。
 */
@Serializable
data class ExportPackageV5(
    @SerialName("format") val format: String = "ra-book-assets",
    @SerialName("schemaVersion") val schemaVersion: Int = 5,
    @SerialName("exportedAt") val exportedAt: Long = System.currentTimeMillis(),
    @SerialName("books") val books: List<ExportBookV5> = emptyList(),
)

@Serializable
data class ExportBookV5(
    @SerialName("bookKey") val bookKey: String,
    @SerialName("identities") val identities: List<RaBookIdentityEntity> = emptyList(),
    @SerialName("builds") val builds: List<RaChapterBuildEntity> = emptyList(),
    @SerialName("analyses") val analyses: List<RaChapterAnalysisEntity> = emptyList(),
    @SerialName("slices") val slices: List<RaChapterSliceEntity> = emptyList(),
    @SerialName("segments") val segments: List<RaSegmentEntity> = emptyList(),
    @SerialName("localSpeakers") val localSpeakers: List<RaLocalSpeakerEntity> = emptyList(),
    @SerialName("localMentions") val localMentions: List<RaLocalMentionEntity> = emptyList(),
    @SerialName("evidence") val evidence: List<RaEvidenceEntity> = emptyList(),
    @SerialName("characters") val characters: List<RaCharacterEntity> = emptyList(),
    @SerialName("aliases") val aliases: List<RaCharacterAliasEntity> = emptyList(),
    @SerialName("attributes") val attributes: List<RaAttributeObsEntity> = emptyList(),
    @SerialName("relations") val relations: List<RaRelationObsEntity> = emptyList(),
    @SerialName("links") val links: List<RaIdentityLinkEntity> = emptyList(),
    @SerialName("decisions") val decisions: List<RaIdentityDecisionEntity> = emptyList(),
    @SerialName("redirects") val redirects: List<RaCharacterRedirectEntity> = emptyList(),
    @SerialName("voiceProfiles") val voiceProfiles: List<RaVoiceProfileEntity> = emptyList(),
    @SerialName("overrides") val overrides: List<RaSegmentOverrideEntity> = emptyList(),
    @SerialName("userOverrides") val userOverrides: List<RaUserOverrideEntity> = emptyList(),
    @SerialName("identityEvents") val identityEvents: List<RaIdentityEventEntity> = emptyList(),
    @SerialName("directionPlans") val directionPlans: List<RaDirectionPlanEntity> = emptyList(),
    @SerialName("directionLines") val directionLines: List<RaDirectionLineEntity> = emptyList(),
    @SerialName("archiveEntries") val archiveEntries: List<RaArchiveEntryEntity> = emptyList(),
    @SerialName("archiveTasks") val archiveTasks: List<RaArchiveTaskEntity> = emptyList(),
    @SerialName("archiveCorrectionTasks") val archiveCorrectionTasks: List<RaArchiveCorrectionTaskEntity> = emptyList(),
    @SerialName("archiveProposals") val archiveProposals: List<RaArchiveProposalEntity> = emptyList(),
    @SerialName("splitRisks") val splitRisks: List<RaSplitRiskEntity> = emptyList(),
    @SerialName("portraits") val portraits: List<ExportPortraitV5> = emptyList(),
)

@Serializable
data class ExportPortraitV5(
    @SerialName("characterId") val characterId: String,
    @SerialName("sha256") val sha256: String,
    @SerialName("base64") val base64: String,
)
