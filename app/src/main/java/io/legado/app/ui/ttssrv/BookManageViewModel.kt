package io.legado.app.ui.ttssrv

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.constant.AppLog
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext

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
) {
    val currentBookName: String
        get() = books.firstOrNull { it.bookKey == currentBookKey }?.name ?: "默认"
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
                if (state.currentBookKey == event.bookKey && state.selectedChapter == event.chapterIndex) reloadLines()
            }
        }
    }

    fun configure(externalBookUrl: String?, embedded: Boolean, initialChapter: Int?) {
        this.externalBookUrl = externalBookUrl
        this.embedded = embedded
        this.initialChapter = initialChapter
    }

    fun load() {
        viewModelScope.launch {
            _uiState.update { it.copy(loading = true) }
            val list = catalog.booksWithData()
            var key = if (externalBookUrl != null) {
                catalog.bookKeyByBookUrl(externalBookUrl!!)
            } else {
                catalog.currentBookKey()
            }
            if (!embedded && key.isNullOrBlank()) key = list.firstOrNull()?.bookKey
            val bookKey = key.orEmpty()
            if (bookKey.isNotBlank() && catalog.currentBookKey() != bookKey && externalBookUrl == null) {
                catalog.setCurrentBookKey(bookKey)
            }
            val summary = list.firstOrNull { it.bookKey == bookKey }
            val bookUrl = externalBookUrl ?: summary?.bookUrl.orEmpty()
            val sourceKey = if (embedded) catalog.sourceKeyByBookUrl(bookUrl).orEmpty() else summary?.sourceKey.orEmpty()
            val records = if (bookKey.isBlank()) emptyList() else characters.characters(bookKey)
            val lineCounts = if (bookKey.isBlank()) emptyMap() else raBuild.lineCounts(bookKey, sourceKey)
            val chapters = if (embedded) listOfNotNull(initialChapter).filter { it in lineCounts } else lineCounts.keys.sorted()
            val resolvedChapters = if (bookUrl.isBlank()) emptyMap() else catalog.resolvedChapters(bookUrl)
            val previous = _uiState.value.selectedChapter
            val selected = when {
                embedded -> initialChapter
                bookKey == _uiState.value.currentBookKey && previous != null && previous in chapters -> previous
                else -> chapters.lastOrNull()
            }
            _uiState.update {
                it.copy(
                    books = list,
                    currentBookKey = bookKey,
                    currentBookUrl = bookUrl,
                    currentSourceKey = sourceKey,
                    records = records,
                    chapters = chapters,
                    resolvedChapters = resolvedChapters,
                    selectedChapter = selected,
                    loading = false,
                )
            }
            reloadLines()
        }
    }

    fun selectBook(bookKey: String) {
        if (bookKey == _uiState.value.currentBookKey) return
        viewModelScope.launch {
            catalog.setCurrentBookKey(bookKey)
            _uiState.update { it.copy(selectedChapter = null) }
            load()
        }
    }

    fun selectChapter(chapter: Int) {
        if (embedded) return
        _uiState.update { it.copy(selectedChapter = chapter) }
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
        val state = _uiState.value
        val ch = state.selectedChapter
        if (ch == null || state.currentBookKey.isBlank()) {
            _uiState.update { it.copy(lines = emptyList()) }
            return
        }
        val chapterCardIds = raBuild.chapterCardIds(state.currentBookKey, state.currentSourceKey, ch)
        val segments = raBuild.segmentsOfChapter(state.currentBookKey, state.currentSourceKey, ch)
        val analysisId = raBuild.getBuild(state.currentBookKey, state.currentSourceKey, ch)?.analysisId
        val cues = visual.cues(analysisId)
        val directionLines = analysisId?.let { id ->
            raDirection.plan(id, "LINE_PERFORMANCE")?.let { plan -> raDirection.lines(plan.id) }
        }.orEmpty().associateBy { it.segmentId }
        val charactersRaw = characters.charactersRaw(state.currentBookKey).associateBy { it.id }
        val finalIdCache = HashMap<String, String>()
        suspend fun displayNameOf(characterId: String?): String {
            if (characterId.isNullOrBlank()) return ""
            val finalId = finalIdCache.getOrPut(characterId) { characters.finalCharacterId(characterId) }
            return charactersRaw[finalId]?.displayName.orEmpty()
        }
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
        _uiState.update {
            if (it.currentBookKey == state.currentBookKey && it.selectedChapter == ch && it.currentSourceKey == state.currentSourceKey)
                it.copy(lines = rows, chapterCardIds = chapterCardIds) else it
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
                if (isNarrator) "" else name)
            raBuild.saveOverride(
                bookKey = state.currentBookKey,
                chapterIndex = ch,
                paragraphIndex = line.paragraphIndex,
                textHash = line.overrideKey,
                characterId = newCharacterId,
                narrator = isNarrator,
            )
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

    fun reanalyze(chapters: Collection<Int>, rebuildCards: Boolean = false) {
        viewModelScope.launch {
            val url = externalBookUrl ?: _uiState.value.currentBookUrl
            if (url.isBlank()) {
                _effects.tryEmit("无法定位该书数据（先朗读一次以建立章节缓存）")
                return@launch
            }
            val ok = runCatching {
                val scheduler: ReadAloudBuildCoordinator = GlobalContext.get().get()
                scheduler.reanalyzeChapters(url, chapters, rebuildCards)
            }.onFailure { AppLog.put("重析入队失败: ${it.localizedMessage}", it) }.isSuccess
            _effects.tryEmit(
                if (ok) "已提交重新分析（${chapters.size} 章）" else "重析提交失败，请查看日志",
            )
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
        val finalName = if (roleType == "路人") ChapterLabels.passerbyName(name, chLabel(chapter)) else name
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
        _effects.tryEmit("已新增人物：$finalName")
        return created.id to finalName
    }
}
