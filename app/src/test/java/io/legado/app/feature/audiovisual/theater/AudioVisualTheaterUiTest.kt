package io.legado.app.feature.audiovisual.theater

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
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

    @Test fun coverShowsAccurateCornerStateAndSilentlyEntersPausedTheaterBeforeAndAfterReady() {
        val info = mutableStateOf(theaterCoverInfo(0, 0, false, false, false))
        var theater = 0
        compose.setContent {
            AppTheme(theme) {
                TheaterCover(ReadAloudPlayerUiState(theaterStatus = info.value.status, theaterHint = info.value.hint),
                    { theater++ }) { Box(Modifier.fillMaxSize()) }
            }
        }
        val cover = compose.onNodeWithTag("theater-cover")
        cover.performClick()
        compose.runOnIdle { assertEquals(1, theater) }
        compose.onNodeWithText("前往影视中心").assertDoesNotExist()
        compose.onNodeWithText(info.value.hint).assertDoesNotExist()
        compose.onNodeWithContentDescription(info.value.hint).assertExists()
        assertTrue(TheaterUiState().isPaused)
        compose.runOnIdle {
            info.value = theaterCoverInfo(1, 6, false, false, true)
            assertEquals(TheaterCoverStatus.READY, info.value.status)
        }
        cover.performClick()
        compose.runOnIdle { assertEquals(2, theater) }
        compose.onNodeWithText("前往影视中心").assertDoesNotExist()
    }

    @Test fun emptyInitialTheaterHasNoStoppedPlaybackOverlay() {
        compose.setContent {
            AppTheme(theme) {
                AudioVisualTheaterScreen(
                    state = TheaterUiState(loading = false, isPaused = true, stopped = false, imagePath = ""),
                    isActive = true,
                    onIntent = {},
                    onBack = {},
                )
            }
        }
        compose.onNodeWithText("本章暂无可用画面").assertIsDisplayed()
        compose.onNodeWithText("朗读已停止").assertDoesNotExist()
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
            val portrait = compose.onNodeWithTag("portrait", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val dialog = compose.onNodeWithTag("dialogue", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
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
            compose.onNodeWithTag("portrait", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithText(line.dialogueText).assertIsDisplayed()
            if (s.isNarrator) compose.onNodeWithText(line.speakerName).assertDoesNotExist()
            else compose.onNodeWithText(line.speakerName).assertIsDisplayed()
        }
    }
    @Test @Config(qualifiers = "w800dp-h360dp-land")
    fun landscapeCutoutPaddingIsStrictlySymmetric() {
        compose.setContent { AppTheme(theme) {
            AudioVisualTheaterScreen(TheaterUiState(loading = false, isNarrator = false,
                imagePath = "/frame.webp", portraitPath = "/face.webp", speakerName = "林砚", dialogueText = "山雨欲来。"),
                true, {}, {}, WindowInsets(left = 40.dp))
        } }
        val root = compose.onNodeWithTag("theater-root").fetchSemanticsNode().boundsInRoot
        val panel = compose.onNodeWithTag("dialogue", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val face = compose.onNodeWithTag("portrait", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(abs((panel.left - root.left) - (root.right - face.right)) <= 1f)
        assertTrue(panel.left - root.left >= root.width * 40 / 800)
        val stage = compose.onNodeWithTag("theater-stage", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(root, stage)
    }

    @Test fun unassignedDialogueLosesThePriorFaceButIsNotNarration() {
        val frame = mutableStateOf(TheaterUiState(loading = false, speakerName = "林砚", isNarrator = false,
            dialogueText = "别怕。", portraitPath = "/face.webp", motion = TheaterMotion("none", 120)))
        compose.setContent { AppTheme(theme) { TheaterDialog(frame.value, false) } }
        compose.onNodeWithTag("portrait", useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { frame.value = frame.value.copy(speakerName = "未指定角色", portraitPath = "", dialogueText = "下一句。") }
        compose.onNodeWithText("未指定角色").assertIsDisplayed()
        compose.onNodeWithText("下一句。").assertIsDisplayed()
        compose.onNodeWithTag("dialogue-group").assertIsDisplayed()
        compose.onNodeWithTag("portrait", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("subtitle-group").assertDoesNotExist()
    }

    @Test fun instantDialogueModeRemovesPortraitWithoutTransitionResidue() {
        val line = TheaterUiState(loading = false, isNarrator = false, portraitPath = "/face.webp",
            speakerName = "林砚", dialogueText = "别怕。", motion = TheaterMotion("none", 120))
        val state = mutableStateOf(line)
        compose.setContent { AppTheme(theme) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.align(Alignment.BottomCenter)) { TheaterDialog(state.value, false) }
                Box(Modifier.align(Alignment.TopStart).requiredSize(48.dp).testTag("dialog-state").clickable {
                    state.value = state.value.copy(isNarrator = !state.value.isNarrator)
                })
            }
        } }
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("dialog-state").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("portrait", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("dialogue-group").assertDoesNotExist()
        compose.onNodeWithTag("subtitle-group").assertIsDisplayed()
    }

    @Test fun dialogAndPortraitShareSyncedTransitionAndRespectAnimPrefs() {
        val line = TheaterUiState(loading = false, isNarrator = false, portraitPath = "/face.webp",
            speakerName = "林砚", dialogueText = "别怕。", motion = TheaterMotion("none", 120))
        val state = mutableStateOf(line)
        compose.setContent { AppTheme(theme) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.align(Alignment.BottomCenter)) { TheaterDialog(state.value, false) }
                Box(Modifier.align(Alignment.TopStart).requiredSize(48.dp).testTag("dialog-state").clickable {
                    state.value = state.value.copy(isNarrator = !state.value.isNarrator)
                })
            }
        } }
        compose.mainClock.autoAdvance = false
        for (style in listOf("fade", "scale", "slide")) {
            for (ms in listOf(120, 220, 360)) {
                compose.runOnIdle { state.value = state.value.copy(motion = TheaterMotion(style, ms)) }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(ms + 64L)
                compose.onNodeWithTag("portrait", useUnmergedTree = true).assertIsDisplayed()

                compose.onNodeWithTag("dialog-state").performClick()
                compose.mainClock.advanceTimeByFrame()
                repeat((ms / 2L / 16L).toInt()) { compose.mainClock.advanceTimeByFrame() }
                compose.onNodeWithTag("portrait", useUnmergedTree = true).assertExists()
                compose.onNodeWithTag("dialogue-group").assertExists()
                compose.onNodeWithTag("subtitle-group").assertExists()
                compose.mainClock.advanceTimeBy(ms + 64L)
                compose.onNodeWithTag("portrait", useUnmergedTree = true).assertDoesNotExist()
                compose.onNodeWithTag("dialogue-group").assertDoesNotExist()
                compose.onNodeWithTag("subtitle-group").assertIsDisplayed()

                compose.onNodeWithTag("dialog-state").performClick()
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(ms + 64L)
                compose.onNodeWithTag("portrait", useUnmergedTree = true).assertIsDisplayed()
            }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        runBlocking {
            VisualStyleStore(app).update { it.copy(theaterDialogAnimStyle = "slide", theaterDialogAnimMs = 360) }
            val saved = VisualStyleStore(app).load()
            assertEquals("slide", saved.theaterDialogAnimStyle)
            assertEquals(360, saved.theaterDialogAnimMs)
        }
    }

    @Test fun theaterTopBarHasNoCinemaButton() {
        val events = mutableListOf<TheaterIntent>()
        compose.setContent { AppTheme(theme) {
            AudioVisualTheaterScreen(TheaterUiState(loading = false, imagePath = "/frame.webp", controlsVisible = true,
                styleName = "水墨古风"), true, events::add, {})
        } }
        compose.onNodeWithTag("theater-top", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("影视中心").assertDoesNotExist()
        compose.onNodeWithContentDescription("切换横竖屏").assertIsDisplayed().performClick()
        assertTrue(events.last() is TheaterIntent.Rotate)
        compose.onNodeWithContentDescription("剧场显示与动效设置").assertIsDisplayed().performClick()
        assertEquals(TheaterIntent.Settings(true), events.last())
        compose.onNodeWithContentDescription("切换画风 · 水墨古风").assertIsDisplayed()
        val lock = compose.onNodeWithTag("direction-lock").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val root = compose.onNodeWithTag("theater-root").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(lock.width / root.width - 44f / 360) < .005f)
        assertTrue(abs(lock.center.y - root.center.y) <= 1f)
    }

}
