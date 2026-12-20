package io.legado.app.data.dao.readaloud

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import io.legado.app.data.entities.readaloud.RaDirectionAudioEntity
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity

@Dao
interface RaDirectionDao {

    @Query("select * from ra_direction_plan where analysisId = :analysisId and module = :module limit 1")
    suspend fun plan(analysisId: String, module: String): RaDirectionPlanEntity?

    @Query("select * from ra_direction_plan where bookKey = :bookKey and chapterIndex = :chapterIndex and module = :module order by directorRevision desc limit 1")
    suspend fun latestPlan(bookKey: String, chapterIndex: Int, module: String): RaDirectionPlanEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlan(entity: RaDirectionPlanEntity)

    @Query("update ra_direction_plan set status = 'STALE', updatedAt = :updatedAt where analysisId = :analysisId and module = 'PLAYBACK_BASE'")
    suspend fun stalePlaybackPlan(analysisId: String, updatedAt: Long)

    @Query("select * from ra_direction_plan where bookKey = :bookKey and chapterIndex = :chapterIndex")
    suspend fun plansOfChapter(bookKey: String, chapterIndex: Int): List<RaDirectionPlanEntity>

    @Query("select * from ra_direction_plan where bookKey = :bookKey and chapterIndex in (:indexes)")
    suspend fun plansOfChapters(bookKey: String, indexes: List<Int>): List<RaDirectionPlanEntity>

    @Query("select * from ra_direction_plan where bookKey = :bookKey")
    suspend fun plansOfBook(bookKey: String): List<RaDirectionPlanEntity>

    @Query("select * from ra_direction_line where planId in (select id from ra_direction_plan where bookKey = :bookKey)")
    suspend fun linesOfBook(bookKey: String): List<RaDirectionLineEntity>

    @Query("delete from ra_direction_plan where analysisId = :analysisId")
    suspend fun deletePlan(analysisId: String)

    // Publishing and invalidation both replace the child rows. Chunk for older SQLite bind limits.
    @Transaction
    suspend fun deletePlansCompletely(ids: List<String>) {
        ids.chunked(900).forEach { batch ->
            purgeShots(batch)
            purgeLines(batch)
            purgeAudio(batch)
            purgePlans(batch)
        }
    }

    @Query("DELETE FROM ra_storyboard_shot WHERE planId IN (:ids)")
    suspend fun purgeShots(ids: List<String>)

    @Query("DELETE FROM ra_direction_line WHERE planId IN (:ids)")
    suspend fun purgeLines(ids: List<String>)

    @Query("DELETE FROM ra_direction_audio WHERE planId IN (:ids)")
    suspend fun purgeAudio(ids: List<String>)

    @Query("DELETE FROM ra_direction_plan WHERE id IN (:ids)")
    suspend fun purgePlans(ids: List<String>)

    @Query("delete from ra_direction_plan where bookKey = :bookKey")
    suspend fun deletePlansOfBook(bookKey: String)

    @Query("select * from ra_direction_line where planId = :planId")
    suspend fun lines(planId: String): List<RaDirectionLineEntity>

    @Query("select * from ra_direction_line where planId = :planId and segmentId = :segmentId limit 1")
    suspend fun line(planId: String, segmentId: String): RaDirectionLineEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLines(entities: List<RaDirectionLineEntity>)

    @Query("select * from ra_direction_audio where planId = :planId order by idx")
    suspend fun audio(planId: String): List<RaDirectionAudioEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAudio(entities: List<RaDirectionAudioEntity>)

    @Query("delete from ra_direction_line where planId in (select id from ra_direction_plan where bookKey = :bookKey)")
    suspend fun deleteLinesOfBook(bookKey: String)

    @Query("delete from ra_direction_audio where planId in (select id from ra_direction_plan where bookKey = :bookKey)")
    suspend fun deleteAudioOfBook(bookKey: String)

    @Transaction
    suspend fun savePlan(
        plan: RaDirectionPlanEntity,
        lines: List<RaDirectionLineEntity>,
        audio: List<RaDirectionAudioEntity>,
    ) {
        upsertPlan(plan)
        purgeLines(listOf(plan.id))
        if (lines.isNotEmpty()) upsertLines(lines)
        purgeAudio(listOf(plan.id))
        if (audio.isNotEmpty()) upsertAudio(audio)
    }
}
