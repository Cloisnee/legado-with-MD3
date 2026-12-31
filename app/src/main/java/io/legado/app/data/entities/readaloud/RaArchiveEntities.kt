package io.legado.app.data.entities.readaloud

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * ROOM114 · S1 全章永久切片。每个正文版本保留完整 1..N，与声景导演 (para, frag) 天然 1:1。
 * 合并朗读只发生在 ra_segment 组装层，本表永远逐号不可变。
 */
@Entity(
    tableName = "ra_chapter_slice",
    primaryKeys = ["bookKey", "publishGen", "analysisId", "sliceNo"],
    indices = [
        Index(value = ["bookKey", "chapterIndex"]),
        Index(value = ["bookKey", "analysisId", "sliceNo"], unique = true),
    ],
)
@Serializable
data class RaChapterSliceEntity(
    @SerialName("analysisId") val analysisId: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("sliceNo") val sliceNo: Int,
    @SerialName("paragraphIndex") val paragraphIndex: Int,
    @SerialName("fragIndex") val fragIndex: Int,
    @SerialName("start") val start: Int,
    @SerialName("end") val end: Int,
    @SerialName("text") val text: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("splitterVersion") val splitterVersion: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("contentHash") val contentHash: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("publishGen") val publishGen: String = analysisId.substringAfter('_'),
)

/** Original publication identity. Active source pointers may share it, but never rewrite its provenance. */
@Entity(
    tableName = "ra_card_publication",
    primaryKeys = ["bookKey", "cardBuildId"],
    indices = [Index(value = ["cardBuildId"], unique = true), Index(value = ["bookKey", "chapterIndex"])],
)
@Serializable
data class RaCardPublicationEntity(
    @SerialName("bookKey") val bookKey: String,
    @SerialName("cardBuildId") val cardBuildId: String,
    @SerialName("sourceKey") val sourceKey: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("contentHash") val contentHash: String,
    @SerialName("splitterVersion") val splitterVersion: String,
    @SerialName("expectedN") val expectedN: Int,
    @SerialName("sliceDigest") val sliceDigest: String,
    @SerialName("emptyReason") val emptyReason: String,
    @SerialName("cardIdsJson") val cardIdsJson: String,
    @SerialName("tempMapJson") val tempMapJson: String,
    @SerialName("dependenciesJson") val dependenciesJson: String,
    @SerialName("graphJson") val graphJson: String,
    @SerialName("label") val label: String,
)
