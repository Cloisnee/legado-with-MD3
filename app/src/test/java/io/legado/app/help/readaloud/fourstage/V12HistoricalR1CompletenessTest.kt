package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.*
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.analysis.v4.*
import io.legado.app.help.readaloud.playback.SpeechVoiceSource
import io.legado.app.help.readaloud.audio.AudioPlanStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import java.net.InetSocketAddress

/** R1 safety witnesses ported to v1.2. Frozen independent originals remain unchanged.
 * Inputs change only in the test-only fixture; all stream, alias, cross-book and archive assertions stay.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12HistoricalR1CompletenessTest {
    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var builds: RaBuildRepository
    private lateinit var chars: RaCharacterRepository
    private lateinit var words: WordLibraryRepository
    private lateinit var models: AiModelRepository
    private lateinit var config: AnalysisConfigStore
    private lateinit var ai: AiSpeechClient
    private lateinit var archives: RaArchiveService
    private lateinit var planA: RaPlanARepository
    private lateinit var maintenance: RaBookMaintenanceRepository

    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext(); app.injectAsAppCtx(); AudioPlanStore.remember(app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        words = WordLibraryRepository(app)
        chars = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        models = AiModelRepository(app); config = AnalysisConfigStore(app)
        ai = AiSpeechClient(models, config, AiRequestScheduler())
        archives = RaArchiveService(db, builds, chars, ai, models, config)
        planA = RaPlanARepository(db, db.raPlanADao)
        val catalog = ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds)
        maintenance = RaBookMaintenanceRepository(app, db, db.raBuildDao, db.raCharacterDao,
            ReadAloudAudioCacheRepository(app), catalog, builds, planA, db.raDirectionDao)
    }
    @After fun teardown() { db.close() }
    private fun paras(vararg p: String) = p.mapIndexed { i, t -> CanonicalSpeechParagraph(i, t, 0) }
    private fun person(key: String, name: String, says: List<Int>) = JSONObject().apply {
        put("key", key); put("name", name); put("roleType", "核心"); put("says", JSONArray(says)); put("mentions", JSONArray())
        put("aliases", JSONArray()); put("gender", JSONObject("""{"value":"未知","state":"存疑","grade":null,"refs":[]}"""))
        put("age", JSONObject("""{"value":"未知","state":"存疑","grade":null,"refs":[]}"""))
    }
    private fun observe(people: List<JSONObject>, facts: List<JSONObject> = emptyList(), edges: List<JSONObject> = emptyList(), voices: List<JSONObject> = emptyList()) =
        FourStageV12Fixture.upgrade(JSONObject().put("chapters", JSONObject().put("c1", JSONObject().apply {
            put("people", JSONArray(people)); put("facts", JSONArray(facts)); put("edges", JSONArray(edges)); put("risks", JSONArray()); put("voices", JSONArray(voices))
        })).toString())
    private fun fact(key: String, sub: String, group: String = "IDENTITY", refs: String = "[[1,1]]") = JSONObject("""{"key":"$key","sub":"$sub","group":"$group","subKind":"${if(group=="APPEARANCE") "面部特征" else "职业"}","value":"测试事实","grade":"A","refs":$refs}""")
    private fun script(raw: String, n: Int = 2): FourStageRunner.ScriptChapter {
        val text = BatchAnalysisRunner.ChapterText(0, "第1章", paras(*Array(n) { "“台词${it+1}。”" }), "", "", "h")
        val slices = ChapterSlicer.slice(text.paragraphs)
        val lines = ScriptContract.decode(raw, "c1", n)
        return FourStageRunner.ScriptChapter(text, slices, lines.lines,
            ScriptAssembly.assemble(text.paragraphs, slices, lines.lines),0,0,0,"m")
    }
    private val s1two get() = """{"chapters":{"c1":{"lines":{"1":["张三","平静","自然朗读"],"2":["李四","平静","自然朗读"]}}}}"""
    private fun payload(obs: ObservationResult): Stage2Payload {
        val s = script(s1two)
        return ObservationAdapter.toStage2Payload(obs, s.assembly, s.slices, 0)
    }
    private fun ref(url: String): AiSpeechClient.ModelRef {
        return AiSpeechClient.ModelRef(model=AiModelEntry("m","p","m","m",requestAttempts=1,validateRetries=0), provider=AiProvider("p","audit",url,"test"))
    }
    private fun serve(body: (JSONObject) -> Pair<String, Boolean>, action: (String, AtomicInteger) -> Unit) {
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/chat/completions") { ex ->
            calls.incrementAndGet()
            try {
                val req = JSONObject(ex.requestBody.bufferedReader().use { it.readText() })
                val (content,sse) = body(req)
                val bytes = if(sse) content.toByteArray() else JSONObject().put("choices",JSONArray().put(JSONObject().put("message",JSONObject().put("content",content)))).toString().toByteArray()
                ex.responseHeaders.set("Content-Type", if(sse) "text/event-stream" else "application/json")
                ex.sendResponseHeaders(200,bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
            } finally { ex.close() }
        }
        server.start()
        try { action("http://127.0.0.1:${server.address.port}",calls) } finally { server.stop(0) }
    }
    private fun sse(raw: String, finish: String? = "stop") = buildString {
        append("data: "); append(JSONObject().put("choices",JSONArray().put(JSONObject().put("delta",JSONObject().put("content",raw)))).toString()); append("\n\n")
        if(finish != null) { append("data: "); append(JSONObject().put("choices",JSONArray().put(JSONObject().put("delta",JSONObject()).put("finish_reason",finish))).toString()); append("\n\ndata: [DONE]\n\n") }
    }

    private fun archiveReply(req: JSONObject): String {
        val task = JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONObject("chapters").getJSONObject("c1").getJSONArray("tasks").getJSONObject(0)
        return JSONObject().put("chapters",JSONObject().put("c1",JSONObject().put("updates",JSONArray().put(JSONObject().apply{
            put("taskKey",task.getString("taskKey"));put("group","IDENTITY");put("title","身份");put("operation","summarize");put("summary","掌柜");put("sentences",JSONArray().put(JSONObject().put("text","他是掌柜。").put("proofKeys",JSONArray().put("p1"))));put("periods",JSONArray())
        })))).toString()
    }
    private fun pipeline(): SpeechAnalysisPipelineV4 {
        val identity=RaBookIdentityRepository(db,db.raBuildDao,db.bookDao,builds)
        val catalog=ReadAloudCatalogRepository(db.bookDao,db.bookChapterDao,db.raBuildDao,builds)
        return SpeechAnalysisPipelineV4(identity,builds,chars,RaDirectionRepository(db.raDirectionDao),catalog,
            IdentityResolver(chars,words),VoiceCastingService(ReadAloudVoicePoolRepository(app),chars),words,models,ai,config,planA,archives)
    }
    @Test fun f01_parent_3A_fence_cancels_S4_response_and_write() {
        val started=java.util.concurrent.CountDownLatch(1)
        val release=java.util.concurrent.CountDownLatch(1)
        val finished=java.util.concurrent.CountDownLatch(1)
        val s4Calls=AtomicInteger()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/chat/completions") { ex ->
            try {
                val req=JSONObject(ex.requestBody.bufferedReader().use { it.readText() })
                val isS4=req.optString("model")=="s4"
                val content=if(isS4){
                    s4Calls.incrementAndGet();started.countDown()
                    release.await(8,java.util.concurrent.TimeUnit.SECONDS)
                    archiveReply(req)
                }else{
                    val row=JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONObject("chapters").getJSONObject("c1").getJSONArray("rows").getJSONArray(0)
                    if(row.length()==2) """{"chapters":{"c1":{"lines":{"1":["张三","平静","自然朗读"]}}}}"""
                    else observe(listOf(person("L1","张三",listOf(1))),facts=listOf(fact("F1","L1")))
                }
                val bytes=JSONObject().put("choices",JSONArray().put(JSONObject().put("message",JSONObject().put("content",content)))).toString().toByteArray()
                ex.sendResponseHeaders(200,bytes.size.toLong());ex.responseBody.use{it.write(bytes)}
                if(isS4)finished.countDown()
            }catch(e:Exception){finished.countDown()}finally{ex.close()}
        }
        server.start()
        try{runBlocking{
            val rr=ref("http://127.0.0.1:${server.address.port}")
            val m4=rr.model.copy(id="s4",modelId="s4",name="s4")
            models.save(AiModelsConfig(listOf(rr.provider),listOf(rr.model,m4),AiStageAssignments(stage1=listOf("m"),stage2=listOf("m"),archive=listOf("s4"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled=true))
            val gate=AnalysisDispatchFence()
            val idRepo=RaBookIdentityRepository(db,db.raBuildDao,db.bookDao,builds)
            val catalog=ReadAloudCatalogRepository(db.bookDao,db.bookChapterDao,db.raBuildDao,builds)
            val pipe=SpeechAnalysisPipelineV4(idRepo,builds,chars,RaDirectionRepository(db.raDirectionDao),catalog,
                IdentityResolver(chars,words),VoiceCastingService(ReadAloudVoicePoolRepository(app),chars),words,models,ai,config,planA,archives)
            val ctx=AiSchedulerContext(AiTaskKind.STAGE1,AiPriority.P0_CURRENT,"bk_fence",listOf(0),preemptible=false,fence=gate)
            val got=pipe.run("https://audit.invalid/fence","fence","bk_fence","src",0,paras("“张三是掌柜。”"),"","",aiContext=ctx,skipLegacyAudio=true)!!
            assertTrue(started.await(8,java.util.concurrent.TimeUnit.SECONDS))
            gate.close("开播阻断")
            kotlinx.coroutines.delay(1100)
            release.countDown();finished.await(8,java.util.concurrent.TimeUnit.SECONDS)
            val until=System.currentTimeMillis()+5000
            while(db.raArchiveDao.entriesOfBook("bk_fence").isEmpty()&&System.currentTimeMillis()<until)kotlinx.coroutines.delay(30)
            val entries=db.raArchiveDao.entriesOfBook("bk_fence")
            println("F01 fence=${gate.reason} stage3=${got.analysis.status} S4_HTTP=${s4Calls.get()} archiveEntriesAfterFence=${entries.size}")
            assertTrue("parent closed 3A fence must cancel S4 and reject the late reply",entries.isEmpty())
        }}finally{release.countDown();server.stop(0)}
    }

    @Test fun c02_actual_Room_46_soft_fixes_publish_and_45_must_not() {
        var missing=false
        serve({req ->
            val body=JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONObject("chapters").getJSONObject("c1")
            if(body.getJSONArray("rows").getJSONArray(0).length()==2){
                val lines=JSONObject()
                for(i in 1..(if(missing)45 else 46))lines.put(i.toString(),JSONArray().put("张三").put(if(i==2)"三个字" else if(i%2==0)"无语" else "平静").put(when(i){3->"甲".repeat(48);4->"";else->"自然朗读"}))
                JSONObject().put("chapters",JSONObject().put("c1",JSONObject().put("lines",lines))).toString() to false
            }else observe(listOf(person("L1","张三",(1..46).toList()))) to false
        }) {url,calls -> runBlocking{
            models.save(AiModelsConfig(listOf(ref(url).provider),listOf(ref(url).model),AiStageAssignments(stage1=listOf("m"),stage2=listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled=false))
            val text=paras(*Array(46){"“台词${it+1}。”"})
            val got=pipeline().run("https://audit.invalid/46","46","bk_good46","src",0,text,"","",skipLegacyAudio=true)!!
            assertEquals(46,builds.segments(got.analysis.id).size)
            val plan=db.raDirectionDao.plan(got.analysis.id,"LINE_PERFORMANCE")!!
            val lines=db.raDirectionDao.lines(plan.id)
            val byId=lines.associateBy{it.segmentId}
            val segs=builds.segments(got.analysis.id)
            assertEquals("平静",byId[segs[1].id]!!.emotionTag)
            assertEquals(40,byId[segs[2].id]!!.instruction.codePointCount(0,byId[segs[2].id]!!.instruction.length))
            assertEquals("自然朗读",byId[segs[3].id]!!.instruction)
            assertEquals("无语",byId[segs[5].id]!!.emotionTag)
            missing=true
            val bad=pipeline().run("https://audit.invalid/45","45","bk_bad45","src",0,text,"","",skipLegacyAudio=true)
            assertNull(bad)
            assertTrue(planA.checkpoint("bk_bad45","src",0,SpeechIdentity.chapterContentHash(text),"SCRIPT_OK",builds.generation())==null)
            println("C02 46/46 READY softEmotion=1 instruction40+empty repaired;45/46 blocked;HTTP=${calls.get()}")
        }}
    }
    @Test fun c03_283_and_406_plain_S1_have_exact_number_set() {
        for(n in listOf(283,406))serve({req ->
            val lines=JSONObject();for(i in 1..n) lines.put(i.toString(),JSONArray().put("旁白"))
            JSONObject().put("chapters",JSONObject().put("c1",JSONObject().put("lines",lines))).toString() to false
        }){url,calls -> runBlocking{
            val text=BatchAnalysisRunner.ChapterText(0,"第1章",paras(*Array(n){"片段$it。"}),"","","h$n")
            val accepted=FourStageRunner(ai).scripts(listOf(text),listOf(ref(url)),"test",AiSchedulerContext(AiTaskKind.STAGE1,AiPriority.P0_CURRENT,"bk",listOf(0),preemptible=false)){}
            assertEquals((1..n).toList(),accepted.getValue(0).lines.map{it.sliceNo})
            assertEquals(1,calls.get());println("C03 n=$n rows=$n HTTP=${calls.get()}")
        }}
    }

    @Test fun d01_v12_relation_value_endpoint_grade_and_evidence_survive_adapter() {
        val relation = JSONObject("""{"key":"F1","sub":"L1","group":"RELATION","subKind":"关系类型","value":"师徒","other":"L2","grade":"A","refs":[[1,1],[2,2]]}""")
        val decoded = ObservationContract.decode(observe(listOf(person("L1", "张三", listOf(1)),
            person("L2", "李四", listOf(2))), facts = listOf(relation)), "c1", 2, mapOf(1 to "张三", 2 to "李四"))
        val projected = payload(decoded)
        val evidence = ObservationAssembly.buildEvidence("a", "bk", projected.evidence)
        val stored = ObservationAssembly.collectObservations("bk", 0, projected.speakers,
            mapOf("L1" to "c1", "L2" to "c2"), evidence).second.single()
        assertEquals("师徒", stored.relation)
        assertEquals("李四", stored.targetText)
        assertEquals("c2", stored.targetCharacterId)
        assertEquals("A", stored.grade)
        assertEquals(listOf(1, 2), decoded.people.first().details.relations.single().ev.lines)
        val relationProofs = evidence.filter { it.type == RaEvidenceType.RELATION }
        assertEquals(2, relationProofs.size)
        assertTrue(relationProofs.all { it.grade == "A" && it.support == "DIRECT" })
        // verified is reserved for identity anchors; a social relation must not certify SAME.
        assertTrue(relationProofs.none { it.verified })
        println("D01 v1.2 relation=$stored; deprecated direction/strength intentionally not on the wire")
    }
}
