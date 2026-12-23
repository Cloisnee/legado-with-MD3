package io.legado.app.help.readaloud.voice

import android.app.Application
import io.legado.app.data.repository.*
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.readaloud.analysis.AiSpeechClient.ModelRef
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class VoiceDesignAndSynthTest {
    private val mp3 = "ID3x".encodeToByteArray()
    private val b64 = Base64.getEncoder().encodeToString(mp3)
    private val design = VoiceDesignClients()
    private val synth = VoiceSynthClients()
    private fun MockWebServer.ref(platform: String): ModelRef {
        val kind = if (platform.endsWith("_vd")) "voice_design" else "voice_clone"
        val model = VoiceSynthPlatforms.templates(kind).first { it.id == platform }.models.first()
        return ModelRef(AiModelEntry(model, platform, model, model),
            AiProvider(platform, platform, url("/v1").toString(), java.util.UUID.randomUUID().toString(), kind = kind, platform = platform))
    }
    private fun MockWebServer.reply(body: String, code: Int = 200) = enqueue(MockResponse.Builder().code(code).body(body).build())
    private fun MockWebServer.next(path: String) = requireNotNull(takeRequest(3, TimeUnit.SECONDS)).also {
        assertEquals("/v1$path", it.target)
    }
    @Test fun fiveRoutesAndRepositoryRoundTripAndDelete() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            MockWebServer().use { s ->
                s.start()
                val refs = listOf(s.ref("fish_vc"), s.ref("mimo_vd"), s.ref("dashscope_vd"))
                val st = ReadAloudSettings(enableCoreVoiceDesign = true)
                val cfg = AiModelsConfig(refs.map { it.provider }, refs.map { it.model })
                assertEquals(VoiceDesignRouteState.Disabled, VoiceDesignRouteResolver.resolve(st.copy(useMultiSpeaker = false), cfg))
                assertEquals(VoiceDesignRouteState.MissingDesignModel, VoiceDesignRouteResolver.resolve(st, cfg))
                assertTrue(f.models.save(cfg))
                suspend fun status() = VoiceDesignRouteResolver.resolve(st, f.models.load())
                assertTrue(f.models.updateStage("synthVoiceDesign", listOf(refs[1].model.id)))
                assertEquals(VoiceDesignRouteState.MissingCloneModel("mimo_vd"), status())
                assertTrue(f.models.updateStage("synthVoiceClone", listOf(refs[0].model.id)))
                assertEquals(VoiceDesignRouteState.LocalRefAndClone("mimo_vd", "fish_vc"), status())
                assertTrue(f.models.updateStage("synthVoiceDesign", listOf(refs[2].model.id)))
                assertEquals(VoiceDesignRouteState.LocalRefAndClone("dashscope_vd", "fish_vc"), status())
                assertTrue(f.models.deleteModel(refs[0].model.id))
                assertEquals(VoiceDesignRouteState.CloudIdDirect("dashscope_vd"), status())
                assertTrue(f.models.deleteProvider("dashscope_vd"))
                assertEquals(VoiceDesignRouteState.MissingDesignModel, status())
            }
        }
    }
    @Test fun mimoDesignAndCloneAndNeutral() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            repeat(3) { s.reply("""{"choices":[{"message":{"audio":{"data":"$b64"}}}]}""") }
            assertArrayEquals(mp3, design.design(s.ref("mimo_vd"), "清冷").audioBytes)
            fun body() = JSONObject(s.next("/chat/completions").body!!.utf8())
            val a = body()
            assertEquals("mp3", a.getJSONObject("audio").getString("format"))
            assertFalse(a.getBoolean("stream"))
            val messages = a.getJSONArray("messages")
            assertEquals("user", messages.getJSONObject(0).getString("role"))
            assertEquals("清冷", messages.getJSONObject(0).getString("content"))
            assertEquals("assistant", messages.getJSONObject(1).getString("role"))
            assertEquals(SAMPLE, messages.getJSONObject(1).getString("content"))
            for (dir in listOf("轻声", "")) {
                assertArrayEquals(mp3, synth.synthesize(s.ref("mimo_vc"), "台词", "平静", dir, mp3, SAMPLE, "", 5000))
                val b = body()
                assertEquals("data:audio/mpeg;base64,$b64", b.getJSONObject("audio").getString("voice"))
                val lines = b.getJSONArray("messages")
                assertEquals(if (dir.isBlank()) 1 else 2, lines.length())
                if (dir.isNotBlank()) assertEquals(dir, lines.getJSONObject(0).getString("content"))
                assertEquals("台词", lines.getJSONObject(lines.length()-1).getString("content"))
            }
        }
    }
    @Test fun fishBinaryMatchesReferenceEncoderExactly() = runBlocking {
        MockWebServer().use { s ->
            s.start(); s.reply("ID3x")
            assertArrayEquals(mp3, synth.synthesize(s.ref("fish_vc"), "你好", "", "", mp3, "语音", "", 5000))
            val req = s.next("/tts")
            assertEquals("application/msgpack", req.headers["Content-Type"])
            assertEquals("s3-pro-free", req.headers["model"])
            assertEquals("84a474657874a6e4bda0e5a5bdaa7265666572656e6365739182a5617564696fc40449443378a474657874a6e8afade99fb3a6666f726d6174a36d7033a76c6174656e6379a862616c616e636564", req.body!!.hex())
        }
    }
    @Test fun cloudCreateSynthesizeDeleteAndReadOnlyProbes() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val ref = s.ref("dashscope_vd")
            s.reply("""{"output":{"voice":"cloud-test","preview_audio":{"data":"$b64"}}}""")
            val created = design.design(ref, "洪亮")
            assertEquals("cloud-test", created.cloudVoiceId); assertArrayEquals(mp3, created.audioBytes)
            fun input() = JSONObject(s.next(CUSTOMIZE).body!!.utf8()).getJSONObject("input")
            val create = input()
            assertEquals("create", create.getString("action")); assertEquals(ref.model.modelId, create.getString("target_model"))
            assertEquals("洪亮", create.getString("voice_prompt"))
            s.reply("""{"output":{"audio":{"data":"$b64"}}}""")
            assertArrayEquals(mp3, synth.synthesize(ref, "你好", "开心", "", null, "", "cloud-test", 5000))
            val speech = JSONObject(s.next("/services/aigc/multimodal-generation/generation").body!!.utf8()).getJSONObject("input")
            assertEquals("cloud-test", speech.getString("voice")); assertEquals("语气呈现开心情绪", speech.getString("instructions"))
            s.reply("{}"); design.delete(ref.provider, created.cloudVoiceId)
            val deleted = input()
            assertEquals("delete", deleted.getString("action")); assertEquals(created.cloudVoiceId, deleted.getString("voice"))
            s.reply("{}"); assertTrue(VoiceSynthPlatforms.probeProvider(ref.provider).ok)
            assertEquals("list", input().getString("action"))
            s.reply("{}", 403); assertEquals(AiModelTestCategory.AUTH, VoiceSynthPlatforms.probeProvider(s.ref("mimo_vd").provider).category)
            assertEquals("GET", s.next("/models").method)
            s.reply("{}", 429); assertEquals(AiModelTestCategory.RATE_LIMIT, VoiceSynthPlatforms.probeProvider(s.ref("fish_vc").provider).category)
            assertEquals("GET", s.next("/model?self=true&page_size=1").method)
        }
    }
    @Test fun mpeg2FramesEndAtNineSeconds() {
        // MPEG-2 Layer III, 64 kbps, 24 kHz: 192 bytes / 24 ms.
        val frame = ByteArray(192).also { it[0] = -1; it[1] = 0xf3.toByte(); it[2] = 0x84.toByte() }
        val input = ByteArray(192 * 600) { frame[it % 192] }
        val clip = VoiceRefAudioProcessor.normalize(input)
        assertEquals(9.0, clip.seconds, 1e-9)
        assertArrayEquals(input.copyOf(192 * 375), clip.bytes)
        assertArrayEquals(frame, clip.bytes.takeLast(192).toByteArray())
        assertArrayEquals(frame, VoiceRefAudioProcessor.normalize(frame).bytes)
        assertTrue(runCatching { VoiceRefAudioProcessor.normalize(mp3) }.isFailure)
        assertTrue(runCatching { VoiceRefAudioProcessor.normalize(frame.copyOf(191)) }.isFailure)
    }
    @Test fun schedulerDeduplicatesLimitsAndCancelsOnlyTheDeletedBook() = runBlocking {
        val scheduler = VoiceDesignScheduler()
        val provider = AiProvider("vd", "设计", "http://localhost", "", kind = "voice_design", maxConcurrency = 1)
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val second = kotlinx.coroutines.CompletableDeferred<Unit>()
        val key = VoiceDesignScheduler.Key("A", "1")
        try {
            val first = scheduler.schedule(key, provider) {
                entered.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
            kotlinx.coroutines.withTimeout(5000) { entered.await() }
            assertSame(first, scheduler.schedule(key, provider) { error("重入") })
            val other = scheduler.schedule(VoiceDesignScheduler.Key("B", "2"), provider) { second.complete(Unit) }
            val independent = scheduler.schedule(VoiceDesignScheduler.Key("B", "3"), provider.copy(id = "vd2")) {}
            assertTrue(kotlinx.coroutines.withTimeout(5000) { independent.await() }.isSuccess)
            assertFalse(second.isCompleted)
            scheduler.cancelBook("A")
            kotlinx.coroutines.withTimeout(5000) { first.join(); second.await() }
            assertTrue(first.isCancelled)
            assertTrue(other.await().isSuccess)
        } finally { scheduler.close() }
    }
}
