package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.analysis.v4.ObservationAssembly
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real HTTP + Room witnesses for the three signals, archive-only scheduling and independent failures. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12ArchiveServiceTest {
    private lateinit var db: AppDatabase
    private lateinit var chars: RaCharacterRepository
    private lateinit var models: AiModelRepository
    private lateinit var config: AnalysisConfigStore
    private lateinit var archive: RaArchiveService
    private lateinit var actor: String
    private lateinit var peer: String
    private val requests = Collections.synchronizedList(ArrayList<Pair<Boolean, String>>())
    private var failA = false
    private var failB = false
    private var blockB: CompletableDeferred<Unit>? = null
    private var release = CountDownLatch(1)
    private lateinit var server: HttpServer

    @Before fun setup() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>(); app.injectAsAppCtx()
        io.legado.app.help.config.AppConfigStore.init(app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        chars = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, WordLibraryRepository(app))
        val builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        models = AiModelRepository(app); config = AnalysisConfigStore(app)
        archive = RaArchiveService(db, builds, chars, AiSpeechClient(models, config, AiRequestScheduler()), models, config)
        actor = chars.ensureCharacter("b", "张三", "核心", "男", "青年", 1, emptyList(), "ACTIVE", "ai", "explicit").id
        peer = chars.ensureCharacter("b", "李四", "核心", "男", "中年", 1, emptyList(), "ACTIVE", "ai", "explicit").id
        seed(0); seed(1)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            try {
                val req = JSONObject(ex.requestBody.bufferedReader().use { it.readText() })
                val input = JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content"))
                val tasks = input.getJSONObject("chapters").getJSONObject("c1").getJSONArray("tasks")
                val correction = tasks.getJSONObject(0).has("triggers")
                requests.add(correction to req.getString("model"))
                if (correction) {
                    blockB?.complete(Unit)
                    if (blockB != null) release.await(20, TimeUnit.SECONDS)
                }
                val fail = if (correction) failB else failA
                val content = if (correction) JSONObject().put("proposals", JSONArray()) else JSONObject().put("updates", JSONArray().apply {
                    for (i in 0 until tasks.length()) {
                        val task = tasks.getJSONObject(i)
                        val groups = task.getJSONArray("targetGroups")
                        for (j in 0 until groups.length()) {
                            val group = groups.getString(j)
                            val proofs = task.getJSONArray("proofs")
                            val matching = (0 until proofs.length()).map { proofs.getJSONObject(it) }.filter { it.optString("group") == group }
                            if (matching.isNotEmpty()) put(JSONObject().put("taskKey", task.getString("taskKey")).put("group", group)
                                .put("title", "已归档综述").put("operation", "summarize").put("summary", "独立保存")
                                .put("sentences", JSONArray().put(JSONObject().put("text", "独立保存。")
                                    .put("proofKeys", JSONArray().put(matching.first().getString("proofKey")))))
                                .put("periods", JSONArray()))
                        }
                    }
                })
                val reply = JSONObject().put("chapters", JSONObject().put("c1", content))
                val bytes = if (fail) "fixture failure".toByteArray() else JSONObject().put("choices", JSONArray().put(JSONObject()
                    .put("message", JSONObject().put("content", reply.toString())))).toString().toByteArray()
                ex.responseHeaders.set("Content-Type", "application/json")
                ex.sendResponseHeaders(if (fail) 500 else 200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            } finally { ex.close() }
        }
        server.start()
        val provider = AiProvider("p", "archive-test", "http://127.0.0.1:${server.address.port}", "test")
        fun model(id: String) = AiModelEntry(id, "p", id, id, requestAttempts = 1, validateRetries = 0, testOk = true)
        models.save(AiModelsConfig(listOf(provider), listOf(model("archive-only"), model("observe-decoy"), model("resolve-decoy")),
            AiStageAssignments(archive = listOf("archive-only"), stage2 = listOf("observe-decoy"), resolve = listOf("resolve-decoy"))))
        config.save(AnalysisConfigStore.Config(archiveEnabled = true))
        Unit
    }

    @After fun close() { release.countDown(); server.stop(0); db.close() }

    private suspend fun seed(chapter: Int) {
        val aid = "a$chapter"
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity(aid, "b", "src", chapter, "h$chapter", SpeechAnalysisPipelineV4.RESOLVER_VERSION, "RESOLVED"))
        db.raBuildDao.upsertBuild(RaChapterBuildEntity("b", "src", chapter, "h$chapter", "IDENTITY_READY", aid))
        db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("$aid#L1", aid, "L1", "[\"张三\"]", "张三",
            characterId = actor, resolution = "RESOLVED")))
        evidence("e$chapter", chapter, "职业身份", "渡口掌柜", "A")
    }
    private suspend fun evidence(id: String, chapter: Int, kind: String, value: String, grade: String, type: String = "ATTRIBUTE") {
        db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity(id, "b", "a$chapter", chapter + 1, 0, 0, 4, "原文依据", type,
            subjectLocalId = "a$chapter#L1", objectText = value, subKind = kind, groupKey = "IDENTITY", grade = grade, refsJson = "[1]")))
    }
    private suspend fun manual() { archive.enqueueChapter("b", 1); archive.enqueueManualCorrection("b", actor) }

    @Test fun V27_noSignalsMakeNoCorrectionTaskOrRequest() = runBlocking {
        archive.enqueueChapter("b", 1)
        assertTrue(db.raArchiveDao.correctionTasksOfBook("b").isEmpty())
        assertTrue(archive.processPending())
        assertTrue(requests.isNotEmpty()); assertTrue(requests.none { it.first })
        assertTrue(db.raArchiveDao.proposalsOfBook("b").isEmpty())
    }
    @Test fun V28_splitRiskQueuesAndConsumesOnlyArchiveModels() = runBlocking {
        db.raArchiveDao.upsertRisk(RaSplitRiskEntity("risk", "b", actor, peer, "李四", "冒名顶替", "[\"e1\"]"))
        archive.enqueueChapter("b", 1)
        val task = db.raArchiveDao.correctionTask("b", actor)!!
        assertTrue(task.triggersJson.contains("SPLIT_RISK")); assertTrue(task.peerIdsJson.contains(peer))
        archive.enqueueChapter("b", 1)
        assertEquals(task.inputDigest, db.raArchiveDao.correctionTask("b", actor)!!.inputDigest)
        assertTrue(archive.processPending())
        assertTrue(requests.any { it.first }); assertTrue(requests.all { it.second == "archive-only" })
        assertEquals("DONE", db.raArchiveDao.correctionTask("b", actor)!!.status)
    }
    @Test fun V28_voiceShiftUsesRealObservationProjection() = runBlocking {
        val ev = EvidenceMap(mapOf("A" to listOf(1)))
        val observation = ObservationResult(listOf(PersonObsV2("L1", "说话人", "核心", listOf(1), emptyList(),
            BaseObs(OptObs("张三", ev), emptyList(), OptObs("男", ev), OptObs("青年", ev)),
            other = OtherObs(voiceChanges = listOf(VoiceChangeObs("成长", "老张", null, "男", "老年", "核心", listOf(1), "continues", ev))))))
        val paras = listOf(CanonicalSpeechParagraph(0, "“年岁已长。”", 0))
        val slices = ChapterSlicer.slice(paras)
        val payload = ObservationAdapter.toStage2Payload(observation, ScriptAssembly.assemble(paras, slices,
            listOf(ScriptLine(1, "张三", "平静", "自然朗读"))), slices, 1)
        val rows = ObservationAssembly.buildEvidence("a1", "b", payload.evidence)
        db.raBuildDao.upsertEvidence(rows.map { it.toEntity() })
        assertTrue(rows.any { it.type.storageValue == "VOICE_STATE" && "成长|continues" in it.objectText })
        archive.enqueueChapter("b", 1)
        assertTrue(db.raArchiveDao.correctionTask("b", actor)!!.triggersJson.contains("VOICE_SHIFT"))
    }
    @Test fun V28_abConflictQueuesButDDoesNot() = runBlocking {
        evidence("g0", 0, "GENDER", "男", "A")
        evidence("g1", 1, "GENDER", "女", "D")
        archive.enqueueChapter("b", 1)
        assertNull(db.raArchiveDao.correctionTask("b", actor))
        evidence("g1", 1, "GENDER", "女", "B")
        archive.enqueueChapter("b", 1)
        assertTrue(db.raArchiveDao.correctionTask("b", actor)!!.triggersJson.contains("CONFLICT:GENDER"))
    }
    @Test fun V28_unknownWithCandidateQueuesButEmptyCandidateDoesNot() = runBlocking {
        db.raCharacterDao.insertDecision(RaIdentityDecisionEntity("d", "b", "a1#L1", "[]", "UNKNOWN"))
        archive.enqueueChapter("b", 1)
        assertNull(db.raArchiveDao.correctionTask("b", actor))
        db.raCharacterDao.insertDecision(RaIdentityDecisionEntity("d", "b", "a1#L1", "[\"$peer\"]", "UNKNOWN"))
        archive.enqueueChapter("b", 1)
        val task = db.raArchiveDao.correctionTask("b", actor)!!
        assertTrue(task.triggersJson.contains("CONFLICT:UNKNOWN"))
        assertTrue(task.peerIdsJson.contains(peer))
    }
    @Test fun V28_manualTaskRetainsMergedSourceOnlyWhenLedgerMatches() = runBlocking {
        chars.mergeCharacters(peer, actor, "早期误合并")
        assertEquals("MERGED", db.raCharacterDao.character(peer)!!.status)
        archive.enqueueManualCorrection("b", actor)
        assertTrue(db.raArchiveDao.correctionTask("b", actor)!!.peerIdsJson.contains(peer))
    }
    @Test fun V29_correctionFailureDoesNotRollbackSummary() = runBlocking {
        failB = true; manual()
        assertTrue(archive.processPending())
        assertTrue(db.raArchiveDao.entriesOfCharacter("b", actor).isNotEmpty())
        assertEquals("DONE", db.raArchiveDao.task("b", actor)!!.status)
        assertEquals("FAILED", db.raArchiveDao.correctionTask("b", actor)!!.status)
        assertEquals(1, db.raArchiveDao.correctionTask("b", actor)!!.attempts)
        assertEquals(listOf(false, true), requests.map { it.first })
    }
    @Test fun V29_summaryFailureDoesNotBlockCorrection() = runBlocking {
        failA = true; manual()
        assertTrue(archive.processPending())
        assertTrue(db.raArchiveDao.entriesOfCharacter("b", actor).isEmpty())
        val retry = db.raArchiveDao.task("b", actor)!!
        assertEquals("PENDING", retry.status)
        assertEquals(1, retry.attempts)
        assertTrue(retry.updatedAt > System.currentTimeMillis())
        assertEquals("DONE", db.raArchiveDao.correctionTask("b", actor)!!.status)
        assertEquals(listOf(false, true), requests.map { it.first })
    }
    @Test fun V29_cancelCorrectionReleasesClaimAndKeepsSummary() = runBlocking {
        blockB = CompletableDeferred(); manual()
        val job = async { archive.processPending() }
        withTimeout(15_000) { blockB!!.await() }
        assertTrue(db.raArchiveDao.entriesOfCharacter("b", actor).isNotEmpty())
        archive.cancelInFlight()
        release.countDown()
        runCatching { job.await() }
        assertTrue(job.isCancelled)
        assertEquals("DONE", db.raArchiveDao.task("b", actor)!!.status)
        assertEquals("PENDING", db.raArchiveDao.correctionTask("b", actor)!!.status)
        assertTrue(db.raArchiveDao.entriesOfCharacter("b", actor).isNotEmpty())
    }

}
