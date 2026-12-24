package io.legado.app.ui.ttssrv

import android.app.Application
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import io.legado.app.data.repository.*
import io.legado.app.domain.model.settings.*
import io.legado.app.help.readaloud.audio.AudioTagCodec
import io.legado.app.help.readaloud.visual.VisualStyleConfig
import io.legado.app.help.readaloud.voice.VoiceDesignRouteState
import io.legado.app.support.CardFirstIntegrationFixture
import io.legado.app.ui.theme.AppTheme
import io.legado.app.ui.widget.components.SplicedColumnGroup
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN-w412dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class VoiceControlsR2Test {
    @get:Rule val compose = createComposeRule()
    private lateinit var f: CardFirstIntegrationFixture
    @Before fun setup() { f = CardFirstIntegrationFixture() }
    @After fun cleanup() = f.close()

    private fun settings(engine: String, theme: String, width: Int, scale: Float) {
        var st by mutableStateOf(ReadAloudSettings(useMultiSpeaker = false, enableCoreVoiceDesign = false))
        var visual by mutableStateOf(VisualStyleConfig())
        var navigation by mutableStateOf(false)
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = engine, themeMode = theme))) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    if (!navigation) Column(Modifier.width(width.dp).verticalScroll(rememberScrollState())) {
                        SplicedColumnGroup(animateGroupSize = false) {
                            VoiceSettingsRows(st, VoiceDesignRouteState.MissingDesignModel, { st = it(st) }, { navigation = true })
                        }
                        SplicedColumnGroup(animateGroupSize = false) { PortraitSettingsRows(visual) { visual = it(visual) } }
                    }
                }
            }
        }
        val parent = "多角色朗读"
        val child = "核心角色启用 AI 声音设计"
        val hint = "尚未配置声音设计模型"
        val photo = "自动生成人物大头照"
        val base = "仅生成基准大头照"
        val both = "生成大头照及情绪差分图"
        val shots = "允许自动生成分镜"
        fun node(s: String) = compose.onNodeWithText(s)
        fun box(s: String) = node(s).fetchSemanticsNode().boundsInRoot
        fun press(s: String) = node(s).performScrollTo().assertIsDisplayed().performClick()
        fun align(a: String,b: String) {
            val p = box(a); val c = box(b)
            assertTrue(p.width > 0); assertEquals(p.left, c.left, 1f); assertEquals(p.right, c.right, 1f)
            val ta = compose.onNodeWithText(a, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val tb = compose.onNodeWithText(b, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertEquals(ta.left,tb.left,1f)
        }
        node(child).assertDoesNotExist(); node(base).assertDoesNotExist()
        val rest = box(photo).top
        compose.mainClock.autoAdvance = false
        node(parent).performClick(); compose.mainClock.advanceTimeBy(80); compose.waitForIdle()
        val part = box(child); val openY = box(photo).top
        assertTrue("$part", part.height > 0f); assertTrue(openY > rest)
        compose.mainClock.advanceTimeBy(1300); compose.waitForIdle()
        val full = box(child)
        assertEquals(full.left,part.left,1f); assertEquals(full.top,part.top,1f)
        assertEquals(full.right,part.right,1f); assertTrue("$part / $full",part.height < full.height)
        assertTrue(openY < box(photo).top); align(parent,child)
        node(parent).performClick(); compose.mainClock.advanceTimeBy(96); compose.waitForIdle()
        node(child).assertDoesNotExist()
        val halfway = box(photo).top
        assertTrue(halfway > rest && halfway < full.bottom + 100f)
        node(parent).performClick(); compose.mainClock.advanceTimeBy(32); compose.waitForIdle()
        assertTrue(box(photo).top > rest); assertEquals(full.left,box(child).left,1f)
        compose.mainClock.autoAdvance = true
        press(child); node(child).assertIsOn(); press(hint)
        compose.runOnIdle { assertTrue(navigation); navigation=false }
        node(child).assertIsOn(); press(parent); node(child).assertDoesNotExist(); node(hint).assertDoesNotExist()
        assertEquals(rest,box(photo).top,1f)
        press(photo); press(base); node(base).assertIsSelected(); node(both).assertIsNotSelected()
        align(photo,base); align(photo,both)
        press(both); node(both).assertIsSelected(); press(shots); press(photo)
        node(base).assertDoesNotExist(); node(both).assertDoesNotExist(); node(shots).assertIsOn()
        press(photo); node(both).assertIsSelected(); press(parent); node(child).assertIsOn()
        compose.runOnIdle { assertTrue(visual.autoStoryboardGenEnabled && st.enableCoreVoiceDesign) }
        println("F01/F02 $engine $theme ${width}dp $scale $rest -> $openY; $part -> $full")
    }
    @Test fun md3LightShutters() = settings("md3","1",360,1f)
    @Test fun md3NarrowDarkShutters() = settings("md3","2",320,1.5f)
    @Test fun miuixDarkShutters() = settings("miuix","2",412,2f)

    @Test fun speechTimingIsExplainedWithoutChangingTheScript() {
        val raw = AudioTagCodec.renderLine(null, listOf(AudioTagCodec.sfxValue("推门声",300),"脚步@0","铃声"),null)
        assertEquals("[[a:sfx=推门声@300]][[a:sfx=脚步@0]][[a:sfx=铃声]]",raw)
        val copy = AudioTagCodec.chipsText(raw)
        assertEquals("音效·推门声@300  音效·脚步  音效·铃声",copy)
        assertEquals(raw,AudioTagCodec.extractRaw("正文$raw")); assertEquals("正文",AudioTagCodec.strip("正文$raw"))
        compose.setContent { AppTheme(AppUiConfiguration()) { ScriptAudioLabel(raw) } }
        compose.onNodeWithText(copy).assertExists()
        compose.onNodeWithContentDescription("推门声，从句首延迟 300 毫秒播放；脚步，从句首播放；铃声，未指定固定延迟", substring=true).assertExists()
    }

    private fun picker(kind: String, fixture: String) {
        val file = File(f.app.cacheDir, "template.json")
        val input = javaClass.getResourceAsStream("/r2/$fixture.json")!!.bufferedReader().use { it.readText() }
        val original = VoiceTemplate.parse(input.encodeToByteArray())
        file.writeText(input)
        var launches = 0
        val owner = object: ActivityResultRegistryOwner {
            override val activityResultRegistry = object: ActivityResultRegistry() {
                override fun <I,O> onLaunch(requestCode: Int, contract: ActivityResultContract<I,O>, input: I, options: ActivityOptionsCompat?) {
                    assertTrue(contract is ActivityResultContracts.OpenDocument)
                    launches++
                    dispatchResult(requestCode, Uri.fromFile(file))
                }
            }
        }
        var cfg by mutableStateOf(runBlocking { f.models.load() })
        var selected by mutableStateOf("auto")
        compose.setContent { AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine="md3"))) {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    VoiceTemplateEditor(cfg,kind,"https://relay.invalid/api","custom","custom-v2",selected,
                        {selected=it}, {f.models.readVoiceTemplate(it,kind)}, { t, remove ->
                            f.models.commitTemplate(cfg,t,remove).also { cfg=f.models.load() }
                        })
                }
            }
        } }
        fun tap(s:String) = compose.onNodeWithText(s).performClick()
        fun waitFor(s:String) = compose.waitUntil(10000) { compose.onAllNodesWithText(s).fetchSemanticsNodes().isNotEmpty() }
        val picker="协议模板 · 导入 JSON"
        compose.onNodeWithText("协议未识别",substring=true).assertExists()
        tap(picker);waitFor("保存协议模板？");tap("取消")
        assertTrue(runBlocking { f.models.load().voiceTemplates.isEmpty() });assertEquals("auto",selected)
        tap(picker);waitFor("保存协议模板？");tap("保存")
        compose.waitUntil(10000) { selected==original.id && cfg.voiceTemplates.singleOrNull()==original }
        assertTrue(file.delete());assertEquals(original,runBlocking { AiModelRepository(f.app).load().voiceTemplates.single() })
        val replacement = input.replace(original.path,"/replacement")
        assertEquals("/replacement", VoiceTemplate.parse(replacement.encodeToByteArray()).path)
        file.writeText(replacement)
        tap(picker);waitFor("覆盖协议模板？");tap("取消")
        assertEquals(original,runBlocking { f.models.load().voiceTemplates.single() })
        tap(picker);waitFor("覆盖协议模板？");tap("覆盖")
        compose.waitUntil(10000) { cfg.voiceTemplates.singleOrNull()?.path=="/replacement" }
        val remove="移除「${original.name}」"
        tap(remove);tap("取消");assertEquals("/replacement",cfg.voiceTemplates.single().path)
        tap(remove);tap("移除");compose.waitUntil(10000) { cfg.voiceTemplates.isEmpty() }
        compose.onNodeWithText("协议未识别",substring=true).assertExists()
        assertEquals(4,launches);assertTrue(f.requests.isEmpty())
    }
    @Test fun designPickerAndConfirmation() = picker("voice_design","01_design")
    @Test fun clonePickerAndConfirmation() = picker("voice_clone","02_clone")
}
