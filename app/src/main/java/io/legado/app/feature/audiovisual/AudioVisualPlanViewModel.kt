package io.legado.app.feature.audiovisual

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.data.repository.RaVisualRepository
import io.legado.app.data.repository.cameraLabel
import io.legado.app.data.repository.typeLabel
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.audio.AudioTagCodec
import io.legado.app.help.readaloud.audio.SoundscapeDirectorService
import io.legado.app.help.readaloud.visual.VisualStyleCard
import io.legado.app.help.readaloud.visual.VisualStyleStore
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@Stable
internal data class ChapterKey(val book: String, val url: String, val source: String, val index: Int?)

@Stable
internal data class PlanRow(val title: String, val detail: String)

@Stable
internal data class AudioVisualUiState(
    val key: ChapterKey? = null,
    val style: String = "",
    val era: String = "",
    val aspect: String = "",
    val defaultAspect: String = "auto",
    val passerby: String = "dialogue",
    val cards: ImmutableList<VisualStyleCard> = persistentListOf(),
    val sounds: ImmutableList<PlanRow> = persistentListOf(),
    val shots: ImmutableList<PlanRow> = persistentListOf(),
    val updates: ImmutableList<PlanRow> = persistentListOf(),
    val portraits: ImmutableList<RaVisualRepository.Portrait> = persistentListOf(),
    val error: String? = null,
)

internal sealed interface PlanIntent {
    data class Open(val key: ChapterKey) : PlanIntent
    data class Lock(val id: String?) : PlanIntent
    data class Aspect(val value: String) : PlanIntent
    data class GlobalAspect(val value: String) : PlanIntent
    data class Passerby(val value: String) : PlanIntent
    data class Save(val card: VisualStyleCard) : PlanIntent
    data class Restore(val id: String) : PlanIntent
    data class Delete(val id: String) : PlanIntent
    data object Rerun : PlanIntent
}

internal class AudioVisualPlanViewModel(
    private val visual: RaVisualRepository,
    private val styles: VisualStyleStore,
    private val director: SoundscapeDirectorService,
) : ViewModel() {
    private val state = MutableStateFlow(AudioVisualUiState())
    val uiState = state.asStateFlow()
    private val messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val effects = messages.asSharedFlow()
    private var selection: ChapterKey? = null
    private var reading: Job? = null

    init {
        viewModelScope.launch {
            AudioPlanStore.updates.collect { event ->
                selection?.takeIf { it.book == event.bookKey && it.index == event.chapterIndex }?.let(::reload)
            }
        }
        viewModelScope.launch { styles.config.collect { selection?.let(::reload) } }
    }

    fun onIntent(intent: PlanIntent) {
        if (intent is PlanIntent.Open) {
            selection = intent.key
            reload(intent.key)
            return
        }
        val key = selection ?: return
        viewModelScope.launch {
            try {
                when (intent) {
                    is PlanIntent.Lock -> if (intent.id == null) visual.clearUserBookStyleLock(key.book)
                        else visual.setUserBookStyleLock(key.book, intent.id)
                    is PlanIntent.Aspect -> visual.setBookAspect(key.book, intent.value)
                    is PlanIntent.GlobalAspect -> styles.update { it.copy(defaultAspectMode = intent.value) }
                    is PlanIntent.Passerby -> styles.update { it.copy(passerbyPortraitMode = intent.value) }
                    is PlanIntent.Save -> styles.save(intent.card)
                    is PlanIntent.Restore -> styles.restore(intent.id)
                    is PlanIntent.Delete -> styles.delete(intent.id)
                    PlanIntent.Rerun -> key.index?.let { messages.emit(director.rerun(key.url, key.book, key.source, it)) }
                    is PlanIntent.Open -> return@launch
                }
                if (key == selection) reload(key)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.emit(e.localizedMessage ?: "更新失败") }
        }
    }

    private fun reload(key: ChapterKey) {
        reading?.cancel()
        reading = viewModelScope.launch {
            try {
                state.value = withContext(Dispatchers.IO) { read(key) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { state.value = AudioVisualUiState(key, error = e.localizedMessage ?: "读取失败") }
        }
    }

    private suspend fun read(key: ChapterKey): AudioVisualUiState {
        val cfg = styles.load()
        val chapter = key.index ?: 0
        val style = visual.effectiveStyleForChapter(key.book, chapter, cfg)
        val source = when { style.locked -> "用户锁定"; style.row == null -> "默认"; else -> "规划自动" }
        val portraits = visual.portraits(key.book)
        val names = portraits.associate { it.id to it.name }
        val cues = visual.chapterCues(key.book, key.source, chapter)
        val sounds = cues.audio.map { item ->
            val lane = when (item.type) { AudioTagCodec.TYPE_AMB -> "环境声"; AudioTagCodec.TYPE_BGM -> "BGM"; else -> "音效" }
            PlanRow("$lane · 第 ${item.para} 行 · ${item.displayName} · ${visual.availability(item)}", item.desc)
        }
        val shots = cues.shots.map { shot ->
            val transition = when (shot.transition) { "cut" -> "硬切"; "flash_white" -> "闪白"; else -> "淡入淡出" }
            val present = RaJsonCodec.decode<List<String>>(shot.presentCardIdsJson).mapNotNull(names::get)
            PlanRow("镜${shot.shotNo} · ${shot.sceneName} · 第 ${shot.startLine}–${shot.endLine} 行",
                "${shot.typeLabel} · ${shot.aspect} · ${shot.cameraLabel} · $transition\n" +
                    (if (present.isEmpty()) "" else "在场：${present.joinToString("、")}\n") + shot.imagePrompt)
        }
        val updates = visual.assetsOfBook(key.book).filter { it.effectiveChapter == key.index && it.kind == "portrait_appearance" }
            .map { PlanRow("${names[it.internalCardId].orEmpty()} · 外观 v${it.appearanceVersion} · 待演进", it.changeSummary) }
        return AudioVisualUiState(key, "${style.card.name} · $source", style.row?.eraNote.orEmpty(), style.bookAspect,
            cfg.defaultAspectMode, cfg.passerbyPortraitMode, cfg.cards.toImmutableList(), sounds.toImmutableList(),
            shots.toImmutableList(), updates.toImmutableList(), portraits.toImmutableList())
    }
}
