package io.legado.app.feature.audiovisual.theater

import androidx.compose.runtime.Stable
import io.legado.app.domain.model.readaloud.visual.EmotionBucket
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

enum class OrientationLock { FOLLOW_SHOT, LOCK_PORTRAIT, LOCK_LANDSCAPE }

fun resolveTheaterOrientation(lock: OrientationLock, aspectPreference: String, currentShotAspect: String): Boolean =
    when (lock) {
        OrientationLock.LOCK_LANDSCAPE -> true
        OrientationLock.LOCK_PORTRAIT -> false
        OrientationLock.FOLLOW_SHOT -> when (aspectPreference) {
            "16:9" -> true
            "9:16" -> false
            else -> currentShotAspect == "16:9"
        }
    }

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
    val orientationLock: OrientationLock = OrientationLock.FOLLOW_SHOT,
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
    data object RotateLock : TheaterIntent
    data object ToggleSubtitles : TheaterIntent
    data object ToggleAudioLanes : TheaterIntent
    data class SelectStyle(val id: String?) : TheaterIntent
}
