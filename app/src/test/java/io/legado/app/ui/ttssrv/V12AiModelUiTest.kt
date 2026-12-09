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
        startKoin { modules(module { single<Context> { app }; single { app }; single { repo } }) }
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
        compose.onNodeWithText("阶段 1·逐号剧本").performClick()
        compose.onNodeWithText("通过模型").assertExists()
        compose.onNodeWithText("失败模型").assertDoesNotExist()
        compose.onNodeWithText("图像模型").assertDoesNotExist()
    }

    @Test fun V10_md3() = exercise("md3")
    @Test fun V10_miuix() = exercise("miuix")
}
