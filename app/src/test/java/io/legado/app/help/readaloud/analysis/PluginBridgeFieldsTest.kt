package io.legado.app.help.readaloud.analysis

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.github.jing332.database.entities.plugin.Plugin
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.speech.plugin.TtsPluginEngineManager
import com.github.jing332.tts.speech.plugin.engine.TtsPluginUiEngineV2
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

/**
 * T40/T41 桥接真值：真实 Rhino 插件逐次读回 `ttsrv.tts.emotion` 与 `ttsrv.tts.instruction`。
 *
 * 测试插件把读到的两个字段原样拼成字节流返回（不产生真实音频），因此断言的是插件 JS
 * 实际看到的值，而不是宿主侧 JSON。覆盖：自由二字情绪原样（含「平静/自然朗读」）、
 * 旁白/标题空值、连续调用互不串值、不读字段的旧插件仍出声。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE, sdk = [35])
class PluginBridgeFieldsTest {

    private fun app(): Application = ApplicationProvider.getApplicationContext()

    companion object {
        /** Rhino 1.8.1 仅在 java.vm.name == "Dalvik"（真机 ART）时注册 `android` 全局包；
         *  真机插件加载路径依赖它（PackageImporter 的 importPackage(android.view)）。
         *  Robolectric 跑在 HotSpot，这里模拟真机 VM 名以走同一条全局初始化路径。 */
        private var originalVmName: String? = null

        @JvmStatic
        @BeforeClass
        fun dalvikVmName() {
            originalVmName = System.getProperty("java.vm.name")
            System.setProperty("java.vm.name", "Dalvik")
        }

        @JvmStatic
        @AfterClass
        fun restoreVmName() {
            originalVmName?.let { System.setProperty("java.vm.name", it) } ?: System.clearProperty("java.vm.name")
        }
    }

    @Before
    fun setUp() {
        app().injectAsAppCtx()
    }

    private val echoPlugin = """
        var PluginJS = {
          id: "probe.bridge.fields",
          name: "BridgeFieldsProbe",
          author: "audit",
          version: 1,
          vars: {},
          getAudio: function (text, locale, voice, speed, volume, pitch) {
            var s = (ttsrv.tts.emotion || "") + "|" + (ttsrv.tts.instruction || "");
            var arr = [];
            for (var i = 0; i < s.length; i++) {
              var c = s.charCodeAt(i);
              arr.push((c >> 8) & 0xff);
              arr.push(c & 0xff);
            }
            return new Uint8Array(arr).buffer;
          }
        };
    """.trimIndent()

    private fun engine(code: String): TtsPluginUiEngineV2 = TtsPluginEngineManager.get(
        app(),
        Plugin(name = "probe", pluginId = "probe.bridge.fields", author = "audit", version = 1, code = code),
    )

    private fun read(engine: TtsPluginUiEngineV2, emotion: String, instruction: String): String = runBlocking {
        engine.source = PluginTtsSource(
            locale = "zh-CN", voice = "v1", pluginId = "probe.bridge.fields",
            emotion = emotion, instruction = instruction,
        )
        engine.getAudio("台词", "zh-CN", "v1", timeoutMs = 15_000).use { input ->
            val bytes = input.readBytes()
            // 测试插件按 UTF-16BE 双字节编码回传，逐字符还原（字段值可能含任意中文）。
            String(CharArray(bytes.size / 2) { i ->
                (((bytes[2 * i].toInt() and 0xff) shl 8) or (bytes[2 * i + 1].toInt() and 0xff)).toChar()
            })
        }
    }

    @Test
    fun `dialogue carries free emotion and instruction verbatim`() {
        val e = engine(echoPlugin)
        assertEquals("克制|缓慢地压低声线", read(e, "克制", "缓慢地压低声线"))
    }

    @Test
    fun `pingjing stays literal and is not blanked`() {
        val e = engine(echoPlugin)
        assertEquals("平静|自然朗读", read(e, "平静", "自然朗读"))
    }

    @Test
    fun `narrator and title carry empty fields and never leak previous values`() {
        val e = engine(echoPlugin)
        assertEquals("克制|缓慢地压低声线", read(e, "克制", "缓慢地压低声线"))
        assertEquals("|", read(e, "", ""))
        assertEquals("悲伤|压低嗓音", read(e, "悲伤", "压低嗓音"))
    }

    @Test
    fun `legacy plugin ignoring the fields still returns audio`() {
        val legacy = """
            var PluginJS = {
              id: "probe.bridge.fields",
              name: "LegacyProbe",
              author: "audit",
              version: 1,
              vars: {},
              getAudio: function (text, locale, voice, speed, volume, pitch) {
                var s = "AUDIO";
                var arr = [];
                for (var i = 0; i < s.length; i++) {
                  var c = s.charCodeAt(i);
                  arr.push((c >> 8) & 0xff);
                  arr.push(c & 0xff);
                }
                return new Uint8Array(arr).buffer;
              }
            };
        """.trimIndent()
        val e = engine(legacy)
        assertEquals("AUDIO", read(e, "愤怒", "厉声"))
    }
}
