package io.legado.app.data.dao.readaloud

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.entities.readaloud.RaStageCheckpointEntity
import io.legado.app.data.entities.readaloud.RaUserOverrideEntity

@Dao
interface RaPlanADao {

    @Query(
        "select * from ra_stage_checkpoint where bookKey = :bookKey and sourceKey = :sourceKey " +
            "and chapterIndex = :chapterIndex and contentHash = :contentHash and stage = :stage " +
            "and generation = :generation limit 1",
    )
    suspend fun checkpoint(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        stage: String,
        generation: Long,
    ): RaStageCheckpointEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCheckpoint(entity: RaStageCheckpointEntity)

    @Query(
        "delete from ra_stage_checkpoint where bookKey = :bookKey and sourceKey = :sourceKey " +
            "and chapterIndex = :chapterIndex and contentHash = :contentHash",
    )
    suspend fun deleteChapterCheckpoints(bookKey: String, sourceKey: String, chapterIndex: Int, contentHash: String)

    @Query("delete from ra_stage_checkpoint where bookKey = :bookKey")
    suspend fun deleteBookCheckpoints(bookKey: String)

    @Query("delete from ra_stage_checkpoint where bookKey = :bookKey and chapterIndex = :chapterIndex")
    suspend fun deleteChapterCheckpoints(bookKey: String, chapterIndex: Int)

    @Query("select * from ra_user_override where bookKey = :bookKey and subjectKey = :subjectKey order by fieldKey")
    suspend fun overrides(bookKey: String, subjectKey: String): List<RaUserOverrideEntity>

    @Query("select * from ra_user_override where bookKey = :bookKey order by subjectKey, fieldKey")
    suspend fun overridesOfBook(bookKey: String): List<RaUserOverrideEntity>

    @Query(
        "select * from ra_user_override where bookKey = :bookKey and subjectKey = :subjectKey " +
            "and fieldKey = :fieldKey limit 1",
    )
    suspend fun override(bookKey: String, subjectKey: String, fieldKey: String): RaUserOverrideEntity?

    @Query("select * from ra_user_override where id = :id limit 1")
    suspend fun overrideById(id: String): RaUserOverrideEntity?

    @Query("select * from ra_identity_event where id = :id limit 1")
    suspend fun eventById(id: String): RaIdentityEventEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOverride(entity: RaUserOverrideEntity)

    @Query("delete from ra_user_override where bookKey = :bookKey and subjectKey = :subjectKey and fieldKey = :fieldKey")
    suspend fun deleteOverride(bookKey: String, subjectKey: String, fieldKey: String)

    @Query("delete from ra_user_override where bookKey = :bookKey")
    suspend fun deleteOverridesOfBook(bookKey: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEvent(entity: RaIdentityEventEntity)

    @Query("select * from ra_identity_event where bookKey = :bookKey order by createdAt desc limit :limit")
    suspend fun events(bookKey: String, limit: Int): List<RaIdentityEventEntity>

    @Query("select * from ra_identity_event where bookKey = :bookKey and (sourceId = :actor or targetId = :actor) order by createdAt desc, id")
    suspend fun eventsForActor(bookKey: String, actor: String): List<RaIdentityEventEntity>

    @Query("select * from ra_identity_event where bookKey = :bookKey and id = :id limit 1")
    suspend fun event(bookKey: String, id: String): RaIdentityEventEntity?

    @Query("delete from ra_identity_event where bookKey = :bookKey")
    suspend fun deleteEventsOfBook(bookKey: String)
}
