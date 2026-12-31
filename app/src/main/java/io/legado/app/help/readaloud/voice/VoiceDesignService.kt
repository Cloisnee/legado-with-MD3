package io.legado.app.help.readaloud.voice

import androidx.room.withTransaction
import io.legado.app.constant.AppLog
import io.legado.app.help.readaloud.analysis.ModelAttempts
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.voice.VoiceDesignRouteResolver.Route
import io.legado.app.help.readaloud.voice.VoiceDesignScheduler.Key
import kotlinx.coroutines.*

class VoiceDesignService(
    private val db: AppDatabase, private val cards: CharacterCardRepository, private val gate: RaBuildGenerationGate,
    private val routes: VoiceDesignRouteResolver, private val clients: VoiceDesignClients,
    private val refs: VoiceRefAudioProcessor, private val deletes: CloudVoiceDeletes, val scheduler: VoiceDesignScheduler,
    private val planA: RaPlanARepository, private val characters: io.legado.app.domain.gateway.RaCharacterGateway,
) {
    /** 读取已经保存的参考音；按完整媒体计算实际时长。 */
    suspend fun referenceSeconds(book: String, relative: String): Int? = withContext(Dispatchers.IO) {
        val file = refs.file(book, relative) ?: return@withContext null
        runCatching { kotlin.math.round(VoiceRefAudioProcessor.normalize(file.readBytes()).seconds).toInt() }
            .getOrNull()?.takeIf { it > 0 }
    }

    fun preheat(book: String, ids: List<String>, generation: Long) {
        scheduler.launch {
            try { ensureDesigned(book, ids, generation, preheat = true) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { AppLog.putAnalysis("【S2·声音设计】预热失败，开口时重新检查") }
        }
    }
    suspend fun ensureDesigned(book: String, ids: List<String>, generation: Long, preheat: Boolean = false) {
        val route = routes.current() ?: return
        if (!gate.isCurrent(book, generation)) return
        deletes.replay()
        val roots = linkedSetOf<String>()
        for (id in ids) {
            var next = id
            val seen = mutableSetOf<String>()
            while (seen.add(next)) {
                val card = cards.card(next)?.takeIf { it.bookKey == book && it.roleType == "核心" } ?: break
                val old = cards.voice(next)
                if (old?.locked == true || old?.source in setOf("user", "manual", "user-keep", "user-pool") || old.valid(book)) break
                val doc = cards.document(card) ?: break
                val from = doc.voiceFrom
                if (preheat && (from != null || doc.base.bodyForm.value == "非人形")) break
                if (from == null) { roots.add(next); break }
                next = from
            }
        }
        if (route.design == null) {
            if (roots.isNotEmpty()) AppLog.putAnalysis("【声音设计】未配置声音设计模型，已有专属声线不变")
            return
        }
        val jobs = roots.map { request(book, it, generation, route, false) }
        val failed = jobs.map { it.await() }.filter { it.isFailure }
        if (failed.isNotEmpty()) AppLog.putAnalysis("【${if (preheat) "S2" else "S3"}·声音设计】${failed.size}/${jobs.size} 失败，已有绑定保留：${failed.first().exceptionOrNull()?.voiceReason()}")
    }
    /** 两个人物入口共用一个事务，先提交池绑定和跟随者，再释放没有使用者的旧音色。 */
    suspend fun usePool(book: String, id: String, tag: String, entry: String) = withContext(Dispatchers.IO) {
        require(tag.isNotBlank()) { "未选择声线" }
        val generation = gate.generation()
        check(gate.withPublication(book, generation) {
            var previous: RaCardVoiceEntity? = null
            planA.applyUserOverride(book, id, "voice", tag, false, true) {
                val card = requireNotNull(cards.card(id)?.takeIf { it.bookKey == book }) { "角色已不存在" }
                previous = cards.voice(id)
                characters.setDefaultVoice(id, tag, entry)
                if (previous?.voiceMode != "pool") updateBorrowers(requireNotNull(cards.voice(id)))
                cards.recordChange(book, id, card.lastChapter, "VOICE", "手动设置声线：$tag")
            }
            previous?.let { releaseUnused(it) }
            true
        } == true) { "书籍已变更" }
    }

    suspend fun redesign(book: String, id: String): Result<Unit> = withContext(Dispatchers.IO) {
        val route = routes.current() ?: return@withContext Result.failure(IllegalStateException("请先开启 AI 声音设计并配齐模型"))
        deletes.replay()
        if (route.design == null) return@withContext Result.failure(VoiceFailure("未配置声音设计模型"))
        request(book, id, gate.generation(), route, true).await()
    }
    private fun RaCardVoiceEntity?.valid(book: String) = this != null && bookKey == book && voiceMode != "pool"
    private fun request(book: String, id: String, generation: Long, route: Route, manual: Boolean) =
        scheduler.schedule(Key(book, id, generation, route.stamp), requireNotNull(route.design).provider) {
            check(gate.isCurrent(book, generation)) { "书籍已变更" }
            val card = requireNotNull(cards.card(id)?.takeIf { it.bookKey == book && it.roleType == "核心" }) { "仅核心角色可设计声线" }
            val doc = cards.document(card)
            require(doc?.voiceFrom == null) { "借声角色请在源卡设计声线" }
            val old = cards.voice(id)
            if (!manual && (old?.locked == true || old?.source in setOf("user", "manual", "user-keep", "user-pool") || old.valid(book))) return@schedule
            val prompt = VoiceDesignPromptBuilder.build(card, doc)
            val ref = requireNotNull(route.design)
            check(routes.current()?.stamp == route.stamp) { "模型分配已改变，请重新选择" }
            val owner = ref.provider.owner
            val operation = "$book:$id:${old?.voiceRevision ?: 0}:${ref.model.modelId}"
            if (manual) deletes.clearUnaccepted(owner, operation)
            var slot = deletes.pending(owner, operation)
            var published = false
            var deployed = false
            var failedDeployment = false
            val attempts = ModelAttempts(ref.model)
            try {
                val result = attempts.run {
                    check(gate.isCurrent(book, generation) && routes.current()?.stamp == route.stamp && cards.voice(id) == old) { "设计任务已变更" }
                    var submitted = false
                    try {
                        clients.design(ref, prompt, slot, saveToCloud = route.clone == null, beforeCreate = {
                            deletes.markSubmitted(owner, operation)
                            submitted = true
                        }, onPreview = { cloud, bytes ->
                            deletes.savePreview(owner, cloud, bytes)
                        }) { created ->
                            deletes.remember(owner, operation, created)
                            slot = created
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        if (submitted && slot == null) {
                            if (e is VoiceFailure && e.status in 400..499 && e.status != 408) deletes.clearUnaccepted(owner, operation)
                            else throw VoiceFailure("声音创建结果未确认，已停止以免重复扣费")
                        }
                        throw e
                    }
                }
                deployed = true
                slot?.let { deletes.ready(owner, it) }
                // 只允许恢复同一创建操作的完整样本，绝不借用上一副声线的旧样本。
                val bytes = result.audioBytes.takeIf { it.isNotEmpty() } ?: slot?.let { deletes.preview(owner, it) }
                if (bytes == null && VoiceSynthPlatforms.resolve(ref.provider)?.id == "moss_vd")
                    throw VoiceFailure("已创建云端声线，但未取得有效试听音频，已停止以免重复创建")
                val clip = bytes?.let(VoiceRefAudioProcessor::normalize)
                val transcript = if (clip == null) "" else result.refTranscript.ifBlank { SAMPLE }
                if (route.clone != null) require(clip != null) { "设计平台没有返回参考音" }
                else require(result.cloudVoiceId.isNotBlank()) { "缺少云端音色 ID" }
                currentCoroutineContext().ensureActive()
                gate.withPublication(book, generation) {
                    withContext(NonCancellable) {
                        var path = ""
                        try {
                            if (clip != null) path = refs.save(book, id, clip)
                            db.withTransaction {
                                val dao = db.characterCardDao
                                check(dao.voice(id) == old && dao.cardByInternalId(id)?.let { it.bookKey == book && it.cardRevision == card.cardRevision && it.roleType == "核心" && it.cardDocumentJson == card.cardDocumentJson } == true && gate.isCurrent(book, generation)) { "声线已变更" }
                                check(routes.current()?.stamp == route.stamp) { "模型分配已改变，请重新选择" }
                                val binding = (old ?: RaCardVoiceEntity(id, book)).copy(
                                    voiceMode = if (route.clone == null) "design_cloud" else "design_local",
                                    designProviderId = owner, designModelId = ref.model.modelId,
                                    localRefPath = path, refTranscript = transcript, cloudVoiceId = if (route.clone == null) result.cloudVoiceId else "",
                                    designPromptSnapshot = prompt, castingGender = card.gender, castingAge = card.ageBand,
                                    castingRoleType = card.roleType, voiceRevision = (old?.voiceRevision ?: 0) + 1,
                                    source = if (manual) "user-design" else "design", voiceFromCardId = null,
                                    locked = manual, updatedAt = System.currentTimeMillis())
                                dao.upsertVoice(binding)
                                if (manual && planA.override(book, id, "voice") != null) {
                                    planA.setOverride(book, id, "voice", "", deleted = true, locked = false)
                                }
                                updateBorrowers(binding)
                            }
                            published = true
                            if (old != null) releaseUnused(old)
                        } catch (e: Exception) {
                            if (!published && path.isNotBlank()) refs.file(book, path)?.delete()
                            throw e
                        }
                    }
                } ?: error("书籍已删除")
            } catch (e: VoiceFailure) {
                failedDeployment = e.deploymentFailed
                throw VoiceFailure("${e.message}（${attempts.summary()}）", e.status, e.retry, e.invalid)
            } finally {
                withContext(NonCancellable) {
                    slot?.let {
                        when {
                            failedDeployment -> deletes.retireFailed(owner, operation, it)
                            published && route.clone == null -> deletes.complete(owner, it, true)
                            deployed || !gate.isCurrent(book,generation) || routes.current()?.stamp != route.stamp -> deletes.enqueue(owner, it, ref.model.modelId)
                            else -> deletes.complete(owner, it, false)
                        }
                    }
                }
            }
        }

    // 专属源重抽或转池时同步跟随者；纯池之间仍遵循一次复制契约。
    internal suspend fun updateBorrowers(binding: RaCardVoiceEntity) {
        val dao = db.characterCardDao
        val rows = dao.voicesOfBook(binding.bookKey).groupBy { it.voiceFromCardId }
        val seen = mutableSetOf<String>()
        val pending = ArrayDeque(listOf(binding.internalCardId))
        while (pending.isNotEmpty()) {
            val key = pending.removeFirst()
            if (!seen.add(key)) continue
            for (row in rows[key].orEmpty()) if (!row.locked && row.internalCardId != binding.internalCardId) {
                dao.upsertVoice(binding.copy(internalCardId = row.internalCardId, voiceFromCardId = key,
                    createdAt = row.createdAt, source = "voiceFrom", locked = false, voiceRevision = row.voiceRevision + 1))
                pending.add(row.internalCardId)
            }
        }
    }
    suspend fun releaseUnused(old: RaCardVoiceEntity) {
        val rows = cards.voicesOfBook(old.bookKey)
        if (old.cloudVoiceId.isNotBlank() && rows.none { it.designProviderId == old.designProviderId && it.cloudVoiceId == old.cloudVoiceId })
            deletes.enqueue(old.designProviderId, old.cloudVoiceId, old.designModelId)
        if (old.localRefPath.isNotEmpty() && rows.none { it.localRefPath == old.localRefPath }) {
            refs.file(old.bookKey, old.localRefPath)?.delete()
            reconcileClones()
        }
    }
    suspend fun deleteCloudVoiceBestEffort(providerId: String, cloudVoiceId: String) = deletes.enqueue(providerId, cloudVoiceId)
    internal fun reconcileClones() { deletes.replay() }
    internal fun count(book: String) = scheduler.count(book)
    fun cancelBook(book: String) { scheduler.cancelBook(book); deletes.replay() }
}
