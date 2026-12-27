package io.legado.app.ui.ttssrv

import android.app.Application
import android.content.Context
import android.content.ClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.repository.*
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.help.config.AppConfigStore
import io.legado.app.ui.theme.AppTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w400dp-h850dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class V12AiModelUiTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var app: Application
    private lateinit var repo: AiModelRepository
    private val failure = "模型无法访问，完整诊断原因".repeat(30) + "末尾不可截断"

    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
        repo = AiModelRepository(app)
        runBlocking {
            repo.save(AiModelsConfig(listOf(AiProvider("p", "厂商金样", "http://localhost", "")), listOf(
                AiModelEntry("a", "p", "通过模型", "chat-a", testOk = true, testLatencyMs = 12),
                AiModelEntry("b", "p", "失败模型", "chat-b", enabled = false, testOk = false, testMessage = failure, testCategory = "auth"),
                AiModelEntry("i", "p", "图像模型", "agnes-image-2.1-flash"),
            )))
        }
        startKoin { modules(module { single<Context> { app }; single { app }; single { repo }
            single { io.legado.app.help.readaloud.voice.VoiceDesignRouteResolver(io.legado.app.data.repository.ReadAloudSettingsRepository(), repo) } }) }
    }

    @After fun cleanup() { stopKoin() }

    private fun exercise(engine: String) {
        val config = AppUiConfiguration(appShell = AppShellSettings(composeEngine = engine, themeMode = "1"))
        compose.setContent { AppTheme(config) { AiModelManageScreen(app, onBack = {}) } }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("厂商金样").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("1/2 已通过").assertExists()
        compose.onNodeWithText("厂商金样").performClick()
        compose.onNodeWithText("已隐藏 1 个其他类型模型 · 显示全部").assertExists()
        compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertCountEquals(0)
        compose.onNodeWithText("图像模型").assertDoesNotExist()
        compose.onNodeWithText("失败模型").performClick()
        compose.onNodeWithText("完整测试原因").assertExists()
        compose.onNodeWithText(failure).assertExists()
        compose.onNodeWithText("复制报错").performClick()
        compose.runOnIdle {
            org.junit.Assert.assertEquals(failure, app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text.toString())
        }
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("已隐藏 1 个其他类型模型 · 显示全部").performClick()
        compose.onNodeWithText("图像模型").performScrollTo().assertExists()
        compose.onNodeWithText("模型分配").performClick()
        compose.onNodeWithText("1 · 人物建卡与修订").performClick()
        compose.onNodeWithText("通过模型").assertExists()
        compose.onNodeWithText("失败模型").assertDoesNotExist()
        compose.onNodeWithText("图像模型").assertDoesNotExist()
    }

    @Test fun V10_md3() = exercise("md3")
    @Test fun V10_miuix() = exercise("miuix")

    private fun longErrorDialog(engine: String) {
        val message = (1..120).joinToString("\n") { "错误明细第${it}行：HTTP 403 请求失败，保留完整上下文" }.take(4060) + "\n报错末尾"
        var copied = ""
        var closed = false
        val config = AppUiConfiguration(appShell = AppShellSettings(composeEngine = engine, themeMode = "1"))
        compose.setContent { AppTheme(config) { ModelTestErrorDialog(message, { closed = true }, { copied = it }) } }
        compose.onNodeWithText("复制报错").assertIsDisplayed().performClick()
        compose.runOnIdle { org.junit.Assert.assertEquals(message, copied) }
        compose.onNodeWithText("关闭").assertIsDisplayed()
        val scroll = compose.onNode(SemanticsMatcher("nonempty error scroll range") { node ->
            node.config.contains(SemanticsProperties.VerticalScrollAxisRange) &&
                node.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f
        })
        val range = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        org.junit.Assert.assertTrue("长报错必须有真实可滚动范围", range.maxValue() > 0f)
        scroll.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f, 10_000f) }
        compose.waitForIdle()
        compose.onNodeWithText("复制报错").assertIsDisplayed().performClick()
        compose.runOnIdle { org.junit.Assert.assertEquals(message, copied) }
        compose.onNodeWithText("关闭").assertIsDisplayed().performClick()
        compose.runOnIdle { org.junit.Assert.assertTrue(closed) }
    }
    @Test fun V10_longErrorScrollAndCopyMd3() = longErrorDialog("md3")
    @Test fun V10_longErrorScrollAndCopyMiuix() = longErrorDialog("miuix")

    @Test fun threeEditableBudgetFieldsSurviveReopenAndOnlyChatOffersThinking() {
        val variants = listOf("chat", "voice_design", "voice_clone", "image", "audio", "audio")
        val providers = variants.mapIndexed { i, kind -> AiProvider("p$i", "平台$i", "http://127.0.0.1", "", kind = kind) }
        val models = providers.mapIndexed { i, p -> AiModelEntry("m$i", p.id, "名称$i", "model-$i", thinkingMode = AiThinkingMode.NONE) }
        org.junit.Assert.assertTrue(runBlocking { repo.save(AiModelsConfig(providers, models)) })
        val draft = androidx.compose.runtime.mutableStateOf(ModelQuotaDraft())
        val text = androidx.compose.runtime.mutableStateOf(true)
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
                ModelQuotaFields(draft.value, text.value) { draft.value = it }
            }
        }
        for ((i, model) in models.withIndex()) {
            val chat = variants[i] == "chat"
            compose.runOnIdle { text.value = chat; draft.value = ModelQuotaDraft(model) }
            compose.onAllNodesWithText("关闭思考方式").assertCountEquals(if (chat) 1 else 0)
            compose.onAllNodesWithText("不评判听感或画风", substring = true).assertCountEquals(if (chat) 0 else 1)
            val fields = compose.onAllNodes(hasSetTextAction()).assertCountEquals(3)
            val values = listOf(1 + i % 5, i, listOf(0, 5, 11, 13, 900, 3600)[i]).map { it.toString() }
            for (n in 0..2) fields[n].performTextReplacement(values[n])
            val edited = compose.runOnIdle { draft.value }
            org.junit.Assert.assertEquals(values, listOf(edited.attempts, edited.validate, edited.seconds))
            val changed = requireNotNull(edited.copy(thinking = AiThinkingMode.AUTO).applyTo(model, chat))
            org.junit.Assert.assertEquals(if (chat) AiThinkingMode.AUTO else AiThinkingMode.NONE, changed.thinkingMode)
            org.junit.Assert.assertTrue(runBlocking { repo.upsertModel(changed) })
            val restored = runBlocking { AiModelRepository(app).load().models.single { it.id == model.id } }
            val state = ModelQuotaDraft(restored)
            org.junit.Assert.assertEquals(values, listOf(state.attempts, state.validate, state.seconds))
            org.junit.Assert.assertEquals(changed.thinkingMode, restored.thinkingMode)
            org.junit.Assert.assertNull(edited.copy(seconds = "4").applyTo(model, chat))
            org.junit.Assert.assertNull(edited.copy(seconds = "3601").applyTo(model, chat))
        }
    }
}
