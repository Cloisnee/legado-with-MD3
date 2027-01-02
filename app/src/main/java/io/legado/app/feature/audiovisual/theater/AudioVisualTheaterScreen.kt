package io.legado.app.feature.audiovisual.theater

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.platform.*
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import io.legado.app.help.readaloud.visual.VisualStyleStore
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.LocalWrapSettingText
import io.legado.app.ui.widget.components.settingItem.TinyDropdownSettingItem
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
    onBack: () -> Unit, cutout: WindowInsets = WindowInsets.displayCutout,
) {
    val mood = remember(state.moodColor) { runCatching { Color(state.moodColor.toColorInt()) }.getOrDefault(Color(0xFF151623)) }
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val safe = cutout.union(WindowInsets.navigationBars)
    val side = with(density) { maxOf(safe.getLeft(this, direction), safe.getRight(this, direction)).toDp() }
    val bottom = with(density) { safe.getBottom(this).toDp() }
    val context = LocalContext.current
    BoxWithConstraints(Modifier.fillMaxSize().testTag("theater-root").background(mood).clickable(
        interactionSource = remember { MutableInteractionSource() }, indication = null,
        onClickLabel = "显示或隐藏播控", onClick = { onIntent(TheaterIntent.ToggleControls) },
    )) {
        val landscape = maxWidth > maxHeight
        if (state.imagePath.isNotEmpty()) TheaterCameraStage(state, isActive)
        if (state.stopped || state.imagePath.isEmpty()) {
            Column(Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(20.dp))
                .padding(horizontal = 24.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    state.loading && !state.stopped -> CircularProgressIndicator()
                    state.stopped -> Text("朗读已停止", color = Color.White)
                    else -> Text("本章暂无可用画面", color = Color.White)
                }
                TextButton(onClick = onBack) { Text("返回播放器", color = Color.White) }
            }
        }
        if (!state.stopped && !state.loading) {
            Column(Modifier.align(Alignment.BottomCenter).padding(start = side, end = side, bottom = bottom)) {
                if (state.subtitlesVisible && state.dialogueText.isNotBlank()) TheaterDialog(state, landscape)
                AnimatedVisibility(state.controlsVisible) { PlaybackBar(state, onIntent) }
            }
            AnimatedVisibility(state.controlsVisible, Modifier.align(Alignment.CenterEnd).padding(end = side + 14.dp),
                enter = fadeIn(), exit = fadeOut()) {
                val locked = state.orientationLocked
                Box(Modifier.size(44.dp).clip(CircleShape).background(if (locked) Color(0xFFCFBCFF) else Color(0xAE0F111A))
                    .testTag("direction-lock").clickable { onIntent(TheaterIntent.ToggleOrientationLock(landscape)) },
                    contentAlignment = Alignment.Center) {
                    Icon(if (locked) Icons.Default.Lock else Icons.Default.LockOpen,
                        if (locked) "解锁方向" else "锁定方向", tint = if (locked) Color(0xFF220B52) else Color.White)
                }
            }
            if (state.settingsOpen) TheaterMotionSheet(state.motion, { onIntent(TheaterIntent.SetMotion(it)) }) {
                onIntent(TheaterIntent.Settings(false))
            }
            var choosing by remember { mutableStateOf(false) }
            AnimatedVisibility(state.controlsVisible || choosing, Modifier.align(Alignment.TopCenter),
                enter = fadeIn(), exit = fadeOut()) {
                Row(Modifier.fillMaxWidth().testTag("theater-top").background(Brush.verticalGradient(listOf(Color(0xDE000000), Color.Transparent)))
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(horizontal = 6.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Control(Icons.AutoMirrored.Filled.ArrowBack, "返回播放器", onBack)
                    Column(Modifier.weight(1f)) {
                        Text(state.chapterTitle, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val type = if (state.shotType == "cg") "CG" else "空镜"
                        Text("镜${state.shotNo}/${state.totalShots} · $type", color = Color.White,
                            style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                    Box(Modifier.alpha(if (state.orientationLocked) 0.38f else 1f)) {
                        Control(Icons.Default.ScreenRotation, "切换横竖屏") {
                            if (state.orientationLocked) android.widget.Toast.makeText(context,
                                "已锁定方向，请先点击右侧锁图标解锁", android.widget.Toast.LENGTH_SHORT).show()
                            onIntent(TheaterIntent.Rotate(landscape))
                        }
                    }
                    Control(Icons.Default.Settings, "剧场显示与动效设置") { onIntent(TheaterIntent.Settings(true)) }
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

@Composable
internal fun TheaterMotionSheet(motion: TheaterMotion, change: (TheaterMotion) -> Unit, close: () -> Unit) {
    AppModalBottomSheet(show = true, onDismissRequest = close, title = "剧场显示与动效设置",
        endAction = { IconButton(onClick = close) { Icon(Icons.Default.Close, "关闭") } }) {
        CompositionLocalProvider(LocalWrapSettingText provides true) {
            Column(Modifier.testTag("motion-sheet").verticalScroll(rememberScrollState())) {
                TinyDropdownSettingItem(
                    title = "头像框 + 对话框同步动画形式", selectedValue = motion.style,
                    displayEntries = VisualStyleStore.animations.values.toTypedArray(),
                    entryValues = VisualStyleStore.animations.keys.toTypedArray(),
                    modifier = Modifier.testTag("motion-style"),
                ) { change(motion.copy(style = it)) }
                TinyDropdownSettingItem(
                    title = "进退场动画速率", selectedValue = motion.ms.toString(),
                    displayEntries = VisualStyleStore.speeds.map { (ms, name) -> "$name ${ms}ms" }.toTypedArray(),
                    entryValues = VisualStyleStore.speeds.keys.map { it.toString() }.toTypedArray(),
                    modifier = Modifier.testTag("motion-speed"),
                ) { change(motion.copy(ms = it.toInt())) }
            }
        }
    }
}
