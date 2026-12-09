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
    @ColumnInfo(defaultValue = "旁白")
    @SerialName("s1Speaker") val s1Speaker: String = "旁白",
    @ColumnInfo(defaultValue = "平静")
    @SerialName("s1Emotion") val s1Emotion: String = "平静",
    @ColumnInfo(defaultValue = "自然朗读")
    @SerialName("s1Instruction") val s1Instruction: String = "自然朗读",
    /** bit0 情绪软修、bit1 指导软修、bit2 多余元素丢弃。 */
    @ColumnInfo(defaultValue = "0")
    @SerialName("s1SoftFixed") val s1SoftFixed: Int = 0,
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
)

/** S4 百科分组综述（与 UI 抽屉 1:1）。 */
@Entity(
    tableName = "ra_archive_entry",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "characterId", "groupKey"]),
    ],
)
@Serializable
data class RaArchiveEntryEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("characterId") val characterId: String,
    @SerialName("groupKey") val groupKey: String,
    @ColumnInfo(defaultValue = "")
    @SerialName("title") val title: String = "",
    /** summarize / evolve / flagConflict / user */
    @ColumnInfo(defaultValue = "summarize")
    @SerialName("operation") val operation: String = "summarize",
    @ColumnInfo(defaultValue = "")
    @SerialName("summary") val summary: String = "",
    /** @Serializable List<ArchiveSentence> */
    @ColumnInfo(defaultValue = "[]")
    @SerialName("sentencesJson") val sentencesJson: String = "[]",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("periodsJson") val periodsJson: String = "[]",
    @ColumnInfo(defaultValue = "C")
    @SerialName("grade") val grade: String = "C",
    @ColumnInfo(defaultValue = "推定")
    @SerialName("state") val state: String = "推定",
    @ColumnInfo(defaultValue = "0")
    @SerialName("locked") val locked: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    @SerialName("stale") val stale: Boolean = false,
    @ColumnInfo(defaultValue = "-1")
    @SerialName("watermarkChapter") val watermarkChapter: Int = -1,
    @ColumnInfo(defaultValue = "0")
    @SerialName("baseRevision") val baseRevision: Long = 0L,
    @ColumnInfo(defaultValue = "")
    @SerialName("updatedBy") val updatedBy: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

/** S4 后台任务：按 (bookKey, characterId) 幂等合并。 */
@Entity(
    tableName = "ra_archive_task",
    primaryKeys = ["bookKey", "characterId"],
    indices = [
        Index(value = ["status", "updatedAt"]),
    ],
)
@Serializable
data class RaArchiveTaskEntity(
    @SerialName("bookKey") val bookKey: String,
    @SerialName("characterId") val characterId: String,
    @ColumnInfo(defaultValue = "[]")
    @SerialName("targetGroupsJson") val targetGroupsJson: String = "[]",
    @ColumnInfo(defaultValue = "")
    @SerialName("inputDigest") val inputDigest: String = "",
    @ColumnInfo(defaultValue = "-1")
    @SerialName("watermarkChapter") val watermarkChapter: Int = -1,
    /** PENDING / RUNNING / DONE / FAILED */
    @ColumnInfo(defaultValue = "PENDING")
    @SerialName("status") val status: String = "PENDING",
    @ColumnInfo(defaultValue = "0")
    @SerialName("attempts") val attempts: Int = 0,
    @ColumnInfo(defaultValue = "")
    @SerialName("lastError") val lastError: String = "",
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

/** 分裂风险 / 待核查称呼。 */
@Entity(
    tableName = "ra_split_risk",
    primaryKeys = ["id"],
    indices = [
        Index(value = ["bookKey", "characterId", "status"]),
    ],
)
@Serializable
data class RaSplitRiskEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("characterId") val characterId: String,
    @SerialName("candidateCharacterId") val candidateCharacterId: String? = null,
    @ColumnInfo(defaultValue = "")
    @SerialName("surface") val surface: String = "",
    @ColumnInfo(defaultValue = "")
    @SerialName("reason") val reason: String = "",
    @ColumnInfo(defaultValue = "[]")
    @SerialName("evidenceIdsJson") val evidenceIdsJson: String = "[]",
    /** OPEN / RESOLVED / DISMISSED */
    @ColumnInfo(defaultValue = "OPEN")
    @SerialName("status") val status: String = "OPEN",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

/** 4B 独立任务；与 4A 物理隔离。 */
@Entity(tableName = "ra_archive_correction_task", primaryKeys = ["bookKey", "characterId"],
    indices = [Index(value = ["status", "updatedAt"]), Index(value = ["bookKey", "status"])])
@Serializable
data class RaArchiveCorrectionTaskEntity(
    @SerialName("bookKey") val bookKey: String,
    @SerialName("characterId") val characterId: String,
    @SerialName("triggersJson") @ColumnInfo(defaultValue = "[]") val triggersJson: String = "[]",
    @SerialName("peerIdsJson") @ColumnInfo(defaultValue = "[]") val peerIdsJson: String = "[]",
    @SerialName("inputDigest") @ColumnInfo(defaultValue = "") val inputDigest: String = "",
    @SerialName("watermarkChapter") @ColumnInfo(defaultValue = "-1") val watermarkChapter: Int = -1,
    @SerialName("status") @ColumnInfo(defaultValue = "PENDING") val status: String = "PENDING",
    @SerialName("attempts") @ColumnInfo(defaultValue = "0") val attempts: Int = 0,
    @SerialName("lastError") @ColumnInfo(defaultValue = "") val lastError: String = "",
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "ra_archive_proposal", primaryKeys = ["id"], indices = [
    Index(value = ["bookKey", "characterId", "status"]), Index(value = ["bookKey", "peerCharacterId", "status"]),
    Index(value = ["bookKey", "status"])])
@Serializable
data class RaArchiveProposalEntity(
    @SerialName("id") val id: String,
    @SerialName("bookKey") val bookKey: String,
    @SerialName("characterId") val characterId: String,
    @SerialName("peerCharacterId") val peerCharacterId: String? = null,
    @SerialName("kind") val kind: String,
    @SerialName("fromChapter") @ColumnInfo(defaultValue = "-1") val fromChapter: Int = -1,
    @SerialName("toChapter") @ColumnInfo(defaultValue = "-1") val toChapter: Int = -1,
    @SerialName("voiceStrategy") @ColumnInfo(defaultValue = "NONE") val voiceStrategy: String = "NONE",
    @SerialName("voiceLabel") @ColumnInfo(defaultValue = "") val voiceLabel: String = "",
    @SerialName("targetGender") @ColumnInfo(defaultValue = "") val targetGender: String = "",
    @SerialName("targetAgeBand") @ColumnInfo(defaultValue = "") val targetAgeBand: String = "",
    @SerialName("targetRoleType") @ColumnInfo(defaultValue = "核心") val targetRoleType: String = "核心",
    @SerialName("evidenceIdsJson") @ColumnInfo(defaultValue = "[]") val evidenceIdsJson: String = "[]",
    @SerialName("reason") @ColumnInfo(defaultValue = "") val reason: String = "",
    @SerialName("status") @ColumnInfo(defaultValue = "PENDING") val status: String = "PENDING",
    @SerialName("appliedEventId") @ColumnInfo(defaultValue = "") val appliedEventId: String = "",
    @SerialName("createdAt") val createdAt: Long = System.currentTimeMillis(),
    @SerialName("updatedAt") val updatedAt: Long = System.currentTimeMillis(),
)
