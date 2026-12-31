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
    @SerialName("cardBuildId") val cardBuildId: String = "",
    @SerialName("publicationId") val publicationId: String = java.util.UUID.randomUUID().toString(),
    @SerialName("reviewReasons") val reviewReasons: String = "[]",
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
    @SerialName("cardBuildId") val cardBuildId: String = "",
    @SerialName("splitterVersion") val splitterVersion: String = "",
    @SerialName("expectedN") val expectedN: Int = -1,
    @SerialName("sliceDigest") val sliceDigest: String = "",
    @SerialName("emptyReason") val emptyReason: String = "",
    @SerialName("scriptDigest") val scriptDigest: String = "",
    @SerialName("presenceJson") val presenceJson: String = "[]",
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
    @SerialName("characterId") val characterId: String? = null,
    @ColumnInfo(defaultValue = "")
    @SerialName("surfaceName") val surfaceName: String = "",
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
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "ra_segment_override",
    primaryKeys = ["bookKey", "sourceKey", "chapterIndex", "contentHash", "analysisId", "paragraphIndex", "start", "end", "textHash"],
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
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
    @SerialName("sourceKey") val sourceKey: String = "",
    @SerialName("contentHash") val contentHash: String = "",
    @SerialName("analysisId") val analysisId: String = "",
    @SerialName("start") val start: Int = -1,
    @SerialName("end") val end: Int = -1,
)
