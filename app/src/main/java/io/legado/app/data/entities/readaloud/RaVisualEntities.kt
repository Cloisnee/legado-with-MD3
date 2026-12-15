package io.legado.app.data.entities.readaloud

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
@Entity(
    tableName = "ra_book_visual_style",
    indices = [
        Index(value = ["bookKey", "source", "effectiveChapter"], unique = true),
        Index(value = ["bookKey", "effectiveChapter"]),
    ],
)
data class RaBookVisualStyleEntity(
    @PrimaryKey @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("effectiveChapter") val effectiveChapter: Int,
    @SerialName("styleCardId") val styleCardId: String,
    @SerialName("eraNote") val eraNote: String = "",
    @SerialName("customArtSuffix") val customArtSuffix: String = "",
    @SerialName("dialogSkinOverride") val dialogSkinOverride: String = "",
    @SerialName("aspectMode") val aspectMode: String = "",
    @SerialName("source") val source: String = "ai",
    @SerialName("locked") val locked: Boolean = false,
    @SerialName("reason") val reason: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = createdAt,
)

@Serializable
@Entity(
    tableName = "ra_storyboard_shot",
    indices = [
        Index(value = ["planId", "shotNo"], unique = true),
        Index(value = ["bookKey", "chapterIndex"]),
        Index(value = ["analysisId"]),
    ],
)
data class RaStoryboardShotEntity(
    @PrimaryKey @SerialName("id") val id: String,
    @SerialName("planId") val planId: String,
    @SerialName("analysisId") val analysisId: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("chapterIndex") val chapterIndex: Int,
    @SerialName("shotNo") val shotNo: Int,
    @SerialName("startLine") val startLine: Int,
    @SerialName("endLine") val endLine: Int,
    @SerialName("startSlice") val startSlice: Int,
    @SerialName("endSlice") val endSlice: Int,
    @SerialName("shotType") val shotType: String = "scene",
    @SerialName("aspect") val aspect: String = "16:9",
    @SerialName("sceneName") val sceneName: String,
    @SerialName("camera") val camera: String = "static",
    @SerialName("transition") val transition: String = "fade",
    @SerialName("moodColor") val moodColor: String = "#000000",
    @SerialName("presentCardIdsJson") val presentCardIdsJson: String = "[]",
    @SerialName("imagePrompt") val imagePrompt: String,
    @SerialName("styleCardId") val styleCardId: String,
    @SerialName("status") val status: String = "PLANNED",
    @SerialName("imagePath") val imagePath: String = "",
    @SerialName("modelId") val modelId: String = "",
    @SerialName("failReason") val failReason: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = createdAt,
)

@Serializable
@Entity(
    tableName = "ra_visual_asset",
    indices = [
        Index(value = ["bookKey", "internalCardId", "appearanceVersion", "emotionBucket"], unique = true),
        Index(value = ["bookKey", "internalCardId"]),
        Index(value = ["bookKey", "status"]),
    ],
)
data class RaVisualAssetEntity(
    @PrimaryKey @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("kind") val kind: String,
    @SerialName("internalCardId") val internalCardId: String,
    @SerialName("appearanceVersion") val appearanceVersion: Int = 0,
    @SerialName("effectiveChapter") val effectiveChapter: Int = 0,
    @SerialName("emotionBucket") val emotionBucket: String = "平静",
    @SerialName("styleCardId") val styleCardId: String,
    @SerialName("changeSummary") val changeSummary: String = "",
    @SerialName("promptText") val promptText: String = "",
    @SerialName("referenceAssetId") val referenceAssetId: String? = null,
    @SerialName("status") val status: String = "PENDING",
    @SerialName("filePath") val filePath: String = "",
    @SerialName("width") val width: Int = 0,
    @SerialName("height") val height: Int = 0,
    @SerialName("modelId") val modelId: String = "",
    @SerialName("source") val source: String = "ai",
    @SerialName("failReason") val failReason: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = createdAt,
)
