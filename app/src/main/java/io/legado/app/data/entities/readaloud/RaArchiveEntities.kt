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
    primaryKeys = ["analysisId", "sliceNo"],
    indices = [
        Index(value = ["bookKey", "chapterIndex"]),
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
)
