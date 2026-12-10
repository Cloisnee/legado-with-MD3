package io.legado.app.feature.characterdetail

import android.app.Application
import android.os.Looper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.fourstage.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.net.InetSocketAddress

/** 仓内永久回归：完整保留 v1.2 首轮独立审核反例及原断言；审核原件只读不变。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12ArchiveStateRegressionTest {
    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var chars: RaCharacterRepository
    private lateinit var builds: RaBuildRepository
    private lateinit var planA: RaPlanARepository
    private lateinit var models: AiModelRepository
    private lateinit var config: AnalysisConfigStore
    private lateinit var archives: RaArchiveService
    private lateinit var vm: CharacterDetailViewModel

    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext()
        app.injectAsAppCtx()
        io.legado.app.help.config.AppConfigStore.init(app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val words = WordLibraryRepository(app)
        chars = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        planA = RaPlanARepository(db, db.raPlanADao)
        models = AiModelRepository(app)
        config = AnalysisConfigStore(app)
        val catalog = ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds)
        val voicePool = ReadAloudVoicePoolRepository(app)
        val read = object : ReadSettingsGateway {
            override val currentSettings = ReadSettings(tocCountWords = false)
            override val settings = flowOf(currentSettings)
            override suspend fun update(transform: (ReadSettings) -> ReadSettings) = Unit
        }
        archives = RaArchiveService(db, builds, chars, AiSpeechClient(models, config, AiRequestScheduler()), models, config)
        val executor = RaArchiveProposalExecutor(db, chars, voicePool, archives)
        vm = CharacterDetailViewModel(
            characters = chars,
            builds = builds,
            catalog = catalog,
            planA = planA,
            texts = ChapterTextProvider(db.bookChapterDao, read),
            voicePool = voicePool,
            portraits = RaPortraitRepository(app),
            auditions = RaVoiceAuditionRepository(app, voicePool),
            archiveStatus = RaArchiveStatusRepository(app),
            voiceCasting = io.legado.app.help.readaloud.analysis.v4.VoiceCastingService(voicePool, chars),
            archiveService = archives,
            proposalExecutor = executor,
        )
    }

    @After fun tearDown() {
        db.close()
    }

    private fun pumpMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private suspend fun waitLoaded(expectedActorId: String): CharacterDetailUiState {
        repeat(150) {
            pumpMain()
            val s = vm.state.value
            if (!s.loading && s.actor?.id == expectedActorId) return s
            delay(20)
        }
        error("ViewModel did not finish loading $expectedActorId: ${vm.state.value}")
    }

    /**
     * R1-P1-4: Raw Evidence tab filters only page-1 state.evidence (32 items) while dropdown lists all chapters.
     */
    @Test fun ui01_rawEvidenceFilterMustCoverAllChaptersShownInDropdown() = runBlocking {
        val actor = chars.ensureCharacter("b", "长篇主角", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        for (ch in 0 until 10) {
            val aid = "a$ch"
            db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity(aid, "b", "src", ch, "h$ch", "v", "RESOLVED"))
            db.raBuildDao.upsertBuild(RaChapterBuildEntity("b", "src", ch, "h$ch", "IDENTITY_READY", aid))
            db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("$aid#L1", aid, "L1", "[\"长篇主角\"]", "长篇主角",
                characterId = actor, resolution = "RESOLVED")))
            db.raBuildDao.upsertEvidence((1..4).map { idx ->
                RaEvidenceEntity("ev_${ch}_$idx", "b", aid, ch + 1, idx, 0, 5, "第${ch + 1}章证物$idx", "ATTRIBUTE",
                    subjectLocalId = "$aid#L1", objectText = "事迹${ch}_$idx", grade = "A", subKind = "本章动线", groupKey = "TIMELINE", refsJson = "[$idx]")
            })
        }
        vm.onIntent(ArchiveIntent.Load("b", actor))
        val state = waitLoaded(actor)
        val dropdownChapters = state.evidenceRefMap.values.map { it.chapter }.distinct().sorted()
        assertEquals(10, dropdownChapters.size)
        val ch0Visible = state.evidence.filter { it.sourceChapter - 1 == 0 }
        assertTrue(
            "Chapter 1 is offered in dropdown ($dropdownChapters) and has 4 evidence rows, but raw tab filter on state.evidence (size=${state.evidence.size}) finds ${ch0Visible.size} rows!",
            ch0Visible.isNotEmpty(),
        )
    }

    /**
     * R1-P1-5: Manual CheckCorrections must reload newly created proposals into ViewModel state without leaving screen.
     */
    @Test fun ui02a_manualCheckCorrectionsMustReloadNewProposalsIntoUiState() = runBlocking {
        val actor = chars.ensureCharacter("b", "张三", "核心", "男", "青年", 1, emptyList(), "ACTIVE", "ai", "explicit").id
        val peer = chars.ensureCharacter("b", "李四", "核心", "男", "中年", 1, emptyList(), "ACTIVE", "ai", "explicit").id
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity("a1", "b", "src", 1, "h1", "v", "RESOLVED"))
        db.raBuildDao.upsertBuild(RaChapterBuildEntity("b", "src", 1, "h1", "IDENTITY_READY", "a1"))
        db.raBuildDao.upsertLocalSpeakers(listOf(
            RaLocalSpeakerEntity("a1#L1", "a1", "L1", "[\"张三\"]", "张三", characterId = actor, resolution = "RESOLVED"),
            RaLocalSpeakerEntity("a1#L2", "a1", "L2", "[\"李四\"]", "李四", characterId = peer, resolution = "RESOLVED"),
        ))
        db.raBuildDao.upsertSegments(listOf(RaSegmentEntity("s1", "a1", "b", 1, 0, 0, 4, 0, "说话", "Character",
            seq = 1, localSpeakerId = "a1#L2", characterId = peer, sliceNoStart = 1, sliceNoEnd = 1, sliceNosJson = "[1]")))
        db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("e1", "b", "a1", 2, 0, 0, 5, "张三其实冒充了李四", "ATTRIBUTE",
            subjectLocalId = "a1#L1", objectText = "冒充李四", grade = "A", subKind = "本章动线", groupKey = "TIMELINE", refsJson = "[1]")))
        db.raArchiveDao.upsertRisk(RaSplitRiskEntity("r1", "b", actor, peer, "李四", "冒名顶替：假扮", "[\"e1\"]"))

        val httpEntered = java.util.concurrent.CountDownLatch(1)
        val allowHttpReply = java.util.concurrent.CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.use { it.readBytes() }
            httpEntered.countDown()
            allowHttpReply.await(5, java.util.concurrent.TimeUnit.SECONDS)
            val propJson = """{"chapters":{"c1":{"proposals":[{"taskKey":"t_$actor","kind":"DISGUISE_MIGRATE","peerKey":"k1","fromChapter":2,"toChapter":2,"voiceStrategy":"REUSE_PEER_VOICE","voiceLabel":"伪装：李四","targetGender":"男","targetAgeBand":"中年","targetRoleType":"核心","proofKeys":["p1"],"reason":"张三在第2章冒充李四"}]}}}"""
            val reply = JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", propJson)))).toString().toByteArray()
            ex.responseHeaders.set("Content-Type", "application/json")
            ex.sendResponseHeaders(200, reply.size.toLong())
            ex.responseBody.use { it.write(reply) }
            ex.close()
        }
        server.start()
        try {
            val prov = AiProvider("p", "t", "http://127.0.0.1:${server.address.port}", "k")
            val mdl = AiModelEntry("m", "p", "m", "m", requestAttempts = 1, validateRetries = 0, testOk = true)
            models.save(AiModelsConfig(listOf(prov), listOf(mdl), AiStageAssignments(archive = listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled = true))

            vm.onIntent(ArchiveIntent.Load("b", actor))
            waitLoaded(actor)
            assertTrue(vm.state.value.proposals.isEmpty())

            vm.onIntent(ArchiveIntent.CheckCorrections)
            // Let mutate()'s immediate load() complete while the AI HTTP request is still in-flight (realistic >1s latency)
            repeat(50) {
                pumpMain()
                if (!vm.state.value.busy && !vm.state.value.loading && httpEntered.count == 0L) return@repeat
                delay(20)
            }
            assertTrue("HTTP call must be in-flight", httpEntered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            allowHttpReply.countDown()
            repeat(80) {
                pumpMain()
                if (db.raArchiveDao.proposalsOfCharacter("b", actor).isNotEmpty()) return@repeat
                delay(50)
            }
            assertEquals("DB has the new proposal", 1, db.raArchiveDao.proposalsOfCharacter("b", actor).size)
            repeat(15) {
                pumpMain()
                delay(30)
            }
            assertEquals(
                "ViewModel state.proposals must refresh after CheckCorrections finishes S4B, without user leaving the screen!",
                1,
                vm.state.value.proposals.size,
            )
        } finally {
            allowHttpReply.countDown()
            server.stop(0)
        }
    }

    /**
     * R1-P1-6: enqueueManualCorrection uses actor.lastChapter instead of max book/peer chapter,
     * silently dropping valid disguise proposals covering chapters where actor was disguised as peer!
     */
    @Test fun ui02b_manualCheckCorrectionsWatermarkMustCoverPeersDisguiseChapters() = runBlocking {
        // Actor appeared as himself in chapter 0 (Ch1), then disguised as Peer in chapter 1 (Ch2)!
        val actor = chars.ensureCharacter("b", "张三", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        val peer = chars.ensureCharacter("b", "李四", "核心", "男", "中年", 1, emptyList(), "ACTIVE", "ai", "explicit").id
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity("a1", "b", "src", 1, "h1", "v", "RESOLVED"))
        db.raBuildDao.upsertBuild(RaChapterBuildEntity("b", "src", 1, "h1", "IDENTITY_READY", "a1"))
        db.raBuildDao.upsertLocalSpeakers(listOf(
            RaLocalSpeakerEntity("a1#L1", "a1", "L1", "[\"张三\"]", "张三", characterId = actor, resolution = "RESOLVED"),
            RaLocalSpeakerEntity("a1#L2", "a1", "L2", "[\"李四\"]", "李四", characterId = peer, resolution = "RESOLVED"),
        ))
        db.raBuildDao.upsertSegments(listOf(RaSegmentEntity("s1", "a1", "b", 1, 0, 0, 4, 0, "说话", "Character",
            seq = 1, localSpeakerId = "a1#L2", characterId = peer, sliceNoStart = 1, sliceNoEnd = 1, sliceNosJson = "[1]")))
        db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("e1", "b", "a1", 2, 0, 0, 5, "张三其实冒充了李四", "ATTRIBUTE",
            subjectLocalId = "a1#L1", objectText = "冒充李四", grade = "A", subKind = "本章动线", groupKey = "TIMELINE", refsJson = "[1]")))
        db.raArchiveDao.upsertRisk(RaSplitRiskEntity("r1", "b", actor, peer, "李四", "冒名顶替：假扮", "[\"e1\"]"))

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.use { it.readBytes() }
            val propJson = """{"chapters":{"c1":{"proposals":[{"taskKey":"t_$actor","kind":"DISGUISE_MIGRATE","peerKey":"k1","fromChapter":2,"toChapter":2,"voiceStrategy":"REUSE_PEER_VOICE","voiceLabel":"伪装：李四","targetGender":"男","targetAgeBand":"中年","targetRoleType":"核心","proofKeys":["p1"],"reason":"张三在第2章冒充李四"}]}}}"""
            val reply = JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", propJson)))).toString().toByteArray()
            ex.responseHeaders.set("Content-Type", "application/json")
            ex.sendResponseHeaders(200, reply.size.toLong())
            ex.responseBody.use { it.write(reply) }
            ex.close()
        }
        server.start()
        try {
            val prov = AiProvider("p", "t", "http://127.0.0.1:${server.address.port}", "k")
            val mdl = AiModelEntry("m", "p", "m", "m", requestAttempts = 1, validateRetries = 0, testOk = true)
            models.save(AiModelsConfig(listOf(prov), listOf(mdl), AiStageAssignments(archive = listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled = true))

            archives.enqueueManualCorrection("b", actor)
            archives.processPendingCorrections()
            val props = db.raArchiveDao.proposalsOfCharacter("b", actor)
            assertEquals("Manual 4B watermark must cover analyzed book/peer chapter 2 (not drop because actor.lastChapter==0)!", 1, props.size)
        } finally {
            server.stop(0)
        }
    }
}
