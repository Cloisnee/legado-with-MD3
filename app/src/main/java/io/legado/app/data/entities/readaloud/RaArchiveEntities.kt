package io.legado.app.data.entities.readaloud

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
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
    val analysisId: String,
    val bookKey: String,
    val chapterIndex: Int,
    val sliceNo: Int,
    val paragraphIndex: Int,
    val fragIndex: Int,
    val start: Int,
    val end: Int,
    val text: String,
    @ColumnInfo(defaultValue = "")
    val splitterVersion: String = "",
    @ColumnInfo(defaultValue = "")
    val contentHash: String = "",
    @ColumnInfo(defaultValue = "旁白")
    val s1Speaker: String = "旁白",
    @ColumnInfo(defaultValue = "平静")
    val s1Emotion: String = "平静",
    @ColumnInfo(defaultValue = "自然朗读")
    val s1Instruction: String = "自然朗读",
    /** bit0 情绪软修、bit1 指导软修、bit2 多余元素丢弃。 */
    @ColumnInfo(defaultValue = "0")
    val s1SoftFixed: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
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
    val id: String,
    val bookKey: String,
    val characterId: String,
    val groupKey: String,
    @ColumnInfo(defaultValue = "")
    val title: String = "",
    /** summarize / evolve / flagConflict / user */
    @ColumnInfo(defaultValue = "summarize")
    val operation: String = "summarize",
    @ColumnInfo(defaultValue = "")
    val summary: String = "",
    /** @Serializable List<ArchiveSentence> */
    @ColumnInfo(defaultValue = "[]")
    val sentencesJson: String = "[]",
    @ColumnInfo(defaultValue = "[]")
    val periodsJson: String = "[]",
    @ColumnInfo(defaultValue = "C")
    val grade: String = "C",
    @ColumnInfo(defaultValue = "推定")
    val state: String = "推定",
    @ColumnInfo(defaultValue = "0")
    val locked: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    val stale: Boolean = false,
    @ColumnInfo(defaultValue = "-1")
    val watermarkChapter: Int = -1,
    @ColumnInfo(defaultValue = "0")
    val baseRevision: Long = 0L,
    @ColumnInfo(defaultValue = "")
    val updatedBy: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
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
    val bookKey: String,
    val characterId: String,
    @ColumnInfo(defaultValue = "[]")
    val targetGroupsJson: String = "[]",
    @ColumnInfo(defaultValue = "")
    val inputDigest: String = "",
    @ColumnInfo(defaultValue = "-1")
    val watermarkChapter: Int = -1,
    /** PENDING / RUNNING / DONE / FAILED */
    @ColumnInfo(defaultValue = "PENDING")
    val status: String = "PENDING",
    @ColumnInfo(defaultValue = "0")
    val attempts: Int = 0,
    @ColumnInfo(defaultValue = "")
    val lastError: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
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
    val id: String,
    val bookKey: String,
    val characterId: String,
    val candidateCharacterId: String? = null,
    @ColumnInfo(defaultValue = "")
    val surface: String = "",
    @ColumnInfo(defaultValue = "")
    val reason: String = "",
    @ColumnInfo(defaultValue = "[]")
    val evidenceIdsJson: String = "[]",
    /** OPEN / RESOLVED / DISMISSED */
    @ColumnInfo(defaultValue = "OPEN")
    val status: String = "OPEN",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)
