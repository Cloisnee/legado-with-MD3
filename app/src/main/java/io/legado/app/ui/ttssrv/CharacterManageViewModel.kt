package io.legado.app.ui.ttssrv

import io.legado.app.data.repository.RaVoiceAuditionRepository
import io.legado.app.help.readaloud.voice.VoiceDesignService

import io.legado.app.data.repository.DeleteImpact
import io.legado.app.data.repository.StaleDeletion
import io.legado.app.data.repository.RaBookMaintenanceRepository
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.model.readaloud.v4.RaBookSummary
import io.legado.app.domain.model.readaloud.v4.RaCharacterView
import io.legado.app.utils.ChapterLabels
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@androidx.compose.runtime.Stable
data class CharacterManageUiState(
    val error: String? = null,
    val books: List<RaBookSummary> = emptyList(),
    val currentBookKey: String = "",
    val records: List<RaCharacterView> = emptyList(),
    val resolvedChapters: Map<Int, ChapterLabels.Resolved> = emptyMap(),
    val roleFilter: String = "全部",
    val loading: Boolean = false,
    val preview: DeleteImpact? = null,
    val deleting: Boolean = false,
) {
    val currentBookName: String
        get() = books.firstOrNull { it.bookKey == currentBookKey }?.name ?: "默认"
}

class CharacterManageViewModel(
    private val builds: RaBuildGateway, private val catalog: ReadAloudCatalogRepository,
    private val characters: RaCharacterGateway, private val voicePool: ReadAloudVoicePoolRepository,
    private val designs: VoiceDesignService, private val auditions: RaVoiceAuditionRepository,
    private val maintenance: RaBookMaintenanceRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(CharacterManageUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    private var sequence = 0L
    private val changed = linkedSetOf<String>()
    private var refresh: kotlinx.coroutines.Job? = null

    init {
        viewModelScope.launch {
            designs.scheduler.events.collect { changedVoice(it.book, it.id) }
        }
    }

    /** Coalesce by actor, not just the last event. Ignore receipts for an old selection. */
    internal fun changedVoice(book: String, actor: String) {
        if (book != _uiState.value.currentBookKey) return
        changed += actor
        if (refresh?.isActive == true) return
        val seq = sequence
        refresh = viewModelScope.launch {
            try {
                while (changed.isNotEmpty() && seq == sequence) {
                    kotlinx.coroutines.delay(64)
                    loadingJob?.join()
                    if (sequence != seq || book != _uiState.value.currentBookKey) return@launch
                    val ids = changed.toSet()
                    changed.clear()
                    val updates = characters.characterChanges(book, ids).associateBy { it.id }
                    _uiState.update { state -> if (sequence != seq || state.currentBookKey != book) state else
                        state.copy(records = state.records.map { updates[it.id] ?: it }) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { if (sequence == seq) _uiState.update { it.copy(error = e.message ?: "声线刷新失败") } }
        }
    }

    val pickerRepo: ReadAloudVoicePoolRepository
        get() = voicePool

    private var loadingJob: kotlinx.coroutines.Job? = null
    private var lockedChapter: Pair<String, Int>? = null
    fun load(chapter: Pair<String, Int>? = lockedChapter) {
        lockedChapter = chapter
        val seq = ++sequence
        refresh?.cancel()
        changed.clear()
        loadingJob?.cancel()
        loadingJob = viewModelScope.launch {
            _uiState.update { it.copy(loading = true, error = null) }
            try {
                val list = catalog.booksWithData()
                val key = if (chapter != null) catalog.bookKeyByBookUrl(chapter.first).orEmpty()
                    else catalog.currentBookKey()?.takeIf(String::isNotBlank) ?: list.singleOrNull()?.bookKey.orEmpty()
                check(key.isNotBlank() || list.isEmpty()) { "请选择有分析记录的书籍" }
                check(key.isBlank() || list.any { it.bookKey == key }) { "书籍记录失效，请重新选择" }
                val bookUrl = chapter?.first ?: list.firstOrNull { it.bookKey == key }?.bookUrl.orEmpty()
                val records = if (key.isBlank()) emptyList() else if (chapter == null) characters.characters(key) else {
                    val source = catalog.sourceKeyByBookUrl(bookUrl).orEmpty()
                    check(source.isNotBlank()) { "没有可用的书源，请重新选择" }
                    val chapterCards = builds.chapterCardIds(key, source, chapter.second)
                    val chapterSpeakers = builds.segmentsOfChapter(key, source, chapter.second).mapNotNull { it.characterId }
                    val visible = characters.characterChanges(key, chapterCards + chapterSpeakers)
                    chapterActors(visible, chapterCards, chapterSpeakers)
                }
                val resolved = if (bookUrl.isBlank()) emptyMap() else catalog.resolvedChapters(bookUrl)
                val filter = if (chapter == null) catalog.characterFilter() else "全部"
                if (sequence != seq) return@launch
                _uiState.update {
                    it.copy(
                        books = list,
                        currentBookKey = key,
                        preview = it.preview?.takeIf { plan -> plan.book == key },
                        records = records,
                        resolvedChapters = resolved,
                        roleFilter = filter,
                        loading = false,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (sequence == seq) _uiState.update { it.copy(loading = false, error = e.message ?: "读取失败") }
            }
        }
    }

    fun selectBook(bookKey: String) {
        if (bookKey == _uiState.value.currentBookKey) return
        viewModelScope.launch {
            catalog.setCurrentBookKey(bookKey)
            load()
        }
    }

    fun setRoleFilter(filter: String) {
        viewModelScope.launch {
            catalog.setCharacterFilter(filter)
            _uiState.update { it.copy(roleFilter = filter) }
        }
    }

    fun dismissDeletion() { _uiState.update { if (it.deleting) it else it.copy(preview=null) } }

    fun previewDeletion(ids: List<String>) {
        val book = _uiState.value.currentBookKey
        if (ids.isEmpty() || _uiState.value.deleting || book.isBlank()) return
        _uiState.update { it.copy(deleting=true,preview=null) }
        viewModelScope.launch {
            try {
                val preview=maintenance.previewDelete(book,ids)
                _uiState.update { if (it.currentBookKey==book) it.copy(preview=preview) else it }
            } catch (e:kotlinx.coroutines.CancellationException) { throw e }
            catch (e:Exception) { _effects.emit(e.message ?: "读取影响范围失败") }
            finally { _uiState.update { it.copy(deleting=false) } }
        }
    }

    fun confirmDeletion(preview: DeleteImpact) {
        val state=_uiState.value
        if (state.deleting || preview != state.preview || state.currentBookKey != preview.book) return
        _uiState.update { it.copy(deleting=true,preview=null) }
        viewModelScope.launch {
            try {
                _effects.emit(maintenance.confirmDelete(preview))
                load()
            } catch (e:kotlinx.coroutines.CancellationException) { throw e }
            catch (e: StaleDeletion) {
                _uiState.update { if (it.currentBookKey == preview.book) it.copy(preview = e.current) else it }
                _effects.emit(requireNotNull(e.message))
            } catch (e: Exception) {
                _effects.emit(e.message ?: "删除失败")
            } finally { _uiState.update { it.copy(deleting=false) } }
        }
    }

    fun mergeCharacters(followerIds: List<String>, targetId: String) {
        if (followerIds.isEmpty()) {
            _effects.tryEmit("请标记至少一个要合并的角色")
            return
        }
        viewModelScope.launch {
            runCatching {
                followerIds.forEach { follower ->
                    characters.mergeCharacters(follower, targetId, "用户手动合并")
                }
            }.onSuccess {
                _effects.tryEmit("角色合并成功（台词按新人物显示，文本未改写）")
                load()
            }.onFailure { _effects.tryEmit("合并失败：${it.localizedMessage ?: "未知错误"}") }
        }
    }

    fun setVoice(characterId: String, voice: String) {
        viewModelScope.launch {
            runCatching {
                val entryId = runCatching {
                    voicePool.loadActivePoolTagEntries()[voice]?.first.orEmpty()
                }.getOrDefault("")
                designs.usePool(_uiState.value.currentBookKey, characterId, voice, entryId)
            }.onSuccess {
                _effects.tryEmit("声线已更新：$voice")
                load()
            }.onFailure { _effects.tryEmit("声线更新失败：${it.localizedMessage ?: "未知错误"}") }
        }
    }

    fun auditionCard(id: String) {
        viewModelScope.launch {
            when (val result = auditions.auditionCard(_uiState.value.currentBookKey, id)) {
                is RaVoiceAuditionRepository.Outcome.Playing -> _effects.emit("开始试听 · ${result.source}")
                is RaVoiceAuditionRepository.Outcome.Failed -> _effects.emit(result.message)
            }
        }
    }

    fun redesign(id: String) {
        viewModelScope.launch {
            designs.redesign(_uiState.value.currentBookKey, id)
                .onSuccess { _effects.emit("专属音色已生成") }
                .onFailure { _effects.emit(it.message ?: "设计失败，已保留原声线") }
        }
    }

    override fun onCleared() { auditions.release() }

}

internal fun chapterActors(all: List<RaCharacterView>, cards: Set<String>, spoken: List<String>): List<RaCharacterView> {
    val ids = cards + spoken
    return all.filter { it.id in ids }
}
