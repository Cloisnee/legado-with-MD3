package io.legado.app.data.dao.readaloud

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.readaloud.RaArchiveEntryEntity
import io.legado.app.data.entities.readaloud.RaArchiveTaskEntity
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import io.legado.app.data.entities.readaloud.RaSplitRiskEntity

@Dao
interface RaArchiveDao {

    // ---------------- ra_chapter_slice ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSlices(rows: List<RaChapterSliceEntity>)

    @Query("select * from ra_chapter_slice where analysisId = :analysisId order by sliceNo")
    suspend fun slicesOfAnalysis(analysisId: String): List<RaChapterSliceEntity>

    @Query(
        "select * from ra_chapter_slice where bookKey = :bookKey and chapterIndex = :chapterIndex " +
            "order by sliceNo desc limit 1",
    )
    suspend fun latestSliceRow(bookKey: String, chapterIndex: Int): RaChapterSliceEntity?

    @Query("delete from ra_chapter_slice where analysisId = :analysisId")
    suspend fun deleteSlicesOfAnalysis(analysisId: String)

    @Query("select * from ra_chapter_slice where bookKey = :bookKey order by chapterIndex, sliceNo")
    suspend fun slicesOfBook(bookKey: String): List<RaChapterSliceEntity>

    @Query("delete from ra_chapter_slice where bookKey = :bookKey")
    suspend fun deleteSlicesOfBook(bookKey: String)

    // ---------------- ra_archive_entry ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntry(row: RaArchiveEntryEntity)

    @Query("select * from ra_archive_entry where bookKey = :bookKey and characterId = :characterId order by groupKey")
    suspend fun entriesOfCharacter(bookKey: String, characterId: String): List<RaArchiveEntryEntity>

    @Query("select * from ra_archive_entry where bookKey = :bookKey order by characterId, groupKey")
    suspend fun entriesOfBook(bookKey: String): List<RaArchiveEntryEntity>

    @Query("select * from ra_archive_entry where id = :id limit 1")
    suspend fun entry(id: String): RaArchiveEntryEntity?

    @Query("delete from ra_archive_entry where id = :id")
    suspend fun deleteEntry(id: String)

    @Query("update ra_archive_entry set stale = :stale, updatedAt = :updatedAt where bookKey = :bookKey and characterId = :characterId")
    suspend fun markCharacterStale(bookKey: String, characterId: String, stale: Boolean, updatedAt: Long)

    @Query("delete from ra_archive_entry where bookKey = :bookKey")
    suspend fun deleteEntriesOfBook(bookKey: String)

    // ---------------- ra_archive_task ----------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(row: RaArchiveTaskEntity)

    @Query("select * from ra_archive_task where bookKey = :bookKey and characterId = :characterId limit 1")
    suspend fun task(bookKey: String, characterId: String): RaArchiveTaskEntity?

    /**
     * 03 §4 可靠积压：PENDING 立即可取；FAILED 按 attempts 指数退避（30s × attempts，封顶 8 档），
     * 避免失败任务忙转打爆服务商。
     */
    @Query(
        "select * from ra_archive_task where (status = 'PENDING' and updatedAt <= :now) " +
            "or (status = 'FAILED' and updatedAt + (case when attempts > 8 then 8 else attempts end) * 30000 <= :now) " +
            "order by updatedAt limit :limit",
    )
    suspend fun dueTasks(limit: Int, now: Long): List<RaArchiveTaskEntity>

    /** 租约回收：进程崩溃留下的 RUNNING 超过租期后重新可消费（attempts 不清零）。 */
    @Query(
        "update ra_archive_task set status = 'PENDING', lastError = :error, updatedAt = :now " +
            "where status = 'RUNNING' and updatedAt < :cutoff",
    )
    suspend fun reclaimStale(now: Long, cutoff: Long, error: String): Int

    @Query("update ra_archive_task set status = 'RUNNING', updatedAt = :updatedAt where bookKey = :bookKey and characterId = :characterId and status in ('PENDING','FAILED')")
    suspend fun claimTask(bookKey: String, characterId: String, updatedAt: Long): Int

    @Query("update ra_archive_task set status = :status, attempts = :attempts, lastError = :error, updatedAt = :updatedAt where bookKey = :bookKey and characterId = :characterId")
    suspend fun updateTask(
        bookKey: String,
        characterId: String,
        status: String,
        attempts: Int,
        error: String,
        updatedAt: Long,
    )

    @Query("delete from ra_archive_task where bookKey = :bookKey")
    suspend fun deleteTasksOfBook(bookKey: String)

    // ---------------- ra_split_risk ----------------

    @Query("select * from ra_split_risk where id = :id limit 1")
    suspend fun risk(id: String): RaSplitRiskEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRisk(row: RaSplitRiskEntity)

    @Query("select * from ra_split_risk where bookKey = :bookKey and status = 'OPEN' order by createdAt")
    suspend fun openRisks(bookKey: String): List<RaSplitRiskEntity>

    @Query("select * from ra_split_risk where bookKey = :bookKey order by createdAt")
    suspend fun risksOfBook(bookKey: String): List<RaSplitRiskEntity>

    @Query("select * from ra_archive_task where bookKey = :bookKey")
    suspend fun tasksOfBook(bookKey: String): List<RaArchiveTaskEntity>

    @Query("delete from ra_split_risk where bookKey = :bookKey")
    suspend fun deleteRisksOfBook(bookKey: String)
}
