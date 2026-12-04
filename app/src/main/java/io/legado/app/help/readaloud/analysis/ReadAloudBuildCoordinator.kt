package io.legado.app.help.readaloud.analysis

import io.legado.app.constant.AppLog
import io.legado.app.data.dao.BookChapterDao
import io.legado.app.data.dao.BookDao
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.sourceKeyOf
import io.legado.app.domain.gateway.RaBookIdentityGateway
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaBuildInput
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.readaloud.v4.RaAnalysisOrigin
import io.legado.app.domain.model.readaloud.v4.RaAnalysisStatus
import io.legado.app.domain.model.readaloud.v4.RaChapterBuild
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import io.legado.app.domain.model.readaloud.v4.isTerminalFailure
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isLocal
import io.legado.app.help.readaloud.analysis.v4.BatchAnalysisRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 朗读建库总调度（02 §1/§6/§7）：统一前后台建库。
 *
 * 前台：当前章 + 预加载章，允许触发阅读器既有下载；P0/P1/P2。
 * 后台：只消费已缓存正文，按锚点选批、有会话额度；缓存落盘事件唤醒。
 * 生命周期挂在 [io.legado.app.service.BaseReadAloudService]。
 */
class ReadAloudBuildCoordinator(
    private val pipeline: SpeechAnalysisPipelineV4,
    private val batch: BatchAnalysisRunner,
    private val textProvider: ChapterTextProvider,
    private val raBuild: RaBuildGateway,
    private val bookIdentity: RaBookIdentityGateway,
    private val bookDao: BookDao,
    private val bookChapterDao: BookChapterDao,
    private val readAloudSettings: ReadAloudSettingsGateway,
    private val analysisConfig: AnalysisConfigStore,
    private val jobs: ChapterJobRegistry,
    private val catalog: ReadAloudCatalogRepository,
) {

    data class ReadyEvent(
        val bookUrl: String,
        val chapterIndex: Int,
        val usedAi: Boolean,
        val message: String,
    )

    enum class BackgroundState {
        RUNNING,
        WAITING_CACHE,
        WAITING_MODELS,
        BUDGET_REACHED,
        PAUSED,
        STOPPED,
    }

    data class BuildStatus(
        val state: BackgroundState = BackgroundState.STOPPED,
        val budgetLeft: Int = 0,
        val builtChapters: Int = 0,
        val cachedPending: Int = 0,
        val bookUrl: String = "",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val _events = MutableSharedFlow<ReadyEvent>(extraBufferCapacity = 32)
    val events = _events.asSharedFlow()
    private val _status = MutableStateFlow(BuildStatus())
    val status = _status.asStateFlow()

    private class Session(
        val id: Long,
        val owner: Any?,
        val book: Book,
        val bookKey: String,
        val sourceKey: String,
        var window: Window,
        val buildGeneration: Long,
        var budgetLeft: Int,
        var paused: Boolean,
        var playbackEpoch: Long,
        var blockOnFailure: Boolean,
        val fence: AnalysisDispatchFence = AnalysisDispatchFence(),
    ) {
        /** 3A 可线性化阻断：非普通暂停，只有用户明确重开才解除。 */
        var strongHold: String? = null
        var stopping = false
        /** 后台 worker 正在等模型/解析配置；恢复播放时保持 WAITING_MODELS，不改写成 RUNNING。 */
        @Volatile var awaitingModels = false
        val foregroundWake = Channel<Unit>(Channel.CONFLATED)
        val pendingForeground = LinkedHashMap<Int, ForegroundTask>()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val modelWake = Channel<Unit>(Channel.CONFLATED)
        var worker: Job? = null
        var activeJob: Job? = null
        var activeChapter: Int? = null
        var background: Job? = null
        var watcher: Job? = null
        var configWatcher: Job? = null
        // 只由后台 worker 访问。记录同正文的 READY 或已达重试上限的 FAILED。
        val verifiedCache = HashMap<Int, VerifiedCache>()
        val changedCache = ConcurrentHashMap<Int, Any>()
    }

    private data class VerifiedCache(val build: RaChapterBuild, val modifiedAt: Long)

    private data class Window(val anchor: Int, val chapters: IntRange, val generation: Long = 0)

    private data class ForegroundTask(
        val book: Book,
        val bookKey: String,
        val sourceKey: String,
        val chapterIndex: Int,
        val priority: AiPriority,
        val force: Boolean,
        val buildGeneration: Long,
        val sessionId: Long? = null,
        val cacheRefresh: Boolean = false,
    ) {
        val bookUrl: String get() = book.bookUrl
    }

    private class StartIntent(
        val id: Long,
        val owner: Any?,
        val book: Book,
        val sourceKey: String,
        var anchor: Int,
        var chapter: Int,
        var paused: Boolean,
        val buildGeneration: Long,
        val blockOnFailure: Boolean,
        var holdReason: String? = null,
    ) {
        var job: Job? = null
    }

    private var pendingStart: StartIntent? = null
    private var session: Session? = null
    private var sessionRequest = 0L

    // ---------------- 生命周期 ----------------

    /** The returned epoch is required by the preparation callback; config/cache events cannot reopen it. */
    fun startSession(
        book: Book,
        chapterIndex: Int,
        paused: Boolean = false,
        owner: Any? = null,
        buildGeneration: Long = raBuild.generation(),
        blockOnFailure: Boolean = false,
        retryBlocked: Boolean = false,
    ): Long? = synchronized(lock) {
        val snapshot = book.copy()
        val sourceKey = sourceKeyOf(snapshot)
        if (!raBuild.canResolveBookUrl(snapshot.bookUrl, buildGeneration)) return@synchronized null
        val existing = session
        val same = existing?.takeIf { !it.stopping && it.owner === owner &&
            it.book.bookUrl == snapshot.bookUrl && it.sourceKey == sourceKey &&
            raBuild.canUseGeneration(it.bookKey, chapterIndex, it.buildGeneration) }
        val pending = pendingStart?.takeIf { it.owner === owner && it.book.bookUrl == snapshot.bookUrl && it.sourceKey == sourceKey }
        if (!retryBlocked) {
            if (pending?.holdReason != null) return@synchronized pending.id
            if (same?.strongHold != null) return@synchronized same.playbackEpoch
        }
        val request = ++sessionRequest
        pendingStart?.job?.cancel()
        pendingStart = null
        if (same != null && same.strongHold == null) {
            same.playbackEpoch = request
            same.blockOnFailure = blockOnFailure
            same.paused = paused
            moveWindow(same, chapterIndex)
            if (!paused) enqueueWindow(same, retryActive = true)
            same.wake.trySend(Unit)
            setStatus(activeState(same), same)
            return@synchronized request
        }
        if (existing != null && !existing.stopping) stop(existing, if (same == null) "换书或来源" else "重新开播")
        val intent = StartIntent(request, owner, snapshot, sourceKey, chapterIndex, chapterIndex, paused,
            buildGeneration, blockOnFailure)
        pendingStart = intent
        intent.job = scope.launch { beginSession(intent) }
        request
    }

    private suspend fun beginSession(intent: StartIntent) {
        val bookKey = bookIdentity.keyOf(intent.book.bookUrl, intent.sourceKey, intent.buildGeneration)
        if (bookKey == null) {
            synchronized(lock) { if (pendingStart === intent) pendingStart = null }
            return
        }
        val cfg = runCatching { analysisConfig.load() }.getOrElse {
            if (it is CancellationException) throw it
            AnalysisConfigStore.Config()
        }
        synchronized(lock) {
            if (pendingStart !== intent) return
            pendingStart = null
            if (!raBuild.canUseGeneration(bookKey, intent.chapter, intent.buildGeneration)) return
            val old = session
            val remainingBudget = old?.takeIf { it.owner === intent.owner && it.bookKey == bookKey &&
                it.sourceKey == intent.sourceKey && it.strongHold != null }?.budgetLeft
            val s = Session(
                intent.id, intent.owner, intent.book, bookKey, intent.sourceKey,
                Window(intent.anchor, intent.chapter..intent.chapter + preloadCount()),
                intent.buildGeneration, remainingBudget ?: cfg.bgSessionBudget, intent.paused,
                intent.id, intent.blockOnFailure,
            )
            s.strongHold = intent.holdReason
            intent.holdReason?.let { s.fence.close(it); s.paused = true }
            session = s
            startForegroundWorker(s)
            enqueueWindow(s)
            startContentWatcher(s)
            if (s.budgetLeft > 0) startBackgroundWorker(s)
            setStatus(activeState(s), s)
            if (old != null && old.book.bookUrl != s.book.bookUrl) {
                AppLog.putAnalysis("【V4·后台】切换书籍：${s.book.name}")
            }
        }
    }

    fun onChapterChanged(bookUrl: String, chapterIndex: Int, owner: Any? = null, sourceKey: String? = null) = synchronized(lock) {
        pendingStart?.takeIf { it.owner === owner && it.book.bookUrl == bookUrl &&
            (sourceKey == null || it.sourceKey == sourceKey) }?.let { intent ->
            if (chapterIndex != intent.chapter && chapterIndex != intent.chapter + 1) intent.anchor = chapterIndex
            intent.chapter = chapterIndex
            return@synchronized
        }
        session?.takeIf { it.owner === owner && !it.stopping && it.book.bookUrl == bookUrl &&
            (sourceKey == null || it.sourceKey == sourceKey) }
            ?.let { moveWindow(it, chapterIndex) }
        Unit
    }

    private fun preloadCount(): Int = runCatching { readAloudSettings.currentSettings.audioPreDownloadNum }
        .getOrDefault(2).coerceIn(0, 10)

    private fun moveWindow(s: Session, chapterIndex: Int) {
        val old = s.window
        val previous = old.chapters.first
        if (chapterIndex == previous) return
        val chapters = chapterIndex..chapterIndex + preloadCount()
        s.window = Window(if (chapterIndex == previous + 1) old.anchor else chapterIndex, chapters, old.generation + 1)
        if (s.activeChapter !in chapters) s.activeJob?.cancel()
        s.pendingForeground.clear()
        enqueueWindow(s)
        s.wake.trySend(Unit)
        setStatus(activeState(s), s)
    }

    fun pauseBackground(owner: Any? = null) = setPaused(true, owner)

    fun resumeBackground(owner: Any? = null) = setPaused(false, owner)

    private fun setPaused(paused: Boolean, owner: Any?) = synchronized(lock) {
        pendingStart?.takeIf { it.owner === owner }?.paused = paused
        session?.takeIf { it.owner === owner && !it.stopping }?.let { s ->
            s.paused = paused
            s.wake.trySend(Unit)
            setStatus(activeState(s), s)
        }
        Unit
    }

    /**
     * 3A：当前章确定不可播时，在共享协调点先立阻断栅栏，再让 worker 停止领章。
     * 不是普通暂停，也不 stop 整个服务；只有用户明确重开才解除。
     */
    fun holdForPlaybackBlock(owner: Any?, epoch: Long, chapter: Int, reason: String): Boolean = synchronized(lock) {
        pendingStart?.takeIf { it.owner === owner && it.id == epoch && it.chapter == chapter }?.let {
            it.holdReason = reason
            it.paused = true
            _status.value = BuildStatus(state = BackgroundState.PAUSED, bookUrl = it.book.bookUrl)
            return@synchronized true
        }
        val s = session?.takeIf { it.owner === owner && it.playbackEpoch == epoch && !it.stopping &&
            it.window.chapters.first == chapter } ?: return@synchronized false
        hold(s, reason)
        true
    }

    // Called under the session lock before the foreground worker can pick the next request.
    private fun hold(s: Session, reason: String) {
        if (s.strongHold != null) return
        s.strongHold = reason
        s.paused = true
        s.fence.close("开播阻断")
        s.pendingForeground.clear()
        s.activeJob?.cancel(CancellationException("开播阻断"))
        s.background?.cancel(CancellationException("开播阻断"))
        pipeline.cancelDeferredAudio(s.bookKey, s.fence)
        setStatus(BackgroundState.PAUSED, s)
        AppLog.putAnalysis("【V4·3A】开播阻断：原因=$reason")
    }

    fun playbackBlockReason(owner: Any?, epoch: Long): String? = synchronized(lock) {
        pendingStart?.takeIf { it.owner === owner && it.id == epoch }?.holdReason
            ?: session?.takeIf { it.owner === owner && it.playbackEpoch == epoch && !it.stopping }?.strongHold
    }

    internal fun playbackContext(owner: Any?, epoch: Long): AiSchedulerContext? = synchronized(lock) {
        val s = session?.takeIf { it.owner === owner && it.playbackEpoch == epoch && !it.stopping } ?: return@synchronized null
        AiSchedulerContext(AiTaskKind.DIRECTOR, AiPriority.P3_BACKGROUND, s.bookKey,
            listOf(s.window.chapters.first), preemptible = true, sourceKey = s.sourceKey, fence = s.fence)
    }

    private suspend fun blockCurrentFailure(task: ForegroundTask, failure: String) {
        val config = analysisConfig.load()
        if (config.fallbackDefaultVoice) return
        val label = label(task)
        synchronized(lock) {
            val s = session?.takeIf { it.id == task.sessionId && !it.stopping && it.blockOnFailure &&
                it.window.chapters.first == task.chapterIndex } ?: return
            hold(s, "$label $failure")
        }
    }

    // 等模型期间保持 WAITING_MODELS：恢复播放不能把状态误写成 RUNNING。
    private fun activeState(s: Session): BackgroundState = when {
        s.strongHold != null -> BackgroundState.PAUSED
        s.awaitingModels -> BackgroundState.WAITING_MODELS
        else -> BackgroundState.RUNNING
    }

    /** 停止领取新任务；返回仍需收尾的任务。 */
    fun stopSession(owner: Any? = null): List<Job> = synchronized(lock) {
        val starting = pendingStart?.takeIf { it.owner === owner }?.let {
            pendingStart = null
            it.job?.also { job -> job.cancel() }
        }
        val current = session?.takeIf { it.owner === owner } ?: return@synchronized listOfNotNull(starting)
        stop(current, "停止会话")
        setStatus(BackgroundState.STOPPED, current)
        listOfNotNull(starting, current.worker, current.background, current.watcher, current.configWatcher)
    }

    // Called under lock; cancellation closes registered sockets without waiting for their readers.
    private fun stop(s: Session, reason: String) {
        s.stopping = true
        s.fence.close(reason)
        s.background?.cancel(CancellationException(reason))
        s.watcher?.cancel()
        s.configWatcher?.cancel()
        s.pendingForeground.clear()
        s.worker?.cancel(CancellationException(reason))
        s.foregroundWake.close()
        pipeline.cancelDeferredAudio(s.bookKey, s.fence)
    }

    fun reanalyze(bookUrl: String, chapterIndex: Int) {
        val buildGeneration = raBuild.generation()
        scope.launch {
            val book = bookDao.getBook(bookUrl) ?: return@launch
            val sourceKey = sourceKeyOf(book)
            val bookKey = bookIdentity.keyOf(bookUrl, sourceKey, buildGeneration) ?: return@launch
            if (!raBuild.canUseGeneration(bookKey, chapterIndex, buildGeneration)) return@launch
            val task = ForegroundTask(book, bookKey, sourceKey, chapterIndex,
                AiPriority.P0_CURRENT, force = true, buildGeneration = buildGeneration)
            val queued = synchronized(lock) {
                val s = session?.takeIf { !it.stopping && it.book.bookUrl == bookUrl &&
                    it.sourceKey == sourceKey && it.bookKey == bookKey } ?: return@synchronized false
                if (s.strongHold != null) return@synchronized true
                s.pendingForeground[chapterIndex] = task.copy(sessionId = s.id)
                s.foregroundWake.trySend(Unit)
                true
            }
            if (!queued) processForeground(task)
        }
    }

    // ---------------- 前台 ----------------

    private fun startForegroundWorker(s: Session) {
        s.worker = scope.launch {
            while (isActive) {
                val job = synchronized(lock) {
                    if (session !== s || s.stopping) return@synchronized null
                    if (s.strongHold != null) return@synchronized null
                    // Pick by priority when the worker is free, not when a cache event arrives.
                    val task = s.pendingForeground.values.minByOrNull { it.priority.level }
                        ?: return@synchronized null
                    s.pendingForeground.remove(task.chapterIndex)
                    launch(start = CoroutineStart.LAZY) { processForeground(task) }.also {
                        s.activeJob = it
                        s.activeChapter = task.chapterIndex
                    }
                }
                if (job == null) {
                    if (s.foregroundWake.receiveCatching().isClosed) break
                    continue
                }
                job.start()
                job.join()
                synchronized(lock) {
                    s.activeJob = null
                    s.activeChapter = null
                    session?.wake?.trySend(Unit)
                }
            }
        }
    }

    private fun enqueueWindow(s: Session, retryActive: Boolean = false) {
        if (s.strongHold != null) return
        s.window.chapters.forEach { chapter ->
            // LAZY 任务领到后还可能没 start；取消中的任务则不能再为新窗口交付。
            // retryActive：用户重新点播同一章时，即使它正在跑也要在当前任务收尾后补排一次，
            // 失败的章因此能立即重析，已就绪的章毫秒级命中缓存。
            if (!retryActive && chapter == s.activeChapter &&
                s.activeJob?.let { !it.isCancelled && !it.isCompleted } == true
            ) {
                return@forEach
            }
            enqueueForeground(s, chapter, cacheRefresh = false)
        }
    }

    private fun priorityInWindow(window: Window, chapter: Int): AiPriority = when (chapter - window.chapters.first) {
        0 -> AiPriority.P0_CURRENT
        1 -> AiPriority.P1_NEXT
        else -> AiPriority.P2_PRELOAD
    }

    // Called under lock. Each queued task reads the latest body on acquisition.
    private fun enqueueForeground(s: Session, chapter: Int, cacheRefresh: Boolean) {
        if (session !== s || s.stopping || s.strongHold != null || chapter in s.pendingForeground) return
        s.pendingForeground[chapter] = ForegroundTask(
            s.book, s.bookKey, s.sourceKey, chapter, priorityInWindow(s.window, chapter),
            force = false, buildGeneration = s.buildGeneration, sessionId = s.id, cacheRefresh = cacheRefresh,
        )
        s.foregroundWake.trySend(Unit)
    }

    private fun refreshPriority(task: ForegroundTask): AiPriority? = synchronized(lock) {
        val s = session ?: return@synchronized null
        if (s.id != task.sessionId || s.stopping || s.strongHold != null || task.chapterIndex !in s.window.chapters ||
            !raBuild.canUseGeneration(task.bookKey, task.chapterIndex, task.buildGeneration)
        ) return@synchronized null
        priorityInWindow(s.window, task.chapterIndex)
    }

    private suspend fun processForeground(task: ForegroundTask) {
        if (!raBuild.canUseGeneration(task.bookKey, task.chapterIndex, task.buildGeneration)) return
        if (task.sessionId != null && refreshPriority(task) == null) return
        val beforeLoad = raBuild.getBuild(task.bookKey, task.sourceKey, task.chapterIndex)
        val text = textProvider.load(task.book, task.chapterIndex, allowDownload = !task.cacheRefresh)
        if (text == null) {
            if (!task.cacheRefresh) markNoContent(task.bookUrl, task.bookKey, task.sourceKey,
                task.chapterIndex, beforeLoad, task.buildGeneration)
            if (!task.cacheRefresh && bookChapterDao.getChapter(task.bookUrl, task.chapterIndex)?.isVolume == false) {
                blockCurrentFailure(task, "正文不可用")
            }
            return
        }
        val flight = ChapterJobRegistry.Key(task.bookKey, task.sourceKey, task.chapterIndex, text.contentHash,
            SpeechAnalysisPipelineV4.RESOLVER_VERSION, stage = "EXTRACT")
        val key = if (task.force) flight.copy(stage = "REANALYZE-${System.nanoTime()}") else flight
        jobs.withForeground(flight) { finishForeground(task, text, key) }
        currentCoroutineContext().ensureActive()
        if (text.matchesContent()) return
        // Let the worker pick by priority again, including any current chapter queued in flight.
        synchronized(lock) {
            val s = session ?: return@synchronized
            val priority = refreshPriority(task) ?: return@synchronized
            // 已有排队任务时不再覆盖：它会在领取时读取最新正文，比旧的 cacheRefresh 副本更准。
            if (s.pendingForeground[task.chapterIndex] == null) {
                s.pendingForeground[task.chapterIndex] = task.copy(priority = priority, cacheRefresh = true)
            }
            s.foregroundWake.trySend(Unit)
        }
    }

    private suspend fun finishForeground(
        task: ForegroundTask,
        text: ChapterTextProvider.Text,
        key: ChapterJobRegistry.Key,
    ) {
        val fence = synchronized(lock) { session?.takeIf { it.id == task.sessionId }?.fence }
        if (task.sessionId != null && fence == null) return
        val input = RaBuildInput(task.buildGeneration, matchesContent = { fence?.reason == null && text.matchesContent() })
        repeat(3) { attempt ->
            if (task.cacheRefresh && refreshPriority(task) == null) return
            if (!raBuild.canUseGeneration(task.bookKey, task.chapterIndex, input.generation) || !input.matchesContent()) return
            val build = if (task.force) null else raBuild.getBuild(task.bookKey, task.sourceKey, task.chapterIndex)
            if (!task.force) {
                if (reuseSavedAnalysis(task.bookKey, task.sourceKey, text, build, input, allowCrossSource = false) != null) {
                    emitReady(task, text, message = "已就绪", usedAi = true)
                    return
                }
                val analysis = build?.analysisId?.let { raBuild.analysisById(it) }
                if (build?.contentHash == text.contentHash && analysis?.resolverVersion == SpeechAnalysisPipelineV4.RESOLVER_VERSION) {
                    if (build.state == RaChapterState.IDENTITY_READY && analysis.status == RaAnalysisStatus.RESOLVED &&
                        (analysis.origin != RaAnalysisOrigin.CROSS_SOURCE_REUSE ||
                            raBuild.getAnalysis(task.bookKey, task.sourceKey, task.chapterIndex,
                                text.contentHash, analysis.resolverVersion)?.id == analysis.id)
                    ) {
                        if (!task.cacheRefresh) emitReady(task, text, message = "已就绪", usedAi = true)
                        return
                    }
                    if (build.state == RaChapterState.EXTRACTED) {
                        val local = batch.convergeExisting(task.bookKey, task.sourceKey,
                            listOf(text.toBatchText(task.bookUrl, input)), task.priority, fence = fence)
                        if (task.chapterIndex in local.ready) {
                            emitReady(task, text, message = "已就绪", usedAi = true)
                            return
                        }
                    }
                }
                if (task.cacheRefresh && build?.contentHash == text.contentHash && build.state == RaChapterState.FAILED) {
                    return // A save event alone does not retry a terminal failure of identical text.
                }
                if (attempt == 0) {
                    val reusedSource = reuseSavedAnalysis(task.bookKey, task.sourceKey, text, build, input,
                        allowCrossSource = true)
                    if (reusedSource != null) {
                        val sameSource = reusedSource == task.sourceKey
                        if (!sameSource) {
                            AppLog.putAnalysis("【V4·${labelFor(task)}·换源复用】同正文分析来自 $reusedSource")
                        }
                        emitReady(task, text, message = if (sameSource) "已就绪" else "换源复用", usedAi = sameSource)
                        return
                    }
                }
            }
            when (val acquire = jobs.acquire(key)) {
                is ChapterJobRegistry.Acquire.Join -> {
                    // 重新核对当前指针，接管期间可能已经提交观察包或切换了正文版本。
                    acquire.result.await()
                }
                is ChapterJobRegistry.Acquire.Owner -> {
                    try {
                        // A background ticket can publish and complete before foreground acquires it.
                        if (!task.force && raBuild.getBuild(task.bookKey, task.sourceKey, task.chapterIndex) != build) {
                            acquire.ticket.complete(ChapterJobRegistry.Outcome.CANCELLED)
                            return@repeat
                        }
                        val result = pipeline.run(
                            bookUrl = task.bookUrl,
                            bookName = task.book.name,
                            bookKey = task.bookKey,
                            sourceKey = task.sourceKey,
                            chapterIndex = task.chapterIndex,
                            paragraphs = text.paragraphs,
                            prevChapterText = text.prevText,
                            nextChapterText = text.nextText,
                            force = task.force,
                            aiContext = AiSchedulerContext(
                                kind = AiTaskKind.STAGE1,
                                priority = task.priority,
                                bookKey = task.bookKey,
                                chapters = listOf(task.chapterIndex),
                                preemptible = false,
                                sourceKey = task.sourceKey, fence = fence,
                            ),
                            taskStartedAt = text.loadedAt,
                            input = input,
                            onBlocked = { if (!task.force && input.matchesContent()) blockCurrentFailure(task, it) },
                            cachedBody = text.cachedBody,
                        )
                        acquire.ticket.complete(when (result?.analysis?.status) {
                            null -> ChapterJobRegistry.Outcome.CANCELLED
                            RaAnalysisStatus.FAILED -> ChapterJobRegistry.Outcome.FAILED
                            else -> ChapterJobRegistry.Outcome.SUCCESS
                        })
                        if (result != null && result.analysis.status != RaAnalysisStatus.FAILED) {
                            emitReady(
                                task,
                                text,
                                message = result.analysis.status.storageValue,
                                usedAi = result.segments.any { it.source.storageValue == "ai" },
                            )
                        }
                    } catch (e: CancellationException) {
                        acquire.ticket.complete(ChapterJobRegistry.Outcome.CANCELLED)
                        throw e
                    } catch (e: Exception) {
                        acquire.ticket.complete(ChapterJobRegistry.Outcome.FAILED)
                        AppLog.putAnalysis("【V4·${label(task)}·前台】失败：${e.javaClass.simpleName}")
                        if (!task.force && input.matchesContent()) blockCurrentFailure(task, "章节提交失败")
                    }
                    return
                }
            }
        }
    }

    private suspend fun labelFor(task: ForegroundTask): String = label(task)

    private suspend fun markNoContent(
        bookUrl: String,
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        expected: RaChapterBuild?,
        buildGeneration: Long,
    ) {
        val chapter = bookChapterDao.getChapter(bookUrl, chapterIndex) ?: return
        val existing = expected
        val state = if (chapter.isVolume) RaChapterState.SKIPPED_EMPTY else RaChapterState.NO_CONTENT
        val now = System.currentTimeMillis()
        raBuild.transitionBuild(
            existing,
            RaChapterBuild(
                bookKey = bookKey,
                sourceKey = sourceKey,
                chapterIndex = chapterIndex,
                contentHash = existing?.contentHash ?: "",
                state = state,
                analysisId = existing?.analysisId,
                failReason = "",
                attempts = existing?.attempts ?: 0,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            ),
            input = RaBuildInput(buildGeneration),
        )
    }

    private fun emitReady(task: ForegroundTask, text: ChapterTextProvider.Text, message: String, usedAi: Boolean) {
        if (!text.matchesContent()) return
        synchronized(lock) {
            if (task.sessionId != null && (session?.id != task.sessionId || session?.stopping == true || session?.strongHold != null)) return
            if (!raBuild.canUseGeneration(task.bookKey, task.chapterIndex, task.buildGeneration)) return
            if (task.cacheRefresh && refreshPriority(task) == null) return
            session?.wake?.trySend(Unit)
            _events.tryEmit(ReadyEvent(task.bookUrl, task.chapterIndex, usedAi, message))
        }
    }

    private suspend fun label(task: ForegroundTask): String =
        catalog.chapterShortLabel(task.bookUrl, task.chapterIndex)

    // ---------------- 后台 ----------------

    private fun startContentWatcher(s: Session) {
        s.configWatcher = scope.launch {
            combine(AiModelRepository.changes, AnalysisConfigStore.changes) { models, analysis -> models to analysis }
                .drop(1).collect {
                    synchronized(lock) {
                        if (session === s && !s.stopping && s.strongHold == null) {
                            s.window.chapters.forEach { chapter -> enqueueForeground(s, chapter, cacheRefresh = false) }
                            s.wake.trySend(Unit)
                            s.modelWake.trySend(Unit)
                        }
                    }
                }
        }
        s.watcher = scope.launch {
            ChapterContentEvents.events.collect { saved ->
                if (saved.bookUrl != s.book.bookUrl) return@collect
                val build = raBuild.getBuild(s.bookKey, s.sourceKey, saved.chapterIndex)
                if (build?.state == RaChapterState.NO_CONTENT) {
                    raBuild.transitionBuild(build, build.copy(
                        state = RaChapterState.CACHED,
                    ), input = RaBuildInput(s.buildGeneration))
                } else {
                    s.changedCache[saved.chapterIndex] = Any()
                }
                synchronized(lock) {
                    val chapter = saved.chapterIndex
                    if (session === s && !s.stopping && chapter in s.window.chapters &&
                        raBuild.canUseGeneration(s.bookKey, chapter, s.buildGeneration)) enqueueForeground(s, chapter, cacheRefresh = true)
                }
                s.wake.trySend(Unit)
            }
        }
    }

    private fun startBackgroundWorker(s: Session) {
        s.background = scope.launch {
            val deferredRecovery = HashSet<Int>()
            var observedGeneration = -1L
            while (isActive) {
                val selection = synchronized(lock) {
                    if (session !== s || s.stopping) return@launch
                    if (s.paused || s.strongHold != null || s.budgetLeft <= 0) {
                        setStatus(if (s.strongHold != null) BackgroundState.PAUSED else BackgroundState.RUNNING, s)
                        null
                    } else s.window to s.budgetLeft
                }
                if (selection == null) {
                    s.wake.receive()
                    continue
                }
                val (window, budgetLeft) = selection
                val cfg = runCatching { analysisConfig.load() }.getOrElse {
                    if (it is CancellationException) throw it
                    AnalysisConfigStore.Config()
                }
                val modelRevision = AiModelRepository.changes.value
                val analysisRevision = AnalysisConfigStore.changes.value
                val signalled = s.wake.tryReceive().isSuccess
                if (observedGeneration != window.generation || signalled) {
                    deferredRecovery.clear()
                    observedGeneration = window.generation
                }
                val states = computeStates(s)
                val recoveryOccupied = jobs.occupiedChapters(s.bookKey, s.sourceKey)
                val extracted = states.filterValues { it == RaChapterState.EXTRACTED }.keys
                    .filterNot { it in window.chapters || it in recoveryOccupied || it in deferredRecovery }
                    .take(minOf(budgetLeft, cfg.bgBatchMaxChapters))
                    .toSet()
                if (extracted.isNotEmpty()) {
                    if (deferForForeground(s)) continue
                    val texts = extracted.mapNotNull { chapter ->
                        val beforeLoad = raBuild.getBuild(s.bookKey, s.sourceKey, chapter)
                        val text = textProvider.load(s.book, chapter, allowDownload = false)
                        if (text == null) {
                            markNoContent(s.book.bookUrl, s.bookKey, s.sourceKey, chapter, beforeLoad, s.buildGeneration)
                            return@mapNotNull null
                        }
                        val input = RaBuildInput(s.buildGeneration, text.matchesContent)
                        if (reuseSavedAnalysis(s.bookKey, s.sourceKey, text, beforeLoad, input, allowCrossSource = false) != null) {
                            return@mapNotNull null
                        }
                        text.toBatchText(s.book.bookUrl, input)
                    }
                    if (texts.isEmpty()) continue
                    if (!canStartBackground(s, window)) continue
                    val outcome = runBatchOnce(s, window, texts, recovery = true)
                    setStatus(BackgroundState.RUNNING, s, computeStates(s))
                    deferredRecovery.addAll(texts.map { it.chapterIndex }.filterNot { it in outcome.ready })
                    continue
                }
                if (!pipeline.hasObservationModels()) {
                    // 没有已验证的严格答题卡模型：不选批、不拉正文，也不打「批次完成」空日志。
                    s.awaitingModels = true
                    setStatus(BackgroundState.WAITING_MODELS, s, states)
                    awaitModelRevision(s, modelRevision, analysisRevision)
                    s.awaitingModels = false
                    continue
                }
                val occupied = jobs.occupiedChapters(s.bookKey, s.sourceKey)
                val chapters = bookChapterDao.getChapterList(s.book.bookUrl)
                val batchIndices = BatchSelector.nextBatch(
                    states = states,
                    anchor = window.anchor,
                    fgWindow = window.chapters,
                    budgetLeft = budgetLeft,
                    maxBatch = cfg.bgBatchMaxChapters,
                    occupied = occupied,
                )
                if (batchIndices == null) {
                    setStatus(BackgroundState.WAITING_CACHE, s, states)
                    s.wake.receive()
                    deferredRecovery.clear()
                    continue
                }
                if (deferForForeground(s)) continue
                val metadata = chapters.associateBy { it.index }
                val texts = ArrayList<BatchAnalysisRunner.ChapterText>()
                var reselect = false
                for (chapter in batchIndices) {
                    val beforeLoad = raBuild.getBuild(s.bookKey, s.sourceKey, chapter)
                    val change = s.changedCache[chapter]
                    val chapterInfo = metadata[chapter]
                    if (chapterInfo == null) {
                        reselect = true
                        continue
                    }
                    val modifiedAt = cachedModifiedAt(s.book, chapterInfo)
                    val text = textProvider.load(s.book, chapter, allowDownload = false)
                    if (s.changedCache[chapter] !== change || cachedModifiedAt(s.book, chapterInfo) != modifiedAt) {
                        reselect = true
                    } else if (text == null) {
                        if (beforeLoad != null && beforeLoad.retryLimitReached) {
                            // A missing/invalid cache entry does not reset failures for the old, valid body.
                            s.verifiedCache[chapter] = VerifiedCache(beforeLoad, modifiedAt)
                            if (change != null) s.changedCache.remove(chapter, change)
                        } else {
                            markNoContent(s.book.bookUrl, s.bookKey, s.sourceKey, chapter, beforeLoad, s.buildGeneration)
                        }
                        reselect = true
                    } else if (verifyCachedBuild(s, text, modifiedAt)) {
                        if (change != null) s.changedCache.remove(chapter, change)
                        reselect = true
                    } else {
                        if (change != null) s.changedCache.remove(chapter, change)
                        texts.add(text.toBatchText(s.book.bookUrl, RaBuildInput(s.buildGeneration, text.matchesContent)))
                    }
                }
                // 已就绪章和正文缺口都断开批次，按最新状态重新选连续章。
                if (reselect) continue
                if (!canStartBackground(s, window)) continue
                val outcome = runBatchOnce(s, window, texts)
                if (outcome.waitingForModels) {
                    s.awaitingModels = true
                    setStatus(BackgroundState.WAITING_MODELS, s, computeStates(s))
                    awaitModelRevision(s, modelRevision, analysisRevision)
                    s.awaitingModels = false
                } else setStatus(activeState(s), s, computeStates(s))
            }
        }
    }

    /** 只等模型/解析配置版本变化；前台结束等残留 wake 信号不会让后台空转。 */
    private suspend fun awaitModelRevision(s: Session, modelRevision: Long, analysisRevision: Long) {
        while (currentCoroutineContext().isActive) {
            if (session !== s || s.stopping) return
            if (AiModelRepository.changes.value != modelRevision ||
                AnalysisConfigStore.changes.value != analysisRevision
            ) return
            s.modelWake.receive()
        }
    }

    // Only defer work after finding a runnable chapter. Cache status must remain available
    // while foreground analysis is waiting. The foreground worker wakes this loop on completion.
    private suspend fun deferForForeground(s: Session): Boolean {
        if (!synchronized(lock) { hasForegroundWork(s) }) return false
        s.wake.receive()
        return true
    }

    // Called with lock held.
    private fun hasForegroundWork(s: Session) = s.activeJob != null || s.pendingForeground.isNotEmpty()

    private fun canStartBackground(s: Session, window: Window): Boolean = synchronized(lock) {
        session === s && !s.paused && !s.stopping && s.strongHold == null && s.budgetLeft > 0 && s.window == window && !hasForegroundWork(s)
    }

    private suspend fun runBatchOnce(
        s: Session,
        window: Window,
        texts: List<BatchAnalysisRunner.ChapterText>,
        recovery: Boolean = false,
    ): BatchAnalysisRunner.Outcome {
        val owned = java.util.concurrent.ConcurrentHashMap<Int, ChapterJobRegistry.Ticket>()
        val earlyReady = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val earlyExtracted = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val runnable = ArrayList<BatchAnalysisRunner.ChapterText>()
        val control = AiRequestControl(incremental = !recovery)
        val controlKeys = ArrayList<ChapterJobRegistry.Key>()
        val onChapterReady: suspend (Int, Boolean) -> Unit = { chapter, identityReady ->
            if (identityReady) {
                earlyReady.add(chapter)
                charge(s)
            } else earlyExtracted.add(chapter)
            owned.remove(chapter)?.let { ticket ->
                if (!ticket.result.isCompleted) {
                    ticket.complete(
                        if (identityReady) ChapterJobRegistry.Outcome.SUCCESS
                        else ChapterJobRegistry.Outcome.EXTRACTED,
                    )
                }
            }
        }
        var outcome = BatchAnalysisRunner.Outcome()
        var started = 0L
        var label = ""
        val batchId = "bg_${java.util.UUID.randomUUID()}"
        var terminal: String? = null
        try {
            texts.forEach { text ->
                val key = ChapterJobRegistry.Key(
                    bookKey = s.bookKey,
                    sourceKey = s.sourceKey,
                    chapterIndex = text.chapterIndex,
                    contentHash = text.contentHash,
                    resolverVersion = SpeechAnalysisPipelineV4.RESOLVER_VERSION,
                    stage = "EXTRACT",
                )
                val ticket = jobs.acquireBackground(key) ?: return@forEach
                controlKeys.add(key)
                owned[text.chapterIndex] = ticket
                ticket.bindControl(control)
                val snapshot = requireNotNull(text.input)
                runnable.add(text.copy(input = snapshot.copy(matchesContent = {
                    s.fence.reason == null && snapshot.matchesContent()
                })))
            }
            if (runnable.isEmpty() || !canStartBackground(s, window)) return BatchAnalysisRunner.Outcome()
            if (!recovery && !batch.canStartCards(s.bookKey, s.sourceKey, runnable)) {
                return BatchAnalysisRunner.Outcome(waitingForModels = true)
            }
            if (!canStartBackground(s, window)) return BatchAnalysisRunner.Outcome()
            label = runnable.map { it.chapterLabel }.let { if (it.size == 1) it.first() else "${it.first()}~${it.last()}" }
            started = System.nanoTime()
            AppLog.putAnalysis("【V4·后台】开始批次 $label（${runnable.size}章） 批=$batchId")
            // 前台只取消本批子任务，背景循环可继续按最新窗口领章。
            outcome = coroutineScope {
                async {
                    control.bind(currentCoroutineContext()[Job])
                    if (recovery) {
                        batch.convergeExisting(s.bookKey, s.sourceKey, runnable,
                            onChapterReady = onChapterReady, control = control, fence = s.fence)
                    } else {
                        val revision = AiModelRepository.cardRevision.value
                        val settings = AnalysisConfigStore.changes.value
                        val result = batch.run(s.bookKey, s.sourceKey, runnable, batchId,
                            onChapterReady = onChapterReady, control = control, fence = s.fence)
                        val charged = result.failed.filter { chapter ->
                            val text = runnable.first { it.chapterIndex == chapter }
                            val original = requireNotNull(text.input)
                            val checked = original.copy(matchesContent = {
                                revision == AiModelRepository.cardRevision.value && settings == AnalysisConfigStore.changes.value &&
                                    original.matchesContent()
                            })
                            markFailed(s, text.copy(input = checked), result.failureReasons.getValue(chapter))
                        }
                        result.copy(failed = charged, deferred = result.failed.filterNot { it in charged }.toSet())
                    }
                }.await()
            }
        } catch (e: CancellationException) {
            terminal = "已取消 原因=${s.fence.reason ?: "前台抢占或版本失效"}"
            if (!currentCoroutineContext().isActive) throw e
        } catch (e: Exception) {
            terminal = "失败 原因=${e.javaClass.simpleName}"
            outcome = BatchAnalysisRunner.Outcome(waitingForModels = true)
        } finally {
            withContext(NonCancellable) {
                controlKeys.forEach { jobs.releaseControl(it, control) }
                owned.forEach { (chapter, ticket) ->
                    if (!ticket.result.isCompleted) {
                        val state = when {
                            chapter in outcome.ready || chapter in earlyReady -> ChapterJobRegistry.Outcome.SUCCESS
                            chapter in outcome.extracted || chapter in earlyExtracted -> ChapterJobRegistry.Outcome.EXTRACTED
                            chapter in outcome.failed -> ChapterJobRegistry.Outcome.FAILED
                            else -> ChapterJobRegistry.Outcome.CANCELLED
                        }
                        ticket.complete(state)
                    }
                }
            }
            if (started != 0L) {
                val ready = (outcome.ready + earlyReady).toSet()
                val extracted = (outcome.extracted + earlyExtracted).toSet() - ready
                val result = terminal ?: if (outcome.waitingForModels) "等待模型" else "完成"
                AppLog.putAnalysis("【V4·后台】批=$batchId $label $result 就绪=${ready.size} " +
                    "失败=${outcome.failed.size} 已提取=${extracted.size} 额度剩余=${s.budgetLeft} " +
                    "耗时=${(System.nanoTime() - started) / 1_000_000}ms")
            }
        }
        return outcome.copy(
            ready = (earlyReady.toList() + outcome.ready).distinct(),
            failed = outcome.failed.filterNot {
                it in earlyReady || it in earlyExtracted || it in outcome.ready || it in outcome.extracted
            },
            extracted = (earlyExtracted.toList() + outcome.extracted).distinct()
                .filterNot { it in earlyReady || it in outcome.ready || it in outcome.failed },
        )
    }

    private fun charge(s: Session) = synchronized(lock) {
        check(s.budgetLeft > 0) { "后台结果超出已领取额度" }
        s.budgetLeft--
    }

    private suspend fun markFailed(s: Session, text: BatchAnalysisRunner.ChapterText, reason: String): Boolean {
        // 落库异常单列 PUBLICATION：不扣章额度，也不冒充模型失败。
        if (reason == CardFailure.PUBLICATION.label) return false
        val existing = raBuild.getBuild(s.bookKey, s.sourceKey, text.chapterIndex)
        if (existing != null && (existing.updatedAt > text.loadedAt ||
                existing.state == RaChapterState.EXTRACTED ||
                existing.state == RaChapterState.IDENTITY_READY)
        ) return false
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            raBuild.transitionBuild(existing, RaChapterBuild(
                bookKey = s.bookKey,
                sourceKey = s.sourceKey,
                chapterIndex = text.chapterIndex,
                contentHash = text.contentHash,
                state = RaChapterState.FAILED,
                failReason = reason,
                attempts = (existing?.takeIf { it.contentHash == text.contentHash }?.attempts ?: 0) + 1,
                createdAt = existing?.createdAt ?: text.loadedAt,
                updatedAt = text.loadedAt,
            ), input = text.input).also { if (it) charge(s) }
        }
    }

    // ---------------- 状态 ----------------

    private fun cachedModifiedAt(book: Book, chapter: BookChapter): Long =
        runCatching { BookHelp.getChapterContentFile(book, chapter).lastModified() }.getOrDefault(0L)

    private suspend fun reuseSavedAnalysis(
        bookKey: String,
        sourceKey: String,
        text: ChapterTextProvider.Text,
        current: RaChapterBuild?,
        input: RaBuildInput,
        allowCrossSource: Boolean,
    ): String? = raBuild.reuseAnalysis(
        build = RaChapterBuild(
            bookKey = bookKey, sourceKey = sourceKey, chapterIndex = text.chapterIndex,
            contentHash = text.contentHash, state = RaChapterState.IDENTITY_READY,
            createdAt = current?.createdAt ?: text.loadedAt, updatedAt = text.loadedAt,
        ),
        resolverVersion = SpeechAnalysisPipelineV4.RESOLVER_VERSION,
        input = input,
        allowCrossSource = allowCrossSource,
    )

    private val RaChapterBuild.retryLimitReached: Boolean
        get() = isTerminalFailure

    /** 复用本源纠正，或核验正文是否仍对应已就绪或已达重试上限的记录。 */
    private suspend fun verifyCachedBuild(s: Session, text: ChapterTextProvider.Text, modifiedAt: Long): Boolean {
        val current = raBuild.getBuild(s.bookKey, s.sourceKey, text.chapterIndex)
        val input = RaBuildInput(s.buildGeneration, text.matchesContent)
        if (reuseSavedAnalysis(s.bookKey, s.sourceKey, text, current, input, allowCrossSource = false) != null) return true
        if (current == null || current.contentHash != text.contentHash) return false
        if (current.retryLimitReached) {
            s.verifiedCache[text.chapterIndex] = VerifiedCache(current, modifiedAt)
            return true
        }
        if (current.state != RaChapterState.IDENTITY_READY && current.state != RaChapterState.STALE) return false
        val analysis = current.analysisId?.let { raBuild.analysisById(it) } ?: return false
        if (analysis.status != RaAnalysisStatus.RESOLVED || analysis.contentHash != text.contentHash ||
            analysis.resolverVersion != SpeechAnalysisPipelineV4.RESOLVER_VERSION
        ) return false
        val ready = if (current.state == RaChapterState.IDENTITY_READY) current else {
            // 早期会话可能只根据缓存时间写过 STALE；正文未变时恢复同一指针。
            current.copy(state = RaChapterState.IDENTITY_READY, failReason = "").also {
                if (!raBuild.transitionBuild(current, it, input = input)) return true // 指针已变，交回选批重读。
            }
        }
        s.verifiedCache[text.chapterIndex] = VerifiedCache(ready, modifiedAt)
        return true
    }

    private suspend fun computeStates(s: Session): Map<Int, RaChapterState> {
        val chapters = bookChapterDao.getChapterList(s.book.bookUrl)
        val builds = raBuild.builds(s.bookKey, s.sourceKey).associateBy { it.chapterIndex }
        return chapters.associate { chapter ->
            val build = builds[chapter.index]
            if (!raBuild.canUseGeneration(s.bookKey, chapter.index, s.buildGeneration)) {
                // 本轮会话不能重新领取已删除的章。用户重析、重开可用新的代次。
                val ready = build?.state == RaChapterState.IDENTITY_READY
                return@associate chapter.index to if (ready) RaChapterState.IDENTITY_READY else RaChapterState.NO_CONTENT
            }
            val hasContent = s.book.isLocal || BookHelp.hasContent(s.book, chapter)
            val fileUpdated = cachedModifiedAt(s.book, chapter)
            val state = when {
                !hasContent && build?.retryLimitReached == true -> RaChapterState.NO_CONTENT
                build != null && hasContent && (build.state == RaChapterState.IDENTITY_READY || build.retryLimitReached) &&
                    (s.changedCache.containsKey(chapter.index) ||
                        ((fileUpdated > build.updatedAt || build.retryLimitReached) &&
                            s.verifiedCache[chapter.index] != VerifiedCache(build, fileUpdated))) -> RaChapterState.STALE
                build == null -> if (hasContent) RaChapterState.CACHED else RaChapterState.NO_CONTENT
                build.state == RaChapterState.IDENTITY_READY || build.state == RaChapterState.SKIPPED_EMPTY ||
                    build.state == RaChapterState.EXTRACTED || build.state == RaChapterState.STALE -> build.state
                build.retryLimitReached -> build.state
                build.state == RaChapterState.FAILED ->
                    if (hasContent) RaChapterState.CACHED else RaChapterState.NO_CONTENT
                build.state == RaChapterState.NO_CONTENT ->
                    if (hasContent && fileUpdated > build.updatedAt) RaChapterState.CACHED else RaChapterState.NO_CONTENT
                else -> RaChapterState.CACHED
            }
            chapter.index to state
        }
    }

    private fun setStatus(
        state: BackgroundState,
        s: Session?,
        states: Map<Int, RaChapterState>? = null,
    ) = synchronized(lock) {
        if (s != null && session !== s) return@synchronized
        val previous = _status.value
        val sameBook = s?.book?.bookUrl == previous.bookUrl
        val built = states?.values?.count { it == RaChapterState.IDENTITY_READY }
            ?: if (sameBook) previous.builtChapters else 0
        val pending = states?.values?.count {
            it == RaChapterState.CACHED || it == RaChapterState.STALE
        } ?: if (sameBook) previous.cachedPending else 0
        val actualState = when {
            state == BackgroundState.STOPPED || s?.stopping == true -> BackgroundState.STOPPED
            s?.strongHold != null -> BackgroundState.PAUSED
            s != null && s.budgetLeft <= 0 -> BackgroundState.BUDGET_REACHED
            s?.paused == true -> BackgroundState.PAUSED
            else -> state
        }
        val next = BuildStatus(
            state = actualState,
            budgetLeft = s?.budgetLeft ?: 0,
            builtChapters = built,
            cachedPending = pending,
            bookUrl = s?.book?.bookUrl.orEmpty(),
        )
        if (next != previous) {
            if (next.state != previous.state) {
                AppLog.putAnalysis("【V4·后台】状态 ${previous.state} → ${next.state}")
            }
            _status.value = next
        }
    }

    private suspend fun ChapterTextProvider.Text.toBatchText(
        bookUrl: String,
        input: RaBuildInput,
    ): BatchAnalysisRunner.ChapterText =
        BatchAnalysisRunner.ChapterText(
            chapterIndex = chapterIndex,
            chapterLabel = catalog.chapterShortLabel(bookUrl, chapterIndex),
            paragraphs = paragraphs,
            prevText = prevText,
            nextText = nextText,
            contentHash = contentHash,
            loadedAt = loadedAt,
            input = input,
            cachedBody = cachedBody,
        )
}
