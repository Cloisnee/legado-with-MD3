package io.legado.app.data.entities.readaloud

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Entity(
    tableName = "ra_book_identity",
    primaryKeys = ["bookUrl"],
    indices = [
        Index(value = ["bookKey"]),
        Index(value = ["bookKey", "sourceKey"]),
    ],
)
@Serializable
data class RaBookIdentityEntity(
    @SerialName("bookUrl") val bookUrl: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("sourceKey") val sourceKey: String,
    /** ROOM114：书名/作者/章节短名快照；下架后角色与剧本页照常展示真实名称。 */
    @ColumnInfo(defaultValue = "")
    @SerialName("bookName") val bookName: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("author") val author: String = "",
    @ColumnInfo(defaultValue = "{}")
    @SerialName("chapterLabelsJson") val chapterLabelsJson: String = "{}",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_chapter_build",
    primaryKeys = ["bookKey", "sourceKey", "chapterIndex"],
    indices = [
        Index(value = ["bookKey", "state"]),
    ],
)
@Serializable
data class RaChapterBuildEntity(
    @SerialName("bookKey") val bookKey: String,
    @SerialName("sourceKey") val sourceKey: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @ColumnInfo(defaultValue = "")
    @SerialName("contentHash") val contentHash: String = "",
    @SerialName("state") val state: String,
    @SerialName("analysisId") val analysisId: String? = null,
    @ColumnInfo(defaultValue = "")
    @SerialName("failReason") val failReason: String = "",
    @ColumnInfo(defaultValue = "0")
    @SerialName("attempts") val attempts: Int = 0,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_chapter_analysis",
    primaryKeys = ["id"],
    indices = [
        Index(
            value = ["bookKey", "sourceKey", "chapterIndex", "contentHash", "resolverVersion"],
            unique = false,
        ),
        Index(value = ["bookKey", "chapterIndex", "updatedAt"]),
    ],
)
@Serializable
data class RaChapterAnalysisEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("sourceKey") val sourceKey: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("contentHash") val contentHash: String,
    @SerialName("resolverVersion") val resolverVersion: String,
    @SerialName("status") val status: String,
    @ColumnInfo(defaultValue = "FOREGROUND")
    @SerialName("origin") val origin: String = "FOREGROUND",
    @SerialName("batchId") val batchId: String? = null,
    @ColumnInfo(defaultValue = "")
    @SerialName("modelId") val modelId: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "")
    @SerialName("observationJson") val observationJson: String = "",
)

@Entity(
    tableName = "ra_segment",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["analysisId"]),
        Index(value = ["bookKey", "chapterIndex", "paragraphIndex"]),
        Index(value = ["characterId"]),
    ],
)
@Serializable
data class RaSegmentEntity(
    @SerialName("id") val id: String,
    @SerialName("analysisId") val analysisId: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("paragraphIndex") val paragraphIndex: Int,
    @SerialName("start") val start: Int,
    @SerialName("end") val end: Int,
    @SerialName("chapterPosition") val chapterPosition: Int,
    @SerialName("text") val text: String,
    @SerialName("roleType") val roleType: String,
    @ColumnInfo(defaultValue = "0")
    @SerialName("seq") val seq: Int = 0,
    @SerialName("localSpeakerId") val localSpeakerId: String? = null,
    @SerialName("characterId") val characterId: String? = null,
    @ColumnInfo(defaultValue = "")
    @SerialName("surfaceName") val surfaceName: String = "",
    @ColumnInfo(defaultValue = "0")
    @SerialName("confidence") val confidence: Float = 0f,
    @ColumnInfo(defaultValue = "rule")
    @SerialName("source") val source: String = "rule",
    @ColumnInfo(defaultValue = "")
    @SerialName("voiceEffect") val voiceEffect: String = "",
    /** ROOM114：S1 全章切片号双向映射（合并朗读段保留组成编号）。 */
    @ColumnInfo(defaultValue = "0")
    @SerialName("sliceNoStart") val sliceNoStart: Int = 0,
    @ColumnInfo(defaultValue = "0")
    @SerialName("sliceNoEnd") val sliceNoEnd: Int = 0,
    @ColumnInfo(defaultValue = "[]")
    @SerialName("sliceNosJson") val sliceNosJson: String = "[]",
    /** 本句已决/用户覆盖的非默认声线方案 ID（可空）。 */
    @SerialName("voiceProfileId") val voiceProfileId: String? = null,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_local_speaker",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["analysisId"]),
        Index(value = ["characterId"]),
        Index(value = ["analysisId", "localKey"], unique = true),
    ],
)
@Serializable
data class RaLocalSpeakerEntity(
    @SerialName("id") val id: String,
    @SerialName("analysisId") val analysisId: String,
    @SerialName("localKey") val localKey: String,
    /** JSON 字符串数组 */
    @SerialName("surfaceNames") val surfaceNames: String,
    @SerialName("primaryName") val primaryName: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("roleType") val roleType: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("gender") val gender: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("ageBand") val ageBand: String = "",
    @SerialName("batchEntityId") val batchEntityId: String? = null,
    @SerialName("characterId") val characterId: String? = null,
    @SerialName("resolution") val resolution: String,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_local_mention",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["analysisId"]),
        Index(value = ["characterId"]),
    ],
)
@Serializable
data class RaLocalMentionEntity(
    @SerialName("id") val id: String,
    @SerialName("analysisId") val analysisId: String,
    @SerialName("localKey") val localKey: String,
    /** JSON 字符串数组 */
    @SerialName("surfaceNames") val surfaceNames: String,
    @SerialName("primaryName") val primaryName: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("roleType") val roleType: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("gender") val gender: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("ageBand") val ageBand: String = "",
    @SerialName("batchEntityId") val batchEntityId: String? = null,
    @SerialName("characterId") val characterId: String? = null,
    @SerialName("resolution") val resolution: String,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_evidence",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey"]),
        Index(value = ["analysisId"]),
        Index(value = ["subjectLocalId"]),
        Index(value = ["bookKey", "semanticKey"]),
    ],
)
@Serializable
data class RaEvidenceEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("analysisId") val analysisId: String,
    @SerialName("sourceChapter") val sourceChapter: Int,
    @SerialName("paragraphIndex") val paragraphIndex: Int,
    @SerialName("start") val start: Int,
    @SerialName("end") val end: Int,
    @SerialName("excerpt") val excerpt: String,
    @SerialName("type") val type: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("subjectLocalId") val subjectLocalId: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("objectText") val objectText: String = "",
    @ColumnInfo(defaultValue = "MAIN_TEXT")
    @SerialName("scope") val scope: String = "MAIN_TEXT",
    @ColumnInfo(defaultValue = "1")
    @SerialName("verified") val verified: Boolean = true,
    @ColumnInfo(defaultValue = "")
    @SerialName("objectLocalId") val objectLocalId: String = "",
    /** 定位方式：EXACT / REALIGNED / NORMALIZED / UNLOCATED */
    @ColumnInfo(defaultValue = "EXACT")
    @SerialName("locator") val locator: String = "EXACT",
    /** 陈述意义：AFFIRM / DENY / UNCERTAIN */
    @ColumnInfo(defaultValue = "AFFIRM")
    @SerialName("assertion") val assertion: String = "AFFIRM",
    /** 发布分级：DIRECT / REPORTED / INFERRED / CONTESTED / DISCARDED */
    @ColumnInfo(defaultValue = "DIRECT")
    @SerialName("support") val support: String = "DIRECT",
    /** 多锚 JSON：[{"at":"p1","quote":"..."}]，主列保留第一锚坐标 */
    @ColumnInfo(defaultValue = "[]")
    @SerialName("anchorsJson") val anchorsJson: String = "[]",
    /** ROOM114：S2 七大类 + 中文 subKind + 单轴 A/B/C/D + 闭区间编号。 */
    @ColumnInfo(defaultValue = "")
    @SerialName("groupKey") val groupKey: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("subKind") val subKind: String = "",
    @ColumnInfo(defaultValue = "C")
    @SerialName("grade") val grade: String = "C",
    @ColumnInfo(defaultValue = "推定")
    @SerialName("state") val state: String = "推定",
    @ColumnInfo(defaultValue = "叙述")
    @SerialName("mode") val mode: String = "叙述",
    @ColumnInfo(defaultValue = "肯定")
    @SerialName("polarity") val polarity: String = "肯定",
    @ColumnInfo(defaultValue = "现场")
    @SerialName("storyScope") val storyScope: String = "现场",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("refsJson") val refsJson: String = "[]",
    /** 跨重析稳定抑制键（不随临时 localId/analysisId 漂移）。 */
    @ColumnInfo(defaultValue = "")
    @SerialName("semanticKey") val semanticKey: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_segment_override",
    primaryKeys = ["bookKey", "chapterIndex", "paragraphIndex", "textHash"],
    indices = [Index(value = ["characterId"])],
)
@Serializable
data class RaSegmentOverrideEntity(
    @SerialName("bookKey") val bookKey: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("paragraphIndex") val paragraphIndex: Int,
    @SerialName("textHash") val textHash: String,
    @SerialName("characterId") val characterId: String? = null,
    @ColumnInfo(defaultValue = "0")
    @SerialName("narrator") val narrator: Boolean = false,
    /** ROOM114：单句级声线覆盖（最高优先级，可空）。 */
    @SerialName("voiceProfileId") val voiceProfileId: String? = null,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)
