package io.legado.app.ui.book.readaloud.cache

import io.legado.app.utils.ChapterLabels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.constant.AppLog
import io.legado.app.data.repository.ReadAloudAudioCacheRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.usecase.SynthesizeChapterAudioUseCase
import io.legado.app.help.readaloud.playback.ReadAloudAudioStore
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import java.util.Locale

class TtsCacheViewModel : ViewModel() {

    private data class QueueItem(val book: String, val chapterIndex: Int)

    private val _uiState = MutableStateFlow(TtsCacheUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<TtsCacheEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    private val catalog by lazy { GlobalContext.get().get<ReadAloudCatalogRepository>() }
    private val raBuild by lazy { GlobalContext.get().get<RaBuildGateway>() }
    private val audioCache by lazy { GlobalContext.get().get<ReadAloudAudioCacheRepository>() }
    private val synthesizeChapter by lazy {
        GlobalContext.get().get<SynthesizeChapterAudioUseCase>()
    }

    /** 待合成队列（顺序 = 卡片上的等待顺序）；暂停的条目留在队列里等恢复 */
    private val queue = mutableListOf<QueueItem>()
    private var current: QueueItem? = null
    private var worker: Job? = null

    /** 代际：停止时自增以作废旧 worker 的状态写入（否则会出现「暂停后又变回缓存中」） */
    private var workerGeneration = 0

    init {
        // 实时日志：AppLog 每次写入都会推送新快照（升序），日志页边播边刷
        viewModelScope.launch {
            AppLog.logsFlow.collect { entries ->
                val liveIds = entries.mapTo(HashSet()) { it.id }
                val mapped = entries.map { entry ->
                    val content = entry.detail?.let { "$it\n${entry.message}" } ?: entry.message
                    TtsLogEntryUi(
                        id = entry.id,
                        timestamp = entry.timestamp,
                        // 正文优先，避免摘要占掉折叠卡片前三行；详情仍只存在内存日志。
                        message = content,
                        hasError = entry.throwable != null,
                        // 异常正文/堆栈不进入搜索、复制或展开内容。
                        fullContent = content,
                        category = entry.category,
                    )
                }
                _uiState.update { state ->
                    state.copy(
                        logs = mapped.toImmutableList(),
                        selectedIds = state.selectedIds.intersect(liveIds).toImmutableSet(),
                        expandedIds = state.expandedIds.intersect(liveIds).toImmutableSet(),
                    )
                }
            }
        }
    }

    fun onIntent(intent: TtsCacheIntent) {
        when (intent) {
            TtsCacheIntent.LoadAudioCache -> loadAudioCache()
            is TtsCacheIntent.ToggleBookExpanded -> _uiState.update { state ->
                state.copy(
                    expandedBooks = (if (intent.book in state.expandedBooks) {
                        state.expandedBooks - intent.book
                    } else {
                        state.expandedBooks + intent.book
                    }).toImmutableSet()
                )
            }

            is TtsCacheIntent.CacheChapter ->
                enqueue(listOf(QueueItem(intent.book, intent.chapterIndex)))

            is TtsCacheIntent.StopChapter -> {
                val item = QueueItem(intent.book, intent.chapterIndex)
                if (current == item) {
                    stopWorker()
                    setChapterState(item, AudioChapterState.Paused, null)
                } else if (chapterState(item) == AudioChapterState.Waiting) {
                    setChapterState(item, AudioChapterState.Paused, null)
                }
                updateSummary()
            }

            is TtsCacheIntent.CacheBook -> {
                val chapters = _uiState.value.books.firstOrNull { it.book == intent.book }
                    ?.chapters
                    ?.filter { !it.isCached || it.isPaused }
                    ?.map { QueueItem(intent.book, it.chapterIndex) }
                    .orEmpty()
                if (chapters.isEmpty()) {
                    _effects.tryEmit(TtsCacheEffect.ShowToast("本书音频已全部缓存"))
                } else {
                    enqueue(chapters)
                }
            }

            is TtsCacheIntent.StopBook -> {
                if (current?.book == intent.book) {
                    stopWorker()
                    current?.let { setChapterState(it, AudioChapterState.Paused, null) }
                }
                _uiState.value.books.firstOrNull { it.book == intent.book }
                    ?.chapters
                    ?.forEach { ch ->
                        val item = QueueItem(intent.book, ch.chapterIndex)
                        if (chapterState(item) == AudioChapterState.Waiting) {
                            setChapterState(item, AudioChapterState.Paused, null)
                        }
                    }
                updateSummary()
            }

            is TtsCacheIntent.ShowDeleteBookDialog ->
                _uiState.update { it.copy(activeDialog = TtsCacheDialog.DeleteBookAudio(intent.book)) }

            is TtsCacheIntent.ShowDeleteChapterDialog -> _uiState.update {
                it.copy(
                    activeDialog = TtsCacheDialog.DeleteChapterAudio(intent.book, intent.chapterIndex)
                )
            }

            is TtsCacheIntent.DeleteBookAudio -> viewModelScope.launch {
                _uiState.update { it.copy(activeDialog = null) }
                val uiBook = _uiState.value.books.firstOrNull { it.book == intent.book }
                val meta = audioCache.readMeta(intent.book)
                val urls = LinkedHashSet<String>().apply {
                    addAll(catalog.bookUrlsOfBookKey(intent.book))
                    meta?.bookUrl?.takeIf { it.isNotBlank() }?.let(::add)
                }
                val displayName = uiBook?.displayName?.takeIf { it.isNotBlank() }
                    ?: catalog.booksWithData().firstOrNull { it.bookKey == intent.book }?.name
                    ?: meta?.bookName?.takeIf { it.isNotBlank() }
                    ?: "已下架书籍"
                if (!audioCache.clearChapterAudio(intent.book)) {
                    _effects.tryEmit(TtsCacheEffect.ShowToast("《$displayName》音频缓存清理不完整，请重试"))
                    loadAudioCache()
                    return@launch
                }
                urls.forEach { url ->
                    runCatching { ReadAloudAudioStore.deleteBookMarkers(url) }
                }
                _effects.tryEmit(TtsCacheEffect.ShowToast("已删除《$displayName》的音频缓存"))
                loadAudioCache()
            }

            is TtsCacheIntent.DeleteChapterAudio -> viewModelScope.launch {
                _uiState.update { it.copy(activeDialog = null) }
                val meta = audioCache.readMeta(intent.book)
                val urls = LinkedHashSet<String>().apply {
                    addAll(catalog.bookUrlsOfBookKey(intent.book))
                    meta?.bookUrl?.takeIf { it.isNotBlank() }?.let(::add)
                }
                audioCache.deleteChapter(intent.book, intent.chapterIndex)
                urls.forEach { url ->
                    runCatching {
                        ReadAloudAudioStore.deleteChapterMarker(url, intent.chapterIndex)
                    }
                }
                val chapterUi = _uiState.value.books.firstOrNull { it.book == intent.book }
                    ?.chapters?.firstOrNull { it.chapterIndex == intent.chapterIndex }
                _effects.tryEmit(
                    TtsCacheEffect.ShowToast(
                        "已删除${ChapterLabels.shortLabelOf(chapterUi?.shortLabel, intent.chapterIndex)}音频缓存",
                    )
                )
                loadAudioCache()
            }

            TtsCacheIntent.ShowClearLogsDialog ->
                _uiState.update { it.copy(activeDialog = TtsCacheDialog.ClearLogs) }

            TtsCacheIntent.ClearLogs -> {
                _uiState.update { it.copy(activeDialog = null) }
                AppLog.clear()
                _effects.tryEmit(TtsCacheEffect.ShowToast("朗读日志已清空"))
            }

            TtsCacheIntent.DismissDialog ->
                _uiState.update { it.copy(activeDialog = null) }

            is TtsCacheIntent.SelectTab -> _uiState.update {
                it.copy(
                    activeTab = intent.tab,
                    selectedIds = persistentSetOf(),
                    expandedIds = persistentSetOf(),
                )
            }

            is TtsCacheIntent.SetSearchMode -> _uiState.update { it.copy(isSearch = intent.isSearch) }
            is TtsCacheIntent.SetSearchKey -> _uiState.update { it.copy(searchKey = intent.key) }
            is TtsCacheIntent.ToggleSelection -> _uiState.update { state ->
                state.copy(
                    selectedIds = (if (intent.id in state.selectedIds) {
                        state.selectedIds - intent.id
                    } else {
                        state.selectedIds + intent.id
                    }).toImmutableSet()
                )
            }

            is TtsCacheIntent.SetSelection ->
                _uiState.update { it.copy(selectedIds = intent.ids.toImmutableSet()) }

            is TtsCacheIntent.ToggleExpand -> _uiState.update { state ->
                if (state.selectedIds.isNotEmpty()) state else state.copy(
                    expandedIds = (if (intent.id in state.expandedIds) {
                        state.expandedIds - intent.id
                    } else {
                        state.expandedIds + intent.id
                    }).toImmutableSet()
                )
            }
        }
    }

    // ---------------- 音频缓存数据 ----------------

    /** 扫描持久化缓存目录 + 本地剧本行数 + Room 章节标题/作者 → 书籍/章节两级统计 */
    private fun loadAudioCache() {
        viewModelScope.launch(Dispatchers.IO) {
            val summaries = catalog.booksWithData()
            val books = audioCache.listBooks().map { bookKey ->
                val summary = summaries.firstOrNull { it.bookKey == bookKey }
                val meta = audioCache.readMeta(bookKey)
                val displayName = summary?.name?.takeIf { it.isNotBlank() }
                    ?: meta?.bookName?.takeIf { it.isNotBlank() } ?: "已下架书籍"
                val author = summary?.author.orEmpty().ifBlank { meta?.author.orEmpty() }
                val bookUrl = summary?.bookUrl.orEmpty().ifBlank { meta?.bookUrl.orEmpty() }
                val resolved = if (summary != null) catalog.resolvedChapters(summary.bookUrl)
                    else catalog.resolvedChaptersByBookKey(bookKey)
                val lineCounts = if (summary == null) emptyMap() else raBuild.lineCounts(bookKey, summary.sourceKey)
                // 听书下载区（与朗读侧同一 Store）：按 bookUrl 查已下载章集合，两处状态互通
                val downloadedSet = if (bookUrl.isBlank()) {
                    emptySet()
                } else {
                    runCatching { ReadAloudAudioStore.downloadedChapters(bookUrl) }
                        .getOrDefault(emptySet())
                }
                val chapters = lineCounts.entries
                    .sortedBy { it.key }
                    .map { (chapterIndex, total) ->
                        val stats = audioCache.chapterStats(bookKey, chapterIndex, total)
                        AudioChapterUi(
                            chapterIndex = chapterIndex,
                            title = resolved[chapterIndex]?.fullTitle.orEmpty(),
                            shortLabel = resolved[chapterIndex]?.shortLabel.orEmpty(),
                            cached = stats.cached,
                            total = stats.total,
                            sizeBytes = stats.sizeBytes,
                            downloaded = chapterIndex in downloadedSet,
                        )
                    }
                AudioBookUi(
                    book = bookKey,
                    displayName = displayName,
                    author = author,
                    cached = chapters.sumOf { it.cached },
                    total = chapters.sumOf { it.total },
                    sizeBytes = chapters.sumOf { it.sizeBytes },
                    chapters = chapters.toImmutableList(),
                    downloadedChapters = downloadedSet.size,
                )
            }
            // 保留进行中的任务状态：返回本页会重新扫描，若不保留会把「等待/缓存中/暂停」清成空闲
            val previous = _uiState.value.books.associateBy { it.book }
            val merged = books.map { book ->
                val old = previous[book.book] ?: return@map book
                book.copy(
                    chapters = book.chapters.map { ch ->
                        val oldCh = old.chapters.firstOrNull { it.chapterIndex == ch.chapterIndex }
                        if (oldCh == null || oldCh.state == AudioChapterState.Idle) {
                            ch
                        } else {
                            ch.copy(
                                state = oldCh.state,
                                progressLabel = oldCh.progressLabel,
                                progress = oldCh.progress,
                            )
                        }
                    }.toImmutableList(),
                ).recalc()
            }
            _uiState.update { it.copy(loading = false, books = merged.toImmutableList()) }
        }
    }

    private suspend fun refreshChapter(item: QueueItem) {
        val summary = catalog.booksWithData().firstOrNull { it.bookKey == item.book }
        val total = summary?.let { raBuild.lineCounts(it.bookKey, it.sourceKey)[item.chapterIndex] } ?: 0
        val stats = audioCache.chapterStats(item.book, item.chapterIndex, total)
        _uiState.update { state ->
            state.copy(
                books = state.books.map { book ->
                    if (book.book != item.book) {
                        book
                    } else {
                        book.copy(
                            chapters = book.chapters.map { ch ->
                                if (ch.chapterIndex != item.chapterIndex) {
                                    ch
                                } else {
                                    ch.copy(
                                        cached = stats.cached,
                                        total = stats.total,
                                        sizeBytes = stats.sizeBytes,
                                    )
                                }
                            }.toImmutableList()
                        ).recalc()
                    }
                }.toImmutableList()
            )
        }
    }

    // ---------------- 队列 / 批量合成 ----------------

    private fun chapterState(item: QueueItem): AudioChapterState? =
        _uiState.value.books.firstOrNull { it.book == item.book }
            ?.chapters?.firstOrNull { it.chapterIndex == item.chapterIndex }
            ?.state

    private fun setChapterState(
        item: QueueItem,
        state: AudioChapterState,
        label: String?,
        progress: Float = 0f,
    ) {
        _uiState.update { s ->
            s.copy(
                books = s.books.map { book ->
                    if (book.book != item.book) {
                        book
                    } else {
                        book.copy(
                            chapters = book.chapters.map { ch ->
                                if (ch.chapterIndex != item.chapterIndex) {
                                    ch
                                } else {
                                    ch.copy(
                                        state = state,
                                        progressLabel = label,
                                        progress = progress,
                                    )
                                }
                            }.toImmutableList()
                        )
                    }
                }.toImmutableList()
            )
        }
        updateSummary()
    }

    private fun updateChapterProgress(item: QueueItem, processed: Int, total: Int) {
        val progress = if (total <= 0) 0f else processed.toFloat() / total
        setChapterState(
            item = item,
            state = AudioChapterState.Downloading,
            label = "$processed/$total",
            progress = progress,
        )
    }

    private fun enqueue(items: List<QueueItem>) {
        var added = false
        items.forEach { item ->
            val state = chapterState(item)
            if (state == AudioChapterState.Waiting || state == AudioChapterState.Downloading) {
                return@forEach
            }
            if (item !in queue) queue.add(item)
            setChapterState(item, AudioChapterState.Waiting, null)
            added = true
        }
        if (added) startWorker()
    }

    private fun nextReady(): QueueItem? {
        val index = queue.indexOfFirst { chapterState(it) == AudioChapterState.Waiting }
        return if (index < 0) null else queue.removeAt(index)
    }

    private fun stopWorker() {
        workerGeneration++
        worker?.cancel()
        worker = null
    }

    private fun startWorker() {
        if (worker?.isActive == true) return
        val generation = ++workerGeneration
        worker = viewModelScope.launch {
            var done = 0
            var failed = 0
            var skipped = 0
            while (isActive && generation == workerGeneration) {
                val item = nextReady() ?: break
                current = item
                setChapterState(item, AudioChapterState.Downloading, "0/0")
                try {
                    val result = synthesizeChapter(
                        book = item.book,
                        chapterIndex = item.chapterIndex,
                        onProgress = { processed, total ->
                            if (generation == workerGeneration) {
                                updateChapterProgress(item, processed, total)
                            }
                        },
                    )
                    done += result.done
                    failed += result.failed
                    skipped += result.skipped
                    refreshChapter(item)
                    setChapterState(
                        item = item,
                        state = if (result.failed > 0) {
                            AudioChapterState.Error
                        } else {
                            AudioChapterState.Idle
                        },
                        label = if (result.failed > 0) "失败 ${result.failed} 条" else null,
                    )
                } catch (e: CancellationException) {
                    current = null
                    throw e
                } catch (e: Exception) {
                    val itemLabel = runCatching {
                        catalog.booksWithData().firstOrNull {
                            it.name == item.book || it.bookKey == item.book
                        }?.let { catalog.chapterShortLabel(it.bookUrl, item.chapterIndex) }
                            ?: "第${item.chapterIndex + 1}章"
                    }.getOrDefault("第${item.chapterIndex + 1}章")
                    AppLog.putAudio(
                        "【音频缓存】批量合成异常 $itemLabel: ${e.localizedMessage}",
                        e,
                    )
                    if (generation == workerGeneration) {
                        setChapterState(item, AudioChapterState.Error, "异常")
                    }
                }
                current = null
            }
            if (generation == workerGeneration) {
                worker = null
                updateSummary()
            }
            if (done + failed + skipped > 0) {
                _effects.tryEmit(
                    TtsCacheEffect.ShowToast(
                        String.format(
                            Locale.getDefault(),
                            "批量合成完成：成功 %d · 失败 %d · 跳过 %d",
                            done,
                            failed,
                            skipped,
                        )
                    )
                )
            }
        }
    }

    private fun updateSummary() {
        val books = _uiState.value.books
        val cur = current
        val summary = when {
            cur != null -> {
                val chapterUi = books.firstOrNull { it.book == cur.book }
                    ?.chapters?.firstOrNull { it.chapterIndex == cur.chapterIndex }
                "音频缓存 ${ChapterLabels.shortLabelOf(chapterUi?.shortLabel, cur.chapterIndex)} " +
                    chapterUi?.progressLabel.orEmpty()
            }

            books.sumOf { it.waitingCount } > 0 ->
                "音频缓存 等待 ${books.sumOf { it.waitingCount }} 章"

            books.sumOf { it.pausedCount } > 0 ->
                "音频缓存 已暂停 ${books.sumOf { it.pausedCount }} 章"

            else -> ""
        }
        _uiState.update { it.copy(audioQueueSummary = summary) }
    }

    companion object {
        fun formatSize(bytes: Long): String {
            return when {
                bytes < 1024 -> "$bytes B"
                bytes < 1024 * 1024 -> "${bytes / 1024} KB"
                else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
            }
        }
    }
}

private fun <T> List<T>.toImmutableList(): ImmutableList<T> =
    persistentListOf<T>().builder().apply { addAll(this@toImmutableList) }.build()

private fun <T> Set<T>.toImmutableSet(): ImmutableSet<T> =
    persistentSetOf<T>().builder().apply { addAll(this@toImmutableSet) }.build()
