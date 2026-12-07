package io.legado.app.help.readaloud.fourstage

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaArchiveEntryEntity
import io.legado.app.data.entities.readaloud.RaArchiveTaskEntity
import io.legado.app.data.entities.readaloud.RaSplitRiskEntity
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.AiTaskKind
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.ValidateOutcome
import io.legado.app.help.readaloud.analysis.queueRefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * S4 档案后台增量更新：完全与开播解耦，按 (bookKey, characterId) 幂等合并，
 * 每批最多 6 人物；逐句绑 proofKey；绝不覆盖用户锁、绝不改身份/声线。
 */
class RaArchiveService(
    private val database: AppDatabase,
    private val build: RaBuildGateway,
    private val characters: RaCharacterGateway,
    private val ai: AiSpeechClient,
    private val models: AiModelRepository,
    private val configStore: AnalysisConfigStore,
) {

    private val dao get() = database.raArchiveDao

    /** S3 事务提交后调用：登记本章 dirty 任务；关闭/缺模型时静默不登记。 */
    suspend fun enqueueChapter(bookKey: String, chapterIndex: Int) = withContext(Dispatchers.IO) {
        val cfg = configStore.load()
        if (!cfg.archiveEnabled) return@withContext
        if (models.queueRefs("archive").isEmpty()) return@withContext
        val now = System.currentTimeMillis()
        for (actor in characters.charactersRaw(bookKey)) {
            if (actor.status.storageValue == "MERGED") continue
            val evidence = runCatching {
                build.evidenceOfCharacter(bookKey, actor.id, 400)
            }.getOrDefault(emptyList()).filter {
                it.sourceChapter == chapterIndex + 1 && it.scope == RaEvidenceScope.MAIN_TEXT
            }
            if (evidence.isEmpty()) continue
            val groups = evidence.mapNotNull(::groupOf).distinct()
            if (groups.isEmpty()) continue
            val digest = SpeechIdentity.cachedBodyHash(
                (evidence.map { it.id }.sorted() + groups.map { it.storage }.sorted()).joinToString("\u0000"),
            )
            val existing = dao.task(bookKey, actor.id)
            if (existing?.status == "RUNNING") continue
            dao.upsertTask(
                RaArchiveTaskEntity(
                    bookKey = bookKey,
                    characterId = actor.id,
                    targetGroupsJson = JSONArray(groups.map { it.storage }).toString(),
                    inputDigest = digest,
                    watermarkChapter = maxOf(existing?.watermarkChapter ?: -1, chapterIndex),
                    status = "PENDING",
                    attempts = existing?.attempts ?: 0,
                    lastError = "",
                    updatedAt = now,
                ),
            )
        }
    }

    /** 删除/撤销证物时标记受影响综述过期并重新入队（03 §4 撤证联动）。 */
    suspend fun markStaleAndRequeue(bookKey: String, characterId: String) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        dao.markCharacterStale(bookKey, characterId, true, now)
        val entries = dao.entriesOfCharacter(bookKey, characterId)
        val groups = entries.map { it.groupKey }.distinct()
        if (groups.isEmpty()) return@withContext
        val existing = dao.task(bookKey, characterId)
        val digest = SpeechIdentity.cachedBodyHash("stale|$bookKey|$characterId|$now")
        dao.upsertTask(
            RaArchiveTaskEntity(
                bookKey = bookKey,
                characterId = characterId,
                targetGroupsJson = JSONArray(groups).toString(),
                inputDigest = digest,
                watermarkChapter = existing?.watermarkChapter ?: -1,
                status = "PENDING",
                attempts = 0,
                lastError = "",
                updatedAt = now,
            ),
        )
    }

    /** 低优先级消费：每批最多 6 个人物任务。 */
    suspend fun processPending(): Boolean = withContext(Dispatchers.IO) {
        val cfg = configStore.load()
        if (!cfg.archiveEnabled) return@withContext false
        val refs = models.queueRefs("archive")
        if (refs.isEmpty()) return@withContext false
        val due = dao.dueTasks(6)
        if (due.isEmpty()) return@withContext false
        val tasks = due.mapNotNull { task ->
            val actor = characters.character(task.characterId) ?: return@mapNotNull null
            val groups = runCatching {
                val arr = JSONArray(task.targetGroupsJson)
                buildList { for (i in 0 until arr.length()) ObsGroup.of(arr.optString(i))?.let(::add) }
            }.getOrDefault(emptyList())
            if (groups.isEmpty()) return@mapNotNull null
            val suppressed = runCatching {
                database.raPlanADao.overrides(task.bookKey, actor.id)
                    .filter { it.deleted }
                    .mapTo(HashSet()) { it.fieldKey }
            }.getOrDefault(emptySet())
            val evidence = runCatching { build.evidenceOfCharacter(task.bookKey, actor.id, 400) }
                .getOrDefault(emptyList())
                .filter { it.scope == RaEvidenceScope.MAIN_TEXT }
            val proofs = ArrayList<Proof>()
            val suppressedKeys = ArrayList<String>()
            evidence.forEach { e ->
                val group = groupOf(e) ?: return@forEach
                if (group !in groups) return@forEach
                val pKey = "p${proofs.size + 1}"
                val isSuppressed = "retract:${io.legado.app.domain.model.readaloud.v4.RaPlanKey.of(e)}" in suppressed
                if (isSuppressed) {
                    suppressedKeys.add(pKey)
                } else {
                    proofs.add(Proof(pKey, group, e))
                }
            }
            if (proofs.isEmpty()) return@mapNotNull null
            val entries = dao.entriesOfCharacter(task.bookKey, actor.id)
            val locked = cfgArchiveLockedKeys(entries)
            val baseRevisions = entries.associate { it.id to it.baseRevision }
            TaskBundle(task, actor.displayName, groups, proofs, entries, locked, suppressedKeys, baseRevisions)
        }
        if (tasks.isEmpty()) return@withContext false
        val slot = "c1"
        val system = cfg.archivePrompt.ifBlank { FourStagePrompts.DEFAULT_S4 }
        val prompt = buildPrompt(slot, tasks)
        var failure = ""
        val context = AiSchedulerContext(
            AiTaskKind.ARCHIVE, AiPriority.P4_ENRICH, tasks.first().task.bookKey,
            tasks.map { it.task.watermarkChapter }, preemptible = true,
        )
        val decoded = ai.completeValidated(
            refs = refs,
            system = system,
            promptFactory = { prompt },
            logTag = "S4·档案更新",
            context = context,
            validate = { raw ->
                runCatching {
                    ArchiveContract.decode(raw, slot, tasks.associate { it.taskKey to ArchiveTask(
                        it.taskKey, it.groups.toSet(), it.proofs.mapTo(HashSet()) { p -> p.key },
                    ) })
                }.fold(
                    onSuccess = { ValidateOutcome(it) },
                    onFailure = { failure = it.localizedMessage ?: it.javaClass.simpleName; ValidateOutcome(null, failure) },
                )
            },
        )
        val now = System.currentTimeMillis()
        // 03 §4：关闭 archiveEnabled 时中止在途 S4 写入，保留历史综述。
        if (!configStore.load().archiveEnabled) return@withContext false
        if (decoded == null) {
            tasks.forEach { bundle ->
                val liveTask = dao.task(bundle.task.bookKey, bundle.task.characterId)
                if (liveTask != null && liveTask.inputDigest == bundle.task.inputDigest) {
                    dao.updateTask(bundle.task.bookKey, bundle.task.characterId, "FAILED",
                        bundle.task.attempts + 1, failure.take(200), now)
                }
            }
            return@withContext false
        }
        val byKey = tasks.associateBy { it.taskKey }
        decoded.groupBy { it.taskKey }.forEach { (taskKey, updates) ->
            val bundle = byKey[taskKey] ?: return@forEach
            // 03 §4 / N28 / N45 条件写守卫：若书籍被删、人物已被合并/删除、或任务期间有新事实到达导致 inputDigest/watermark 漂移，拒绝落盘过期综述。
            val liveActor = characters.character(bundle.task.characterId) ?: return@forEach
            if (liveActor.bookKey != bundle.task.bookKey || liveActor.status.storageValue == "MERGED") return@forEach
            val liveTask = dao.task(bundle.task.bookKey, bundle.task.characterId) ?: return@forEach
            if (liveTask.inputDigest != bundle.task.inputDigest ||
                liveTask.watermarkChapter > bundle.task.watermarkChapter
            ) return@forEach
            val proofs = bundle.proofs.associateBy { it.key }
            var watermark = bundle.task.watermarkChapter
            for (update in updates) {
                val entryId = archiveEntryId(bundle.task.bookKey, bundle.task.characterId, update.group)
                val existing = dao.entry(entryId)
                if (existing?.locked == true) continue
                val expectedRev = bundle.baseRevisions[entryId] ?: 0L
                if (existing != null && existing.baseRevision != expectedRev) continue
                val usedProofs = update.sentences.flatMap { it.proofKeys }.mapNotNull { proofs[it] }
                val grade = usedProofs.maxByOrNull { gradeRank(it.evidence.grade) }?.evidence?.grade ?: "C"
                val state = usedProofs.maxByOrNull { gradeRank(it.evidence.grade) }?.evidence?.state ?: "推定"
                dao.upsertEntry(
                    RaArchiveEntryEntity(
                        id = entryId,
                        bookKey = bundle.task.bookKey,
                        characterId = bundle.task.characterId,
                        groupKey = update.group.storage,
                        title = update.title,
                        operation = update.operation,
                        summary = update.summary,
                        sentencesJson = RaJsonCodec.encode(
                            update.sentences.map { sentence ->
                                sentence.copy(evidenceIds = sentence.proofKeys.mapNotNull { proofs[it]?.evidence?.id })
                            },
                        ),
                        periodsJson = RaJsonCodec.encode(update.periods),
                        grade = grade,
                        state = state,
                        locked = false,
                        stale = false,
                        watermarkChapter = maxOf(existing?.watermarkChapter ?: -1, bundle.task.watermarkChapter),
                        baseRevision = expectedRev + 1L,
                        updatedBy = "S4",
                        createdAt = existing?.createdAt ?: now,
                        updatedAt = now,
                    ),
                )
                watermark = maxOf(watermark, bundle.task.watermarkChapter)
            }
            dao.updateTask(bundle.task.bookKey, bundle.task.characterId, "DONE", bundle.task.attempts, "", now)
            database.raCharacterDao.updateArchiveMeta(
                bundle.task.characterId, watermark, now, "S4",
            )
        }
        AppLog.putAnalysis("【四阶段·S4】档案更新完成：任务 ${tasks.size}、条目 ${decoded.size}")
        true
    }

    private fun buildPrompt(slot: String, tasks: List<TaskBundle>): String {
        val root = JSONObject()
        val chapters = JSONObject()
        val arr = JSONArray()
        tasks.forEach { bundle ->
            val proofs = JSONArray()
            bundle.proofs.forEach { proof ->
                proofs.put(JSONObject().apply {
                    put("proofKey", proof.key)
                    put("group", proof.group.storage)
                    put("subKind", proof.evidence.subKind.ifBlank { proof.evidence.type.storageValue })
                    put("excerpt", proof.evidence.excerpt)
                    put("refs", JSONArray().apply { put(JSONArray().apply { put(proof.evidence.sourceChapter); put(proof.evidence.paragraphIndex) }) })
                    put("grade", proof.evidence.grade)
                    put("state", proof.evidence.state)
                    put("chapterLabel", "第${proof.evidence.sourceChapter}章")
                })
            }
            val previous = JSONArray()
            bundle.entries.forEach { entry ->
                previous.put(JSONObject().apply {
                    put("group", entry.groupKey)
                    put("summary", entry.summary)
                    put("sentences", entry.sentencesJson)
                })
            }
            arr.put(JSONObject().apply {
                put("taskKey", bundle.taskKey)
                put("actorKey", bundle.taskKey)
                put("watermark", bundle.task.watermarkChapter)
                put("targetGroups", JSONArray(bundle.groups.map { it.storage }))
                put("previousEntries", previous)
                put("proofs", proofs)
                put("lockedKeys", JSONArray(bundle.lockedKeys))
                put("suppressedProofKeys", JSONArray(bundle.suppressedKeys))
            })
        }
        chapters.put(slot, JSONObject().put("tasks", arr))
        root.put("chapters", chapters)
        return root.toString()
    }

    private fun cfgArchiveLockedKeys(entries: List<RaArchiveEntryEntity>): List<String> =
        entries.filter { it.locked }.map { "${it.groupKey}:${it.title}" }.distinct()

    private fun archiveEntryId(bookKey: String, characterId: String, group: ObsGroup): String =
        "ae_" + SpeechIdentity.cachedBodyHash("$bookKey|$characterId|${group.storage}").take(32)

    private fun gradeRank(grade: String) = when (grade) { "A" -> 4; "B" -> 3; "C" -> 2; "D" -> 1; else -> 0 }

    private fun groupOf(e: RaEvidence): ObsGroup? {
        if (e.groupKey.isNotBlank()) return ObsGroup.of(e.groupKey)
        val kind = runCatching {
            org.json.JSONArray(e.anchorsJson).optJSONObject(0)?.optString("kind").orEmpty()
        }.getOrDefault("")
        if (kind.isNotBlank()) ObservationContract.normalizeSubKind(kind)?.let { return it.first }
        return when (e.type) {
            RaEvidenceType.APPEARANCE -> ObsGroup.APPEARANCE
            RaEvidenceType.RELATION -> ObsGroup.RELATION
            RaEvidenceType.VOICE_STATE -> ObsGroup.BEHAVIOR
            RaEvidenceType.ATTRIBUTE -> e.subKind.takeIf { it.isNotBlank() }
                ?.let { ObservationContract.normalizeSubKind(it)?.first } ?: ObsGroup.IDENTITY
            else -> ObsGroup.IDENTITY
        }
    }

    private data class Proof(val key: String, val group: ObsGroup, val evidence: RaEvidence)

    private data class TaskBundle(
        val task: RaArchiveTaskEntity,
        val actorName: String,
        val groups: List<ObsGroup>,
        val proofs: List<Proof>,
        val entries: List<RaArchiveEntryEntity>,
        val lockedKeys: List<String>,
        val suppressedKeys: List<String> = emptyList(),
        val baseRevisions: Map<String, Long> = emptyMap(),
    ) {
        val taskKey: String get() = "t_${task.characterId}"
    }
}
