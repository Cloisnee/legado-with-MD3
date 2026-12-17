package io.legado.app.feature.audiovisual.theater

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlin.math.sin

private data class ShotKey(val path: String, val camera: String, val transition: String, val lines: Int)

internal fun cameraDuration(camera: String, lines: Int) = when (camera) {
    "push_in", "pull_out", "pan_left", "pan_right" -> (lines * 900).coerceIn(5000, 14000)
    "shake_light" -> 450
    "shake_heavy" -> 700
    "flash" -> 260
    else -> 0
}

@Composable
internal fun TheaterCameraStage(state: TheaterUiState, isActive: Boolean) {
    val shotKey = ShotKey(state.imagePath, state.camera, state.transition, state.lines)
    val moving = isActive && !state.isPaused && !state.stopped
    AnimatedContent(
        targetState = shotKey, modifier = Modifier.fillMaxSize().testTag("theater-stage"), label = "剧场切镜",
        transitionSpec = {
            val ms = when (targetState.transition) {
                "cut", "flash_white" -> 60
                else -> 450
            }
            fadeIn(tween(ms)) togetherWith fadeOut(tween(ms))
        },
    ) { shot ->
        val duration = cameraDuration(shot.camera, shot.lines)
        val end = if (shot.camera == "flash") 0f else duration.toFloat()
        val elapsed = remember(shot) { Animatable(0f) }
        // Animatable retains its value when the lifecycle or playback cancels this effect.
        LaunchedEffect(shot, moving) {
            if (moving && elapsed.value < end) {
                elapsed.animateTo(end, tween((end - elapsed.value).toInt(), easing = LinearEasing))
            }
        }
        Box(Modifier.fillMaxSize()) {
            AsyncImage(shot.path, null, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    val t = (elapsed.value / duration.coerceAtLeast(1)).coerceIn(0f, 1f)
                    val smooth = t * t * (3 - 2 * t)
                    val scale = when (shot.camera) {
                        "push_in" -> 1f + 0.12f * smooth
                        "pull_out" -> 1.14f - 0.14f * smooth
                        "pan_left", "pan_right" -> {
                            val direction = if (shot.camera == "pan_left") -1 else 1
                            translationX = size.width * 0.05f * (2 * smooth - 1) * direction
                            1.12f
                        }
                        "shake_light", "shake_heavy" -> {
                            val amplitude = (if (shot.camera == "shake_light") 6.dp else 16.dp).toPx()
                            val decay = amplitude * (1 - t) * (1 - t)
                            translationX = decay * sin(50f * t)
                            translationY = decay * sin(73f * t) * 0.55f
                            1f + 2f * decay / size.minDimension.coerceAtLeast(1f)
                        }
                        else -> 1f
                    }
                    scaleX = scale
                    scaleY = scale
                })
        }
    }
    val curtain = remember(shotKey) { Animatable(0f) }
    val flashMs = when {
        state.transition == "flash_white" -> 220
        state.camera == "flash" -> cameraDuration(state.camera, state.lines)
        else -> 0
    }
    if (flashMs > 0) {
        LaunchedEffect(shotKey, moving) {
            if (moving && curtain.value < 1f) {
                curtain.animateTo(1f, tween(((1f - curtain.value) * flashMs).toInt(), easing = LinearEasing))
            }
        }
        Box(Modifier.fillMaxSize().graphicsLayer {
            alpha = if (!moving && curtain.value == 0f) 0f else 0.85f * (1f - curtain.value)
        }.background(Color.White))
    }
}
