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

/** R1 seam safety witnesses ported to v1.2. Original frozen audit remains unchanged. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12HistoricalR1SeamsTest {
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
    private suspend fun seedEvidence(book: String="bk_s4", group: String="IDENTITY", number: Int=1, actorId: String?=null): String {
        val actor = actorId ?: chars.ensureCharacter(book,"柳砚","核心","男","青年",0,emptyList(),"ACTIVE","ai","inferred").id
        val aid="a_$book"
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity(aid,book,"src",0,"h",SpeechAnalysisPipelineV4.RESOLVER_VERSION,"RESOLVED"))
        db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("$aid#L1",aid,"L1","[\"柳砚\"]","柳砚",characterId=actor,resolution="RESOLVED")))
        db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("e_$number",book,aid,1,0,0,6,"渡口掌柜柳砚","ATTRIBUTE",subjectLocalId="$aid#L1",objectText="职业$number",groupKey=group,subKind=if(group=="APPEARANCE")"面部特征" else "职业",grade="A",state="已确认")))
        return actor
    }
    private fun pipeline(): SpeechAnalysisPipelineV4 {
        val identity=RaBookIdentityRepository(db,db.raBuildDao,db.bookDao,builds)
        val catalog=ReadAloudCatalogRepository(db.bookDao,db.bookChapterDao,db.raBuildDao,builds)
        return SpeechAnalysisPipelineV4(identity,builds,chars,RaDirectionRepository(db.raDirectionDao),catalog,
            IdentityResolver(chars,words),VoiceCastingService(ReadAloudVoicePoolRepository(app),chars),words,models,ai,config,planA)
    }
    @Test fun s01_cross_source_reuse_preserves_published_slices() {
        serve({req ->
            val row=JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONObject("chapters").getJSONObject("c1").getJSONArray("rows").getJSONArray(0)
            if(row.length()==2) """{"chapters":{"c1":{"lines":{"1":["张三","平静","自然朗读"]}}}}""" to false
            else observe(listOf(person("L1","张三",listOf(1))),facts=listOf(fact("F1","L1"))) to false
        }){url,_ -> runBlocking{
            models.save(AiModelsConfig(listOf(ref(url).provider),listOf(ref(url).model),AiStageAssignments(stage1=listOf("m"),stage2=listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled=false))
            val got=pipeline().run("https://audit.invalid/reuse","r","bk_reuse","src",0,paras("“张三是掌柜。”"),"","",skipLegacyAudio=true)!!
            val donor=builds.getBuild("bk_reuse","src",0)!!
            assertEquals(1,db.raArchiveDao.slicesOfAnalysis(got.analysis.id).size)
            assertEquals("src",builds.reuseAnalysis(donor.copy(sourceKey="new",analysisId=null),SpeechAnalysisPipelineV4.RESOLVER_VERSION,io.legado.app.domain.gateway.RaBuildInput(builds.generation())))
            val copied=builds.getBuild("bk_reuse","new",0)!!.analysisId!!
            val slices=db.raArchiveDao.slicesOfAnalysis(copied)
            println("S01 copied=$copied slices=$slices")
            assertEquals("source reuse cannot lose immutable slices",1,slices.size)
        }}
    }
    @Test fun s02_missing_S4_queue_also_retains_dirty() = runBlocking {
        val id=seedEvidence();config.save(AnalysisConfigStore.Config(archiveEnabled=true))
        models.save(AiModelsConfig())
        archives.enqueueChapter("bk_s4",0)
        println("S02 task=${db.raArchiveDao.task("bk_s4",id)}")
        assertNotNull(db.raArchiveDao.task("bk_s4",id))
    }
    @Test fun s03_voice_apply_is_intersected_not_just_range_overlap() {
        val v=JSONObject("""{"sub":"L1","kind":"DISGUISE","label":"老者声","targetGender":"男","targetAgeBand":"老年","targetRoleType":"核心","apply":[[1,2]],"refs":[[1,1]],"grade":"A","mode":"叙述","polarity":"肯定","scope":"现场"}""")
        val r=ObservationContract.decode(observe(listOf(person("L1","张三",listOf(1)),person("L2","李四",listOf(2))),voices=listOf(v)),"c1",2,mapOf(1 to "张三",2 to "李四"))
        println("S03 says=${r.people.first().says} apply=${r.voices.single().apply}")
        assertEquals(listOf(1),r.voices.single().apply.flatMap{it.toList()})
    }
    @Test fun s04_valid_gender_state_grade_refs_must_reach_durable_store() {
        val p=person("L1","阿竹",listOf(1)).put("gender",JSONObject("""{"value":"女","state":"已确认","grade":"A","refs":[[1,1]]}"""))
        val r=ObservationContract.decode(observe(listOf(p)),"c1",1,mapOf(1 to "阿竹"))
        val ss=ChapterSlicer.slice(paras("“我是女子阿竹。”"));val a=ScriptAssembly.assemble(paras("“我是女子阿竹。”"),ss,listOf(ScriptLine(1,"阿竹","平静","自然朗读")))
        val pay=ObservationAdapter.toStage2Payload(r,a,ss,0)
        val evidence=ObservationAssembly.buildEvidence("a","bk",pay.evidence)
        val attrs=ObservationAssembly.collectObservations("bk",0,pay.speakers,mapOf("L1" to "c"),evidence).first
        println("S04 gender=${r.people.single().base.gender} persistedEvidence=$evidence persistedAttributes=$attrs")
        assertTrue("explicit gender must carry evidence/state/grade, not just transient speaker value",evidence.isNotEmpty()||attrs.any{it.key=="gender"&&it.value=="女"})
    }

}
