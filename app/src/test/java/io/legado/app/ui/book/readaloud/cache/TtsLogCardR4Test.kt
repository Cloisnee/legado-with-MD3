package io.legado.app.ui.book.readaloud.cache

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import io.legado.app.constant.AppLog
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.help.config.AppConfigStore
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

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w400dp-h850dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class TtsLogCardR4Test {
    @get:Rule val compose = createComposeRule()

    @Before fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
    }

    @Test fun summaryPrecedesIndentedBodyAndTapTogglesBothWays() {
        val body = "第一行\n第二行\n第三行\n结尾"
        val entry = TtsLogEntryUi(1, 0, "本章合成失败", body, true, AppLog.Category.AUDIO)
        compose.setContent {
            var expanded by remember { mutableStateOf(false) }
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3"))) {
                LogEntryCard(entry, "12:34", false, false, expanded, {}, { expanded = !expanded })
            }
        }
        val header = compose.onNodeWithText("[12:34] 本章合成失败", useUnmergedTree = true)
        val detail = compose.onNodeWithText(body, useUnmergedTree = true)
        val bounds = header.fetchSemanticsNode().boundsInRoot
        val text = detail.fetchSemanticsNode().boundsInRoot
        assertTrue(text.left > bounds.left && text.top >= bounds.bottom)
        fun lines(): Int {
            val result = mutableListOf<TextLayoutResult>()
            detail.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(result) }
            return result.single().lineCount
        }
        val card = compose.onNode(hasClickAction() and hasText(body))
        assertEquals(2, lines()); card.performClick(); assertEquals(4, lines()); card.performClick(); assertEquals(2, lines())
        val summaryOnly = entry.copy(detail = null, category = AppLog.Category.ANALYSIS)
        assertEquals(entry.summary, summaryOnly.fullContent)
    }
}
