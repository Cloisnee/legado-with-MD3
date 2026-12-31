package io.legado.app.help.readaloud.analysis

import io.legado.app.constant.AppLog
import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.BookChapterDao
import io.legado.app.data.entities.Book
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.ChapterCardRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.sourceKeyOf
import io.legado.app.domain.gateway.RaBookIdentityGateway
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.help.readaloud.audio.SoundscapeDirectorService
import io.legado.app.help.readaloud.cardfirst.CardFirstPipeline
import io.legado.app.help.readaloud.cardfirst.CardsOutcome
import io.legado.app.help.readaloud.cardfirst.ChapterCardInput
import io.legado.app.help.readaloud.cardfirst.ScriptOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 朗读建库总调度（04）：
 * - 前台窗口 F=[C,C+P]：逐章 ensureScript（当前章 S1→S2→S3，后续章同）；
 * - 后台窗口 G=[F.end+1,F.end+B]：只 ensureCards，只读已缓存正文，从不要求 S3 模型；
 * - 事件唤醒：开始/切章/缓存落盘/恢复/模型与配置变更（由 UI 调 wake）；
 * - 同章业务由 CardFirstPipeline 的章节锁串行，前后台不各跑一份。
 */
class ReadAloudBuildCoordinator(
    private val pipeline: CardFirstPipeline,
    private val textProvider: ChapterTextProvider,
    private val raBuild: RaBuildGateway,
    private val bookIdentity: RaBookIdentityGateway,
    private val bookDao: BookDao,
    private val bookChapterDao: BookChapterDao,
    private val readAloudSettings: ReadAloudSettingsGateway,
    private val analysisConfig: AnalysisConfigStore,
    private val catalog: ReadAloudCatalogRepository,
    private val chapterCards: ChapterCardRepository,
    private val soundscape: SoundscapeDirectorService,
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
        BUFFER_READY,
        WAITING_MODELS,
        PAUSED,
        STOPPED,
    }

    data class BuildStatus(
        val state: BackgroundState = BackgroundState.STOPPED,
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
        var anchor: Int,
        var paused: Boolean,
        val buildGeneration: Long,
        var playbackEpoch: Long,
        var blockOnFailure: Boolean,
        val fence: AnalysisDispatchFence = AnalysisDispatchFence(),
    ) {
        var strongHold: String? = null
        var stopping = false
        @Volatile var awaitingModels = false
        val fgWake = Channel<Unit>(Channel.CONFLATED)
        val bgWake = Channel<Unit>(Channel.CONFLATED)
        var foregroundJob: Job? = null
        var backgroundJob: Job? = null
        var watcherJob: Job? = null
        var configWatcherJob: Job? = null
        fun wakeAll() {
            fgWake.trySend(Unit)
            bgWake.trySend(Unit)
        }
        var builtChapters = 0
        var cachedPending = 0
        @Volatile var foregroundReady = false
        @Volatile var backgroundChapter: Int? = null
        @Volatile var backgroundAttempt: kotlinx.coroutines.Deferred<Boolean?>? = null
    }

    private class StartIntent(
        val id: Long,
        val owner: Any?,
        val book: Book,
        val sourceKey: String,
        var chapter: Int,
        var paused: Boolean,
        val buildGeneration: Long,
        val blockOnFailure: Boolean,
    ) {
        var holdReason: String? = null
        var job: Job? = null
    }

    private var pendingStart: StartIntent? = null
    private var session: Session? = null
    private var sessionRequest = 0L

    // ---------------- 生命周期 ----------------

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
        val same = existing?.takeIf {
            !it.stopping && it.owner === owner && it.book.bookUrl == snapshot.bookUrl &&
                it.sourceKey == sourceKey && raBuild.canUseGeneration(it.bookKey, chapterIndex, it.buildGeneration)
        }
        val pending = pendingStart?.takeIf {
            it.owner === owner && it.book.bookUrl == snapshot.bookUrl && it.sourceKey == sourceKey
        }
        if (!retryBlocked) {
            if (pending?.holdReason != null) return@synchronized pending.id
            if (same?.strongHold != null) return@synchronized same.playbackEpoch
        }
        val request = ++sessionRequest
        pendingStart?.job?.cancel()
        pendingStart = null
        if (same != null && same.strongHold == null) {
            val anchorChanged = same.anchor != chapterIndex
            val pauseChanged = same.paused != paused
            same.playbackEpoch = request
            same.blockOnFailure = blockOnFailure
            if (anchorChanged) {
                same.foregroundReady = false
                same.awaitingModels = false
                same.cachedPending = 0
                val foregroundEnd = chapterIndex + preloadCount()
                if (same.backgroundChapter !in chapterIndex..foregroundEnd) same.backgroundAttempt?.cancel()
                same.anchor = chapterIndex
            }
            same.paused = paused
            if (anchorChanged || pauseChanged) {
                same.wakeAll()
                setStatus(activeState(same), same)
                if (pauseChanged) AppLog.putAnalysis(if (paused) "【朗读分析】管线已暂停" else "【朗读分析】管线已恢复")
            }
            return@synchronized request
        }
        if (existing != null && !existing.stopping) stop(existing, "重新开播")
        val intent = StartIntent(request, owner, snapshot, sourceKey, chapterIndex, paused, buildGeneration, blockOnFailure)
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
        synchronized(lock) {
            if (pendingStart !== intent) return
            pendingStart = null
            if (!raBuild.canUseGeneration(bookKey, intent.chapter, intent.buildGeneration)) return
            session?.takeIf { !it.stopping }?.let { stop(it, "切换书籍") }
            val s = Session(
                id = intent.id,
                owner = intent.owner,
                book = intent.book,
                bookKey = bookKey,
                sourceKey = intent.sourceKey,
                anchor = intent.chapter,
                paused = intent.paused,
                buildGeneration = intent.buildGeneration,
                playbackEpoch = intent.id,
                blockOnFailure = intent.blockOnFailure,
            )
            s.strongHold = intent.holdReason
            intent.holdReason?.let { s.fence.close(it); s.paused = true }
            session = s
            startWatchers(s)
            startForegroundLoop(s)
            startBackgroundLoop(s)
            setStatus(activeState(s), s)
            scope.launch {
                val anchorLabel = runCatching { catalog.chapterShortLabel(s.book.bookUrl, s.anchor) }
                    .getOrDefault("第${s.anchor + 1}章")
                val ahead = runCatching { analysisConfig.load().backgroundAheadChapters }.getOrDefault(0)
                AppLog.putAnalysis("【朗读分析】管线启动：当前 $anchorLabel（前台 ${preloadCount() + 1} 章 / 后台预建 $ahead 章）")
            }
        }
    }

    fun onChapterChanged(bookUrl: String, chapterIndex: Int, owner: Any? = null, sourceKey: String? = null) =
        synchronized(lock) {
            pendingStart?.takeIf {
                it.owner === owner && it.book.bookUrl == bookUrl &&
                    (sourceKey == null || it.sourceKey == sourceKey)
            }?.let { intent ->
                intent.chapter = chapterIndex
                return@synchronized
            }
            session?.takeIf {
                it.owner === owner && !it.stopping && it.book.bookUrl == bookUrl &&
                    (sourceKey == null || it.sourceKey == sourceKey)
            }?.let { s ->
                if (s.anchor != chapterIndex) {
                    s.foregroundReady = false
                    s.awaitingModels = false
                    s.cachedPending = 0
                    val foregroundEnd = chapterIndex + preloadCount()
                    if (s.backgroundChapter !in chapterIndex..foregroundEnd) s.backgroundAttempt?.cancel()
                    s.anchor = chapterIndex
                    s.wakeAll()
                    setStatus(activeState(s), s)
                }
            }
            Unit
        }

    fun pauseBackground(owner: Any? = null) = setPaused(true, owner)

    fun resumeBackground(owner: Any? = null) = setPaused(false, owner)

    fun wake(owner: Any? = null) = synchronized(lock) {
        session?.takeIf { it.owner === owner && !it.stopping }?.wakeAll()
        Unit
    }

    private fun setPaused(paused: Boolean, owner: Any?) = synchronized(lock) {
        pendingStart?.takeIf { it.owner === owner }?.paused = paused
        session?.takeIf { it.owner === owner && !it.stopping }?.let { s ->
            if (s.paused == paused) return@let
            s.paused = paused
            s.wakeAll()
            setStatus(activeState(s), s)
            AppLog.putAnalysis(if (paused) "【朗读分析】管线已暂停" else "【朗读分析】管线已恢复")
        }
        Unit
    }

    fun holdForPlaybackBlock(owner: Any?, epoch: Long, chapter: Int, reason: String): Boolean = synchronized(lock) {
        pendingStart?.takeIf { it.owner === owner && it.id == epoch && it.chapter == chapter }?.let {
            it.holdReason = reason
            it.paused = true
            _status.value = BuildStatus(state = BackgroundState.PAUSED, bookUrl = it.book.bookUrl)
            return@synchronized true
        }
        val s = session?.takeIf {
            it.owner === owner && it.playbackEpoch == epoch && !it.stopping && it.anchor == chapter
        } ?: return@synchronized false
        hold(s, reason)
        true
    }

    private fun hold(s: Session, reason: String) {
        if (s.strongHold != null) return
        s.strongHold = reason
        s.paused = true
        s.fence.close("开播阻断")
        s.foregroundJob?.cancel(CancellationException("开播阻断"))
        s.backgroundJob?.cancel(CancellationException("开播阻断"))
        soundscape.cancelDeferredAudio(s.bookKey, s.fence)
        setStatus(BackgroundState.PAUSED, s)
        AppLog.putAnalysis("【后台】开播阻断：原因=$reason")
    }

    fun playbackBlockReason(owner: Any?, epoch: Long): String? = synchronized(lock) {
        pendingStart?.takeIf { it.owner === owner && it.id == epoch }?.holdReason
            ?: session?.takeIf { it.owner === owner && it.playbackEpoch == epoch && !it.stopping }?.strongHold
    }

    internal fun playbackContext(owner: Any?, epoch: Long): AiSchedulerContext? = synchronized(lock) {
        val s = session?.takeIf { it.owner === owner && it.playbackEpoch == epoch && !it.stopping }
            ?: return@synchronized null
        AiSchedulerContext(
            AiTaskKind.DIRECTOR, AiPriority.P3_BACKGROUND, s.bookKey,
            listOf(s.anchor), preemptible = true, sourceKey = s.sourceKey, fence = s.fence,
        )
    }

    fun stopSession(owner: Any? = null): List<Job> = synchronized(lock) {
        val starting = pendingStart?.takeIf { it.owner === owner }?.let {
            pendingStart = null
            it.job?.also { job -> job.cancel() }
        }
        val current = session?.takeIf { it.owner === owner } ?: return@synchronized listOfNotNull(starting)
        stop(current, "停止会话")
        setStatus(BackgroundState.STOPPED, current)
        listOfNotNull(starting, current.foregroundJob, current.backgroundJob, current.watcherJob, current.configWatcherJob)
    }

    fun stopBook(bookKey: String, reason: String = "书籍分析资产删除"): List<Job> = synchronized(lock) {
        val current = session?.takeIf { it.bookKey == bookKey && !it.stopping }
            ?: return@synchronized emptyList()
        stop(current, reason)
        if (session === current) setStatus(BackgroundState.STOPPED, current)
        listOfNotNull(current.foregroundJob, current.backgroundJob, current.watcherJob, current.configWatcherJob)
    }

    private fun stop(s: Session, reason: String) {
        if (s.stopping) return
        s.stopping = true
        AppLog.putAnalysis("【朗读分析】管线已停止")
        s.fence.close(reason)
        s.watcherJob?.cancel()
        s.configWatcherJob?.cancel()
        s.foregroundJob?.cancel(CancellationException(reason))
        s.backgroundJob?.cancel(CancellationException(reason))
        soundscape.cancelDeferredAudio(s.bookKey, s.fence)
    }

    suspend fun reanalyzeChapters(plan: io.legado.app.domain.model.readaloud.v4.ChapterRerun,
        onCommitted: (completed: Int) -> Unit = {},
        onStep: (index: Int, completed: Int) -> Unit = { _, _ -> },
    ) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val book = requireNotNull(bookDao.getBook(plan.url)) { "书籍已下架，无法读取正文" }
        check(sourceKeyOf(book) == plan.source && bookIdentity.bookKeyOf(plan.url) == plan.book &&
            bookIdentity.sourceKeyOf(plan.url) == plan.source) { "书源已变动，请重新预览" }
        fun checkParent(current: io.legado.app.domain.model.readaloud.v4.RaChapterBuild?,
            expected: io.legado.app.domain.model.readaloud.v4.RaChapterBuild) {
            check(current?.publicationId == expected.publicationId && current.cardBuildId == expected.cardBuildId &&
                current.analysisId == expected.analysisId && current.contentHash == expected.contentHash && current.state == expected.state) {
                "第${expected.chapterIndex+1}章已换版，请重新预览"
            }
        }
        val now = raBuild.builds(plan.book,plan.source)
        check(plan == io.legado.app.domain.model.readaloud.v4.ChapterRerun.preview(plan.url,plan.book,plan.source,
            now,plan.selected,plan.full,plan.extend)) { "预览已变化，请重新确认" }
        stopBook(plan.book, "显式重新分析").forEach { it.join() }
        val generation = chapterCards.invalidateInFlight(plan.book)
        for ((n,parent) in plan.parents.withIndex()) {
            currentCoroutineContext().ensureActive()
            val ch = parent.chapterIndex
            onStep(ch,n)
            check(raBuild.canUseGeneration(plan.book,ch,generation)) { "重析已中止" }
            val text = requireNotNull(textProvider.load(book,ch,allowDownload = false)) { "本章正文未缓存或读取失败" }
            checkParent(raBuild.getBuild(plan.book,plan.source,ch),parent)
            check(parent.contentHash == text.contentHash) { "正文已变化，请重新确认" }
            requireNotNull(chapterCards.chapterCards(plan.book,plan.source,ch,text.contentHash)) { "名册已失效" }
            val script = parent.state == io.legado.app.domain.model.readaloud.v4.RaChapterState.SCRIPT_READY
            val ticket = java.util.UUID.randomUUID().toString()
            val input = ChapterCardInput(plan.url,book.name,plan.book,plan.source,ch,catalog.chapterShortLabel(plan.url,ch),
                text.contentHash,text.paragraphs,text.prevText,text.nextText,generation,
                rebuildCards = plan.full, rebuildScript = script, expectedParent = parent.publicationId, publicationTicket = ticket,
                matchesContent = { raBuild.canUseGeneration(plan.book,ch,generation) && text.matchesContent() })
            try {
                if (script) when (val result = pipeline.ensureScript(input,AiPriority.P0_CURRENT)) {
                    is ScriptOutcome.Ready -> Unit
                    is ScriptOutcome.Failed -> error(result.reason)
                    is ScriptOutcome.WaitingForModel -> error(result.reason)
                    else -> error("剧本未提交：请求已取消或版本变化")
                } else when (val result = pipeline.ensureCards(input,AiPriority.P0_CURRENT)) {
                    is CardsOutcome.Ready -> Unit
                    is CardsOutcome.Failed -> error(result.reason)
                    is CardsOutcome.WaitingForModel -> error(result.reason)
                    else -> error("名册未提交：请求已取消或版本变化")
                }
            } finally {
                // Also settle cancellation racing with Room's return dispatch. Never credit another writer's ticket.
                val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    chapterCards.build(plan.book, plan.source, ch)?.publicationId == ticket
                }
                if (saved) {
                    _events.tryEmit(ReadyEvent(plan.url, ch, true, ""))
                    onCommitted(n + 1)
                }
            }
        }
    }

    // ---------------- 前台 ----------------

    private fun startWatchers(s: Session) {
        s.configWatcherJob = scope.launch {
            combine(AiModelRepository.changes, AnalysisConfigStore.changes) { m, c -> m to c }
                .drop(1)
                .collect {
                    synchronized(lock) {
                        if (session === s && !s.stopping && s.strongHold == null) {
                            if (s.awaitingModels) s.foregroundReady = false
                            s.awaitingModels = false
                            s.wakeAll()
                        }
                    }
                }
        }
        s.watcherJob = scope.launch {
            ChapterContentEvents.events.collect { saved ->
                if (saved.bookUrl != s.book.bookUrl) return@collect
                synchronized(lock) {
                    if (session === s && !s.stopping && s.strongHold == null) {
                        val windowEnd = minOf(s.anchor + preloadCount(), s.book.totalChapterNum - 1)
                        if (saved.chapterIndex in s.anchor..windowEnd) {
                            s.foregroundReady = false
                            s.awaitingModels = false
                        }
                        s.wakeAll()
                    }
                }
            }
        }
    }

    private fun startForegroundLoop(s: Session) {
        s.foregroundJob = scope.launch {
            while (isActive && !s.stopping) {
                if (s.strongHold != null || s.paused) {
                    s.fgWake.receive()
                    continue
                }
                if (s.foregroundReady || s.awaitingModels) {
                    s.fgWake.receive()
                    continue
                }
                val start = s.anchor
                val windowEnd = start + preloadCount()
                val totalChapters = s.book.totalChapterNum
                val end = minOf(windowEnd, totalChapters - 1)
                var allReady = true
                var cachedPending = 0
                for (chapter in start..end) {
                    if (s.stopping || s.strongHold != null || s.paused || s.anchor != start) break
                    if (chapter >= totalChapters || bookChapterDao.getChapter(s.book.bookUrl, chapter) == null) break
                    val text = textProvider.load(s.book, chapter, allowDownload = true)
                    if (text == null) {
                        cachedPending++
                        allReady = false
                        setStatus(BackgroundState.WAITING_CACHE, s)
                        continue
                    }
                    val build = chapterCards.build(s.bookKey, s.sourceKey, chapter)
                    if (build?.state == "SCRIPT_READY" && build.contentHash == text.contentHash) {
                        notifyReady(s, chapter, usedAi = false)
                        continue
                    }
                    val priority = when (chapter - start) {
                        0 -> AiPriority.P0_CURRENT
                        1 -> AiPriority.P1_NEXT
                        else -> AiPriority.P2_PRELOAD
                    }
                    when (val outcome = runPipeline(text, s, priority, foreground = true)) {
                        true -> notifyReady(s, chapter, usedAi = true)
                        false -> {
                            allReady = false
                            if (s.strongHold != null || s.awaitingModels) break
                        }
                        null -> return@launch
                    }
                }
                if (s.anchor != start || s.stopping) continue
                s.cachedPending = cachedPending
                val becameReady = allReady && !s.foregroundReady
                s.foregroundReady = allReady
                if (s.awaitingModels) {
                    if (_status.value.state != BackgroundState.WAITING_MODELS) {
                        AppLog.putAnalysis("【朗读分析】等待模型恢复")
                    }
                    setStatus(BackgroundState.WAITING_MODELS, s)
                } else if (s.foregroundReady) {
                    if (becameReady) {
                        synchronized(lock) {
                            s.bgWake.trySend(Unit)
                            if (s.backgroundJob?.isActive != true &&
                                _status.value.state !in setOf(BackgroundState.WAITING_MODELS, BackgroundState.WAITING_CACHE)
                            ) setStatus(BackgroundState.BUFFER_READY, s)
                        }
                    }
                }
                if (!s.foregroundReady && !s.awaitingModels) {
                    // 缓存到达、章节切换或显式配置/模型变化通过 watcher 唤醒。
                    s.fgWake.receive()
                }
            }
        }
    }

    // ---------------- 后台 ----------------

    private fun startBackgroundLoop(s: Session) {
        s.backgroundJob = scope.launch {
            var announcedStartRange: String? = null
            var announcedReadyRange: String? = null
            var announcedWindowAnchor: Int? = null
            while (isActive && !s.stopping) {
                if (s.strongHold != null || s.paused) {
                    s.bgWake.receive()
                    continue
                }
                if (!s.foregroundReady || s.awaitingModels) {
                    s.bgWake.receive()
                    continue
                }
                val cfg = runCatching { analysisConfig.load() }.getOrElse {
                    if (it is CancellationException) throw it
                    AnalysisConfigStore.Config()
                }
                val ahead = cfg.backgroundAheadChapters
                val start = s.anchor + preloadCount() + 1
                val end = minOf(start + ahead - 1, s.book.totalChapterNum - 1)
                if (ahead <= 0 || start >= s.book.totalChapterNum) {
                    if (announcedWindowAnchor != s.anchor) {
                        announcedWindowAnchor = s.anchor
                        AppLog.putAnalysis("【朗读分析】当前窗口已就绪")
                    }
                    setStatus(BackgroundState.BUFFER_READY, s)
                    s.bgWake.receive()
                    continue
                }
                val rangeKey = "${s.anchor}:$start:$end"
                var blockedByCache = false
                var waitingForModels = false
                var attemptFailed = false
                var interrupted = false
                var missingLabel = ""
                var cachedPending = 0
                for (chapter in start..end) {
                    if (s.stopping || s.strongHold != null || s.paused || !s.foregroundReady || s.anchor + preloadCount() + 1 != start) {
                        interrupted = true
                        break
                    }
                    if (chapter >= s.book.totalChapterNum || bookChapterDao.getChapter(s.book.bookUrl, chapter) == null) break
                    val text = textProvider.load(s.book, chapter, allowDownload = false)
                    if (text == null) {
                        cachedPending++
                        blockedByCache = true
                        missingLabel = runCatching { catalog.chapterShortLabel(s.book.bookUrl, chapter) }
                            .getOrDefault("第${chapter + 1}章")
                        break
                    }
                    val build = chapterCards.build(s.bookKey, s.sourceKey, chapter)
                    if ((build?.state == "CARDS_READY" || build?.state == "SCRIPT_READY") && build.contentHash == text.contentHash) continue
                    if (announcedStartRange != rangeKey) {
                        announcedStartRange = rangeKey
                        val firstLabel = runCatching { catalog.chapterShortLabel(s.book.bookUrl, chapter) }
                            .getOrDefault("第${chapter + 1}章")
                        val actualRangeLabel = if (chapter == end) firstLabel else {
                            val lastLabel = runCatching { catalog.chapterShortLabel(s.book.bookUrl, end) }
                                .getOrDefault("第${end + 1}章")
                            "$firstLabel～$lastLabel"
                        }
                        AppLog.putAnalysis("【后台预建】前台窗口就绪，开始预建 $actualRangeLabel（阶段1～2）")
                    }
                    s.backgroundChapter = chapter
                    val attempt = async { runPipeline(text, s, AiPriority.P3_BACKGROUND, foreground = false) }
                    s.backgroundAttempt = attempt
                    val outcome = try { attempt.await() } catch (cancel: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        null
                    } finally { s.backgroundAttempt = null; s.backgroundChapter = null }
                    when (outcome) {
                        true -> s.builtChapters++
                        false -> {
                            waitingForModels = s.awaitingModels
                            attemptFailed = !waitingForModels
                            break
                        }
                        null -> {
                            interrupted = true
                            break
                        }
                    }
                }
                // 锚点/暂停状态变化使本轮失效：不把旧窗口结果写回状态，也不丢弃已排队的唤醒。
                if (interrupted) continue
                s.cachedPending = cachedPending
                when {
                    blockedByCache -> {
                        setStatus(BackgroundState.WAITING_CACHE, s)
                        AppLog.putAnalysis("【后台预建】等待正文缓存（$missingLabel 未缓存）")
                    }
                    waitingForModels || s.awaitingModels -> {
                        if (_status.value.state != BackgroundState.WAITING_MODELS) {
                            AppLog.putAnalysis("【朗读分析】等待模型恢复")
                        }
                        setStatus(BackgroundState.WAITING_MODELS, s)
                    }
                    attemptFailed -> setStatus(BackgroundState.RUNNING, s)
                    else -> {
                        if (announcedReadyRange != rangeKey) {
                            announcedReadyRange = rangeKey
                            val lastLabel = runCatching { catalog.chapterShortLabel(s.book.bookUrl, end) }
                                .getOrDefault("第${end + 1}章")
                            when {
                                end == s.book.totalChapterNum - 1 -> AppLog.putAnalysis("【后台预建】缓冲已就绪（已预建至 $lastLabel，已达全书末章）")
                                else -> AppLog.putAnalysis("【后台预建】缓冲已就绪（已预建至 $lastLabel）")
                            }
                        }
                        setStatus(BackgroundState.BUFFER_READY, s)
                    }
                }
                // 成功完成一轮后也在此等待；事件（切章/模型配置/正文缓存）负责唤醒。
                // CardsOutcome.Failed 与 Stale 同样休眠，避免对同一章空转重试。
                s.bgWake.receive()
            }
        }
    }

    /** true=SCRIPT_READY；false=未完成；null=协程取消。 */
    private suspend fun runPipeline(
        text: ChapterTextProvider.Text,
        s: Session,
        priority: AiPriority,
        foreground: Boolean,
    ): Boolean? {
        val label = runCatching { catalog.chapterShortLabel(s.book.bookUrl, text.chapterIndex) }
            .getOrDefault("第${text.chapterIndex + 1}章")
        val input = ChapterCardInput(
            bookUrl = s.book.bookUrl,
            bookName = s.book.name,
            bookKey = s.bookKey,
            sourceKey = s.sourceKey,
            chapterIndex = text.chapterIndex,
            chapterLabel = label,
            contentHash = text.contentHash,
            paragraphs = text.paragraphs,
            prevText = text.prevText,
            nextText = text.nextText,
            generation = s.buildGeneration,
            fence = s.fence,
            canDispatch = { !s.stopping && !s.paused && s.strongHold == null },
            matchesContent = {
                raBuild.canUseGeneration(s.bookKey, text.chapterIndex, s.buildGeneration) &&
                    text.matchesContent()
            },
        )
        return try {
            if (foreground) {
                when (val outcome = pipeline.ensureScript(input, priority)) {
                    is ScriptOutcome.Ready -> true
                    is ScriptOutcome.WaitingForModel -> {
                        s.awaitingModels = true
                        AppLog.putAnalysis("【前台·$label】${outcome.reason}")
                        false
                    }
                    is ScriptOutcome.Failed -> {
                        s.awaitingModels = false
                        if (s.blockOnFailure) hold(s, "$label ${outcome.reason}") else {
                            AppLog.putAnalysis("【前台·$label】${outcome.reason}")
                        }
                        false
                    }
                    ScriptOutcome.Cancelled -> null
                    ScriptOutcome.Stale -> false
                }
            } else {
                when (val outcome = pipeline.ensureCards(input, priority)) {
                    is CardsOutcome.Ready -> {
                        s.awaitingModels = false
                        true
                    }
                    is CardsOutcome.WaitingForModel -> {
                        s.awaitingModels = true
                        false
                    }
                    is CardsOutcome.Failed -> {
                        AppLog.putAnalysis("【后台预建·$label】人物卡建库失败：${outcome.reason}")
                        false
                    }
                    CardsOutcome.Cancelled -> null
                    CardsOutcome.Stale -> false
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.putAnalysis("【前台·$label】建库异常：${e.localizedMessage}")
            false
        }
    }

    private fun notifyReady(s: Session, chapter: Int, usedAi: Boolean) {
        _events.tryEmit(ReadyEvent(s.book.bookUrl, chapter, usedAi, ""))
    }

    private fun preloadCount(): Int = runCatching { readAloudSettings.currentSettings.audioPreDownloadNum }
        .getOrDefault(2).coerceIn(0, 10)

    private fun activeState(s: Session): BackgroundState = when {
        s.strongHold != null || s.paused -> BackgroundState.PAUSED
        s.awaitingModels -> BackgroundState.WAITING_MODELS
        else -> BackgroundState.RUNNING
    }

    private fun setStatus(state: BackgroundState, s: Session) {
        _status.value = BuildStatus(
            state = state,
            builtChapters = s.builtChapters,
            cachedPending = s.cachedPending,
            bookUrl = s.book.bookUrl,
        )
    }
}
