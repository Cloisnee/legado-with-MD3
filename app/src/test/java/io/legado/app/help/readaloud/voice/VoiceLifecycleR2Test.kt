package io.legado.app.help.readaloud.voice

import io.legado.app.support.importBooksZip
import io.legado.app.help.readaloud.cardfirst.manifest
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.playback.ReadAloudAudioCacheKeys
import android.app.Application
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.domain.usecase.SynthesizeChapterAudioUseCase
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.analysis.queueRefs
import io.legado.app.help.readaloud.cardfirst.ScriptOutcome
import io.legado.app.help.readaloud.playback.AudioCachePublisher
import io.legado.app.help.readaloud.playback.isUsableCacheFile
import io.legado.app.help.readaloud.playback.LoudnessNormalizer
import io.legado.app.help.readaloud.playback.SpeechVoiceSource
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit

/** All HTTP stays on MockWebServer. Audio is silent, structurally valid test data. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class VoiceLifecycleR2Test {
    private val silent = requireNotNull(javaClass.getResourceAsStream("/r3/quiet.mp3")).use { it.readBytes() }
    private val wav = ByteBuffer.allocate(44+144000).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".encodeToByteArray()); putInt(36+144000); put("WAVEfmt ".encodeToByteArray()); putInt(16)
        putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
        put("data".encodeToByteArray()); putInt(144000)
    }.array()
    private val b64 = Base64.getEncoder().encodeToString(wav)
    private val design = template("01_design")
    private val clone = template("02_clone")
    private fun template(n:String) = VoiceTemplate.parse(javaClass.getResourceAsStream("/r2/$n.json")!!.use { it.readBytes() })
    private fun MockWebServer.wire(path:String) = requireNotNull(takeRequest(4,TimeUnit.SECONDS)).also {
        assertEquals("POST",it.method); assertEquals(path,it.target)
    }
    private fun MockWebServer.mp3() = enqueue(MockResponse.Builder().addHeader("Content-Type","audio/mpeg").body(Buffer().write(silent)).build())
    private fun MockWebServer.answer(body:String, code:Int=200) = enqueue(MockResponse.Builder().code(code).body(body).build())
    private suspend fun CardFirstIntegrationFixture.bind(s:MockWebServer, fish:Boolean=false) {
        val original = models.load()
        val api = s.url("/relay/").toString()
        val templates = listOf(design,clone)
        val endpoints = templates.mapIndexed { i,t -> AiProvider("p$i", "relay$i",api,"loopback",kind=t.kind,
            platform="custom",voiceProtocol=if (!fish) t.id else if (i==0) "fish_vd" else "fish_compat") }
        val entries = endpoints.mapIndexed { i,p -> AiModelEntry("m$i",p.id,"voice$i",
            if (!fish) "demo-$i" else if(i==0) "voice-design-1" else "fish-audio/s3-pro-free",testOk=true,timeoutMs=0,validateRetries=0) }
        assertTrue(models.save(original.copy(providers=original.providers+endpoints,models=original.models+entries,
            voiceTemplates=if(fish) emptyList() else templates)))
        aloud.update { it.copy(enableCoreVoiceDesign=true, useMultiSpeaker=true, ttsMaxRetry=1) }
        assertTrue(models.updateStage("synthVoiceDesign",listOf("m0")))
        assertTrue(VoiceDesignRouteResolver.resolve(aloud.currentSettings,models.load()) is VoiceDesignRouteState.MissingCloneModel)
        assertTrue(models.updateStage("synthVoiceClone",listOf("m1")))
        assertNotNull(routes.current());assertEquals(0,s.requestCount)
    }
    private fun local(block:suspend (CardFirstIntegrationFixture, MockWebServer) -> Unit) = runBlocking {
        MockWebServer().use { s -> s.start(); CardFirstIntegrationFixture().use { f -> block(f,s) } }
    }
    @Test fun twoTemplatesPersistBindExecuteAndInvalidateWithoutChangingOtherStages() = local { f,s ->
        f.bind(s)
        val cfg = AiModelRepository(f.app).load()
        val d = cfg.queueRefs("synthVoiceDesign").single()
        val c = cfg.queueRefs("synthVoiceClone").single()
        assertEquals(design,d.provider.voiceTemplate);assertEquals(clone,c.provider.voiceTemplate)
        assertTrue(f.models.commitTemplate(cfg,clone,false));assertEquals(cfg,f.models.load())
        assertNull(VoiceSynthPlatforms.resolve(c.provider.copy(kind="voice_design")))
        assertTrue(VoiceSynthPlatforms.probeProvider(c.provider).message.contains("未验证合成"))
        assertEquals(0,s.requestCount)
        s.answer("""{"result":{"items":[{"audio":"$b64","transcript":"$SAMPLE"}]}}""")
        val phrase = "低声\n不替换{{model}}，他说：\"慢\"。"
        val original = f.designClients.design(d,phrase)
        assertArrayEquals(wav,original.audioBytes);assertEquals(SAMPLE,original.refTranscript)
        val req = s.wire("/relay/voice/design")
        assertEquals("Bearer loopback",req.headers["Authorization"]);assertEquals("demo-0",req.headers["X-Model"])
        val sent = JSONObject(req.body!!.utf8());assertEquals(phrase,sent.getString("prompt"));assertEquals(SAMPLE,sent.getString("sample"))
        assertEquals(false,sent.get("stream"));assertEquals(1,sent.get("n"))
        s.mp3()
        val clip = VoiceSynthClients().synthesize(c,phrase,"惊喜","柔和",wav,SAMPLE,"",0)
        assertArrayEquals(silent,clip)
        val vc = s.wire("/relay/voice/speech");assertNull(vc.headers["Authorization"]);assertEquals("loopback",vc.headers["x-api-key"])
        val content = JSONObject(vc.body!!.utf8()); assertEquals(phrase,content.getString("input"))
        val reference = content.getJSONArray("references").getJSONObject(0)
        assertEquals(b64,reference.getString("audio"));assertEquals("audio/wav",reference.getString("mime"));assertEquals(SAMPLE,reference.getString("text"))
        assertEquals("惊喜",content.getJSONObject("delivery").getString("emotion")); assertEquals("柔和",content.getJSONObject("delivery").getString("notes"))
        val revision = VoiceTemplate.parse(clone.source.replace("/voice/speech","/voice/speak").encodeToByteArray())
        assertNotEquals(clone.revision,revision.revision)
        assertTrue(f.models.commitTemplate(cfg,revision,false))
        assertFalse(f.models.commitTemplate(cfg,clone,true))
        val latest = AiModelRepository(f.app).load()
        assertEquals(setOf("synthVoiceClone"),latest.invalidVoiceStages)
        assertTrue(latest.queueRefs("synthVoiceClone").isEmpty());assertNull(f.routes.current())
        assertEquals(d,latest.queueRefs("synthVoiceDesign").single());assertEquals(cfg.stages.stage1,latest.stages.stage1)
        assertNull(latest.models.single { it.id=="m1" }.testOk)
        assertFalse(f.models.updateModelTest("m1",true,1,"late",expected=c.model to c.provider))
        assertTrue(f.models.updateStage("synthVoiceClone",listOf("m1")))
        assertEquals(revision,f.routes.current()?.clone?.provider?.voiceTemplate)
        assertTrue(f.models.commitTemplate(f.models.load(),revision,true));assertNull(f.routes.current());assertEquals(2,s.requestCount)
        println("J01/J02/J04/J07 design=POST:1 clone=POST:1 import=0 stale=denied")
    }
    @Test fun displayNameIsHarmlessButAccountAndAddressChangesRejectLateResults() = local { f,s ->
        f.bind(s)
        val before = f.models.load()
        val first = requireNotNull(f.routes.current())
        fun AiModelsConfig.edit(change:(AiProvider)->AiProvider) = copy(providers=providers.map { if (it.id=="p0") change(it) else it })
        assertTrue(f.models.save(before.edit { it.copy(name="新名字") }))
        assertEquals(first.stamp,f.routes.current()?.stamp)
        val same = f.models.load()
        assertEquals(true,same.models.single { it.id=="m0" }.testOk)
        for (mode in listOf("account","url","protocol","kind","platform")) {
            val old = f.models.load()
            val pair = old.models.single { it.id=="m0" } to old.providers.single { it.id=="p0" }
            val next = old.edit { when(mode) {
                "account" -> it.copy(apiKey="changed")
                "url" -> it.copy(baseUrl=s.url("/prefix/").toString())
                "protocol" -> it.copy(voiceProtocol="auto")
                "kind" -> it.copy(kind="voice_clone")
                else -> it.copy(platform="mimo_vd")
            } }
            assertTrue(f.models.save(next))
            val changed = f.models.load()
            assertNotEquals(pair.second.voiceEpoch,changed.providers.single { it.id=="p0" }.voiceEpoch)
            assertNull(changed.models.single { it.id=="m0" }.testOk); assertEquals(listOf("m1"),changed.stages.synthVoiceClone)
            assertTrue(changed.stages.synthVoiceDesign.isEmpty()); assertNull(f.routes.current()?.design); assertNotNull(f.routes.current()?.clone)
            assertFalse(f.models.updateModelTest("m0",true,1,"late",expected=pair))
            assertTrue(f.models.save(changed.edit { pair.second }));assertTrue(f.models.updateStage("synthVoiceDesign",listOf("m0")))
            assertNotNull(f.routes.current()); assertTrue(f.models.updateModelTest("m0",true,2,"test"))
        }
        val exported = f.models.exportJson()
        assertTrue(f.models.importJson(exported.replace("loopback","updated")).first)
        assertNull(f.routes.current());assertEquals(0,s.requestCount)
    }
    @Test fun fishWavAuditionCloningRetrySkipAndReplacementRoundTrip() = local { f,s ->
        f.bind(s,fish=true)
        val key = f.bookKey
        val actor = f.room.cards.createCard(key,"演员","核心","女","青年",0, emptyList(), manualType=true)
        assertEquals("核心",actor.roleType)
        assertEquals("路人",f.wordLibrary.snapshot().decide("演员","核心").type)
        val id = actor.internalId
        s.answer("""{"candidates":[{"audio_base64":"$b64","transcript":"$SAMPLE"}]}""")
        f.designs.redesign(key,id).getOrThrow()
        assertEquals(SAMPLE,JSONObject(s.wire("/relay/v1/voice-design").body!!.utf8()).getString("reference_text"))
        val row = requireNotNull(f.room.cards.voice(id))
        val ref = requireNotNull(f.aiVoice.preview(row))
        assertEquals("wav",ref.extension);assertArrayEquals(wav,ref.readBytes());assertEquals(9,f.designs.referenceSeconds(key,row.localRefPath))
        assertEquals(SAMPLE,row.refTranscript)
        val voice = requireNotNull(f.aiVoice.voice(row,f.routes.current()))
        val path = File(f.app.cacheDir,"line.mp3").also { it.delete() }
        suspend fun line(text:String) = f.aiVoice.synthesize(voice,text,"平静","轻缓",path)
        repeat(2) { s.answer("{}",503) }
        val failed = line("不能换声的句子")
        assertFalse(failed.ok);assertTrue(failed.reason.orEmpty().contains("重试 1 次"));assertFalse(path.exists())
        assertEquals(row,f.room.cards.voice(id));assertEquals(3,s.requestCount)
        s.mp3();assertTrue(line("下一句").ok);assertArrayEquals(silent,path.readBytes())
        for (text in listOf("不能换声的句子","不能换声的句子","下一句")) {
            val sent = JSONObject(s.wire("/relay/compat/v1/audio/speech").body!!.utf8())
            assertEquals("[轻缓] $text",sent.getString("input"))
            val item=sent.getJSONObject("provider").getJSONObject("options").getJSONObject("fish-audio").getJSONArray("references").getJSONObject(0)
            assertEquals(SAMPLE,item.getString("text"));assertEquals(b64,item.getString("audio"))
        }
        s.answer("""{"candidates":[{"audio_base64":"$b64","transcript":"不匹配"}]}""")
        assertTrue(f.designs.redesign(key,id).isFailure);s.wire("/relay/v1/voice-design")
        assertEquals(row,f.room.cards.voice(id));assertArrayEquals(wav,ref.readBytes())
        val out = ByteArrayOutputStream()
        assertEquals(1,f.maintenance.exportBooksZip(listOf(key),out,BookZipExportOptions(true,true,true,true)))
        val result=f.maintenance.importBooksZip(out.toByteArray().inputStream());assertTrue(result.second,result.first)
        val imported = requireNotNull(f.room.cards.voice(id))
        assertEquals(row.refTranscript,imported.refTranscript); assertArrayEquals(wav,f.aiVoice.preview(imported)!!.readBytes())
        ref.writeText("ID3x");assertNull(f.aiVoice.preview(imported));assertFalse(f.aiVoice.current(voice))
        assertEquals(ReadAloudVoice.ENGINE_AI_VOICE,f.aiVoice.voice(imported,null)?.engineType)
        assertFalse(line("坏参考").ok);assertArrayEquals(silent,path.readBytes());assertEquals(5,s.requestCount)
        println("B05/B07/B09/B13 WAV=9s clone=3 failed=2 next=1 wrongTranscript=denied invalidRef=0")
    }
    @Test fun batchExhaustionCountsEachCueOnceWithoutPoolOrSuccessCache() = local { f,s ->
        f.cacheChapters(0..0)
        val t = requireNotNull(f.textProvider.load(f.book,0,allowDownload=false))
        val input = f.input().copy(contentHash=t.contentHash, paragraphs=t.paragraphs, prevText=t.prevText,nextText=t.nextText,matchesContent=t.matchesContent)
        assertTrue(f.pipeline.ensureScript(input,AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
        f.bind(s)
        val key=f.bookKey
        val actor=f.room.cards.cards(key).single()
        s.answer("""{"result":{"items":[{"audio":"$b64"}]}}""")
        f.designs.redesign(key,actor.internalId).getOrThrow();s.wire("/relay/voice/design")
        val binding=f.room.cards.voice(actor.internalId)
        val source = object:SpeechVoiceSource {
            override suspend fun byTag(tag:String):ReadAloudVoice? = error("不能向音色池借音")
            override suspend fun narrator() = ReadAloudVoice("n","fixture","n","n","旁白")
            override suspend fun defaultDialog(gender:String,seed:Int):ReadAloudVoice? = error("不能换默认对白")
        }
        val build = BuildSpeechPlanUseCase(f.room.cards,source,f.aiVoice,f.designs)
        val rows=f.room.builds.segments(requireNotNull(f.room.chapters.build(key,f.sourceKey,0)?.analysisId))
        val plan=build(key,rows)
        assertTrue(plan.isNotEmpty()); assertTrue(plan.all { it.voice?.engineType==ReadAloudVoice.ENGINE_AI_VOICE && it.fallbackVoices.isEmpty() })
        val cache=ReadAloudAudioCacheRepository(f.app)
        val batch=SynthesizeChapterAudioUseCase(cache,f.catalog,f.textProvider,f.room.builds,RaDirectionRepository(f.db.raDirectionDao),build,f.aloud,LoudnessNormalizer(f.app),f.aiVoice)
        repeat(rows.size*2) { s.answer("{}",503) }
        val priorId = io.legado.app.constant.AppLog.logs.lastOrNull()?.id ?: 0L
        val result=batch(key,0)
        val logged = io.legado.app.constant.AppLog.logs.filter { it.id > priorId && it.detail != null }
        assertEquals(plan.map { it.segment.text }, logged.map { it.detail })
        assertTrue(logged.all { "批量合成" in it.message && "重试 1 次" in it.message && it.detail!! !in it.message })
        assertEquals(rows.size,result.failed);assertEquals(0,result.done);assertEquals(0,result.skipped);assertTrue(result.files.isEmpty())
        assertEquals(1+rows.size*2,s.requestCount);assertEquals(binding,f.room.cards.voice(actor.internalId))
        assertFalse(cache.bookDir(key).walk().any { it.name.contains(".part_") || it.extension=="mp3" })
        assertTrue(f.models.updateStage("synthVoiceClone",emptyList()))
        assertNull(f.routes.current());assertTrue(build(key,rows).all { it.voice?.engineType==ReadAloudVoice.ENGINE_AI_VOICE && it.fallbackVoices.isEmpty() })
        println("B08 cues=${rows.size} failed=${result.failed} cache=${result.files.size} http=${s.requestCount-1}")
    }
    @Test fun singleMossPermitSurvivesWaiterCancellationAndReleases() = runBlocking {
        val p=AiProvider("p","relay","https://api.mosi.cn/v1/","mock",kind="voice_design",platform="custom",maxConcurrency=8)
        val limit=VoiceSynthLimiter()
        val ready=CompletableDeferred<Unit>(); val release=CompletableDeferred<Unit>()
        val first=launch { limit.limited(p) { ready.complete(Unit);release.await() } }
        ready.await()
        var count=0
        val waiting=launch(start=CoroutineStart.UNDISPATCHED) { limit.limited(p.copy(id="other")) { count++ } }
        assertEquals(0,count);waiting.cancelAndJoin();release.complete(Unit);first.join()
        withTimeout(3000) { limit.limited(p) { count++ } };assertEquals(1,count)
    }
    @Test fun cloudJournalRecoversAfterRestartAndKeepsForeignAccountPending() = local { f,s ->
        f.enableDesign(s.url("/v1").toString(),true)
        val current = requireNotNull(requireNotNull(f.routes.current()).design)
        val owner=current.provider.owner
        val file=File(f.base,"_store/pending_cloud_voice_deletes.json")
        val actor=f.room.cards.createCard(f.bookKey,"林青","核心","女","青年",0,emptyList())
        val op="${f.bookKey}:${actor.internalId}:0:${current.model.modelId}"
        f.cloud.remember(owner,op,"resumable")
        f.cloud.remember(owner,"lost:deleted:0:model","orphan")
        f.cloud.remember("vd@earlier-account","","foreign")
        f.cloud.replay().join();assertEquals(0,s.requestCount)
        val next=CloudVoiceDeletes(f.app,f.models,f.designClients,f.db)
        try {
            for ((code,text) in listOf(404 to "{}",200 to """{"success":false}""",404 to """{"code":"VoiceNotExist"}""")) {
                s.answer(text,code);next.replay().join()
                val input=JSONObject(s.wire("/api/v1$CUSTOMIZE").body!!.utf8()).getJSONObject("input")
                assertEquals("orphan",input.getString("voice_id"));assertEquals("delete_voice",input.getString("action"))
                assertEquals(!text.contains("VoiceNotExist"),file.readText().contains("orphan"))
            }
            assertEquals("resumable",next.pending(owner,op));assertTrue(file.readText().contains("foreign"))
            next.replay().join();assertEquals(3,s.requestCount)
        } finally { next.close() }
    }
    @Test fun cloudCloneRetainsOnlyThePreviewAndReleasesTemporarySlots() = local { f,s ->
        f.enableDesign(s.url("/v1").toString(),true)
        assertTrue(f.models.updateStage("synthVoiceClone",listOf("vc")))
        val actor=f.room.cards.createCard(f.bookKey,"林青","核心","女","青年",0,emptyList())
        val id=actor.internalId
        for (take in listOf("first","missing")) {
            val output=JSONObject().put("voice_id",take)
            if(take=="first") output.put("preview_audio",JSONObject().put("data",b64).put("transcript",SAMPLE))
            s.answer(JSONObject().put("output",output).toString());s.answer("""{"output":{"status":"OK"}}""");s.answer("""{"success":true}""")
            assertEquals(take=="first",f.designs.redesign(f.bookKey,id).isSuccess)
            for (op in listOf("create_voice","query_voice","delete_voice")) {
                val input=JSONObject(s.wire("/api/v1$CUSTOMIZE").body!!.utf8()).getJSONObject("input")
                assertEquals(op,input.getString("action"));if(op!="create_voice") assertEquals(take,input.getString("voice_id"))
            }
            withTimeout(5000) { while(File(f.base,"_store/pending_cloud_voice_deletes.json").readText().contains(take)) delay(20) }
            val row=requireNotNull(f.room.cards.voice(id));assertEquals("design_local",row.voiceMode);assertEquals("",row.cloudVoiceId)
            assertEquals(SAMPLE,row.refTranscript);assertArrayEquals(wav,f.aiVoice.preview(row)!!.readBytes())
        }
        assertEquals(6,s.requestCount)
    }
    @Test fun malformedCachesAndCancelledPublicationsNeverReplaceGoodAudio() = local { f,s ->
        val dir=File(f.app.cacheDir,"cache-validation").apply { mkdirs() }
        val cache=File(dir,"cue.mp3")
        for (bad in listOf(byteArrayOf(),ByteArray(43),"ID3x".encodeToByteArray(),"<html>missing".encodeToByteArray(),
            "\uFEFF  {\"error\":true}".encodeToByteArray(),silent.copyOf(silent.size-1),wav.copyOf(44),wav.copyOf(47))) {
            cache.writeBytes(bad);assertFalse(cache.isUsableCacheFile())
        }
        cache.writeBytes(wav);assertTrue(cache.isUsableCacheFile())
        cache.writeBytes(silent);assertTrue(cache.isUsableCacheFile())
        val generation=f.room.builds.generation()
        suspend fun publish(v:Boolean, block:suspend(File)->String?) = AudioCachePublisher.synthesize(f.room.builds,f.bookKey,0,generation,cache,{v},block)
        assertNotNull(publish(false) { it.writeBytes(wav);null })
        assertEquals("failure",publish(true) { it.writeText("bad");"failure" })
        coroutineScope {
            val written=CompletableDeferred<Unit>()
            val job=launch { publish(true) { it.writeBytes(wav);written.complete(Unit);awaitCancellation() } }
            withTimeout(5000) { written.await() };job.cancelAndJoin()
        }
        assertArrayEquals(silent,cache.readBytes());assertEquals(listOf("cue.mp3"),dir.list()!!.toList())
        assertEquals(0,s.requestCount)
    }
    @Test fun missingCloudPreviewTranscriptFileAccountOrDesignNeverFallsBackOrPays() = local { f, s ->
        f.enableDesign(s.url("/v1").toString(), true)
        val k = f.bookKey
        val id = f.room.cards.createCard(k, "林秋", "核心", "女", "青年", 0, emptyList()).internalId
        val relative = VoiceRefAudioProcessor.path(k, id, "wav")
        val cloud = io.legado.app.data.entities.readaloud.RaCardVoiceEntity(id, k, voiceMode = "design_cloud",
            cloudVoiceId = "test-foreign-id", designProviderId = "not-this-account", refTranscript = SAMPLE)
        val out = File(f.app.cacheDir, "$id-failed.mp3")
        suspend fun rejected(row: io.legado.app.data.entities.readaloud.RaCardVoiceEntity, why: String) {
            f.room.cards.bindVoice(row)
            val voice = requireNotNull(f.aiVoice.voice(row, f.routes.current()))
            assertEquals(ReadAloudVoice.ENGINE_AI_VOICE, voice.engineType)
            assertFalse(f.aiVoice.current(voice))
            val result = f.aiVoice.synthesize(voice, "绝不换池", "", "", out)
            assertEquals("$why（未请求）", result.reason)
            assertEquals(0, result.retries); assertEquals(0, s.requestCount)
            assertFalse(out.exists()); assertEquals(row, f.room.cards.voice(id))
        }
        rejected(cloud, "原设计账号或区域不匹配")
        assertTrue(f.models.updateStage("synthVoiceDesign", emptyList()))
        rejected(cloud, "未配置声音设计模型，无法使用原云端声线")
        assertTrue(f.models.updateStage("synthVoiceClone", listOf("vc")))
        rejected(cloud, "需要本地参考音或重新设计")
        val broken = cloud.copy(localRefPath = relative)
        rejected(broken, "本地参考音文件缺失")
        File(f.base, relative).apply { parentFile!!.mkdirs(); writeBytes(wav.copyOf(44)) }
        rejected(broken, "本地参考音损坏或格式不支持")
        File(f.base, relative).writeBytes(wav)
        rejected(broken.copy(refTranscript = ""), "缺少参考音逐字稿")
    }

    @Test fun cloudSampleSurvivesDesignRemovalPortableImportAndMixedModelRetries() = local { f,s ->
        f.enableDesign(s.url("/v1").toString(),true)
        val k = f.bookKey
        val actor = f.room.cards.createCard(k,"林青","核心","女","青年",0,emptyList())
        s.answer("""{"output":{"voice_id":"cloud-local-only","preview_audio":{"data":"$b64"}}}""")
        s.answer("{}",503); s.answer("""{"output":{"status":"OK"}}""")
        f.designs.redesign(k,actor.internalId).getOrThrow()
        for (op in listOf("create_voice","query_voice","query_voice")) {
            val msg = JSONObject(s.wire("/api/v1$CUSTOMIZE").body!!.utf8()).getJSONObject("input")
            assertEquals(op,msg.getString("action"))
            if(op != "create_voice") assertEquals("cloud-local-only", msg.getString("voice_id"))
        }
        val row = requireNotNull(f.room.cards.voice(actor.internalId))
        assertEquals("design_cloud",row.voiceMode); assertArrayEquals(wav,f.aiVoice.preview(row)!!.readBytes())
        assertTrue(f.models.updateStage("synthVoiceClone",listOf("vc")))
        val voice = requireNotNull(f.aiVoice.voice(row,f.routes.current()))
        assertTrue(f.models.updateStage("synthVoiceDesign", emptyList()))
        assertTrue(f.aiVoice.current(voice)); assertNull(f.routes.current()?.design)
        assertTrue(f.aiVoice.unavailable(row.copy(localRefPath=""),f.routes.current()).contains("需要本地参考"))
        assertTrue(f.aiVoice.unavailable(row.copy(refTranscript=""),f.routes.current()).contains("逐字稿"))
        val zip = ByteArrayOutputStream(); f.maintenance.exportBooksZip(listOf(k),zip,BookZipExportOptions(true,false,false,false))
        assertEquals(row,f.room.cards.voice(actor.internalId))
        assertEquals(1,f.maintenance.estimateExportSizeBytes(listOf(k),BookZipExportOptions(false)).omittedVoices.size)
        s.answer("""{"success":true}""")
        val imported = f.maintenance.importBooksZip(zip.toByteArray().inputStream()); assertTrue(imported.second,imported.first)
        assertEquals("delete_voice",JSONObject(s.wire("/api/v1$CUSTOMIZE").body!!.utf8()).getJSONObject("input").getString("action"))
        val local = requireNotNull(f.room.cards.voice(actor.internalId))
        assertEquals("design_local",local.voiceMode); assertEquals("",local.cloudVoiceId); assertEquals(SAMPLE,local.refTranscript)
        assertArrayEquals(wav,f.aiVoice.preview(local)!!.readBytes()); assertEquals(9,f.designs.referenceSeconds(k,local.localRefPath))
        val next = requireNotNull(f.aiVoice.voice(local,f.routes.current()))
        val dest = File(f.app.cacheDir,"cloned-line.mp3")
        val encoded = Base64.getEncoder().encodeToString(silent)
        s.answer("{}",429); repeat(2) { s.answer("{}") }; s.answer("""{"choices":[{"message":{"audio":{"data":"$encoded"}}}]}""")
        val delivered = f.aiVoice.synthesize(next,"台词","平静","",dest)
        assertTrue(delivered.ok); assertEquals(3, delivered.retries)
        repeat(4) { assertTrue(s.wire("/api/v1/chat/completions").body!!.utf8().contains("base64")) }
        repeat(2) { s.answer("{}",429) }; assertFalse(f.aiVoice.synthesize(next,"限流","","",dest).ok)
        for (status in listOf(401,403,429,200)) {
            s.answer("""{"error":{"code":"insufficient_quota","message":"private-key"},"request_id":"demo"}""",status)
            val reason = f.aiVoice.synthesize(next,"失败","","",dest).reason.orEmpty()
            assertTrue(reason, "request_id=demo" in reason && "private-key" !in reason)
        }
        assertEquals(14,s.requestCount)
    }

    @Test fun unconfirmedCreateSurvivesRestartAndBlocksOnlyItsOwnActor() = local { f,s ->
        f.enableDesign(s.url("/v1").toString(),true)
        val k=f.bookKey; val id=f.room.cards.createCard(k,"新人物","核心","女","青年",0,emptyList()).internalId
        s.answer("{}",503)
        f.designs.ensureDesigned(k,listOf(id),f.room.gate.generation(),true)
        f.designs.ensureDesigned(k,listOf(id),f.room.gate.generation())
        assertEquals(1,s.requestCount)
        val designRef = requireNotNull(f.routes.current()?.design)
        val owner = designRef.provider.owner
        f.cloud.markSubmitted(owner,"other")
        val after = CloudVoiceDeletes(f.app,f.models,f.designClients,f.db)
        try {
            for(op in listOf("$k:$id:0:${designRef.model.modelId}","other"))
                assertTrue(runCatching { after.pending(owner,op) }.exceptionOrNull()?.message.orEmpty().contains("未确认"))
            assertNull(after.pending(owner,"unrelated"))
        } finally { after.close() }
    }

    @Test fun failedDeploymentIsReleasedButQueryDenialResumesOnlyItsOwnId() = local { f,s ->
        f.enableDesign(s.url("/v1").toString(), true)
        val k = f.bookKey
        val id = f.room.cards.createCard(k,"林语","核心","女","青年",0,emptyList()).internalId
        val ref = requireNotNull(f.routes.current()?.design)
        val operation = "$k:$id:0:${ref.model.modelId}"
        fun command(action: String) {
            val input = JSONObject(s.wire("/api/v1$CUSTOMIZE").body!!.utf8()).getJSONObject("input")
            assertEquals(action, input.getString("action"))
            if (action != "create_voice") assertEquals("slot-one", input.getString("voice_id"))
        }
        s.answer("""{"output":{"voice_id":"slot-one","preview_audio":{"data":"$b64"}}}""")
        s.answer("""{"request_id":"deny-id","output":{"code":"PermissionDenied","message":"private-echo"}}""")
        val diagnostic = f.designs.redesign(k, id).exceptionOrNull()?.message.orEmpty()
        assertTrue(diagnostic, "查询 POST" in diagnostic && "code=PermissionDenied" in diagnostic && "request_id=deny-id" in diagnostic)
        assertFalse("private-echo" in diagnostic); assertNull(f.room.cards.voice(id))
        command("create_voice"); command("query_voice")
        assertEquals("slot-one", f.cloud.pending(ref.provider.owner, operation))
        assertArrayEquals(wav, f.cloud.preview(ref.provider.owner, "slot-one"))
        s.answer("""{"output":{"voice_id":"slot-one","status":"FAILED"}}""")
        s.answer("""{"success":true}""")
        f.designs.ensureDesigned(k, listOf(id), f.room.gate.generation())
        command("query_voice"); command("delete_voice")
        f.cloud.replay().join()
        assertNull(f.cloud.preview(ref.provider.owner, "slot-one"))
        val after = CloudVoiceDeletes(f.app, f.models, f.designClients, f.db)
        try {
            val failure = runCatching { after.pending(ref.provider.owner, operation) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("部署失败"))
        } finally { after.close() }
        f.designs.ensureDesigned(k, listOf(id), f.room.gate.generation())
        assertNull(f.room.cards.voice(id)); assertEquals(4, s.requestCount)
        s.answer("""{"output":{"voice_id":"explicit-redesign"}}""")
        s.answer("""{"output":{"status":"OK"}}""")
        f.designs.redesign(k,id).getOrThrow()
        assertEquals("explicit-redesign", f.room.cards.voice(id)?.cloudVoiceId); assertEquals(6, s.requestCount)
    }

    @Test fun portableCloudPreviewAndBorrowerReachANewDatabaseAndUseOnlyClone() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            val key = "r3-portable-book"
            val out = ByteArrayOutputStream()
            val ids = CardFirstIntegrationFixture().use { f ->
                val ids = listOf("原身", "化身").map { f.room.cards.createCard(key,it,"核心","女","青年",0,emptyList()).internalId }
                val path = f.refs.save(key, ids.first(), VoiceRefAudioProcessor.normalize(wav))
                val binding = io.legado.app.data.entities.readaloud.RaCardVoiceEntity(ids.first(),key,voiceMode="design_cloud",
                    cloudVoiceId="private-cloud-resource",localRefPath=path,refTranscript=SAMPLE,designProviderId="origin",designModelId="model")
                f.room.cards.bindVoice(binding)
                f.room.cards.bindVoice(binding.copy(internalCardId=ids.last(),voiceFromCardId=ids.first(),source="voiceFrom"))
                val options = BookZipExportOptions(true,false,false,false)
                assertEquals(1,f.maintenance.exportBooksZip(listOf(key),out,options))
                assertEquals(binding,f.room.cards.voice(ids.first()))
                val book = out.manifest().books.single()
                assertEquals(setOf("voices/"+path.substringAfterLast('/')),book.mediaSha256.keys)
                assertEquals(2,book.cardVoices.size)
                assertTrue(book.cardVoices.all { it.voiceMode=="design_local" && it.cloudVoiceId=="" && it.refTranscript==SAMPLE && it.localRefPath==path })
                java.util.zip.ZipInputStream(out.toByteArray().inputStream()).use { z ->
                    while (true) {
                        val item = z.nextEntry ?: break
                        if (item.name.endsWith(".json")) assertFalse("private-cloud-resource" in z.readBytes().decodeToString())
                    }
                }
                val lean = ByteArrayOutputStream()
                val noRefs = options.copy(includeVoiceRefs=false)
                assertEquals(1,f.maintenance.exportBooksZip(listOf(key),lean,noRefs))
                assertEquals(2,f.maintenance.estimateExportSizeBytes(listOf(key),noRefs).omittedVoices.size)
                assertTrue(lean.manifest().books.single().cardVoices.all { it.voiceMode=="pool" && it.refTranscript=="" && it.localRefPath=="" && it.cloudVoiceId=="" })
                assertTrue(requireNotNull(f.aiVoice.preview(binding)).delete())
                ids
            }
            CardFirstIntegrationFixture().use { f ->
                assertTrue(f.room.cards.cards(key).isEmpty())
                f.enableDesign(s.url("/v1").toString())
                val imported = f.maintenance.importBooksZip(out.toByteArray().inputStream())
                assertTrue(imported.second, imported.first)
                val rows = ids.map { requireNotNull(f.room.cards.voice(it)) }
                assertEquals(ids.first(), rows.last().voiceFromCardId)
                assertEquals(rows.first().localRefPath,rows.last().localRefPath)
                for (v in rows) {
                    assertEquals("design_local",v.voiceMode); assertEquals("",v.cloudVoiceId); assertEquals(SAMPLE,v.refTranscript)
                    val clip = VoiceRefAudioProcessor.normalize(requireNotNull(f.aiVoice.preview(v)).readBytes())
                    assertEquals("wav",clip.ext); assertArrayEquals(wav,clip.bytes); assertEquals(9.0,clip.seconds,0.0)
                }
                val source = object: SpeechVoiceSource {
                    override suspend fun byTag(tag:String):ReadAloudVoice? = error("不得改池")
                    override suspend fun narrator() = ReadAloudVoice("n","fixture","n","n","旁白")
                    override suspend fun defaultDialog(gender:String,seed:Int):ReadAloudVoice? = error("不得换默认声线")
                }
                val build = BuildSpeechPlanUseCase(f.room.cards,source,f.aiVoice,f.designs)
                val lines = ids.mapIndexed { i,id -> RaSegment("l$i","a",key,0,i,0,2,0,"原文",SpeechRoleType.Character,characterId=id) }
                val plan = build(key, lines, cachedScriptGeneration=f.room.gate.generation())
                assertEquals(ids, plan.map { it.voice?.speakerId }); assertTrue(plan.all { it.fallbackVoices.isEmpty() })
                assertEquals(0,s.requestCount)
                val clip = Base64.getEncoder().encodeToString(silent)
                s.answer("""{"choices":[{"message":{"audio":{"data":"$clip"}}}]}""")
                val target = File(f.app.cacheDir,"r3-portable-clone.mp3")
                assertTrue(f.aiVoice.synthesize(requireNotNull(plan.last().voice),"原文","平静","",target).ok)
                assertArrayEquals(silent,target.readBytes()); assertEquals(1,s.requestCount)
                val body = JSONObject(s.wire("/v1/chat/completions").body!!.utf8())
                assertEquals("mimo-v2.5-tts-voiceclone",body.getString("model"))
                assertEquals("data:audio/wav;base64,$b64",body.getJSONObject("audio").getString("voice"))
            }
        }
    }

    @Test fun changingOnlyDesignKeepsCloneKeyButSwitchingCloneRejectsAnInflightReply() = local { f,s ->
        f.bind(s,fish=true)
        val k = f.bookKey
        val id = f.room.cards.createCard(k,"安安","核心","女","青年",0,emptyList()).internalId
        val path = f.refs.save(k,id,VoiceRefAudioProcessor.normalize(wav))
        val row = io.legado.app.data.entities.readaloud.RaCardVoiceEntity(id,k,voiceMode="design_cloud",locked=true,
            cloudVoiceId="previous-cloud",localRefPath=path,refTranscript=SAMPLE,designProviderId="origin",designModelId="model")
        f.room.cards.bindVoice(row)
        val cfg = f.models.load()
        val old = cfg.queueRefs("synthVoiceClone").single()
        val second = old.model.copy(id="m2",modelId="fish-audio/s3-pro")
        assertTrue(f.models.save(cfg.copy(models=cfg.models+second)))
        suspend fun selected() = requireNotNull(f.aiVoice.voice(row, f.routes.current()))
        fun key(v: ReadAloudVoice) = ReadAloudAudioCacheKeys.voiceKey(v,"平静","轻读",SpeechRoleType.Character)
        val initial = selected()
        assertTrue(f.models.updateStage("synthVoiceDesign",emptyList()))
        assertEquals(key(initial),key(selected())); assertTrue(f.aiVoice.current(initial))
        val newId = f.room.cards.createCard(k,"新人","核心","女","青年",0,emptyList()).internalId
        assertEquals("未配置声音设计模型",f.designs.redesign(k,newId).exceptionOrNull()?.message)
        f.designs.ensureDesigned(k, listOf(id,newId), f.room.gate.generation())
        assertEquals(0,s.requestCount)
        val target = File(f.app.cacheDir,"r3-guarded.mp3").apply { writeBytes(silent) }
        coroutineScope {
            val reply = async(Dispatchers.IO) { f.aiVoice.synthesize(initial,"原文","平静","轻读",target) }
            try {
                assertEquals("fish-audio/s3-pro-free",JSONObject(s.wire("/relay/compat/v1/audio/speech").body!!.utf8()).getString("model"))
                assertTrue(f.models.updateStage("synthVoiceClone",listOf("m2")))
            } finally { s.enqueue(MockResponse.Builder().addHeader("Content-Type","audio/mpeg").body(Buffer().write(silent.copyOf(192))).build()) }
            val result = withTimeout(8000) { reply.await() }
            assertFalse(result.ok); assertTrue(result.reason.orEmpty().contains("声线已变更"))
        }
        assertNotEquals(key(initial),key(selected())); assertFalse(f.aiVoice.current(initial))
        assertArrayEquals(silent,target.readBytes()); assertEquals(row,f.room.cards.voice(id)); assertEquals(1,s.requestCount)
        val badDest = File(target,"impossible.mp3")
        s.mp3()
        val failed = f.aiVoice.synthesize(selected(),"原文","平静","轻读",badDest)
        assertFalse(failed.ok); assertTrue(failed.reason.orEmpty().contains("落盘失败")); assertEquals(0,failed.retries)
        assertEquals(2,s.requestCount); assertArrayEquals(wav,requireNotNull(f.aiVoice.preview(row)).readBytes())
    }
}
