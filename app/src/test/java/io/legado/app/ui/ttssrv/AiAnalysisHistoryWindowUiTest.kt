package io.legado.app.ui.ttssrv

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.legado.app.R
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.support.CardFirstIntegrationFixture
import io.legado.app.ui.theme.AppTheme
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.koin.core.context.loadKoinModules
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w400dp-h850dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class AiAnalysisHistoryWindowUiTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var f: CardFirstIntegrationFixture
    @Before fun setup() {
        stopKoin()
        f = CardFirstIntegrationFixture()
        loadKoinModules(module { single { f.config } })
    }
    @After fun cleanup() { f.close() }

    private fun openEditAndPersist(engine: String, entryTitle: String, sheetTitle: String, read: (AnalysisConfigStore.Config) -> Int) {
        compose.setContent { AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = engine, themeMode = "1"))) {
            AiAnalysisSettingsScreen(onBack = {})
        } }
        compose.onNodeWithText(entryTitle).performScrollTo().performClick()
        compose.onAllNodes(hasText(sheetTitle) and hasClickAction()).onLast().performClick()
        compose.onNodeWithText(f.app.getString(R.string.edit)).performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("7")
        // The shared slider commits numeric input when its row is collapsed.
        compose.onAllNodes(hasText(sheetTitle) and hasClickAction()).onLast().performClick()
        compose.waitUntil(10_000) { runBlocking { read(f.config.load()) == 7 } }
        compose.runOnIdle { runBlocking {
            Assert.assertEquals(7, read(AnalysisConfigStore(f.app).load()))
        } }
    }
    private fun readContext(title: String, explanation: String) {
        compose.setContent { AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3"))) {
            AiAnalysisSettingsScreen(onBack = {})
        } }
        compose.onNodeWithText(title).performScrollTo()
        compose.onNodeWithText("$explanation · 600 字").assertExists()
        compose.onNodeWithText(title).performClick()
        compose.onNodeWithText(explanation).assertExists()
        compose.onNodeWithText("1B 台词导演",substring = true).assertDoesNotExist()
        compose.onAllNodes(hasText(title) and hasClickAction()).onLast().performClick()
        compose.onNodeWithText(f.app.getString(R.string.edit)).assertExists()
    }
    @Test fun previousContextIsReadOnlyInBothLabels() = readContext("前情提要字数", "阶段1建卡与阶段3剧本读取上一章结尾作为只读前情（0＝不取）")
    @Test fun nextContextIsReadOnlyInBothLabels() = readContext("后续剧情字数", "阶段1建卡与阶段3剧本读取下一章开头作为只读后续（0＝不取）")

    @Test fun coreChaptersMd3() = openEditAndPersist("md3", "核心/特殊历史窗章数", "核心/特殊历史窗章数") { it.coreHistoryChapters }
    @Test fun coreMaxMd3() = openEditAndPersist("md3", "核心/特殊历史窗最大卡数", "核心/特殊最大卡数") { it.coreHistoryMaxCards }
    @Test fun passerbyChaptersMd3() = openEditAndPersist("md3", "路人历史窗章数", "路人历史窗章数") { it.passerbyHistoryChapters }
    @Test fun passerbyMaxMd3() = openEditAndPersist("md3", "路人历史窗最大卡数", "路人最大卡数") { it.passerbyHistoryMaxCards }
    @Test fun coreChaptersMiuix() = openEditAndPersist("miuix", "核心/特殊历史窗章数", "核心/特殊历史窗章数") { it.coreHistoryChapters }
    @Test fun coreMaxMiuix() = openEditAndPersist("miuix", "核心/特殊历史窗最大卡数", "核心/特殊最大卡数") { it.coreHistoryMaxCards }
    @Test fun passerbyChaptersMiuix() = openEditAndPersist("miuix", "路人历史窗章数", "路人历史窗章数") { it.passerbyHistoryChapters }
    @Test fun passerbyMaxMiuix() = openEditAndPersist("miuix", "路人历史窗最大卡数", "路人最大卡数") { it.passerbyHistoryMaxCards }
}
