package io.legado.app.feature.audiovisual

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.lifecycle.ViewModelStore
import io.legado.app.help.config.AppConfigStore
import io.legado.app.support.CardFirstIntegrationFixture
import splitties.init.injectAsAppCtx
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.legado.app.domain.model.settings.*
import io.legado.app.help.readaloud.visual.VisualStyleStore
import io.legado.app.ui.theme.AppTheme
import kotlinx.collections.immutable.toImmutableList
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AudioVisualPlanUiTest {
    @get:Rule val compose = createComposeRule()
    private val events = mutableListOf<PlanIntent>()
    private val state = mutableStateOf(AudioVisualUiState(style = VisualStyleStore.DEFAULT,
        cards = VisualStyleStore.defaults.toImmutableList()))
    @Before fun initHost() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
    }

    private fun show() {
        compose.setContent { AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
            Column(Modifier.fillMaxSize()) { AudioVisualPlanTab(state.value, StylePreview()) {
                events += it
                if (it is PlanIntent.Lock) state.value = state.value.copy(locked = it.id != null, style = it.id ?: state.value.style)
            } }
        } }
    }
    @Test fun emptyPlanUsesUnifiedSettingRowAndNoBookRouteShowsTheSameState() {
        CardFirstIntegrationFixture().use { f ->
            val route = mutableStateOf(false)
            val viewModels = ViewModelStore()
            val noBookVm = AudioVisualPlanViewModel(f.visual, f.styles, f.soundscape, f.models,
                f.imageScheduler, f.portraitVisual, f.storyboardVisual, f.room.cards, io.legado.app.domain.model.readaloud.archive.ArchiveFilterStore())
            viewModels.put("no-book", noBookVm)
            compose.setContent { AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
                if (route.value) AudioVisualRoute("", "", "", null, noBookVm)
                else Column(Modifier.fillMaxSize()) { AudioVisualPlanTab(state.value, StylePreview()) {
                    events += it
                    if (it is PlanIntent.Lock) state.value = state.value.copy(locked = it.id != null, style = it.id ?: state.value.style)
                } }
            } }
            compose.onNodeWithText("暂无视听规划").assertIsDisplayed()
            compose.onNodeWithText("朗读分析产出后自动出现，或点右上角重析生成").assertIsDisplayed()
            compose.onNodeWithText("本章暂无记录").assertDoesNotExist()
            compose.onNodeWithTag("plan-style").assertIsDisplayed()
            compose.onNodeWithTag("plan-aspect").assertIsDisplayed()
            compose.runOnIdle { state.value = state.value.copy(sounds = listOf(PlanRow("雨声", "窗外")).toImmutableList()) }
            compose.onNodeWithText("暂无视听规划").assertDoesNotExist()
            compose.onNodeWithText("声音设计").assertIsDisplayed()
            compose.onNodeWithText("分镜头脚本").assertIsDisplayed()
            compose.onNodeWithText("雨声").assertIsDisplayed()
            compose.runOnIdle { route.value = true }
            compose.onNodeWithText("暂无视听规划").assertIsDisplayed()
            compose.onNodeWithText("朗读分析产出后自动出现").assertIsDisplayed()
            viewModels.clear()
        }
    }

    @Test fun equalHeightDualCardsAndTwoColumnPickerStayInSyncWithExternalLock() {
        show()
        val left = compose.onNodeWithTag("plan-style").fetchSemanticsNode().boundsInRoot
        val right = compose.onNodeWithTag("plan-aspect").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(left.width - right.width) <= 1f)
        assertTrue(abs(left.top - right.top) <= 1f && abs(left.bottom - right.bottom) <= 1f)
        assertTrue(right.left > left.right)
        compose.onNodeWithText("点卡片选画风").performClick()
        compose.onNodeWithTag("picker-sheet").assertIsDisplayed()
        val first = VisualStyleStore.defaults[0].id
        val second = VisualStyleStore.defaults[1].id
        val a = compose.onNodeWithTag("style-$first").fetchSemanticsNode().boundsInRoot
        val b = compose.onNodeWithTag("style-$second").fetchSemanticsNode().boundsInRoot
        assertTrue(abs(a.top - b.top) <= 1f && abs(a.width - b.width) <= 1f)
        assertTrue(a.right < b.left)
        compose.onNodeWithTag("style-$first").performClick().assertIsSelected()
        assertEquals(PlanIntent.Lock(first), events.last())
        compose.onNodeWithTag("style-$first").performClick().assertIsNotSelected()
        assertEquals(PlanIntent.Lock(null), events.last())
        compose.onNodeWithContentDescription("关闭").performClick()
        compose.onNodeWithContentDescription("切换锁定/自动").performClick()
        assertEquals(PlanIntent.Lock(first), events.last())
        compose.onNodeWithText("点卡片选画风").performClick()
        compose.onNodeWithTag("style-$first").assertIsSelected()
    }
    @Test fun newAndExistingStyleEditorsExposeNegativePromptAndNativeSheetActions() {
        show()
        compose.onNodeWithText("点卡片选画风").performClick()
        compose.onNodeWithTag("new-style").assertIsDisplayed().performClick()
        compose.onNodeWithTag("editor-sheet").assertIsDisplayed()
        compose.onNodeWithText("新建画风卡").assertIsDisplayed()
        compose.onNodeWithTag("negative-prompt").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("save-style").assertIsDisplayed()
        compose.onNodeWithContentDescription("更多画风操作").assertIsDisplayed()
        compose.onNodeWithContentDescription("关闭编辑").assertIsDisplayed().performClick()
        compose.onNodeWithTag("picker-sheet").assertIsDisplayed()
        compose.onNodeWithContentDescription("编辑水墨古风").performClick()
        compose.onNodeWithText("编辑画风卡").assertIsDisplayed()
        compose.onNodeWithTag("negative-prompt").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("另存为自定义卡").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("更多画风操作").performClick()
        compose.onNodeWithText("拷贝画风").assertIsDisplayed()
        compose.onNodeWithText("粘贴画风").assertIsDisplayed()
    }
    @Test fun bookAspectSheetOffersEveryCanonicalModeAndEmitsSelection() {
        show()
        compose.onNodeWithTag("plan-aspect").performClick()
        listOf("跟随全局", "自适应", "9:16 竖屏", "16:9 横屏").forEach {
            compose.onAllNodesWithText(it).onLast().assertIsDisplayed()
        }
        compose.onNodeWithText("16:9 横屏").performClick()
        assertEquals(PlanIntent.Aspect("16:9"), events.last())
    }
}
