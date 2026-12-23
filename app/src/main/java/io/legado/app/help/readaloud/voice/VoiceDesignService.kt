package io.legado.app.help.readaloud.voice

import androidx.room.withTransaction
import io.legado.app.constant.AppLog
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
    /** 读取已经保存的参考音；短样本可能未经截断，不应一律标作 9 秒。 */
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
                if (old?.locked == true || old.valid(book)) break
                val doc = cards.document(card) ?: break
                val from = doc.voiceFrom
                if (preheat && (from != null || doc.base.bodyForm.value == "非人形")) break
                if (from == null) { roots.add(next); break }
                next = from
            }
        }
        val jobs = roots.map { request(book, it, generation, route, false) }
        val failed = jobs.map { it.await() }.filter { it.isFailure }
        if (failed.isNotEmpty()) AppLog.putAnalysis("【${if (preheat) "S2" else "S3"}·声音设计】${failed.size}/${jobs.size} 失败，回落音色池：${failed.first().exceptionOrNull()?.javaClass?.simpleName}")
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
        request(book, id, gate.generation(), route, true).await()
    }
    private fun RaCardVoiceEntity?.valid(book: String) = this != null && when (voiceMode) {
        "design_local" -> refs.file(book, localRefPath) != null
        "design_cloud" -> cloudVoiceId.isNotBlank()
        else -> false
    }
    private fun request(book: String, id: String, generation: Long, route: Route, manual: Boolean) =
        scheduler.schedule(Key(book, id), route.design.provider) {
            check(gate.isCurrent(book, generation)) { "书籍已变更" }
            val card = requireNotNull(cards.card(id)?.takeIf { it.bookKey == book && it.roleType == "核心" }) { "仅核心角色可设计声线" }
            val doc = cards.document(card)
            require(doc?.voiceFrom == null) { "借声角色请在源卡设计声线" }
            val old = cards.voice(id)
            if (!manual && (old?.locked == true || old.valid(book))) return@schedule
            val prompt = VoiceDesignPromptBuilder.build(card, doc)
            val ref = route.design
            val result = if (ref.model.timeoutMs == 0L) clients.design(ref, prompt) else
                withTimeoutOrNull(ref.model.timeoutMs) { clients.design(ref, prompt) } ?: error("设计超时")
            var published = false
            try {
                val clip = result.audioBytes.takeIf { it.isNotEmpty() }?.let(VoiceRefAudioProcessor::normalize)
                if (route.clone != null) require(clip != null) { "设计平台没有返回参考音" }
                else require(result.cloudVoiceId.isNotBlank()) { "缺少云端音色 ID" }
                currentCoroutineContext().ensureActive()
                gate.withPublication(book, generation) {
                    withContext(NonCancellable) {
                        val original = refs.file(book, old?.localRefPath.orEmpty())?.takeIf { it.name == "$id.mp3" }
                        val backup = original?.readBytes()
                        var wrote = false
                        try {
                            db.withTransaction {
                                val dao = db.characterCardDao
                                check(dao.voice(id) == old && dao.cardByInternalId(id)?.bookKey == book && gate.isCurrent(book, generation)) { "声线已变更" }
                                val path = clip?.let { refs.save(book, id, it).also { wrote = true } }.orEmpty()
                                val binding = (old ?: RaCardVoiceEntity(id, book)).copy(
                                    voiceMode = if (route.clone == null) "design_cloud" else "design_local",
                                    designProviderId = ref.provider.id, designModelId = ref.model.modelId,
                                    localRefPath = path, refTranscript = result.refTranscript, cloudVoiceId = result.cloudVoiceId,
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
                            if (old != null && old.cloudVoiceId != result.cloudVoiceId) releaseUnused(old)
                        } catch (e: Exception) {
                            if (!published && wrote) {
                                if (backup == null) refs.file(book, VoiceRefAudioProcessor.path(book, id))?.delete()
                                else refs.save(book, id, VoiceRefAudioProcessor.Clip(backup, 0.0))
                            }
                            throw e
                        }
                    }
                } ?: error("书籍已删除")
            } finally {
                if (!published && result.cloudVoiceId.isNotBlank()) deletes.enqueue(ref.provider.id, result.cloudVoiceId, ref.provider.platform)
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
            deleteCloudVoiceBestEffort(old.designProviderId, old.cloudVoiceId)
        if (old.localRefPath.isNotEmpty() && rows.none { it.localRefPath == old.localRefPath }) refs.file(old.bookKey, old.localRefPath)?.delete()
    }
    suspend fun deleteCloudVoiceBestEffort(providerId: String, cloudVoiceId: String) = deletes.enqueue(providerId, cloudVoiceId)
    fun cancelBook(book: String) { scheduler.cancelBook(book); deletes.replay() }
}
