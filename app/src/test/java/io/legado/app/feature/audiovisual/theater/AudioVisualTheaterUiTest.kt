package io.legado.app.feature.audiovisual.theater

import android.app.Application
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.readaloud.visual.VisualStyleStore
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerUiState
import io.legado.app.ui.book.readaloud.player.TheaterCover
import io.legado.app.ui.book.readaloud.player.TheaterCoverStatus
import io.legado.app.ui.book.readaloud.player.theaterCoverInfo
import io.legado.app.ui.theme.AppTheme
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import splitties.init.injectAsAppCtx
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w360dp-h800dp-port")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AudioVisualTheaterUiTest {
    @get:Rule val compose = createComposeRule()
    private val theme = AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))

    @Before fun initializeThemeHost() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
    }

    @Test fun coverBlocksEmptyAndBusyWithActionableDialogAndOpensOnlyWhenReady() {
        val info = mutableStateOf(theaterCoverInfo(0, 0, false, false, false))
        var theater = 0
        var center = 0
        compose.setContent {
            AppTheme(theme) {
                TheaterCover(ReadAloudPlayerUiState(theaterStatus = info.value.status, theaterHint = info.value.hint),
                    { theater++ }, { center++ }) { Box(Modifier.fillMaxSize()) }
            }
        }
        val cover = compose.onNodeWithTag("theater-cover")
        cover.performClick()
        compose.onNodeWithText(info.value.hint).assertIsDisplayed()
        compose.onNodeWithText("前往影视中心").assertIsDisplayed()
        compose.onNodeWithText("关闭").performClick()
        compose.runOnIdle {
            assertEquals(0, theater)
            assertEquals(0, center)
            info.value = theaterCoverInfo(0, 6, false, true, true)
        }
        cover.performClick()
        compose.onNodeWithText(info.value.hint).assertIsDisplayed()
        compose.onNodeWithText("前往影视中心").performClick()
        compose.runOnIdle {
            assertEquals(0, theater)
            assertEquals(1, center)
            info.value = theaterCoverInfo(1, 6, false, false, true)
            assertEquals(TheaterCoverStatus.READY, info.value.status)
        }
        cover.performClick()
        compose.onNodeWithText("前往影视中心").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, theater) }
    }

    @Test fun portrait360x800FaceAboveLeftAndSixSkins() = checkDialog(false)

    @Test @Config(qualifiers = "w800dp-h360dp-land")
    fun landscape800x360FaceOnRightAndSixSkins() = checkDialog(true)

    private fun checkDialog(landscape: Boolean) {
        val line = TheaterUiState(loading = false, speakerName = "宫理", isNarrator = false,
            dialogueText = "再往前走一点。", portraitPath = "/test/face.webp")
        val snapshot = mutableStateOf(line)
        compose.setContent {
            AppTheme(theme) {
                BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomStart) {
                    val actualLandscape = maxWidth > maxHeight
                    check(actualLandscape == landscape) { "Window: $maxWidth × $maxHeight" }
                    TheaterDialog(snapshot.value, actualLandscape)
                }
            }
        }
        val skins = VisualStyleStore.defaults.map { it.dialogSkinId }.toSet()
        assertEquals(setOf("skin_scroll", "skin_glass", "skin_cyber", "skin_parchment", "skin_noir", "skin_galgame"), skins)
        for (skin in skins) {
            compose.runOnIdle { snapshot.value = line.copy(dialogSkinId = skin) }
            compose.onNodeWithText(line.dialogueText).assertIsDisplayed()
            val portrait = compose.onNodeWithTag("portrait").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val dialog = compose.onNodeWithTag("dialogue").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(portrait.width > 0 && abs(portrait.width - portrait.height) <= 1f)
            if (landscape) {
                assertTrue("$skin $portrait $dialog", portrait.left >= dialog.right - 1f)
                assertTrue(abs(portrait.bottom - dialog.bottom) <= 1f)
            } else {
                assertTrue("$skin $portrait $dialog", portrait.bottom <= dialog.top + 1f)
                assertTrue(abs(portrait.left - dialog.left) <= 1f)
            }
        }
        for (s in listOf(line.copy(isNarrator = true), line.copy(shotType = "cg"), line.copy(isNarrator = true, shotType = "cg"))) {
            compose.runOnIdle { snapshot.value = s }
            compose.mainClock.advanceTimeBy(500)
            compose.onNodeWithTag("portrait").assertDoesNotExist()
            compose.onNodeWithText(line.dialogueText).assertIsDisplayed()
            if (s.isNarrator) compose.onNodeWithText(line.speakerName).assertDoesNotExist()
            else compose.onNodeWithText(line.speakerName).assertIsDisplayed()
        }
    }
}
