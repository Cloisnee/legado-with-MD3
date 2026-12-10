package io.legado.app.feature.characterdetail

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import io.legado.app.domain.model.readaloud.v4.RaAttributeObservation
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
@Config(application = Application::class, sdk = [35], qualifiers = "w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class V12ArchiveComponentsUiTest {
    @get:Rule val compose = createComposeRule()
    @Before fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.injectAsAppCtx(); AppConfigStore.init(app)
    }
    private val observation = RaAttributeObservation("o", "b", "c", "职业身份", "两行同一观察", 0,
        evidenceId = "e1", evidenceIdsJson = """["e1","e2"]""", source = "explicit", grade = "A")

    @Test fun V17_pendingRecognizesSecondaryProofAndLegacyFallback() {
        assertEquals(listOf("e1", "e2"), observationEvidenceIds(observation))
        assertTrue(listOf(observation).filter { observationEvidenceIds(it).none(setOf("e2")::contains) }.isEmpty())
        assertEquals(listOf("e1"), observationEvidenceIds(observation.copy(evidenceIdsJson = "[]")))
        assertEquals(listOf("e1"), observationEvidenceIds(observation.copy(evidenceIdsJson = "broken")))
        assertEquals(listOf("e1"), observationEvidenceIds(observation.copy(evidenceIdsJson = "[null,42,\"\"]")))
        assertTrue(observationEvidenceIds(observation.copy(evidenceId = "", evidenceIdsJson = "[]")).isEmpty())
    }
    private fun allObservationLines(engine: String) {
        val refs = mapOf("e1" to EvidenceRefLabel(0, "第1章", listOf(2)), "e2" to EvidenceRefLabel(0, "第1章", listOf(6)))
        var opened = ""
        val config = AppUiConfiguration(appShell = AppShellSettings(composeEngine = engine, themeMode = "1", fontScale = 14))
        compose.setContent { AppTheme(config) {
            ArchiveObservationCard(observation, refs, { opened = it }, {})
        } }
        compose.onNodeWithText("[第1章·2,6]").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("e1", opened) }
        compose.onNodeWithText("[第1章·2]").assertDoesNotExist()
    }
    @Test fun V38_allObservationLinesMd3() = allObservationLines("md3")
    @Test fun V38_allObservationLinesMiuix() = allObservationLines("miuix")
    private fun narrowAgeChoices(engine: String) {
        var selected by androidx.compose.runtime.mutableStateOf("青年")
        var saved = false
        val config = AppUiConfiguration(appShell = AppShellSettings(composeEngine = engine, themeMode = "1", fontScale = 14))
        compose.setContent { AppTheme(config) {
            ArchiveFieldDialog("ageBand", ArchiveField("ageBand", "年龄段", "青年", "原文", false), selected, false,
                emptyList(), emptyMap(), { selected = it }, {}, { saved = true }, {}, {})
        } }
        for (age in listOf("幼年", "少年", "青年", "中年", "老年")) compose.onNodeWithText(age).assertIsDisplayed()
        compose.onNodeWithText("老年").performClick()
        compose.runOnIdle { assertEquals("老年", selected) }
        compose.onNodeWithText("保存并锁定").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(saved) }
    }
    @Test fun V36_narrowLargeFontAgeChoicesMd3() = narrowAgeChoices("md3")
    @Test fun V36_narrowLargeFontAgeChoicesMiuix() = narrowAgeChoices("miuix")

}
