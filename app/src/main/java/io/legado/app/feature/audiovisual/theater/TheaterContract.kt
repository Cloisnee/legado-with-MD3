package io.legado.app.feature.audiovisual.theater

import androidx.compose.runtime.Stable
import io.legado.app.domain.model.readaloud.visual.EmotionBucket
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

internal fun resolveTheaterOrientation(manualLandscape: Boolean?, aspectPreference: String, currentShotAspect: String) =
    manualLandscape ?: when (aspectPreference) {
        "16:9" -> true
        "9:16" -> false
        else -> currentShotAspect == "16:9"
    }

internal fun shouldKeepTheaterScreenOn(active: Boolean, isPaused: Boolean, stopped: Boolean): Boolean =
    active && !isPaused && !stopped

internal fun TheaterUiState.rotate(currentLandscape: Boolean) =
    if (orientationLocked) this else copy(manualLandscape = !currentLandscape)

internal fun TheaterUiState.toggleLock(currentLandscape: Boolean) =
    copy(orientationLocked = !orientationLocked, manualLandscape = if (orientationLocked) null else currentLandscape)

@Stable
internal data class TheaterMotion(val style: String = "scale", val ms: Int = 220)

@Stable
internal data class TheaterStyle(val id: String, val name: String)

@Stable
internal data class TheaterUiState(
    val bookKey: String = "",
    val bookName: String = "",
    val chapterIndex: Int = -1,
    val chapterTitle: String = "",
    val isPaused: Boolean = true,
    val stopped: Boolean = false,
    val loading: Boolean = true,
    val shotNo: Int = 0,
    val totalShots: Int = 0,
    val shotType: String = "scene",
    val sceneName: String = "",
    val imagePath: String = "",
    val imageAspect: String = "",
    val camera: String = "static",
    val transition: String = "fade",
    val moodColor: String = "#151623",
    val lines: Int = 1,
    val lineOrdinal: Int = 0,
    val dialogueText: String = "",
    val isNarrator: Boolean = true,
    val speakerName: String = "",
    val emotionTag: String = "",
    val emotionBucket: EmotionBucket = EmotionBucket.平静,
    val portraitPath: String = "",
    val styleCardId: String = "",
    val styleName: String = "",
    val dialogSkinId: String = "skin_glass",
    val accentColor: String = "#4A8FE7",
    val styles: ImmutableList<TheaterStyle> = persistentListOf(),
    val lockedStyle: Boolean = false,
    val aspectPreference: String = "auto",
    val orientationLocked: Boolean = false,
    val manualLandscape: Boolean? = null,
    val motion: TheaterMotion = TheaterMotion(),
    val settingsOpen: Boolean = false,
    val controlsVisible: Boolean = false,
    val subtitlesVisible: Boolean = true,
    val audioLanesMuted: Boolean = false,
)

internal sealed interface TheaterIntent {
    data object ToggleControls : TheaterIntent
    data object PreviousChapter : TheaterIntent
    data object PreviousLine : TheaterIntent
    data object TogglePause : TheaterIntent
    data object NextLine : TheaterIntent
    data object NextChapter : TheaterIntent
    data class ToggleOrientationLock(val landscape: Boolean) : TheaterIntent
    data class Rotate(val landscape: Boolean) : TheaterIntent
    data class Settings(val show: Boolean) : TheaterIntent
    data class SetMotion(val motion: TheaterMotion) : TheaterIntent
    data object ToggleSubtitles : TheaterIntent
    data object ToggleAudioLanes : TheaterIntent
    data class SelectStyle(val id: String?) : TheaterIntent
}
