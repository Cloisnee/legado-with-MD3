package io.legado.app.feature.audiovisual.theater

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt

@Composable
internal fun AudioVisualTheaterScreen(
    state: TheaterUiState, isActive: Boolean, onIntent: (TheaterIntent) -> Unit,
    onBack: () -> Unit, onOpenCenter: () -> Unit,
) {
    val mood = remember(state.moodColor) { Color(state.moodColor.toColorInt()) }
    BoxWithConstraints(Modifier.fillMaxSize().background(mood).clickable(
        interactionSource = remember { MutableInteractionSource() }, indication = null,
        onClickLabel = "显示或隐藏播控", onClick = { onIntent(TheaterIntent.ToggleControls) },
    )) {
        val landscape = maxWidth > maxHeight
        if (state.imagePath.isNotEmpty()) TheaterCameraStage(state, isActive)
        if (state.stopped || state.imagePath.isEmpty()) {
            Column(Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(20.dp))
                .padding(horizontal = 24.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (state.loading && !state.stopped) CircularProgressIndicator() else {
                    Text(if (state.stopped) "朗读已停止" else "本章暂无可用画面", color = Color.White)
                    Row {
                        TextButton(onClick = onBack) { Text("返回播放器", color = Color.White) }
                        if (!state.stopped) TextButton(onClick = onOpenCenter) { Text("前往影视中心", color = Color.White) }
                    }
                }
            }
        }
        if (!state.stopped && !state.loading) {
            Column(Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing)) {
                if (state.subtitlesVisible && state.dialogueText.isNotBlank()) TheaterDialog(state, landscape)
                AnimatedVisibility(state.controlsVisible) { PlaybackBar(state, onIntent) }
            }
            var choosing by remember { mutableStateOf(false) }
            AnimatedVisibility(state.controlsVisible || choosing, Modifier.align(Alignment.TopCenter),
                enter = fadeIn(), exit = fadeOut()) {
                Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xDE000000), Color.Transparent)))
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(horizontal = 6.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Control(Icons.AutoMirrored.Filled.ArrowBack, "返回播放器", onBack)
                    Column(Modifier.weight(1f)) {
                        Text(state.chapterTitle, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val type = if (state.shotType == "cg") "CG" else "空镜"
                        Text("镜${state.shotNo}/${state.totalShots} · $type", color = Color.White,
                            style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                    val (icon, label) = when (state.orientationLock) {
                        OrientationLock.FOLLOW_SHOT -> Icons.Default.ScreenRotation to "跟随镜头"
                        OrientationLock.LOCK_PORTRAIT -> Icons.Default.ScreenLockPortrait to "锁定竖屏"
                        OrientationLock.LOCK_LANDSCAPE -> Icons.Default.ScreenLockLandscape to "锁定横屏"
                    }
                    Control(icon, label) { onIntent(TheaterIntent.RotateLock) }
                    Box {
                        Control(Icons.Default.Palette, "切换画风 · ${state.styleName}") { choosing = true }
                        DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                            fun select(id: String?) {
                                choosing = false
                                onIntent(TheaterIntent.SelectStyle(id))
                            }
                            DropdownMenuItem(text = { Text(if (state.lockedStyle) "跟随规划" else "✓ 跟随规划") },
                                onClick = { select(null) })
                            state.styles.forEach { card ->
                                DropdownMenuItem(text = { Text(if (card.id == state.styleCardId) "✓ ${card.name}" else card.name) },
                                    onClick = { select(card.id) })
                            }
                        }
                    }
                    Control(Icons.Default.Movie, "影视中心", onOpenCenter)
                }
            }
        }
    }
}

@Composable
private fun PlaybackBar(state: TheaterUiState, onIntent: (TheaterIntent) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.64f)).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        Control(if (state.audioLanesMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
            if (state.audioLanesMuted) "恢复声效" else "静音声效") { onIntent(TheaterIntent.ToggleAudioLanes) }
        Control(Icons.Default.SkipPrevious, "上一章") { onIntent(TheaterIntent.PreviousChapter) }
        Control(Icons.Default.FastRewind, "上一句") { onIntent(TheaterIntent.PreviousLine) }
        Box(Modifier.background(MaterialTheme.colorScheme.primary, CircleShape)) {
            Control(if (state.isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                if (state.isPaused) "播放" else "暂停") { onIntent(TheaterIntent.TogglePause) }
        }
        Control(Icons.Default.FastForward, "下一句") { onIntent(TheaterIntent.NextLine) }
        Control(Icons.Default.SkipNext, "下一章") { onIntent(TheaterIntent.NextChapter) }
        Control(if (state.subtitlesVisible) Icons.Default.Subtitles else Icons.Default.SubtitlesOff,
            if (state.subtitlesVisible) "纯赏图" else "显示字幕") { onIntent(TheaterIntent.ToggleSubtitles) }
    }
}

@Composable
private fun Control(icon: ImageVector, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, description, tint = Color.White) }
}
