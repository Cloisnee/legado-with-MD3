package io.legado.app.help.readaloud.fourstage

import androidx.room.withTransaction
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
import io.legado.app.domain.model.readaloud.v4.semanticOverrideKeys
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.AiTaskKind
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.ValidateOutcome
import io.legado.app.help.readaloud.analysis.queueRefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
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

    /**
     * S3 事务提交后调用：登记本章 dirty 任务。
     * 关闭 archiveEnabled 或暂缺模型也必须保留有效 dirty（03 §4）；开关只影响消费，不影响登记。
     */
    suspend fun enqueueChapter(bookKey: String, chapterIndex: Int) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        database.withTransaction {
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
                // 用户覆盖 revision 参与 dirty 摘要：撤证/改字段后，在途 S4 的旧摘要必然失配。
                // 身份 revision 同理：合并/拆分后旧任务不得再写综述。
                val overrideRevision = runCatching {
                    database.raPlanADao.overrides(bookKey, actor.id).maxOfOrNull { it.revision } ?: 0L
                }.getOrDefault(0L)
                val identityRevision = runCatching {
                    database.raCharacterDao.character(actor.id)?.identityRevision ?: 0L
                }.getOrDefault(0L)
                val digest = SpeechIdentity.cachedBodyHash(
                    (evidence.map { it.id }.sorted() + groups.map { it.storage }.sorted() +
                        "user:$overrideRevision" + "identity:$identityRevision").joinToString("\u0000"),
                )
                val existing = dao.task(bookKey, actor.id)
                val previousGroups = runCatching {
                    val arr = JSONArray(existing?.targetGroupsJson.orEmpty())
                    buildList { for (i in 0 until arr.length()) ObsGroup.of(arr.optString(i))?.let(::add) }
                }.getOrDefault(emptyList())
                val mergedGroups = (previousGroups + groups).distinct()
                dao.upsertTask(
                    RaArchiveTaskEntity(
                        bookKey = bookKey,
                        characterId = actor.id,
                        targetGroupsJson = JSONArray(mergedGroups.map { it.storage }).toString(),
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

    private val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<kotlinx.coroutines.Job>()

    /** 关闭开关/删书立即取消在途 S4，不等末尾不写；保留历史综述。 */
    suspend fun cancelInFlight() {
        inFlight.toList().forEach { it.cancel(CancellationException("档案整理已关闭")) }
    }

    /** 兼容旧二进制调用：无上下文版本。 */
    suspend fun processPending(): Boolean = processPending(null)

    companion object {
        /** 进程崩溃留下的 RUNNING 租约：超过该时长回收重排，避免永久卡死。 */
        private const val RUNNING_LEASE_MS = 10 * 60_000L

        /** 设置重开/补模型/启动后的显式唤醒；无模型或开关关闭时静默返回。 */
        suspend fun wake() {
            val service = runCatching {
                org.koin.core.context.GlobalContext.get().get<RaArchiveService>()
            }.getOrNull() ?: return
            runCatching { service.processPending() }
        }

        /** 设置关闭/删书时取消在途 S4；没有实例时静默。 */
        suspend fun cancelInFlightGlobal() {
            val service = runCatching {
                org.koin.core.context.GlobalContext.get().get<RaArchiveService>()
            }.getOrNull() ?: return
            runCatching { service.cancelInFlight() }
        }
    }

    /** 低优先级消费：每批最多 6 个人物任务；[contextOverride] 让 S4 继承父会话 fence/控制链。 */
    suspend fun processPending(contextOverride: AiSchedulerContext? = null): Boolean = withContext(Dispatchers.IO) {
        val cfg = configStore.load()
        if (!cfg.archiveEnabled) return@withContext false
        val refs = models.queueRefs("archive")
        if (refs.isEmpty()) return@withContext false
        val wakeNow = System.currentTimeMillis()
        dao.reclaimStale(wakeNow, wakeNow - RUNNING_LEASE_MS, "租约过期，重新入队")
        val due = dao.dueTasks(6, wakeNow)
        if (due.isEmpty()) return@withContext false
        val claimNow = System.currentTimeMillis()
        var skippedLocked = false
        val tasks = database.withTransaction {
            due.mapNotNull { task ->
                val live = dao.task(task.bookKey, task.characterId) ?: return@mapNotNull null
                if (live.inputDigest != task.inputDigest || live.updatedAt != task.updatedAt || live.status == "RUNNING") return@mapNotNull null
                val actor = characters.character(task.characterId) ?: return@mapNotNull null
                val groups = runCatching {
                    val arr = JSONArray(task.targetGroupsJson)
                    buildList { for (i in 0 until arr.length()) ObsGroup.of(arr.optString(i))?.let(::add) }
                }.getOrDefault(emptyList())
                if (groups.isEmpty()) return@mapNotNull null
                val entries = dao.entriesOfCharacter(task.bookKey, actor.id)
                val lockedGroups = entries.filter { it.locked }.mapTo(HashSet()) { it.groupKey }
                val activeGroups = groups.filterNot { it.storage in lockedGroups }
                if (activeGroups.isEmpty()) {
                    dao.updateTask(task.bookKey, actor.id, "DONE", task.attempts, "用户已锁定全部目标组", claimNow)
                    skippedLocked = true
                    return@mapNotNull null
                }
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
                var proofSeq = 0
                evidence.forEach { e ->
                    val group = groupOf(e) ?: return@forEach
                    if (group !in activeGroups) return@forEach
                    // 句柄命名空间与 suppressedProofKeys 共用：抑制叶也占用独立编号，绝不与有效句柄碰撞。
                    val pKey = "p${++proofSeq}"
                    val isSuppressed = e.semanticOverrideKeys().any { it in suppressed }
                    if (isSuppressed) {
                        suppressedKeys.add(pKey)
                    } else {
                        proofs.add(Proof(pKey, group, e))
                    }
                }
                if (proofs.isEmpty()) {
                    dao.updateTask(task.bookKey, actor.id, "DONE", task.attempts, "无有效待整理证物", claimNow)
                    skippedLocked = true
                    return@mapNotNull null
                }
                val locked = cfgArchiveLockedKeys(entries)
                val baseRevisions = entries.associate { it.id to it.baseRevision }
                // 原子领取：并发发布入口只能有一个把 PENDING/FAILED 改成 RUNNING。
                if (dao.claimTask(task.bookKey, task.characterId, claimNow) == 0) return@mapNotNull null
                TaskBundle(task, actor.displayName, activeGroups, proofs, entries, locked, suppressedKeys, baseRevisions)
            }
        }
        if (tasks.isEmpty()) return@withContext skippedLocked
        val slot = "c1"
        val system = cfg.archivePrompt.ifBlank { FourStagePrompts.DEFAULT_S4 }
        val prompt = buildPrompt(slot, tasks)
        var failure = ""
        val context = contextOverride?.copy(
            kind = AiTaskKind.ARCHIVE,
            priority = AiPriority.P4_ENRICH,
            bookKey = tasks.first().task.bookKey,
            chapters = tasks.map { it.task.watermarkChapter },
            preemptible = true,
        ) ?: AiSchedulerContext(
            AiTaskKind.ARCHIVE, AiPriority.P4_ENRICH, tasks.first().task.bookKey,
            tasks.map { it.task.watermarkChapter }, preemptible = true,
        )
        try {
            val decoded = kotlinx.coroutines.coroutineScope {
                val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                if (job != null) inFlight.add(job)
                try {
                    ai.completeValidated(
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
                } finally {
                    if (job != null) inFlight.remove(job)
                }
            }
            val now = System.currentTimeMillis()
            // 03 §4：关闭 archiveEnabled 时中止在途 S4 写入，保留历史综述。
            if (!configStore.load().archiveEnabled) return@withContext false
            if (context.fence?.reason != null || context.canDispatch?.invoke() == false) return@withContext false
            if (decoded == null) {
                database.withTransaction { tasks.forEach { bundle ->
                    val liveTask = dao.task(bundle.task.bookKey, bundle.task.characterId)
                    if (liveTask?.status == "RUNNING" && liveTask.updatedAt == claimNow && liveTask.inputDigest == bundle.task.inputDigest) {
                        dao.updateTask(bundle.task.bookKey, bundle.task.characterId, "PENDING",
                            bundle.task.attempts + 1, failure.take(200),
                            now + minOf(bundle.task.attempts + 1, 8) * 30_000L)
                    }
                } }
                return@withContext false
            }
            val byKey = tasks.associateBy { it.taskKey }
            val answeredKeys = decoded.mapTo(HashSet()) { it.taskKey }
            database.withTransaction { tasks.filter { it.taskKey !in answeredKeys }.forEach { bundle ->
                val live = dao.task(bundle.task.bookKey, bundle.task.characterId) ?: return@forEach
                if (live.status == "RUNNING" && live.updatedAt == claimNow && live.inputDigest == bundle.task.inputDigest) {
                    dao.updateTask(
                        bundle.task.bookKey, bundle.task.characterId, "PENDING",
                        bundle.task.attempts, "模型未返回该人物更新", now,
                    )
                }
            } }
            database.withTransaction {
                decoded.groupBy { it.taskKey }.forEach { (taskKey, updates) ->
                    val bundle = byKey[taskKey] ?: return@forEach
                    // 03 §3：提交事务首行重验身份/任务/覆盖 revision；不能用事务外的旧快照。
                    val liveActor = database.raCharacterDao.character(bundle.task.characterId) ?: return@forEach
                    if (liveActor.bookKey != bundle.task.bookKey || liveActor.status == "MERGED") return@forEach
                    val liveTask = dao.task(bundle.task.bookKey, bundle.task.characterId) ?: return@forEach
                    if (liveTask.status != "RUNNING" || liveTask.updatedAt != claimNow ||
                        liveTask.inputDigest != bundle.task.inputDigest ||
                        liveTask.watermarkChapter > bundle.task.watermarkChapter
                    ) return@forEach
                    val proofs = bundle.proofs.associateBy { it.key }
                    // 在途期间新增撤证：提交前重读用户抑制，绝不把已撤事实写成新鲜综述。
                    val revoked = runCatching {
                        database.raPlanADao.overrides(bundle.task.bookKey, bundle.task.characterId)
                            .filter { it.deleted }
                            .mapTo(HashSet()) { it.fieldKey }
                    }.getOrDefault(emptySet())
                    var watermark = bundle.task.watermarkChapter
                    val completedGroups = LinkedHashSet<ObsGroup>()
                    for (update in updates) {
                        if (update.group !in bundle.groups) continue
                        val entryId = archiveEntryId(bundle.task.bookKey, bundle.task.characterId, update.group)
                        val existing = dao.entry(entryId)
                        if (existing?.locked == true || dao.entriesOfCharacter(bundle.task.bookKey, bundle.task.characterId)
                                .any { it.locked && it.groupKey == update.group.storage }) {
                            completedGroups.add(update.group)
                            continue
                        }
                        val expectedRev = bundle.baseRevisions[entryId] ?: 0L
                        if (existing != null && existing.baseRevision != expectedRev) continue
                        val usedProofs = update.sentences.flatMap { it.proofKeys }.mapNotNull { proofs[it] }
                        if (usedProofs.isEmpty() || usedProofs.any { proof ->
                                proof.evidence.semanticOverrideKeys().any { key -> key in revoked }
                            }
                        ) continue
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
                        completedGroups.add(update.group)
                        watermark = maxOf(watermark, bundle.task.watermarkChapter)
                    }
                    val latest = dao.task(bundle.task.bookKey, bundle.task.characterId) ?: return@forEach
                    if (latest.inputDigest != bundle.task.inputDigest) return@forEach
                    val lockedNow = dao.entriesOfCharacter(bundle.task.bookKey, bundle.task.characterId)
                        .filter { it.locked }.mapTo(HashSet()) { it.groupKey }
                    val remaining = bundle.groups.filterNot { it in completedGroups || it.storage in lockedNow }
                    if (remaining.isEmpty()) {
                        dao.updateTask(bundle.task.bookKey, bundle.task.characterId, "DONE", bundle.task.attempts, "", now)
                    } else {
                        // 漏组必须保留 dirty 与旧综述，绝不能把整任务标 DONE 后永远丢失。
                        dao.upsertTask(
                            latest.copy(
                                targetGroupsJson = JSONArray(remaining.map { it.storage }).toString(),
                                status = "PENDING",
                                lastError = "漏组：${remaining.joinToString("、") { it.storage }}",
                                updatedAt = now,
                            ),
                        )
                    }
                    if (completedGroups.isNotEmpty()) {
                        database.raCharacterDao.updateArchiveMeta(
                            bundle.task.characterId, watermark, now, "S4",
                        )
                    }
                }
            }
            AppLog.putAnalysis("【四阶段·S4】档案更新完成：任务 ${tasks.size}、条目 ${decoded.size}")
            true
        } finally {
            // 正常提交、被新章 supersede 的任务不动；取消/关闭/父 fence/抛错立即释放本次租约。
            withContext(NonCancellable) {
                database.withTransaction {
                    tasks.forEach { bundle ->
                        val live = dao.task(bundle.task.bookKey, bundle.task.characterId)
                        if (live?.status == "RUNNING" && live.inputDigest == bundle.task.inputDigest && live.updatedAt == claimNow) {
                            dao.updateTask(live.bookKey, live.characterId, "PENDING", live.attempts,
                                "在途任务中止，保留待整理", System.currentTimeMillis())
                        }
                    }
                }
            }
        }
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
