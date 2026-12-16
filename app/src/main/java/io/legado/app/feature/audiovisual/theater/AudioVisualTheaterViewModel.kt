package io.legado.app.feature.audiovisual.theater

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.repository.RaVisualRepository
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackInfo
import io.legado.app.domain.model.readaloud.ReadAloudSessionStatus
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.visual.EmotionBucket
import io.legado.app.help.readaloud.visual.ImageSynthScheduler
import io.legado.app.help.readaloud.visual.PortraitVisualService
import io.legado.app.help.readaloud.visual.StoryboardVisualService
import io.legado.app.help.readaloud.visual.VisualStyleStore
import io.legado.app.model.ReadAloudSessionStore
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerCoordinator
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

internal fun List<RaStoryboardShotEntity>.frameAt(line: Int): RaStoryboardShotEntity? =
    lastOrNull { it.startLine <= line && it.imagePath.isNotBlank() }
        ?: firstOrNull { it.imagePath.isNotBlank() }

@OptIn(ExperimentalCoroutinesApi::class)
internal class AudioVisualTheaterViewModel(
    sessions: ReadAloudSessionStore,
    private val visual: RaVisualRepository,
    private val styles: VisualStyleStore,
    private val portraits: PortraitVisualService,
    storyboard: StoryboardVisualService,
    scheduler: ImageSynthScheduler,
    private val player: ReadAloudPlayerCoordinator,
) : ViewModel() {
    private val state = MutableStateFlow(TheaterUiState())
    val uiState = state.asStateFlow()
    private val refreshStyle = MutableStateFlow(0)
    private var hideControls: Job? = null

    private data class Chapter(val book: String, val source: String, val index: Int)
    private fun ReadAloudPlaybackInfo.chapter() = Chapter(bookKey, sourceKey, chapterIndex)

    init {
        viewModelScope.launch {
            sessions.state.map { it.status to player.running }.distinctUntilChanged().collect { (status, running) ->
                state.update { it.copy(isPaused = status != ReadAloudSessionStatus.Playing, stopped = !running) }
            }
        }
        viewModelScope.launch {
            player.audioLanesMuted.collect { muted -> state.update { it.copy(audioLanesMuted = muted) } }
        }
        viewModelScope.launch {
            val lines = sessions.state.map { it.playback.copy(chapterPosition = 0) }.distinctUntilChanged()
            lines.map { it.chapter() }.distinctUntilChanged().collectLatest { chapter ->
                val (book, source, index) = chapter
                if (book.isBlank() || index < 0) {
                    state.update { it.copy(loading = false, imagePath = "", portraitPath = "", dialogueText = "") }
                    return@collectLatest
                }
                state.update { it.copy(loading = true, imagePath = "", portraitPath = "", dialogueText = "") }
                val name = player.snapshot().bookName
                val config = styles.load()
                val choices = config.cards.map { TheaterStyle(it.id, it.name) }.toImmutableList()
                val pictures = storyboard.playbackShots(book, source, index)
                val portraitEvents = scheduler.events.filter {
                    it.bookKey == book && it.state == "READY" && "|portrait|" in it.taskKey
                }.map { }.onStart { emit(Unit) }
                val label = visual.chapterLabel(book, index)
                combine(lines.filter { it.chapter() == chapter }, pictures, portraitEvents, refreshStyle) {
                        line, shots, _, _ ->
                    val shot = shots.firstOrNull { line.lineOrdinal in it.startLine..it.endLine } ?: shots.firstOrNull()
                    val frame = shots.frameAt(line.lineOrdinal)
                    val narrator = line.roleType == SpeechRoleType.Narrator || line.characterId.isNullOrBlank()
                    val bucket = EmotionBucket.classify(line.emotionTag)
                    val style = visual.effectiveStyleForChapter(book, index, config)
                    val portrait = if (narrator || shot?.shotType == "cg" || frame?.shotType == "cg") "" else {
                        portraits.theaterPortrait(book, index, requireNotNull(line.characterId), bucket)
                    }
                    TheaterUiState(
                        bookKey = book, bookName = name, chapterIndex = index,
                        chapterTitle = label.ifBlank { line.chapterTitle }, loading = false,
                        shotNo = shot?.shotNo ?: 0, totalShots = shots.size,
                        shotType = shot?.shotType ?: "scene", sceneName = shot?.sceneName.orEmpty(),
                        imagePath = frame?.imagePath.orEmpty(), imageAspect = frame?.aspect ?: shot?.aspect.orEmpty(),
                        camera = frame?.camera ?: "static", transition = frame?.transition ?: "fade",
                        lines = frame?.let { it.endLine - it.startLine + 1 } ?: 1,
                        moodColor = frame?.moodColor ?: "#151623",
                        lineOrdinal = line.lineOrdinal, dialogueText = line.text, isNarrator = narrator,
                        speakerName = line.characterName, emotionTag = line.emotionTag, emotionBucket = bucket,
                        portraitPath = portrait, styleCardId = style.card.id, styleName = style.card.name,
                        dialogSkinId = style.dialogSkinId, accentColor = style.card.accentColor,
                        styles = choices, lockedStyle = style.locked, aspectPreference = style.preferredAspect,
                    )
                }.flowOn(Dispatchers.IO).collect { projection ->
                    state.update { old -> projection.copy(
                        isPaused = old.isPaused, stopped = old.stopped, audioLanesMuted = old.audioLanesMuted,
                        controlsVisible = old.controlsVisible, subtitlesVisible = old.subtitlesVisible,
                        orientationLock = old.orientationLock,
                    ) }
                }
            }
        }
    }

    fun onIntent(intent: TheaterIntent) {
        when (intent) {
            TheaterIntent.ToggleControls -> state.update { it.copy(controlsVisible = !it.controlsVisible) }
            TheaterIntent.PreviousChapter -> player.previousChapter()
            TheaterIntent.PreviousLine -> player.previousParagraph()
            TheaterIntent.TogglePause -> player.togglePause()
            TheaterIntent.NextLine -> player.nextParagraph()
            TheaterIntent.NextChapter -> player.nextChapter()
            TheaterIntent.RotateLock -> state.update {
                val locks = OrientationLock.entries
                it.copy(orientationLock = locks[(it.orientationLock.ordinal + 1) % locks.size])
            }
            TheaterIntent.ToggleSubtitles -> state.update { it.copy(subtitlesVisible = !it.subtitlesVisible) }
            TheaterIntent.ToggleAudioLanes -> viewModelScope.launch { player.toggleAudioLanes() }
            is TheaterIntent.SelectStyle -> {
                val book = state.value.bookKey
                viewModelScope.launch {
                    if (intent.id == null) visual.clearUserBookStyleLock(book)
                    else visual.setUserBookStyleLock(book, intent.id)
                    refreshStyle.update { it + 1 }
                }
            }
        }
        hideControls?.cancel()
        if (state.value.controlsVisible) hideControls = viewModelScope.launch {
            delay(3500)
            state.update { it.copy(controlsVisible = false) }
        }
    }
}
