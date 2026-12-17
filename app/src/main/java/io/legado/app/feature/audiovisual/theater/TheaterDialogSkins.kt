package io.legado.app.feature.audiovisual.theater

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.toColorInt
import coil3.compose.AsyncImage

private data class Skin(
    val top: Color, val bottom: Color, val ink: Color, val edge: Color, val badge: Color,
    val shape: Shape, val font: FontFamily = FontFamily.Default,
)

@Composable
private fun dialogSkin(id: String, accent: Color): Skin = when (id) {
    "skin_scroll" -> Skin(Color(0xFFFDF4DA), Color(0xF2E6D3A7), Color(0xFF362B20),
        Color(0xFF987338), Color(0xFF962F21), RoundedCornerShape(4.dp), FontFamily.Serif)
    "skin_cyber" -> Skin(Color(0xF108132B), Color(0xEE111329), Color(0xFFDBFDFF),
        Color(0xFF43F9FF), Color(0xFF922163), CutCornerShape(13.dp), FontFamily.Monospace)
    "skin_parchment" -> Skin(Color(0xFFF4D598), Color(0xF3C59659), Color(0xFF331F14),
        Color(0xFF885217), Color(0xFF673315), CutCornerShape(8.dp), FontFamily.Serif)
    "skin_noir" -> Skin(Color(0xE5202328), Color(0xED101115), Color(0xFFE6E6EC),
        Color(0xFF9BABB9), Color(0xFF42474F), RoundedCornerShape(2.dp), FontFamily.Monospace)
    "skin_galgame" -> Skin(Color(0xF9FFFFFF), Color(0xECFFE1EF), Color(0xFF4C2740),
        Color(0xFFF392C0), Color(0xFFB33A75), RoundedCornerShape(22.dp))
    else -> if (isSystemInDarkTheme()) Skin(Color(0xD4212C41), Color(0xBB0D1424), Color.White,
        Color(0x88E8F1FF), accent, RoundedCornerShape(20.dp)) else Skin(Color(0xEDFFFFFF),
        Color(0xD5D5E3F3), Color(0xFF142235), Color.White, accent, RoundedCornerShape(20.dp))
}

@Composable
private fun Frame(skin: Skin, id: String, portrait: Boolean = false) {
    Canvas(Modifier.fillMaxSize()) {
        val rim = if (portrait) 2.dp.toPx() else 1.dp.toPx()
        val outline = skin.shape.createOutline(size, layoutDirection, this)
        drawOutline(outline, Brush.verticalGradient(listOf(skin.top, skin.bottom)))
        drawOutline(outline, skin.edge, style = Stroke(rim * 2))
        if (portrait || id !in setOf("skin_noir", "skin_glass")) {
            inset(4.dp.toPx()) {
                val inner = skin.shape.createOutline(size, layoutDirection, this)
                val tint = if (id == "skin_cyber") Color(0xFFFF4FAF) else skin.edge
                drawOutline(inner, tint.copy(alpha = 0.84f), style = Stroke(1.dp.toPx()))
                if (portrait || id == "skin_cyber") {
                    drawOutline(inner, tint.copy(alpha = 0.18f), style = Stroke(6.dp.toPx()))
                }
            }
        }
        if (id == "skin_scroll" || id == "skin_parchment") {
            val d = 8.dp.toPx()
            for (x in listOf(d, size.width - d)) for (y in listOf(d, size.height - d)) {
                val center = Offset(x, y)
                val r = d * 0.64f
                if (id == "skin_parchment") {
                    val star = Path().apply {
                        moveTo(x - r, y); lineTo(x - r / 4, y - r / 4); lineTo(x, y - r)
                        lineTo(x + r / 4, y - r / 4); lineTo(x + r, y); lineTo(x + r / 4, y + r / 4)
                        lineTo(x, y + r); lineTo(x - r / 4, y + r / 4); close()
                    }
                    drawPath(star, skin.edge)
                } else {
                    drawCircle(skin.edge, r, center, style = Stroke(rim))
                    drawCircle(skin.edge, r / 2, center)
                }
            }
        }
    }
}

@Composable
private fun Portrait(state: TheaterUiState, skin: Skin, landscape: Boolean) {
    Box(Modifier.size(if (landscape) 116.dp else 108.dp).testTag("portrait").clip(skin.shape)) {
        Frame(skin, state.dialogSkinId, portrait = true)
        Crossfade(state.portraitPath, Modifier.padding(7.dp).fillMaxSize().clip(skin.shape),
            animationSpec = tween(200), label = "表情差分") { path ->
            AsyncImage(path, state.speakerName, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

private val TheaterUiState.isDialogueStyle: Boolean get() = !isNarrator && shotType != "cg"

@Composable
internal fun TheaterDialog(state: TheaterUiState, isLandscape: Boolean) {
    // None 也会让 AnimatedContent 保留上一帧到过渡结束；瞬切时按显示模式重建，绝不残留旧头像。
    key(if (state.motion.style == "none") state.isDialogueStyle else null) {
        val ms = state.motion.ms
        AnimatedContent(state, contentKey = { it.isDialogueStyle },
            contentAlignment = Alignment.BottomCenter, label = "对白与字幕", transitionSpec = {
                val transitions = when (state.motion.style) {
                    "none" -> EnterTransition.None togetherWith ExitTransition.None
                    "fade" -> fadeIn(tween(ms)) togetherWith fadeOut(tween(ms))
                    "slide" -> (slideInVertically(tween(ms)) { it / 3 } + fadeIn(tween(ms))) togetherWith
                        (slideOutVertically(tween(ms)) { it / 3 } + fadeOut(tween(ms)))
                    else -> (scaleIn(tween(ms), initialScale = 0.92f) + fadeIn(tween(ms))) togetherWith
                        (scaleOut(tween(ms), targetScale = 0.92f) + fadeOut(tween(ms)))
                }
                transitions.using(null)
            }) { frame ->
                val accent = runCatching { Color(frame.accentColor.toColorInt()) }.getOrDefault(Color(0xFF356496))
                val skin = dialogSkin(frame.dialogSkinId, accent)
                val dialogue = frame.isDialogueStyle
                val face = dialogue && frame.portraitPath.isNotBlank()
                val group = Modifier.fillMaxWidth().padding(horizontal = if (isLandscape) 16.dp else 14.dp, vertical = 14.dp)
                    .testTag(if (dialogue) "dialogue-group" else "subtitle-group")
                if (isLandscape) {
                    Row(group, horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
                        DialoguePanel(frame, skin, dialogue, Modifier.weight(1f), true)
                        if (face) Portrait(frame, skin, true)
                    }
                } else {
                    Column(group, horizontalAlignment = Alignment.Start) {
                        if (face) Portrait(frame, skin, false)
                        DialoguePanel(frame, skin, dialogue, Modifier.fillMaxWidth(), false)
                    }
                }
        }
    }
}

@Composable
private fun DialoguePanel(state: TheaterUiState, skin: Skin, dialogue: Boolean, modifier: Modifier, landscape: Boolean) {
    val shape = if (dialogue) skin.shape else RoundedCornerShape(12.dp)
    val ink = if (dialogue) skin.ink else Color.White
    Box(modifier.testTag("dialogue").clip(shape)) {
        if (dialogue) Box(Modifier.matchParentSize()) { Frame(skin, state.dialogSkinId) }
        else Box(Modifier.matchParentSize().background(Color(0xA6000000)))
        Column(Modifier.fillMaxWidth().heightIn(min = if (dialogue && landscape) 116.dp else 0.dp)
            .padding(horizontal = 18.dp, vertical = if (dialogue) 14.dp else 9.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (dialogue) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val nameShape = if (state.dialogSkinId == "skin_glass") CircleShape else shape
                    Text(state.speakerName, color = Color.White, style = MaterialTheme.typography.labelLarge,
                        fontFamily = skin.font, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).background(skin.badge, nameShape)
                            .padding(horizontal = 12.dp, vertical = 4.dp))
                    Text(state.emotionBucket.name, color = ink.copy(alpha = 0.8f), style = MaterialTheme.typography.labelMedium)
                }
            } else if (!state.isNarrator) {
                Text(state.speakerName, color = Color(0xFFD0D5E2), maxLines = 1, style = MaterialTheme.typography.labelMedium)
            }
            key(state.lineOrdinal, state.dialogueText) {
                Text(state.dialogueText, color = ink, style = MaterialTheme.typography.bodyLarge,
                    fontFamily = if (dialogue) skin.font else FontFamily.Default,
                    modifier = Modifier.heightIn(max = if (landscape) 90.dp else 170.dp).verticalScroll(rememberScrollState()))
            }
        }
    }
}
