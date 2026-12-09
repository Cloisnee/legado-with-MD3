package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.readaloud.RaPlanADao
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.entities.readaloud.RaArchiveTaskEntity
import io.legado.app.data.entities.readaloud.RaStageCheckpointEntity
import io.legado.app.data.entities.readaloud.RaUserOverrideEntity
import io.legado.app.domain.model.readaloud.v4.RaStageCheckpoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import org.json.JSONArray

import java.security.MessageDigest

/**
 * 方案 A 的本地真源：1A/1B 阶段断点、用户权威覆盖与可逆身份事件。
 * 断点只服务未完成的工作版本；已发布章节仍以 ra_chapter_build / ra_chapter_analysis 指针为准。
 */
class RaPlanARepository(
    private val database: AppDatabase,
    private val dao: RaPlanADao,
) {

    suspend fun checkpoint(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        stage: String,
        generation: Long,
    ): RaStageCheckpoint? = withContext(Dispatchers.IO) {
        dao.checkpoint(bookKey, sourceKey, chapterIndex, contentHash, stage, generation)?.let { row ->
            RaStageCheckpoint(
                stage = row.stage,
                payloadJson = row.payloadJson,
                modelId = row.modelId,
                inputFingerprint = row.inputFingerprint,
                parentDigest = row.parentDigest,
                generation = row.generation,
                createdAt = row.createdAt,
            )
        }
    }

    suspend fun saveCheckpoint(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        stage: String,
        generation: Long,
        semanticVersion: String,
        inputFingerprint: String,
        parentDigest: String,
        payloadJson: String,
        modelId: String = "",
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val key = listOf(bookKey, sourceKey, chapterIndex, contentHash, stage, generation)
            .joinToString("|")
        dao.upsertCheckpoint(
            RaStageCheckpointEntity(
                id = "cp_" + digest(key).take(32),
                bookKey = bookKey,
                sourceKey = sourceKey,
                chapterIndex = chapterIndex,
                contentHash = contentHash,
                stage = stage,
                generation = generation,
                semanticVersion = semanticVersion,
                inputFingerprint = inputFingerprint,
                parentDigest = parentDigest,
                payloadJson = payloadJson,
                modelId = modelId,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    /** 供已有 Room 事务内调用：不切线程。 */
    suspend fun clearChapterInTransaction(bookKey: String, chapterIndex: Int) {
        dao.deleteChapterCheckpoints(bookKey, chapterIndex)
    }

    suspend fun clearChapter(bookKey: String, sourceKey: String, chapterIndex: Int, contentHash: String) =
        withContext(Dispatchers.IO) {
            dao.deleteChapterCheckpoints(bookKey, sourceKey, chapterIndex, contentHash)
        }

    suspend fun clearChapter(bookKey: String, chapterIndex: Int) = withContext(Dispatchers.IO) {
        dao.deleteChapterCheckpoints(bookKey, chapterIndex)
    }

    suspend fun clearBook(bookKey: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            dao.deleteBookCheckpoints(bookKey)
            dao.deleteOverridesOfBook(bookKey)
            dao.deleteEventsOfBook(bookKey)
        }
    }

    suspend fun overrides(bookKey: String, characterId: String): List<RaUserOverrideEntity> =
        withContext(Dispatchers.IO) { dao.overrides(bookKey, characterId) }

    suspend fun overridesOfBook(bookKey: String): List<RaUserOverrideEntity> =
        withContext(Dispatchers.IO) { dao.overridesOfBook(bookKey) }

    suspend fun override(bookKey: String, characterId: String, fieldKey: String): RaUserOverrideEntity? =
        withContext(Dispatchers.IO) { dao.override(bookKey, characterId, fieldKey) }

    suspend fun setOverride(
        bookKey: String,
        characterId: String,
        fieldKey: String,
        value: String,
        deleted: Boolean,
        locked: Boolean,
        source: String = "user",
    ): RaUserOverrideEntity = withContext(Dispatchers.IO) {
        val previous = dao.override(bookKey, characterId, fieldKey)
        val now = System.currentTimeMillis()
        val entity = RaUserOverrideEntity(
            id = previous?.id ?: ("ov_" + digest("$bookKey|$characterId|$fieldKey").take(32)),
            bookKey = bookKey,
            subjectKey = characterId,
            fieldKey = fieldKey,
            value = value,
            deleted = deleted,
            locked = locked,
            source = source,
            revision = (previous?.revision ?: 0L) + 1,
            createdAt = previous?.createdAt ?: now,
            updatedAt = now,
        )
        dao.upsertOverride(entity)
        entity
    }

    /** 一次用户动作 = 一次覆盖写入 + 一条可审计事件，同一事务。 */
    suspend fun applyUserOverride(
        bookKey: String,
        characterId: String,
        fieldKey: String,
        value: String,
        deleted: Boolean,
        locked: Boolean,
        reason: String = "",
        write: suspend () -> Unit = {},
    ): RaUserOverrideEntity = withContext(Dispatchers.IO) {
        database.withTransaction {
            val previous = dao.override(bookKey, characterId, fieldKey)
            write()
            val now = System.currentTimeMillis()
            val entity = RaUserOverrideEntity(
                id = previous?.id ?: ("ov_" + digest("$bookKey|$characterId|$fieldKey").take(32)),
                bookKey = bookKey,
                subjectKey = characterId,
                fieldKey = fieldKey,
                value = value,
                deleted = deleted,
                locked = locked,
                source = "user",
                revision = (previous?.revision ?: 0L) + 1,
                createdAt = previous?.createdAt ?: now,
                updatedAt = now,
            )
            dao.upsertOverride(entity)
            if (deleted) {
                database.raArchiveDao.markCharacterStale(bookKey, characterId, true, now)
                requeueArchive(bookKey, characterId, entity.revision, now)
            }
            dao.upsertEvent(
                RaIdentityEventEntity(
                    id = "ev_" + digest("$bookKey|$characterId|$fieldKey|${entity.revision}|$now").take(32),
                    bookKey = bookKey,
                    op = if (deleted) "SUPPRESS" else "FIELD",
                    targetId = characterId,
                    source = "USER",
                    beforeJson = previous?.let {
                        "{\"value\":\"${it.value.escape()}\",\"deleted\":${it.deleted},\"locked\":${it.locked}}"
                    } ?: "{}",
                    afterJson = "{\"value\":\"${value.escape()}\",\"deleted\":$deleted,\"locked\":$locked}",
                    reason = reason,
                    createdAt = now,
                ),
            )
            entity
        }
    }

    /**
     * 03 §4 撤证联动：用户抑制立即把受影响综述标 stale，并把该角色有效组重新入队。
     * 摘要带覆盖 revision，在途 S4 的 inputDigest 必然失配，晚回不写。
     */
    private suspend fun requeueArchive(bookKey: String, characterId: String, revision: Long, now: Long) {
        val entries = database.raArchiveDao.entriesOfCharacter(bookKey, characterId)
        val existing = database.raArchiveDao.task(bookKey, characterId)
        val groups = LinkedHashSet<String>()
        entries.forEach { entry -> entry.groupKey.takeIf { it.isNotBlank() }?.let(groups::add) }
        runCatching {
            val arr = JSONArray(existing?.targetGroupsJson.orEmpty())
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(groups::add)
        }
        if (groups.isEmpty()) return
        database.raArchiveDao.upsertTask(
            RaArchiveTaskEntity(
                bookKey = bookKey,
                characterId = characterId,
                targetGroupsJson = JSONArray(groups.toList()).toString(),
                inputDigest = "user|$bookKey|$characterId|$revision|$now",
                watermarkChapter = existing?.watermarkChapter ?: -1,
                status = "PENDING",
                attempts = 0,
                lastError = "",
                updatedAt = now,
            ),
        )
    }

    suspend fun archiveProposals(bookKey: String, characterId: String) = withContext(Dispatchers.IO) {
        database.raArchiveDao.proposalsOfCharacter(bookKey, characterId)
    }

    suspend fun evidenceSummaries(bookKey: String, characterId: String): List<RaEvidence> = withContext(Dispatchers.IO) {
        database.raBuildDao.archiveEvidence(bookKey, characterId, Int.MAX_VALUE, 0).map { it.toDomain() }
    }

    suspend fun evidencePage(bookKey: String, characterId: String, offset: Int, limit: Int): List<RaEvidence> =
        withContext(Dispatchers.IO) { database.raBuildDao.archiveEvidence(bookKey, characterId, limit, offset).map { it.toDomain() } }

    suspend fun evidenceById(bookKey: String, id: String): RaEvidence? = withContext(Dispatchers.IO) {
        database.raBuildDao.evidenceByIds(listOf(id)).singleOrNull { it.bookKey == bookKey }?.toDomain()
    }

    suspend fun eventsForActor(bookKey: String, actor: String): List<RaIdentityEventEntity> =
        withContext(Dispatchers.IO) { dao.eventsForActor(bookKey, actor) }

    suspend fun appearances(bookKey: String, characterId: String): Pair<Set<Int>, Set<Int>> = withContext(Dispatchers.IO) {
        val chapters = database.raBuildDao.allBuildsOf(bookKey).filter { it.state == "IDENTITY_READY" }
            .associate { it.analysisId to it.chapterIndex }
        val spoken = database.raBuildDao.segmentsOfCharacter(characterId).filter { it.roleType != "narrator" }
            .mapNotNull { chapters[it.analysisId] }.toSet()
        val mentioned = database.raBuildDao.localMentionsOfCharacter(characterId).mapNotNull { chapters[it.analysisId] }.toSet()
        spoken to mentioned
    }

    suspend fun events(bookKey: String, limit: Int = 100): List<RaIdentityEventEntity> =
        withContext(Dispatchers.IO) { dao.events(bookKey, limit) }

    suspend fun event(bookKey: String, id: String): RaIdentityEventEntity? =
        withContext(Dispatchers.IO) { dao.event(bookKey, id) }

    companion object {
        fun digest(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }

        private fun String.escape(): String =
            replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")
    }
}
