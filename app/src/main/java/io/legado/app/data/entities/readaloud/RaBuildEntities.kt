package io.legado.app.data.entities.readaloud

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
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
    val bookUrl: String,
    val bookKey: String,
    val sourceKey: String,
    /** ROOM114：书名/作者/章节短名快照；下架后角色与剧本页照常展示真实名称。 */
    @ColumnInfo(defaultValue = "")
    val bookName: String = "",
    @ColumnInfo(defaultValue = "")
    val author: String = "",
    @ColumnInfo(defaultValue = "{}")
    val chapterLabelsJson: String = "{}",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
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
    val bookKey: String,
    val sourceKey: String,
    val chapterIndex: Int,
    @ColumnInfo(defaultValue = "")
    val contentHash: String = "",
    val state: String,
    val analysisId: String? = null,
    @ColumnInfo(defaultValue = "")
    val failReason: String = "",
    @ColumnInfo(defaultValue = "0")
    val attempts: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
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
    val id: String,
    val bookKey: String,
    val sourceKey: String,
    val chapterIndex: Int,
    val contentHash: String,
    val resolverVersion: String,
    val status: String,
    @ColumnInfo(defaultValue = "FOREGROUND")
    val origin: String = "FOREGROUND",
    val batchId: String? = null,
    @ColumnInfo(defaultValue = "")
    val modelId: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "")
    val observationJson: String = "",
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
    val id: String,
    val analysisId: String,
    val bookKey: String,
    val chapterIndex: Int,
    val paragraphIndex: Int,
    val start: Int,
    val end: Int,
    val chapterPosition: Int,
    val text: String,
    val roleType: String,
    @ColumnInfo(defaultValue = "0")
    val seq: Int = 0,
    val localSpeakerId: String? = null,
    val characterId: String? = null,
    @ColumnInfo(defaultValue = "")
    val surfaceName: String = "",
    @ColumnInfo(defaultValue = "0")
    val confidence: Float = 0f,
    @ColumnInfo(defaultValue = "rule")
    val source: String = "rule",
    @ColumnInfo(defaultValue = "")
    val voiceEffect: String = "",
    /** ROOM114：S1 全章切片号双向映射（合并朗读段保留组成编号）。 */
    @ColumnInfo(defaultValue = "0")
    val sliceNoStart: Int = 0,
    @ColumnInfo(defaultValue = "0")
    val sliceNoEnd: Int = 0,
    @ColumnInfo(defaultValue = "[]")
    val sliceNosJson: String = "[]",
    /** 本句已决/用户覆盖的非默认声线方案 ID（可空）。 */
    val voiceProfileId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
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
    val id: String,
    val analysisId: String,
    val localKey: String,
    /** JSON 字符串数组 */
    val surfaceNames: String,
    val primaryName: String,
    @ColumnInfo(defaultValue = "")
    val roleType: String = "",
    @ColumnInfo(defaultValue = "")
    val gender: String = "",
    @ColumnInfo(defaultValue = "")
    val ageBand: String = "",
    val batchEntityId: String? = null,
    val characterId: String? = null,
    val resolution: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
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
    val id: String,
    val analysisId: String,
    val localKey: String,
    /** JSON 字符串数组 */
    val surfaceNames: String,
    val primaryName: String,
    @ColumnInfo(defaultValue = "")
    val roleType: String = "",
    @ColumnInfo(defaultValue = "")
    val gender: String = "",
    @ColumnInfo(defaultValue = "")
    val ageBand: String = "",
    val batchEntityId: String? = null,
    val characterId: String? = null,
    val resolution: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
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
    val id: String,
    val bookKey: String,
    val analysisId: String,
    val sourceChapter: Int,
    val paragraphIndex: Int,
    val start: Int,
    val end: Int,
    val excerpt: String,
    val type: String,
    @ColumnInfo(defaultValue = "")
    val subjectLocalId: String = "",
    @ColumnInfo(defaultValue = "")
    val objectText: String = "",
    @ColumnInfo(defaultValue = "MAIN_TEXT")
    val scope: String = "MAIN_TEXT",
    @ColumnInfo(defaultValue = "1")
    val verified: Boolean = true,
    @ColumnInfo(defaultValue = "")
    val objectLocalId: String = "",
    /** 定位方式：EXACT / REALIGNED / NORMALIZED / UNLOCATED */
    @ColumnInfo(defaultValue = "EXACT")
    val locator: String = "EXACT",
    /** 陈述意义：AFFIRM / DENY / UNCERTAIN */
    @ColumnInfo(defaultValue = "AFFIRM")
    val assertion: String = "AFFIRM",
    /** 发布分级：DIRECT / REPORTED / INFERRED / CONTESTED / DISCARDED */
    @ColumnInfo(defaultValue = "DIRECT")
    val support: String = "DIRECT",
    /** 多锚 JSON：[{"at":"p1","quote":"..."}]，主列保留第一锚坐标 */
    @ColumnInfo(defaultValue = "[]")
    val anchorsJson: String = "[]",
    /** ROOM114：S2 七大类 + 中文 subKind + 单轴 A/B/C/D + 闭区间编号。 */
    @ColumnInfo(defaultValue = "")
    val groupKey: String = "",
    @ColumnInfo(defaultValue = "")
    val subKind: String = "",
    @ColumnInfo(defaultValue = "C")
    val grade: String = "C",
    @ColumnInfo(defaultValue = "推定")
    val state: String = "推定",
    @ColumnInfo(defaultValue = "叙述")
    val mode: String = "叙述",
    @ColumnInfo(defaultValue = "肯定")
    val polarity: String = "肯定",
    @ColumnInfo(defaultValue = "现场")
    val storyScope: String = "现场",
    @ColumnInfo(defaultValue = "[]")
    val refsJson: String = "[]",
    /** 跨重析稳定抑制键（不随临时 localId/analysisId 漂移）。 */
    @ColumnInfo(defaultValue = "")
    val semanticKey: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_segment_override",
    primaryKeys = ["bookKey", "chapterIndex", "paragraphIndex", "textHash"],
    indices = [Index(value = ["characterId"])],
)
@Serializable
data class RaSegmentOverrideEntity(
    val bookKey: String,
    val chapterIndex: Int,
    val paragraphIndex: Int,
    val textHash: String,
    val characterId: String? = null,
    @ColumnInfo(defaultValue = "0")
    val narrator: Boolean = false,
    /** ROOM114：单句级声线覆盖（最高优先级，可空）。 */
    val voiceProfileId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)
