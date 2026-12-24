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
    private val sessions: ReadAloudSessionStore,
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

    private val preview = MutableStateFlow(ReadAloudPlaybackInfo())
    private var linked = player.running
    private var opened = false

    suspend fun open(url: String, index: Int) {
        if (opened || sessions.state.value.playback.bookKey.isNotBlank()) return
        val line = player.previewLine(url, index)
        // 待命也有前台服务，但此时没有任何实时台词。IO 期间若已开播，实时行优先。
        if (sessions.state.value.playback.bookKey.isBlank()) {
            preview.value = line
            state.update { it.copy(controlsVisible = true, isPaused = true) }
        }
        opened = true
    }

    init {
        viewModelScope.launch {
            sessions.state.map { it.status to player.running }.distinctUntilChanged().collect { (status, running) ->
                if (running || status != ReadAloudSessionStatus.Idle) linked = true
                state.update { it.withPlayback(status, linked, running) }
            }
        }
        viewModelScope.launch {
            player.audioLanesMuted.collect { muted -> state.update { it.copy(audioLanesMuted = muted) } }
        }
        viewModelScope.launch {
            val lines = combine(sessions.state, preview) { session, initial ->
                val live = session.playback
                if (live.bookKey.isNotBlank() && (player.running || session.status != ReadAloudSessionStatus.Idle))
                    live.copy(chapterPosition = 0) else initial
            }.distinctUntilChanged()
            lines.map { it.chapter() }.distinctUntilChanged().collectLatest { chapter ->
                val (book, source, index) = chapter
                if (book.isBlank() || index < 0) {
                    state.update { it.copy(loading = false, imagePath = "", portraitPath = "", dialogueText = "") }
                    return@collectLatest
                }
                state.update { it.copy(loading = true, imagePath = "", portraitPath = "", dialogueText = "") }
                val name = player.snapshot().bookName
                styles.load()
                val pictures = storyboard.playbackShots(book, source, index)
                val portraitEvents = scheduler.events.filter {
                    it.bookKey == book && it.state == "READY" && "|portrait|" in it.taskKey
                }.map { }.onStart { emit(Unit) }
                val label = visual.chapterLabel(book, index)
                combine(lines.filter { it.chapter() == chapter }, pictures, portraitEvents, refreshStyle, styles.config) {
                        line, shots, _, _, config ->
                    val choices = config.cards.map { TheaterStyle(it.id, it.name) }.toImmutableList()
                    val shot = shots.firstOrNull { line.lineOrdinal in it.startLine..it.endLine } ?: shots.firstOrNull()
                    val frame = shots.frameAt(line.lineOrdinal)
                    val narrator = line.roleType == SpeechRoleType.Narrator
                    val bucket = EmotionBucket.classify(line.emotionTag)
                    val style = visual.effectiveStyleForChapter(book, index, config)
                    val portrait = if (narrator || line.characterId.isNullOrBlank() || shot?.shotType == "cg" || frame?.shotType == "cg") "" else {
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
                        speakerName = if (!narrator && line.characterId.isNullOrBlank()) "未指定角色" else line.characterName, emotionTag = line.emotionTag, emotionBucket = bucket,
                        portraitPath = portrait, styleCardId = style.card.id, styleName = style.card.name,
                        dialogSkinId = style.dialogSkinId, accentColor = style.card.accentColor,
                        motion = TheaterMotion(config.theaterDialogAnimStyle, config.theaterDialogAnimMs),
                        styles = choices, lockedStyle = style.locked, aspectPreference = style.preferredAspect,
                    )
                }.flowOn(Dispatchers.IO).collect { projection ->
                    state.update { old -> projection.copy(
                        isPaused = old.isPaused, stopped = old.stopped, audioLanesMuted = old.audioLanesMuted,
                        controlsVisible = old.controlsVisible, subtitlesVisible = old.subtitlesVisible,
                        orientationLocked = old.orientationLocked, manualLandscape = old.manualLandscape, settingsOpen = old.settingsOpen,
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
            is TheaterIntent.Rotate -> state.update { it.rotate(intent.landscape) }
            is TheaterIntent.ToggleOrientationLock -> state.update { it.toggleLock(intent.landscape) }
            is TheaterIntent.Settings -> state.update { it.copy(settingsOpen = intent.show, controlsVisible = true) }
            is TheaterIntent.SetMotion -> viewModelScope.launch {
                styles.update { it.copy(theaterDialogAnimStyle = intent.motion.style, theaterDialogAnimMs = intent.motion.ms) }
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
        if (state.value.controlsVisible && !state.value.settingsOpen) hideControls = viewModelScope.launch {
            delay(3500)
            state.update { it.copy(controlsVisible = false) }
        }
    }
}

internal fun TheaterUiState.withPlayback(status: ReadAloudSessionStatus, linked: Boolean, running: Boolean) =
    copy(isPaused = status != ReadAloudSessionStatus.Playing, stopped = linked && !running && status == ReadAloudSessionStatus.Idle)
