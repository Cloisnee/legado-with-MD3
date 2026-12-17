package io.legado.app.ui.ttssrv

import android.app.Application
import android.content.Context
import android.media.MediaPlayer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.data.repository.TtsServerCenterRepository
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
import org.koin.core.context.GlobalContext

data class CharacterManageUiState(
    val books: List<RaBookSummary> = emptyList(),
    val currentBookKey: String = "",
    val records: List<RaCharacterView> = emptyList(),
    val resolvedChapters: Map<Int, ChapterLabels.Resolved> = emptyMap(),
    val roleFilter: String = "全部",
    val loading: Boolean = false,
) {
    val currentBookName: String
        get() = books.firstOrNull { it.bookKey == currentBookKey }?.name ?: "默认"
}

class CharacterManageViewModel(private val builds: RaBuildGateway) : ViewModel() {

    private val _uiState = MutableStateFlow(CharacterManageUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    private val catalog by lazy { GlobalContext.get().get<ReadAloudCatalogRepository>() }
    private val characters by lazy { GlobalContext.get().get<RaCharacterGateway>() }
    private val voicePool by lazy { GlobalContext.get().get<ReadAloudVoicePoolRepository>() }
    private val app by lazy { GlobalContext.get().get<Context>() as Application }
    private val centerRepo by lazy { TtsServerCenterRepository(app) }
    private val player by lazy { MediaPlayer() }

    val pickerRepo: ReadAloudVoicePoolRepository
        get() = voicePool

    private var loadingJob: kotlinx.coroutines.Job? = null
    private var lockedChapter: Pair<String, Int>? = null
    fun load(chapter: Pair<String, Int>? = lockedChapter) {
        lockedChapter = chapter
        loadingJob?.cancel()
        loadingJob = viewModelScope.launch {
            _uiState.update { it.copy(loading = true) }
            val list = catalog.booksWithData()
            val key = if (chapter != null) catalog.bookKeyByBookUrl(chapter.first).orEmpty()
                else catalog.currentBookKey().takeIf { id -> list.any { it.bookKey == id } } ?: list.firstOrNull()?.bookKey.orEmpty()
            if (chapter == null && key.isNotBlank() && catalog.currentBookKey() != key) catalog.setCurrentBookKey(key)
            val bookUrl = chapter?.first ?: list.firstOrNull { it.bookKey == key }?.bookUrl.orEmpty()
            val all = if (key.isBlank()) emptyList() else characters.characters(key)
            val records = if (chapter == null || key.isBlank()) all else {
                val source = catalog.sourceKeyByBookUrl(bookUrl).orEmpty()
                val chapterCards = builds.chapterCardIds(key, source, chapter.second)
                val chapterSpeakers = builds.segmentsOfChapter(key, source, chapter.second).mapNotNull { it.characterId }
                chapterActors(all, chapterCards, chapterSpeakers)
            }
            val resolved = if (bookUrl.isBlank()) emptyMap() else catalog.resolvedChapters(bookUrl)
            _uiState.update {
                it.copy(
                    books = list,
                    currentBookKey = key,
                    records = records,
                    resolvedChapters = resolved,
                    roleFilter = if (chapter == null) catalog.characterFilter() else "全部",
                    loading = false,
                )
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

    fun deleteCharacters(ids: List<String>) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            runCatching { characters.deleteCharacters(ids) }
                .onSuccess {
                    _effects.tryEmit("已删除 ${ids.size} 个角色")
                    load()
                }
                .onFailure { _effects.tryEmit("删除失败：${it.localizedMessage ?: "未知错误"}") }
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
                characters.setDefaultVoice(characterId, voice, entryId)
            }.onSuccess {
                _effects.tryEmit("声线已更新：$voice")
                load()
            }.onFailure { _effects.tryEmit("声线更新失败：${it.localizedMessage ?: "未知错误"}") }
        }
    }

    fun audition(voiceTag: String, text: String) {
        if (voiceTag.isBlank()) {
            _effects.tryEmit("该角色未设置声线")
            return
        }
        viewModelScope.launch {
            val active = runCatching { voicePool.loadActiveVoiceBanks().toSet() }.getOrDefault(emptySet())
            val groups = runCatching { centerRepo.loadGroups() }.getOrDefault(emptyList())
            val entry = groups
                .filter { it.name in active }
                .flatMap { it.entries }
                .firstOrNull { it.tag == voiceTag }
            if (entry == null) {
                _effects.tryEmit(
                    if (active.isEmpty()) {
                        "未选择声线池：请到 我的→朗读→引擎与音色→配置列表 选中声线池后再试听"
                    } else {
                        "当前已选声线池中没有标签「$voiceTag」"
                    },
                )
                return@launch
            }
            val out = runCatching {
                if (entry.id != 0L) {
                    centerRepo.auditionByEntry(entry.groupId, entry.id, text)
                } else {
                    centerRepo.auditionDetailed(entry.tagRuleId, voiceTag, text)
                }
            }.getOrNull()
            val path = out?.path
            if (out?.ok == true && !path.isNullOrBlank()) {
                runCatching {
                    player.reset()
                    player.setDataSource(path)
                    player.prepare()
                    player.start()
                }.onSuccess {
                    _effects.tryEmit("播放中")
                }.onFailure {
                    _effects.tryEmit("播放失败：${it.localizedMessage}")
                }
            } else {
                _effects.tryEmit("试听失败：${out?.message?.ifBlank { "合成失败" } ?: "合成失败"}")
            }
        }
    }

    override fun onCleared() {
        runCatching { player.release() }
        super.onCleared()
    }
}

internal fun chapterActors(all: List<RaCharacterView>, cards: Set<String>, spoken: List<String>): List<RaCharacterView> {
    val ids = cards + spoken
    return all.filter { it.id in ids }
}
