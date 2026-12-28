package io.legado.app.help.readaloud.voice

import android.app.Application
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.repository.*
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import mockwebserver3.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class VoicePlatformLifecycleR4Test {
    private val sample = voiceFixture("r3/quiet.mp3")
    private val b64 = Base64.getEncoder().encodeToString(sample)
    private fun local(test: suspend CardFirstIntegrationFixture.(MockWebServer) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            CardFirstIntegrationFixture().use { fixture -> fixture.test(server) }
        }
    }
    private suspend fun CardFirstIntegrationFixture.configure(server: MockWebServer) {
        val t = breeze()
        val cfg = models.load()
        val providers = listOf("voice_design", "voice_clone").map { kind ->
            AiProvider(kind, "微风蓝", server.url("/v1").toString(), "fixture-$kind", kind = kind, platform = "custom",
                maxConcurrency = 2, voiceProtocol = t.id)
        }
        val entries = providers.map { AiModelEntry(it.id, it.id, "试音", "breeze-custom", timeoutMs = 5000,
            testOk = true, requestAttempts = 1, validateRetries = 0) }
        assertTrue(models.save(cfg.copy(voiceTemplates = listOf(t), providers = cfg.providers + providers, models = cfg.models + entries)))
        aloud.update { it.copy(enableCoreVoiceDesign = true, useMultiSpeaker = true) }
        assertTrue(models.updateStage("synthVoiceDesign", listOf("voice_design")))
        assertEquals(t, routes.current()?.design?.provider?.voiceTemplate)
        assertTrue(VoiceDesignRouteResolver.resolve(aloud.currentSettings,models.load()) is VoiceDesignRouteState.CloudIdDirect)
    }
    private suspend fun CardFirstIntegrationFixture.actor(name: String) = room.cards.createCard(bookKey, name, "核心", "女", "青年", 0, emptyList()).internalId
    private suspend fun CardFirstIntegrationFixture.remove(id: String) {
        maintenance.confirmDelete(maintenance.previewDelete(bookKey, listOf(id)))
        assertNull(room.cards.voice(id)); assertNull(room.cards.card(id))
        cloud.replay().join()
    }
    private suspend fun CardFirstIntegrationFixture.line(row: RaCardVoiceEntity, text: String) {
        val voice = requireNotNull(aiVoice.voice(row, routes.current()))
        val out = File(app.cacheDir, "r4-$text.mp3")
        val result = aiVoice.synthesize(voice, text, "平静", "", out)
        assertTrue(result.reason, result.ok); assertArrayEquals(sample,out.readBytes())
    }
    private fun MockWebServer.speech(slot: String, key: String) = wire("POST", "/v1/text-to-speech/$slot?output_format=mp3").let {
        assertEquals("fixture-$key",it.headers["xi-api-key"])
        JSONObject(it.body!!.utf8()).getString("text")
    }
    private fun MockWebServer.registration() {
        jsonReply("""{"generated_voice_id":"p2"}""")
        jsonReply("""{"voice_id":"clone-slot"}""")
    }
    private fun MockWebServer.checkRegistration() {
        val upload = wire("POST", "/v1/voice-previews/clone")
        assertEquals("fixture-voice_clone",upload.headers["xi-api-key"])
        assertTrue(upload.headers["Content-Type"].orEmpty().startsWith("multipart/form-data; boundary="))
        val text = requireNotNull(upload.body).toByteArray().toString(Charsets.ISO_8859_1)
        assertTrue(text.contains("name=\"files\"; filename=\"ref.mp3\"")); assertTrue(text.contains("Content-Type: audio/mpeg"))
        assertTrue(text.contains(sample.toString(Charsets.ISO_8859_1))); assertFalse(text.contains(SAMPLE))
        val save = wire("POST", "/v1/voice-previews/p2/save")
        assertEquals("fixture-voice_clone",save.headers["xi-api-key"])
        assertTrue(JSONObject(save.body!!.utf8()).getString("voice_name").startsWith("ra_"))
    }

    @Test fun twoStepDesignDirectLineParallelCloneCacheSharedSampleAndRealCardDeletion() = local { s ->
        configure(s)
        val design = requireNotNull(routes.current()?.design)
        s.jsonReply("""[{"model_id":"breeze-custom"},{"model_id":"breeze-hq"},{"model_id":"breeze-hq"}]""")
        assertEquals(listOf("breeze-custom", "breeze-hq"), models.fetchProviderModels(design.provider).getOrThrow().map { it.modelId })
        assertEquals("fixture-voice_design",s.wire("GET", "/v1/models").headers["xi-api-key"])
        val id = actor("小蓝")
        s.jsonReply("""{"previews":[{"generated_voice_id":"draft","audio_base_64":"$b64"}]}""")
        s.jsonReply("""{"voice_id":"design-slot"}""")
        designs.redesign(bookKey,id).getOrThrow()
        s.wire("POST", "/v1/voice-previews/design?output_format=mp3"); s.wire("POST", "/v1/voice-previews/draft/save")
        val row = requireNotNull(room.cards.voice(id))
        assertEquals("design_cloud",row.voiceMode); assertEquals("design-slot",row.cloudVoiceId)
        assertArrayEquals(sample,requireNotNull(aiVoice.preview(row)).readBytes())
        s.audioReply(sample); line(row,"云端台词"); assertEquals("云端台词",s.speech("design-slot","voice_design"))
        assertTrue(models.updateStage("synthVoiceClone",listOf("voice_clone")))
        assertEquals(breeze(),routes.current()?.clone?.provider?.voiceTemplate)
        val duplicate = row.copy(internalCardId = actor("小青"), voiceMode = "design_local", cloudVoiceId = "",
            localRefPath = refs.save(bookKey,"copied",VoiceRefAudioProcessor.normalize(sample)))
        room.cards.bindVoice(duplicate)
        s.registration(); repeat(2) { s.audioReply(sample) }
        coroutineScope { launch { line(row, "原件") }; launch { line(duplicate, "副本") } }
        s.checkRegistration()
        assertEquals(setOf("原件","副本"), List(2) { s.speech("clone-slot", "voice_clone") }.toSet())
        val cache = File(base,"_store/clone_voice_cache.json")
        val journal = JSONArray(cache.readText()); assertEquals(1,journal.length())
        val item = journal.getJSONObject(0)
        assertEquals(routes.current()?.clone?.provider?.owner,item.getString("owner"))
        assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(sample).toHexString(),item.getString("sha256"))
        assertEquals("clone-slot",item.getString("voiceId")); assertFalse(cache.readText().contains("fixture-"))
        s.jsonReply("""{"deleted":true,"voice_id":"design-slot"}""")
        remove(id)
        assertEquals("fixture-voice_design",s.wire("DELETE", "/v1/voices/design-slot").headers["xi-api-key"])
        assertEquals(1,JSONArray(cache.readText()).length())
        s.audioReply(sample); line(duplicate,"再读"); assertEquals("再读",s.speech("clone-slot","voice_clone"))
        s.jsonReply("""{"deleted":true,"voice_id":"clone-slot"}"""); remove(duplicate.internalCardId)
        assertEquals("fixture-voice_clone",s.wire("DELETE", "/v1/voices/clone-slot").headers["xi-api-key"])
        assertEquals(0, JSONArray(cache.readText()).length()); assertEquals(11,s.requestCount)
        assertEquals(0, JSONArray(File(base,"_store/pending_cloud_voice_deletes.json").readText()).length())
    }

    @Test fun switchWhileSpeakingDefersDeletionUntilTheLastUseFinishes() = local { s ->
        configure(s); assertTrue(models.updateStage("synthVoiceClone",listOf("voice_clone")))
        val clone = requireNotNull(routes.current()?.clone)
        val registered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        coroutineScope {
            val job = async(Dispatchers.IO) {
                cloud.clones.use(clone.provider, clone.model.modelId, sample, { "in-flight" }) { slot ->
                    registered.complete(Unit); release.await(); slot
                }
            }
            withTimeout(5000) { registered.await() }
            try {
                assertTrue(models.updateStage("synthVoiceClone",emptyList()))
                cloud.replay().join(); assertEquals(0,s.requestCount)
                s.jsonReply("""{"deleted":true}""")
            } finally { release.complete(Unit) }
            assertEquals("in-flight",job.await())
        }
        s.wire("DELETE", "/v1/voices/in-flight"); cloud.replay().join()
        assertEquals(1,s.requestCount); assertFalse(cloud.clones.occupied(clone.provider.owner,"in-flight"))
    }

    @Test fun lostCloneReceiptCannotSubmitTheSampleTwice() = local { s ->
        configure(s); assertTrue(models.updateStage("synthVoiceClone",listOf("voice_clone")))
        val ref = requireNotNull(routes.current()?.clone)
        val id = actor("未确认")
        room.cards.bindVoice(RaCardVoiceEntity(id,bookKey,voiceMode="design_local",refTranscript=SAMPLE,
            localRefPath=refs.save(bookKey,id,VoiceRefAudioProcessor.normalize(sample))))
        val client = VoiceSynthClients(cloud)
        s.jsonReply("{}",503)
        suspend fun attempt() = runCatching { client.synthesize(ref,"一", "", "", sample, SAMPLE, "", 5000) }.exceptionOrNull()
        assertEquals(503,(attempt() as VoiceFailure).status); s.wire("POST","/v1/voice-previews/clone")
        cloud.replay().join()
        assertTrue(requireNotNull(attempt()).message.orEmpty().contains("未确认")); assertEquals(1,s.requestCount)
    }

    @Test fun mossDeletionReleasesTheLocalSlotOnceWithoutSendingDelete() = local { s ->
        val cfg = models.load()
        val p = AiProvider("m", "MOSS",s.url("/v1").toString(),"fixture",kind="voice_design",platform="moss_vd")
        assertTrue(models.save(cfg.copy(providers=cfg.providers+p)))
        val saved = models.load().providers.single { it.id=="m" }
        val id = actor("清槽")
        room.cards.bindVoice(RaCardVoiceEntity(id,bookKey,voiceMode="design_cloud",designProviderId=saved.owner,
            designModelId="moss-voice-design-2.0",cloudVoiceId="moss-slot"))
        val previous = AppLog.logsFlow.value.lastOrNull()?.id ?: 0L
        remove(id); cloud.replay().join()
        val logs = AppLog.logsFlow.value.filter { it.id > previous && it.message.startsWith("【云端清槽】") }
        assertEquals(1,logs.size); assertTrue("暂不支持远程删槽，已解除本地绑定" in logs.single().message)
        assertEquals(0,s.requestCount); assertEquals(0,JSONArray(File(base,"_store/pending_cloud_voice_deletes.json").readText()).length())
    }

    @Test fun customModelsWithoutSpecExplainManualInputAndFishRelayAliasesSurviveFiltering() = local { s ->
        val v1 = VoiceTemplate.parse(voiceFixture("r2/02_clone.json"))
        val p = AiProvider("f","中转",s.url("/compat/v1").toString(),"fixture",kind="voice_clone",platform="custom",voiceProtocol=v1.id,voiceTemplate=v1)
        val message = models.fetchProviderModels(p).exceptionOrNull()?.message.orEmpty()
        assertTrue("当前自定义模板未配置 models 拉取端点，请手动填写模型 ID" in message); assertEquals(0,s.requestCount)
        s.jsonReply("""{"data":[{"id":"relay/fish-s3-pro"},{"id":"alias-v2"},{"id":" "}]}""")
        val ids = models.fetchProviderModels(p.copy(voiceProtocol="fish_compat",voiceTemplate=null)).getOrThrow()
        assertEquals(listOf("relay/fish-s3-pro","alias-v2"),ids.map { it.modelId }); assertTrue(ids.all { it.modalityHint=="audio" })
        s.wire("GET","/compat/v1/models"); assertEquals(1,s.requestCount)
    }
}
