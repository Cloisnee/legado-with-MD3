package io.legado.app.ui.ttssrv

import io.legado.app.domain.model.readaloud.v4.ChapterRerun
import io.legado.app.domain.model.readaloud.v4.RaChapterBuild
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.repository.RaBookMaintenanceRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.gateway.RaDirectionGateway
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaBookSummary
import io.legado.app.domain.model.readaloud.v4.RaCharacterView
import io.legado.app.domain.model.readaloud.v4.RaScriptLineRow
import io.legado.app.help.readaloud.analysis.ReadAloudBuildCoordinator
import io.legado.app.utils.ChapterLabels
import io.legado.app.domain.model.readaloud.spanOverrideKey
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

@androidx.compose.runtime.Stable
data class BookManageUiState(
    val books: List<RaBookSummary> = emptyList(),
    val currentBookKey: String = "",
    val currentBookUrl: String = "",
    val currentSourceKey: String = "",
    val records: List<RaCharacterView> = emptyList(),
    val chapters: List<Int> = emptyList(),
    val selectedChapter: Int? = null,
    val lines: List<RaScriptLineRow> = emptyList(),
    val chapterCardIds: Set<String> = emptySet(),
    val resolvedChapters: Map<Int, ChapterLabels.Resolved> = emptyMap(),
    val loading: Boolean = false,
    val removalMessage: String? = null,
    val removalConfirm: Boolean = false,
    val removing: Boolean = false,
    val roots: List<RaChapterBuild> = emptyList(),
    val rerunMessage: String? = null,
    val running: Boolean = false,
    val failure: String = "",
    val selectionLost: Boolean = false,
) {
    val currentBookName: String
        get() = books.firstOrNull { it.bookKey == currentBookKey && it.sourceKey == currentSourceKey }?.selectionLabel ?: "默认"
}

class BookManageViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(BookManageUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    private val catalog by lazy { GlobalContext.get().get<ReadAloudCatalogRepository>() }
    private val raBuild by lazy { GlobalContext.get().get<RaBuildGateway>() }
    private val visual by lazy { GlobalContext.get().get<io.legado.app.data.repository.RaVisualRepository>() }
    private val raDirection by lazy { GlobalContext.get().get<RaDirectionGateway>() }
    private val characters by lazy { GlobalContext.get().get<RaCharacterGateway>() }
    private val maintenance by lazy { GlobalContext.get().get<RaBookMaintenanceRepository>() }
    private val voicePool by lazy { GlobalContext.get().get<ReadAloudVoicePoolRepository>() }

    val pickerRepo: ReadAloudVoicePoolRepository
        get() = voicePool

    private var externalBookUrl: String? = null
    private var embedded = false
    private var initialChapter: Int? = null

    init {
        viewModelScope.launch {
            io.legado.app.help.readaloud.audio.AudioPlanStore.updates.collect { event ->
                val state = uiState.value
                if (state.currentBookKey == event.bookKey && state.currentBookUrl == event.bookUrl && state.selectedChapter == event.chapterIndex) reloadLines()
            }
        }
    }

    fun configure(externalBookUrl: String?, embedded: Boolean, initialChapter: Int?) {
        this.externalBookUrl = externalBookUrl
        this.embedded = embedded
        this.initialChapter = initialChapter
    }

    private var loadSeq = 0L
    private var lineSeq = 0L
    private var opening: kotlinx.coroutines.Job? = null
    fun load() {
        val seq = ++loadSeq
        lineSeq++
        opening?.cancel()
        opening = viewModelScope.launch {
            try {
                _uiState.update { it.copy(loading = true) }
                val list = catalog.cinemaSources()
                val summary = catalog.cinemaBook(list, externalBookUrl)
                val problem = catalog.selectionProblem(list, summary, embedded)
                val bookKey = summary?.bookKey.orEmpty()
                val bookUrl = summary?.bookUrl.orEmpty()
                val sourceKey = summary?.sourceKey.orEmpty()
                val roots = if (problem != null) emptyList() else raBuild.builds(bookKey,sourceKey)
                    .filter { it.state == RaChapterState.CARDS_READY || it.state == RaChapterState.SCRIPT_READY }
                val records = if (problem != null) emptyList() else characters.characters(bookKey)
                val lineCounts = if (problem != null) emptyMap() else raBuild.lineCounts(bookKey, sourceKey)
                val chapters = if (embedded) listOfNotNull(initialChapter).filter { it in lineCounts } else lineCounts.keys.sorted()
                val labels = if (problem != null) emptyMap() else catalog.sourceLabels(bookUrl)
                if (seq != loadSeq) return@launch
                val previous = _uiState.value.takeIf { it.currentBookKey == bookKey && it.currentSourceKey == sourceKey }
                val requested = if (embedded) initialChapter else previous?.selectedChapter
                val lost = requested != null && requested !in chapters && (!embedded || roots.none { it.chapterIndex == requested })
                val selected = if (lost || embedded) requested?.takeIf { it in chapters } else requested ?: chapters.lastOrNull()
                val failure = problem ?: when {
                    roots.isEmpty() -> "当前来源还没有已发布章节"
                    roots.any { it.state == RaChapterState.SCRIPT_READY && it.chapterIndex !in lineCounts } -> "本章剧本原片不完整，请重新分析"
                    else -> ""
                }
                _uiState.update {
                    it.copy(
                        books = list, roots = roots, failure = failure, selectionLost = lost,
                        currentBookKey = bookKey, currentBookUrl = bookUrl, currentSourceKey = sourceKey,
                        records = records, chapters = chapters, resolvedChapters = labels,
                        selectedChapter = selected, loading = selected != null && failure.isBlank(),
                        lines = previous?.takeIf { old -> old.selectedChapter == selected }?.lines.orEmpty(),
                        chapterCardIds = previous?.takeIf { old -> old.selectedChapter == selected }?.chapterCardIds.orEmpty(),
                    )
                }
                if (selected != null && failure.isBlank()) reloadLines()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { if (seq == loadSeq) _uiState.update { it.copy(loading=false,failure="读取失败：${e.localizedMessage}") } }
        }
    }

    fun selectBook(row: RaBookSummary) {
        val state = _uiState.value
        if (row !in state.books || row.bookKey == state.currentBookKey && row.sourceKey == state.currentSourceKey) return
        viewModelScope.launch {
            catalog.selectCinemaBook(row)
            _uiState.update { it.copy(selectedChapter = null) }
            load()
        }
    }

    fun selectChapter(chapter: Int) {
        if (embedded || chapter !in _uiState.value.chapters) return
        _uiState.update { it.copy(selectedChapter = chapter, selectionLost = false, failure = "", loading = true,
            lines = emptyList(), chapterCardIds = emptySet()) }
        viewModelScope.launch { reloadLines() }
    }

    fun chLabel(chapter: Int): String =
        _uiState.value.resolvedChapters[chapter]?.shortLabel ?: ChapterLabels.of(null, chapter)

    fun chFullTitle(chapter: Int): String =
        _uiState.value.resolvedChapters[chapter]?.fullTitle ?: chLabel(chapter)

    fun tailMin(): Int {
        val sorted = _uiState.value.chapters.sorted()
        if (sorted.isEmpty()) return 0
        var tail = sorted.last()
        for (i in sorted.size - 2 downTo 0) {
            if (sorted[i] == sorted[i + 1] - 1) tail = sorted[i] else break
        }
        return tail
    }

    private suspend fun reloadLines() {
        val request = ++lineSeq
        val state = _uiState.value
        val ch = state.selectedChapter
        if (ch == null || state.currentBookKey.isBlank()) {
            _uiState.update { it.copy(lines = emptyList()) }
            return
        }
        fun current(it: BookManageUiState) = request == lineSeq && it.currentBookKey == state.currentBookKey &&
            it.selectedChapter == ch && it.currentSourceKey == state.currentSourceKey
        try {
            val root = raBuild.getBuild(state.currentBookKey, state.currentSourceKey, ch)
            if (root?.state != RaChapterState.SCRIPT_READY) {
                _uiState.update { if (current(it)) it.copy(selectionLost = true, loading = false,
                    lines = emptyList(), chapterCardIds = emptySet()) else it }
                return
            }
            val chapterCardIds = raBuild.chapterCardIds(state.currentBookKey, state.currentSourceKey, ch)
            val segments = raBuild.segmentsOfChapter(state.currentBookKey, state.currentSourceKey, ch)
            val analysisId = root.analysisId
            val cues = visual.cues(analysisId)
            val directionLines = analysisId?.let { id ->
                raDirection.plan(id, "LINE_PERFORMANCE")?.let { plan -> raDirection.lines(plan.id) }
            }.orEmpty().associateBy { it.segmentId }
            val names = state.records.associate { it.id to it.name }
            val redirect = GlobalContext.get().get<io.legado.app.data.repository.CharacterCardRepository>().redirectIndex(state.currentBookKey)
            fun displayNameOf(characterId: String?): String = names[redirect[characterId] ?: characterId].orEmpty()
            val rows = segments.mapIndexed { index, segment ->
                val displayName = if (segment.roleType == SpeechRoleType.Narrator) {
                    "旁白"
                } else {
                    displayNameOf(segment.characterId).ifBlank { segment.surfaceName.ifBlank { "未识别" } }
                }
                RaScriptLineRow(
                    segmentId = segment.id,
                    absIndex = index,
                    paragraphIndex = segment.paragraphIndex,
                    speaker = displayName,
                    characterId = segment.characterId,
                    text = segment.text,
                    emotion = directionLines[segment.id]?.emotionTag.orEmpty(),
                    audio = cues.tags(index + 1),
                    shotBadge = cues.badge(index + 1),
                    overrideKey = segment.spanOverrideKey(),
                )
            }
            check(raBuild.getBuild(state.currentBookKey, state.currentSourceKey, ch)?.publicationId == root.publicationId) {
                "本章已换版，请重新读取"
            }
            _uiState.update {
                if (current(it)) it.copy(lines = rows, chapterCardIds = chapterCardIds, failure = "",
                    selectionLost = false, loading = false) else it
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            _uiState.update { if (current(it)) it.copy(failure = e.message ?: "剧本读取失败", loading = false) else it }
        }
    }

    /** 保存说话人修改；只处理实际改动的行。 */
    fun savePending(
        pending: Map<Int, String>,
        pendingIds: Map<Int, String>,
    ) {
        viewModelScope.launch {
            val saved = doSavePending(pending, pendingIds)
            _effects.tryEmit(if (saved > 0) "已保存：$saved 句说话人" else "保存失败：改动无效")
        }
    }

    private suspend fun doSavePending(
        pending: Map<Int, String>,
        pendingIds: Map<Int, String>,
    ): Int {
        val state = _uiState.value
        val ch = state.selectedChapter ?: return 0
        if (pending.isEmpty() || state.currentBookKey.isBlank()) return 0
        var saved = 0
        pending.forEach { (lineIndex, speakerName) ->
            val line = state.lines.getOrNull(lineIndex) ?: return@forEach
            val name = speakerName.trim()
            if (name.isBlank()) return@forEach
            val isNarrator = name == "旁白"
            val newCharacterId = if (isNarrator) null else pendingIds[lineIndex]?.takeIf { it.isNotBlank() }
            if (!isNarrator && newCharacterId.isNullOrBlank()) return@forEach
            if (name == line.speaker && newCharacterId == line.characterId) return@forEach
            raBuild.assignSegments(state.currentBookKey, ch, listOf(line.segmentId), newCharacterId,
                if (isNarrator) "" else name, state.currentSourceKey)
            saved++
        }
        raBuild.getBuild(state.currentBookKey, state.currentSourceKey, ch)?.analysisId
            ?.let { raDirection.markPlaybackStale(it) }
        if (saved > 0) reloadLines()
        return saved
    }

    private var pendingRemoval: (suspend () -> String)? = null

    fun dismissRemoval() {
        pendingRemoval = null
        _uiState.update { it.copy(removalMessage = null, removalConfirm = false) }
    }

    private fun removalAction(action: suspend () -> Unit) {
        if (_uiState.value.removing) return
        _uiState.update { it.copy(removing = true) }
        viewModelScope.launch {
            try { action() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                val reason = e.message.orEmpty().take(160)
                _uiState.update { it.copy(removalMessage = if (reason.startsWith("状态待核对")) reason else "删除失败，未删除：$reason", removalConfirm = false) }
            } finally { _uiState.update { it.copy(removing = false) } }
        }
    }

    fun deleteChapters(target: Int, rollback: Boolean) = removalAction {
        val state = _uiState.value
        val targets = if (rollback) state.chapters.filter { it >= target } else listOf(target)
        val start = target.takeIf { rollback }
        val preview = maintenance.previewChapters(state.currentBookKey,state.currentSourceKey,targets,start)
        if (state.currentBookKey != _uiState.value.currentBookKey || state.currentSourceKey != _uiState.value.currentSourceKey) return@removalAction
        pendingRemoval = if (preview.affected == 0) null else suspend {
            check(state.currentBookKey == _uiState.value.currentBookKey && state.currentSourceKey == _uiState.value.currentSourceKey) { "书源已切换" }
            maintenance.deleteChapters(state.currentBookKey,state.currentSourceKey,targets,start,state.currentBookName,preview)
        }
        _uiState.update { it.copy(removalConfirm = preview.affected > 0, removalMessage = if (preview.affected > 0) preview.message else "只有人物名册，没有可删除的剧本") }
    }

    fun confirmRemoval() = removalAction {
        val submit = pendingRemoval
        dismissRemoval()
        if (submit != null) {
            val result = submit()
            _uiState.update { it.copy(selectedChapter = null) }
            load()
            if ("待清理" in result) _uiState.update { it.copy(removalMessage = result) } else _effects.tryEmit(result)
        }
    }

    fun deleteBook(bookKey: String) {
        viewModelScope.launch {
            val name = _uiState.value.books.firstOrNull { it.bookKey == bookKey }?.name.orEmpty()
            val deleted = maintenance.deleteBook(bookKey, name)
            catalog.setCurrentBookKey("")
            _uiState.update { it.copy(selectedChapter = null) }
            load()
            _effects.tryEmit(if (deleted) "已删除书籍分析数据" else "部分资产删除失败，请重试并查看日志")
        }
    }

    private var batch: kotlinx.coroutines.Job? = null
    fun dismissBatch() {
        if (_uiState.value.running) batch?.cancel() else _uiState.update { it.copy(rerunMessage = null) }
    }
    fun reanalyze(plan: ChapterRerun) {
        if (batch?.isActive == true) return
        val state = _uiState.value
        if (state.currentBookKey != plan.book || state.currentSourceKey != plan.source) return
        batch = viewModelScope.launch {
            var done = 0
            var started = 0
            var current = plan.parents.first().chapterIndex
            val total = plan.parents.size
            _uiState.update { it.copy(running = true,rerunMessage = "核对预览…") }
            val message = try {
                GlobalContext.get().get<ReadAloudBuildCoordinator>().reanalyzeChapters(plan, onCommitted = { done = it }) { chapter, completed ->
                    current = chapter; started = completed + 1
                    _uiState.update { it.copy(rerunMessage = "已完成 $completed / $total · 正在重析 ${chLabel(chapter)}") }
                }
                "已完成 $total 章"
            } catch (e: Exception) {
                val why = if (e is kotlinx.coroutines.CancellationException) "已取消" else e.localizedMessage.orEmpty()
                val stop = if (started > done) "${chLabel(current)} 未提交" else "批次停止"
                "已完成 $done 章，$stop：$why。其余 ${total-started} 章未开始。"
            }
            _uiState.update { it.copy(running = false,rerunMessage = message) }
            load()
        }
    }

    /** 新增人物并通过回调返回 (id, 最终主名)。 */
    fun createCharacter(
        name: String,
        roleType: String,
        gender: String,
        voice: String,
        chapter: Int,
        onCreated: (String, String) -> Unit,
    ) {
        viewModelScope.launch {
            val created = doCreateCharacter(name, roleType, gender, voice, chapter)
            if (created != null) onCreated(created.first, created.second)
        }
    }

    private suspend fun doCreateCharacter(
        name: String,
        roleType: String,
        gender: String,
        voice: String,
        chapter: Int,
    ): Pair<String, String>? {
        val state = _uiState.value
        val finalName = name.trim()
        val created = characters.ensureCharacter(
            bookKey = state.currentBookKey,
            displayName = finalName,
            roleType = roleType,
            gender = gender,
            ageBand = "青年",
            chapterIndex = chapter,
            aliases = emptyList(),
        )
        if (voice.isNotBlank()) {
            val entryId = runCatching {
                voicePool.loadActivePoolTagEntries()[voice]?.first.orEmpty()
            }.getOrDefault("")
            characters.setDefaultVoice(created.id, voice, entryId)
        }
        _uiState.update { it.copy(records = characters.characters(it.currentBookKey)) }
        _effects.tryEmit("已新增人物：${created.displayName}")
        return created.id to created.displayName
    }
}
