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
class V12HistoricalR1SafetyTest {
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

    @Test fun p01_reported_or_denied_same_edges_must_not_merge() {
        for ((mode,polarity) in listOf("传闻" to "肯定","推测" to "肯定","模仿" to "肯定","叙述" to "否定")) {
            val e = JSONObject("""{"left":"L1","right":"L2","kind":"SAME","mode":"$mode","polarity":"$polarity","grade":"B","refs":[[1,1]]}""")
            val r = ObservationContract.decode(observe(listOf(person("L1","张三",listOf(1)),person("L2","李四",listOf(2))),edges=listOf(e)),"c1",2,mapOf(1 to "张三",2 to "李四"))
            val merged = payload(r).mergeSpeakers({_,_->true})
            println("P01 mode=$mode polarity=$polarity speakers=${merged.speakers.map{it.name}}")
            assertEquals("$mode/$polarity cannot certify SAME",2,merged.speakers.size)
        }
    }
    @Test fun p02_repeated_local_person_keys_are_both_quarantined() {
        val r = ObservationContract.decode(observe(listOf(person("L1","张三",listOf(1)),person("L1","李四",listOf(2)))),"c1",2,mapOf(1 to "张三",2 to "李四"))
        println("P02 people=${r.people} issues=${r.issues}")
        assertFalse("duplicate L1 must not retain the first identity",r.people.any{it.key=="L1"})
    }
    @Test fun p03_discrete_fact_refs_must_survive_production_adapter() {
        val p = paras("第一份证据。","中间无关。","最后一份独立证据。")
        val ss = ChapterSlicer.slice(p)
        val lines = ss.map { ScriptLine(it.sliceNo,"张三","平静","自然朗读",false,false) }
        val a = ScriptAssembly.assemble(p,ss,lines)
        val r = ObservationContract.decode(observe(listOf(person("L1","张三",listOf(1,2,3))),listOf(fact("F1","L1",refs="[[1,1],[3,3]]"))),"c1",3,mapOf(1 to "张三",2 to "张三",3 to "张三"))
        val proofs = ObservationAssembly.buildEvidence("a","bk",ObservationAdapter.toStage2Payload(r,a,ss,0).evidence)
        println("P03 refs=${r.people.first().details.identity.single().ev.lines} stored=$proofs")
        assertTrue("all discrete referenced excerpts must be retrievable",proofs.any{it.excerpt.contains("最后一份独立证据")})
    }
    @Test fun p04_casting_requires_valid_refs_and_apply_subset() {
        val voice = JSONObject("""{"sub":"L1","kind":"DISGUISE","label":"无依据换声","targetGender":"男","targetAgeBand":"老年","targetRoleType":"核心","apply":[[1,2]],"refs":[],"grade":"A","mode":"叙述","polarity":"肯定","scope":"现场"}""")
        val r = ObservationContract.decode(observe(listOf(person("L1","张三",listOf(1)),person("L2","李四",listOf(2))),voices=listOf(voice)),"c1",2,mapOf(1 to "张三",2 to "李四"))
        println("P04 voices=${r.voices}")
        assertFalse("empty references cannot authorize a new voice",r.voices.any{it.eligibleForCasting})
    }
    @Test fun p05_streamed_escaped_duplicate_must_not_commit() {
        val raw = """{"chapters":{"c1":{"lines":{"1":["张三","平静","自然朗读"],"\u0031":["李四","平静","自然朗读"]}}}}"""
        serve({sse(raw) to true}) { url,calls -> runBlocking {
            val text = BatchAnalysisRunner.ChapterText(0,"第1章",paras("“你好。”"),"","","h")
            val commits = AtomicInteger()
            val result = FourStageRunner(ai).scripts(listOf(text),listOf(ref(url)),"test",AiSchedulerContext(AiTaskKind.STAGE1,AiPriority.P0_CURRENT,"bk",listOf(0),preemptible=false)) { commits.incrementAndGet() }
            println("P05 calls=${calls.get()} commits=${commits.get()} accepted=${result.keys}")
            assertEquals("Unicode duplicate may not pass via JSONObject normalization",0,commits.get())
        }}
    }
    @Test fun p06_last_slot_length_termination_must_not_commit() {
        val raw = """{"chapters":{"c1":{"lines":{"1":["旁白"]}}}}"""
        serve({sse(raw,"length") to true}) { url,calls -> runBlocking {
            val text = BatchAnalysisRunner.ChapterText(0,"第1章",paras("这是一行。"),"","","h")
            val commits = AtomicInteger()
            val result = FourStageRunner(ai).scripts(listOf(text),listOf(ref(url)),"test",AiSchedulerContext(AiTaskKind.STAGE1,AiPriority.P0_CURRENT,"bk",listOf(0),preemptible=false)) { commits.incrementAndGet() }
            println("P06 calls=${calls.get()} commits=${commits.get()} accepted=${result.keys}")
            assertEquals("single final slot requires successful transport termination",0,commits.get())
        }}
    }
    @Test fun p07_partial_bad_slot_must_obey_validateRetries_zero() {
        val raw = """{"chapters":{"c1":{"lines":{"1":["旁白"]}},"c2":{"lines":{}}}}"""
        serve({raw to false}) { url,calls -> runBlocking {
            val texts = (0..1).map{BatchAnalysisRunner.ChapterText(it,"第${it+1}章",paras("正文。"),"","","h$it")}
            val result = FourStageRunner(ai).scripts(texts,listOf(ref(url)),"test",AiSchedulerContext(AiTaskKind.STAGE1,AiPriority.P0_CURRENT,"bk",listOf(0,1),preemptible=false)) {}
            println("P07 V=0 physical=${calls.get()} accepted=${result.keys}")
            assertEquals("partial success must not reset exhausted V budget",1,calls.get())
        }}
    }
    @Test fun p08_S3_production_arbiter_must_accept_fourstage_envelope() = runBlocking {
        val speaker = RaLocalSpeaker("a#L1","a","L1",listOf("青衣客"),"青衣客",roleType="核心")
        val card = RaCharacterCard("chr_target","张三",emptyList(),"核心","未知","未知",0,0,emptyList(),emptyList(),emptyList(),emptyList())
        val q = IdentityQuestion("Q1","第1章",speaker,emptyList(),"本章语境",listOf(card))
        val raw = """{"chapters":{"c1":{"decisions":[{"questionId":"Q1","verdict":"UNKNOWN","candidateKey":null,"proofKeys":[],"confidence":0.0,"reason":"证据不足"}]}}}"""
        serve({ req ->
            println("P08 wire user=${req.getJSONArray("messages").getJSONObject(1).getString("content")}")
            raw to false
        }) { url,calls -> runBlocking {
            models.save(AiModelsConfig(listOf(ref(url).provider),listOf(ref(url).model),AiStageAssignments(resolve=listOf("m"))))
            val got = AiIdentityArbiter(models,ai,config,CharacterCardProjector()).decide("bk",listOf(q))
            println("P08 calls=${calls.get()} decoded=$got")
            assertNotNull("contract-valid S3 envelope must decode through real production arbiter",got)
        }}
    }
    @Test fun p09_low_confidence_DIFFERENT_must_be_UNKNOWN() {
        val speaker = RaLocalSpeaker("a#L1","a","L1",listOf("张三"),"张三")
        val card = RaCharacterCard("c","李四",emptyList(),"核心","男","青年",0,0,emptyList(),emptyList(),emptyList(),emptyList())
        val proof = RaEvidence("e","bk","a",1,0,0,5,"张三不是李四",RaEvidenceType.CONTRADICTION,subjectLocalId=speaker.id,objectText="李四",verified=true,support="DIRECT",assertion="DENY")
        val q=IdentityQuestion("Q1","第1章",speaker,listOf(proof),"",listOf(card),independentNames=mapOf("c" to setOf("李四")))
        val got=validateIdentityDecisions("""{"decisions":[{"q":"Q1","verdict":"DIFFERENT","target":"K1","confidence":0.1,"evidence":["E1"],"reason":"x"}]}""",listOf(q)).data!!.single()
        println("P09 verdict=${got.verdict} confidence=${got.confidence}")
        assertEquals(RaVerdict.UNKNOWN,got.verdict)
    }
    private suspend fun seedEvidence(book: String="bk_s4", group: String="IDENTITY", number: Int=1, actorId: String?=null): String {
        val actor = actorId ?: chars.ensureCharacter(book,"柳砚","核心","男","青年",0,emptyList(),"ACTIVE","ai","inferred").id
        val aid="a_$book"
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity(aid,book,"src",0,"h",SpeechAnalysisPipelineV4.RESOLVER_VERSION,"RESOLVED"))
        db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("$aid#L1",aid,"L1","[\"柳砚\"]","柳砚",characterId=actor,resolution="RESOLVED")))
        db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("e_$number",book,aid,1,0,0,6,"渡口掌柜柳砚","ATTRIBUTE",subjectLocalId="$aid#L1",objectText="职业$number",groupKey=group,subKind=if(group=="APPEARANCE")"面部特征" else "职业",grade="A",state="已确认")))
        return actor
    }
    private fun archiveReply(req: JSONObject): String {
        val task = JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONObject("chapters").getJSONObject("c1").getJSONArray("tasks").getJSONObject(0)
        return JSONObject().put("chapters",JSONObject().put("c1",JSONObject().put("updates",JSONArray().put(JSONObject().apply{
            put("taskKey",task.getString("taskKey"));put("group","IDENTITY");put("title","身份");put("operation","summarize");put("summary","掌柜");put("sentences",JSONArray().put(JSONObject().put("text","他是掌柜。").put("proofKeys",JSONArray().put("p1"))));put("periods",JSONArray())
        })))).toString()
    }
    @Test fun p10_disabled_archive_must_retain_dirty_for_reenable() = runBlocking {
        val id=seedEvidence()
        config.save(AnalysisConfigStore.Config(archiveEnabled=false))
        archives.enqueueChapter("bk_s4",0)
        config.save(AnalysisConfigStore.Config(archiveEnabled=true))
        val task=db.raArchiveDao.task("bk_s4",id)
        println("P10 reenabled dirty=$task")
        assertNotNull("disabled S4 must retain new-fact dirty task",task)
    }
    @Test fun p11_archive_omitted_group_must_stay_dirty() {
        serve({archiveReply(it) to false}) { url,_ -> runBlocking {
            models.save(AiModelsConfig(listOf(ref(url).provider),listOf(ref(url).model),AiStageAssignments(archive=listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled=true))
            val id=seedEvidence();seedEvidence(group="APPEARANCE",number=2,actorId=id)
            archives.enqueueChapter("bk_s4",0); archives.processPending()
            val task=db.raArchiveDao.task("bk_s4",id)!!
            println("P11 status=${task.status} targets=${task.targetGroupsJson} entries=${chars.archiveEntries("bk_s4",id).map{it.groupKey}}")
            assertNotEquals("missing APPEARANCE must not be marked DONE","DONE",task.status)
        }}
    }
    @Test fun p12_suppressed_proof_handle_must_not_alias_valid_proof() {
        var collision=false
        serve({ req ->
            val task=JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONObject("chapters").getJSONObject("c1").getJSONArray("tasks").getJSONObject(0)
            val suppressed=task.getJSONArray("suppressedProofKeys"); val proofs=task.getJSONArray("proofs")
            val s=(0 until suppressed.length()).map{suppressed.getString(it)}.toSet()
            collision=(0 until proofs.length()).any{proofs.getJSONObject(it).getString("proofKey") in s}
            println("P12 suppressed=$suppressed proofs=$proofs collision=$collision")
            archiveReply(req) to false
        }) {url,_ -> runBlocking {
            models.save(AiModelsConfig(listOf(ref(url).provider),listOf(ref(url).model),AiStageAssignments(archive=listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled=true))
            val id=seedEvidence();seedEvidence(number=2,actorId=id)
            // Match the production suppression key, independent of semantic UI key mismatch.
            val proofs=builds.evidenceOfCharacter("bk_s4",id,400)
            planA.applyUserOverride("bk_s4",id,"retract:${RaPlanKey.of(proofs.first())}","",deleted=true,locked=true)
            archives.enqueueChapter("bk_s4",0);archives.processPending()
            assertFalse("suppressed and valid proof handle sets must be disjoint",collision)
        }}
    }
    @Test fun p13_AI_bound_profile_must_not_override_later_user_locked_range() = runBlocking {
        val id=chars.ensureCharacter("bk_v","张三","核心","男","青年",0,emptyList(),"ACTIVE","ai","inferred").id
        chars.setDefaultVoice(id,"natural","natural")
        val range=VoiceProfileSelector.encodeSliceRange(0,"h",listOf(4..4))
        chars.saveVoiceProfile(RaVoiceProfile("ai_old","bk_v",id,RaVoiceProfileKind.DISGUISE,label="AI",voiceTag="older",rangeJson=range))
        chars.saveVoiceProfile(RaVoiceProfile("user_new","bk_v",id,RaVoiceProfileKind.BODY,label="用户",voiceTag="user",rangeJson=range,locked=true,source="user"))
        val voiceSource=object:SpeechVoiceSource {
            override suspend fun byTag(tag:String)=ReadAloudVoice(tag,"system","","",tag)
            override suspend fun narrator()=byTag("narrator")
            override suspend fun defaultDialog(gender:String,seed:Int)=byTag("dialog")
        }
        val seg=RaSegment("s","a","bk_v",0,0,0,4,0,"你好。",SpeechRoleType.Character,characterId=id,sliceNoStart=4,sliceNoEnd=4,sliceNosJson="[4]",voiceProfileId="ai_old")
        val got=BuildSpeechPlanUseCase(chars,voiceSource)("bk_v",listOf(seg)).single()
        println("P13 selected=${got.voice?.id}")
        assertEquals("user",got.voice?.id)
    }
    @Test fun p14_missing_schemaVersion_must_be_rejected() = runBlocking {
        val raw="""{"format":"ra-book-assets","books":[{"bookKey":"bk_import"}]}"""
        val got=maintenance.importBooksJson(ByteArrayInputStream(raw.toByteArray()))
        println("P14 import=$got")
        assertFalse("schemaVersion is required, not default-inferred",got.first)
    }
    @Test fun p15_import_must_not_overwrite_other_books_archive_primary_key() = runBlocking {
        val a=chars.ensureCharacter("bk_a","甲","核心","男","青年",0,emptyList(),"ACTIVE","ai","inferred")
        val b=chars.ensureCharacter("bk_b","乙","核心","女","青年",0,emptyList(),"ACTIVE","ai","inferred")
        db.raArchiveDao.upsertEntry(RaArchiveEntryEntity("victim","bk_b",b.id,"IDENTITY",summary="乙的私有档案"))
        val incoming=ExportPackageV5(books=listOf(ExportBookV5("bk_a",characters=listOf(db.raCharacterDao.character(a.id)!!),archiveEntries=listOf(RaArchiveEntryEntity("victim","bk_a",a.id,"IDENTITY",summary="甲的内容")))))
        val got=maintenance.importBooksJson(ByteArrayInputStream(RaJsonCodec.encode(incoming).toByteArray()))
        val victim=db.raArchiveDao.entry("victim")!!
        println("P15 import=$got victimOwner=${victim.bookKey} value=${victim.summary}")
        assertFalse("cross-book existing primary-key collision must reject the whole import",got.first)
        assertEquals("bk_b",victim.bookKey)
    }
    @Test fun p16_two_historical_endpoints_with_reported_alias_must_remain_separate() = runBlocking {
        val known=chars.ensureCharacter("bk_alias","李四","核心","男","青年",0,emptyList(),"ACTIVE","ai","inferred")
        val p=person("L1","张三",listOf(1)).put("aliases",JSONArray().put(JSONObject("""{"surface":"李四","type":"其他","grade":"D","mode":"传闻","polarity":"肯定","refs":[[1,1]]}""")))
        val result=ObservationContract.decode(observe(listOf(p)),"c1",1,mapOf(1 to "张三"))
        val ss=ChapterSlicer.slice(paras("“张三在此。”")); val line=ScriptContract.decode("""{"chapters":{"c1":{"lines":{"1":["张三","平静","自然朗读"]}}}}""","c1",1)
        val pl=ObservationAdapter.toStage2Payload(result,ScriptAssembly.assemble(paras("“张三在此。”"),ss,line.lines),ss,1)
        val speaker=ObservationAssembly.buildLocalSpeakers("an",pl.speakers)
        val got=IdentityResolver(chars,words).resolveChapter("bk_alias",1,"第2章",speaker,emptyList(),ObservationAssembly.buildEvidence("an","bk_alias",pl.evidence))
        println("P16 existing=${known.id} resolved=${got.resolutions} aliases=${pl.speakers.single().aliases}")
        assertNotEquals("D-grade hearsay alias must not be an exact-match identity anchor",known.id,got.resolutions.values.single().characterId)
    }
    @Test fun c01_nonstream_valid_S1_is_accepted() {
        serve({"""{"chapters":{"c1":{"lines":{"1":["旁白"]}}}}""" to false}) {url,_ -> runBlocking {
            val t=BatchAnalysisRunner.ChapterText(0,"第1章",paras("正文。"),"","","h")
            val got=FourStageRunner(ai).scripts(listOf(t),listOf(ref(url)),"test",AiSchedulerContext(AiTaskKind.STAGE1,AiPriority.P0_CURRENT,"bk",listOf(0),preemptible=false)) {}
            assertEquals(setOf(0),got.keys)
        }}
    }

    private fun pipeline(): SpeechAnalysisPipelineV4 {
        val identity=RaBookIdentityRepository(db,db.raBuildDao,db.bookDao,builds)
        val catalog=ReadAloudCatalogRepository(db.bookDao,db.bookChapterDao,db.raBuildDao,builds)
        return SpeechAnalysisPipelineV4(identity,builds,chars,RaDirectionRepository(db.raDirectionDao),catalog,
            IdentityResolver(chars,words),VoiceCastingService(ReadAloudVoicePoolRepository(app),chars),words,models,ai,config,planA)
    }
    @Test fun p17_bad_streamed_S1_reaches_real_Room_and_READY() {
        val bad="""{"chapters":{"c1":{"lines":{"1":["张三","平静","自然朗读"],"\u0031":["李四","平静","自然朗读"]}}}}"""
        serve({req ->
            val user=JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content"))
            val row=user.getJSONObject("chapters").getJSONObject("c1").getJSONArray("rows").getJSONArray(0)
            if(row.length()==2) sse(bad) to true else observe(listOf(person("L1","李四",listOf(1)))) to false
        }) {url,calls -> runBlocking {
            models.save(AiModelsConfig(listOf(ref(url).provider),listOf(ref(url).model),AiStageAssignments(stage1=listOf("m"),stage2=listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled=false))
            val got=pipeline().run("https://audit.invalid/b","test","bk_db","src",0,paras("“你好。”"),"","",skipLegacyAudio=true)
            val state=builds.getBuild("bk_db","src",0)
            println("P17 result=${got?.analysis?.status} state=${state?.state} storedSlices=${db.raArchiveDao.slicesOfBook("bk_db").size} HTTP=${calls.get()}")
            assertNotEquals("duplicate-key wire must never produce IDENTITY_READY",RaChapterState.IDENTITY_READY,state?.state)
        }}
    }
    @Test fun p18_same_person_explicit_gender_in_later_chapter_must_upgrade_unknown() {
        serve({req ->
            val user=JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content"))
            val body=user.getJSONObject("chapters").getJSONObject("c1")
            if(body.getJSONArray("rows").getJSONArray(0).length()==2) {
                """{"chapters":{"c1":{"lines":{"1":["阿竹","平静","自然朗读"]}}}}""" to false
            } else {
                val p=person("L1","阿竹",listOf(1))
                if(body.getInt("chapter")==1) {
                    p.put("gender",JSONObject("""{"value":"女","state":"已确认","grade":"A","refs":[[1,1]]}"""))
                    p.put("age",JSONObject("""{"value":"少年","state":"已确认","grade":"A","refs":[[1,1]]}"""))
                }
                observe(listOf(p)) to false
            }
        }) {url,_ -> runBlocking {
            models.save(AiModelsConfig(listOf(ref(url).provider),listOf(ref(url).model),AiStageAssignments(stage1=listOf("m"),stage2=listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled=false))
            val pipe=pipeline()
            assertNotNull(pipe.run("https://audit.invalid/g","g","bk_g","src",0,paras("“我是阿竹。”"),"","",skipLegacyAudio=true))
            val before=chars.charactersRaw("bk_g").single()
            assertEquals("男",before.gender)
            assertEquals("D",before.genderGrade)
            assertNotNull(pipe.run("https://audit.invalid/g","g","bk_g","src",1,paras("“我是少女阿竹。”"),"","",skipLegacyAudio=true))
            val after=chars.character(before.id)!!
            println("P18 before=${before.gender}/${before.ageBand} after=${after.gender}/${after.ageBand} state=${after.genderState}/${after.genderGrade} attrs=${chars.attributesOf(after.id)}")
            assertEquals("女",after.gender)
            assertEquals("少年",after.ageBand)
        }}
    }
    @Test fun p19_frontend_extraction_snapshot_must_preserve_voice_edges_and_slices() {
        val s1="""{"chapters":{"c1":{"lines":{"1":["张三","平静","自然朗读"]}}}}"""
        val voice=JSONObject("""{"sub":"L1","kind":"DISGUISE","label":"老者声","targetGender":"男","targetAgeBand":"老年","targetRoleType":"核心","apply":[[1,1]],"refs":[[1,1]],"grade":"A","mode":"叙述","polarity":"肯定","scope":"现场"}""")
        serve({req ->
            val row=JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONObject("chapters").getJSONObject("c1").getJSONArray("rows").getJSONArray(0)
            if(row.length()==2) s1 to false else observe(listOf(person("L1","张三",listOf(1))),voices=listOf(voice)) to false
        }){url,_ -> runBlocking{
            models.save(AiModelsConfig(listOf(ref(url).provider),listOf(ref(url).model),AiStageAssignments(stage1=listOf("m"),stage2=listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled=false))
            val got=pipeline().run("https://audit.invalid/cp","cp","bk_cp","src",0,paras("“我是老者声音。”"),"","",skipLegacyAudio=true)!!
            val snap=JSONObject(got.analysis.observationJson)
            println("P19 extractionSnapshotKeys=${snap.keys().asSequence().toList()} snapshot=$snap")
            assertTrue("foreground EXTRACTED restart needs voices",snap.has("voices"))
            assertTrue("foreground EXTRACTED restart needs edges",snap.has("edges"))
            assertTrue("foreground EXTRACTED restart needs risks",snap.has("risks"))
            assertTrue("foreground EXTRACTED restart needs slices",snap.has("slices"))
        }}
    }
    @Test fun p20_contiguous_unquoted_same_person_must_merge_only_at_final_assembly() {
        val raw="""{"chapters":{"c1":{"lines":{"1":["张三","惊慌","内心一紧"],"2":["张三","惊慌","内心一紧"]}}}}"""
        serve({req ->
            val row=JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content")).getJSONObject("chapters").getJSONObject("c1").getJSONArray("rows").getJSONArray(0)
            if(row.length()==2) raw to false else observe(listOf(person("L1","张三",listOf(1,2)))) to false
        }){url,_ -> runBlocking{
            models.save(AiModelsConfig(listOf(ref(url).provider),listOf(ref(url).model),AiStageAssignments(stage1=listOf("m"),stage2=listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled=false))
            val got=pipeline().run("https://audit.invalid/merge","merge","bk_merge","src",0,paras("糟了！他们回来了。"),"","",skipLegacyAudio=true)!!
            val segs=builds.segments(got.analysis.id)
            val slices=db.raArchiveDao.slicesOfAnalysis(got.analysis.id)
            println("P20 sliceCount=${slices.size} segments=${segs.map{it.text to it.sliceNosJson}}")
            assertEquals(2,slices.size)
            assertEquals("same unquoted contiguous performance must become one final segment",1,segs.size)
            assertEquals("[1,2]",segs.single().sliceNosJson)
        }}
    }
    @Test fun p21_edge_admission_matrix_must_fail_closed() {
        val outcomes=listOf("传闻" to "肯定","推测" to "肯定","模仿" to "肯定","叙述" to "否定").map { (m,p) ->
            val e=JSONObject("""{"left":"L1","right":"L2","kind":"SAME","grade":"B","mode":"$m","polarity":"$p","refs":[[1,1]]}""")
            val r=ObservationContract.decode(observe(listOf(person("L1","张三",listOf(1)),person("L2","李四",listOf(2))),edges=listOf(e)),"c1",2,mapOf(1 to "张三",2 to "李四"))
            "$m/$p" to payload(r).mergeSpeakers({_,_->true}).speakers.size
        }
        println("P21 matrix=$outcomes")
        assertTrue(outcomes.toString(),outcomes.all{it.second==2})
    }
    @Test fun p22_suppression_during_archive_HTTP_must_not_clear_stale() {
        var id=""
        serve({req -> runBlocking {
            val proof=builds.evidenceOfCharacter("bk_s4",id,400).first()
            planA.applyUserOverride("bk_s4",id,"retract:${RaPlanKey.of(proof)}","",deleted=true,locked=true)
            archiveReply(req) to false
        }}){url,_ -> runBlocking{
            models.save(AiModelsConfig(listOf(ref(url).provider),listOf(ref(url).model),AiStageAssignments(archive=listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled=true))
            id=seedEvidence()
            archives.enqueueChapter("bk_s4",0);archives.processPending()
            val entries=chars.archiveEntries("bk_s4",id)
            println("P22 afterInFlightSuppression entries=$entries")
            assertFalse("late reply citing newly revoked proof cannot become fresh archive",entries.any{!it.stale})
        }}
    }
    @Test fun p23_version5_import_rejects_invalid_portrait_even_with_png_prefix() = runBlocking {
        val a=chars.ensureCharacter("bk_img","甲","核心","男","青年",0,emptyList(),"ACTIVE","ai","inferred")
        val bytes=byteArrayOf(0x89.toByte(),0x50,0x4e,0x47,0x00,0x00,0x00,0x00)
        val hash=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}
        val pkg=ExportPackageV5(books=listOf(ExportBookV5("bk_img",characters=listOf(db.raCharacterDao.character(a.id)!!),portraits=listOf(ExportPortraitV5(a.id,hash,java.util.Base64.getEncoder().encodeToString(bytes))))))
        val got=maintenance.importBooksJson(ByteArrayInputStream(RaJsonCodec.encode(pkg).toByteArray()))
        println("P23 fakePngImport=$got")
        assertFalse("8 invalid bytes are not a PNG image",got.first)
    }

}
