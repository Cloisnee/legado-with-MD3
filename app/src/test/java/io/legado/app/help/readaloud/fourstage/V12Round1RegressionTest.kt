package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.gateway.DownloadCacheSettingsGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.domain.model.settings.DownloadCacheSettings
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.analysis.v4.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.net.InetSocketAddress

/** 仓内永久回归：完整保留 v1.2 首轮独立审核反例及原断言；审核原件只读不变。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12Round1RegressionTest {
    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var chars: RaCharacterRepository
    private lateinit var builds: RaBuildRepository
    private lateinit var planA: RaPlanARepository
    private lateinit var models: AiModelRepository
    private lateinit var config: AnalysisConfigStore
    private lateinit var archives: RaArchiveService
    private lateinit var executor: RaArchiveProposalExecutor

    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext()
        app.injectAsAppCtx()
        io.legado.app.help.config.AppConfigStore.init(app)
        runCatching { stopKoin() }
        startKoin {
            modules(module {
                single<DownloadCacheSettingsGateway> {
                    object : DownloadCacheSettingsGateway {
                        private val flow = MutableStateFlow(DownloadCacheSettings())
                        override val currentSettings: DownloadCacheSettings get() = flow.value
                        override val settings: Flow<DownloadCacheSettings> = flow
                        override suspend fun update(transform: (DownloadCacheSettings) -> DownloadCacheSettings) {
                            flow.value = transform(flow.value)
                        }
                    }
                }
            })
        }
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val words = WordLibraryRepository(app)
        chars = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        planA = RaPlanARepository(db, db.raPlanADao)
        models = AiModelRepository(app)
        config = AnalysisConfigStore(app)
        archives = RaArchiveService(db, builds, chars, AiSpeechClient(models, config, AiRequestScheduler()), models, config)
        executor = RaArchiveProposalExecutor(db, chars, ReadAloudVoicePoolRepository(app), archives)
    }

    @After fun tearDown() {
        db.close()
        runCatching { stopKoin() }
    }

    private fun <T> withHttp(code: Int, body: String, block: suspend (String) -> T): T = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.use { it.readBytes() }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun s2Person(
        id: String,
        name: String,
        says: List<Int>,
        mentions: List<Int> = emptyList(),
        gender: String = "男",
        genderGrade: String = "A",
        age: String = "青年",
        ageGrade: String = "A",
        aliases: List<Triple<String, String, Int>> = emptyList(),
        roleType: String = "核心",
    ): JSONObject {
        val line = (says + mentions).firstOrNull() ?: 1
        fun opt(v: String, g: String = "A", l: Int = line) = JSONObject()
            .put("value", v).put("ev", JSONObject().put(g, JSONArray().put(l)))
        return JSONObject().apply {
            put("id", id)
            put("kind", if (says.isEmpty()) "被提及人" else "说话人")
            put("roleType", roleType)
            put("says", JSONArray(says))
            put("mentions", JSONArray(mentions))
            put("base", JSONObject().apply {
                put("name", opt(name))
                put("aliases", JSONArray().apply {
                    aliases.forEach { (av, ag, al) ->
                        put(JSONObject().put("value", av).put("type", "昵称")
                            .put("ev", JSONObject().put(ag, JSONArray().put(al))))
                    }
                })
                put("gender", opt(gender, genderGrade))
                put("age", opt(age, ageGrade))
            })
            put("details", JSONObject())
            put("other", JSONObject())
        }
    }

    private fun wrapS2(vararg people: JSONObject): String =
        JSONObject().put("chapters", JSONObject().put("c1", JSONObject().put("people", JSONArray(people.toList())))).toString()

    /** R1-P0-1a: HTTP 200 valid chat completion with usage.credits/balance MUST pass. */
    @Test fun adv01a_http200WithUsageCreditsOrBalanceMustPass() {
        val body = """{"id":"chatcmpl-1","choices":[{"message":{"role":"assistant","content":"pong"}}],"usage":{"prompt_tokens":1,"completion_tokens":1,"credits_used":0.0001,"balance":99.5}}"""
        val res = AiModelTestCategory.response(200, body, 35)
        assertTrue("HTTP 200 OpenRouter/proxy response must pass, got ok=${res.ok} cat=${res.category} msg=${res.message}", res.ok)
        assertEquals(AiModelTestCategory.PASS, res.category)
    }

    /** R1-P0-1b: HTTP 200 valid Gemini reply mentioning "not found" MUST pass; while HTTP 200 proxy error object MUST fail. */
    @Test fun adv01b_http200GeminiReplyMustPassWhileExplicitErrorObjectFails() {
        val gemini200 = """{"candidates":[{"content":{"parts":[{"text":"Pong! I have not found any issue with your connection."}]}}]}"""
        val okRes = AiModelTestCategory.response(200, gemini200, 42)
        assertTrue("HTTP 200 Gemini reply must pass, got ok=${okRes.ok} cat=${okRes.category} msg=${okRes.message}", okRes.ok)
        val proxyErr200 = """{"error":{"message":"insufficient quota for key","code":"insufficient_quota"}}"""
        val failRes = AiModelTestCategory.response(200, proxyErr200, 40)
        assertFalse("HTTP 200 explicit error object must still fail", failRes.ok)
        assertEquals(AiModelTestCategory.QUOTA, failRes.category)
    }

    /** R1-P0-2: StepFun valid API key probing /v1/audio/music/query {"task_id":"probe-not-exist"} returns HTTP 404 or 400 "task not found" — MUST pass! */
    @Test fun adv02_stepfunValidKey404OrTaskNotFoundMustPass() {
        val res404 = withHttp(404, """{"error":{"message":"task not found","type":"invalid_request_error"}}""") { base ->
            AudioSynthPlatforms.probe(AudioSynthPlatforms.PLATFORM_STEPFUN, base, "sk-valid-key")
        }
        val res400 = withHttp(400, """{"error":{"message":"task_id probe-not-exist not found"}}""") { base ->
            AudioSynthPlatforms.probe(AudioSynthPlatforms.PLATFORM_STEPFUN, base, "sk-valid-key")
        }
        assertTrue("StepFun valid key 404 task-not-found must pass probe, got ok=${res404.ok} cat=${res404.category} msg=${res404.message}", res404.ok)
        assertTrue("StepFun valid key 400 task-not-found must pass probe, got ok=${res400.ok} cat=${res400.category} msg=${res400.message}", res400.ok)
    }

    /** R1-P1-1a: S2 same-name two cards ("赵奎" & "赵奎", no splitRisks) MUST merge in production ObservationAdapter -> mergeSpeakers. */
    @Test fun adv03_s2SameNameTwoCardsMustMergeInProductionPayload() {
        val raw = wrapS2(
            s2Person("L1", "赵奎", says = listOf(1)),
            s2Person("L2", "赵奎", says = listOf(2)),
        )
        val paragraphs = listOf(
            CanonicalSpeechParagraph(0, "“站住！”", 0),
            CanonicalSpeechParagraph(1, "“把东西交出来！”", 10),
        )
        val slices = ChapterSlicer.slice(paragraphs)
        val assembly = ScriptAssembly.assemble(paragraphs, slices, listOf(
            ScriptLine(1, "赵奎", "愤怒", "喝斥"),
            ScriptLine(2, "赵奎", "愤怒", "逼问"),
        ))
        val result = ObservationContract.decode(raw, "c1", 2, mapOf(1 to "赵奎", 2 to "赵奎"))
        assertEquals("preview merges same-name cards", 1, result.people.size)
        val merged = ObservationAdapter.toStage2Payload(result, assembly, slices, 0).mergeSpeakers({ _, _ -> true })
        assertEquals("production mergeSpeakers must merge same-name cards without splitRisks", 1, merged.speakers.size)
    }

    /** R1-P1-1b: Opposite A-grade gender MUST NOT merge in production ObservationAdapter -> mergeSpeakers. */
    @Test fun adv04a_oppositeGenderMustNotMergeInProduction() {
        val paragraphs = listOf(
            CanonicalSpeechParagraph(0, "“我是甲。”", 0),
            CanonicalSpeechParagraph(1, "“我是乙。”", 10),
        )
        val slices = ChapterSlicer.slice(paragraphs)
        val assembly = ScriptAssembly.assemble(paragraphs, slices, listOf(
            ScriptLine(1, "甲", "平静", "自然"),
            ScriptLine(2, "乙", "平静", "自然"),
        ))
        val rawGender = wrapS2(
            s2Person("L1", "张三", says = listOf(1), gender = "男", genderGrade = "A", aliases = listOf(Triple("小张", "A", 1))),
            s2Person("L2", "小张", says = listOf(2), gender = "女", genderGrade = "A"),
        )
        val res = ObservationContract.decode(rawGender, "c1", 2, mapOf(1 to "甲", 2 to "乙"))
        assertEquals("preview refuses opposite A-grade gender merge", 2, res.people.size)
        val merged = ObservationAdapter.toStage2Payload(res, assembly, slices, 0).mergeSpeakers({ _, _ -> true })
        assertEquals("production must NOT merge opposite A-grade genders", 2, merged.speakers.size)
    }

    /** R1-P1-1c: Bare class name alias ("老人") MUST NOT merge in production ObservationAdapter -> mergeSpeakers. */
    @Test fun adv04b_bareClassAliasMustNotMergeInProduction() {
        val paragraphs = listOf(
            CanonicalSpeechParagraph(0, "“我是甲。”", 0),
            CanonicalSpeechParagraph(1, "“我是乙。”", 10),
        )
        val slices = ChapterSlicer.slice(paragraphs)
        val assembly = ScriptAssembly.assemble(paragraphs, slices, listOf(
            ScriptLine(1, "甲", "平静", "自然"),
            ScriptLine(2, "乙", "平静", "自然"),
        ))
        val rawBare = wrapS2(
            s2Person("L1", "张三", says = listOf(1), aliases = listOf(Triple("老人", "A", 1))),
            s2Person("L2", "老人", says = listOf(2)),
        )
        val res = ObservationContract.decode(rawBare, "c1", 2, mapOf(1 to "甲", 2 to "乙"))
        assertEquals("preview refuses bare class name merge", 2, res.people.size)
        val merged = ObservationAdapter.toStage2Payload(res, assembly, slices, 0).mergeSpeakers({ _, _ -> true })
        assertEquals("production must NOT merge via bare class name alias '老人'", 2, merged.speakers.size)
    }

    /** R1-P1-2a: DISGUISE_MIGRATE with voiceStrategy=NONE must NOT fabricate a DISGUISE voice profile. */
    @Test fun adv05a_disguiseNoneStrategyMustNotFabricateVoiceProfile() = runBlocking {
        val zs = chars.ensureCharacter("b", "张三", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        val ls = chars.ensureCharacter("b", "李四", "核心", "男", "中年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        chars.setDefaultVoice(zs, "男青年01", "ez")
        chars.setDefaultVoice(ls, "男中年01", "el")
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity("a2", "b", "src", 2, "h2", "v", "RESOLVED"))
        db.raBuildDao.upsertBuild(RaChapterBuildEntity("b", "src", 2, "h2", "IDENTITY_READY", "a2"))
        db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("a2#L1", "a2", "L1", "[\"李四\"]", "李四",
            characterId = ls, resolution = "RESOLVED")))
        db.raBuildDao.upsertSegments(listOf(RaSegmentEntity("s2", "a2", "b", 2, 0, 0, 5, 0, "台词", "Character",
            seq = 1, localSpeakerId = "a2#L1", characterId = ls, sliceNoStart = 1, sliceNoEnd = 1, sliceNosJson = "[1]")))
        db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("e2", "b", "a2", 3, 0, 0, 5, "原来他一直用本音假装李四", "ATTRIBUTE",
            subjectLocalId = "a2#L1", objectText = "伪装", grade = "A", subKind = "本章动线", groupKey = "TIMELINE", refsJson = "[1]")))
        val pNone = RaArchiveProposalEntity("prop_none_disguise", "b", zs, ls, "DISGUISE_MIGRATE", 2, 2,
            "NONE", "", evidenceIdsJson = "[\"e2\"]", reason = "用本音冒充")
        db.raArchiveDao.upsertProposal(pNone)
        executor.applyProposal("b", pNone.id).getOrThrow()
        assertTrue("voiceStrategy=NONE must NOT create DISGUISE profile",
            db.raCharacterDao.voiceProfilesOf(zs).none { it.kind == "DISGUISE" })
    }

    /** R1-P1-2b: LONG_VOICE_SHIFT with voiceStrategy=NONE must be rejected by ArchiveCorrectionContract. */
    @Test fun adv05b_longVoiceShiftWithNoneStrategyMustBeRejected() {
        val task = CorrectionTask("t1", "b", "zs", mapOf("p1" to CorrectionProof("e2", "A")), emptyMap(), 5)
        val rawShiftNone = """{"chapters":{"c1":{"proposals":[{"taskKey":"t1","kind":"LONG_VOICE_SHIFT","peerKey":null,"fromChapter":2,"toChapter":null,"voiceStrategy":"NONE","voiceLabel":"成长","targetGender":"","targetAgeBand":"","targetRoleType":"","proofKeys":["p1"],"reason":"成长"}]}}}"""
        val decoded = ArchiveCorrectionContract.decode(rawShiftNone, "c1", mapOf("t1" to task))
        assertTrue("LONG_VOICE_SHIFT with voiceStrategy=NONE must be rejected", decoded.isEmpty())
    }

    /** R1-P1-3a: Suppressing an attribute override on Character X must NOT block applying a 4B proposal on Character Y. */
    @Test fun adv06a_otherCharacterOverrideMustNotBlockProposalApply() = runBlocking {
        val x = chars.ensureCharacter("b", "无关甲", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        val y = chars.ensureCharacter("b", "张三", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        val peer = chars.ensureCharacter("b", "李四", "核心", "男", "中年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        chars.setDefaultVoice(y, "男青年01", "ey")
        chars.setDefaultVoice(peer, "男中年01", "ep")
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity("a1", "b", "src", 1, "h1", "v", "RESOLVED"))
        db.raBuildDao.upsertBuild(RaChapterBuildEntity("b", "src", 1, "h1", "IDENTITY_READY", "a1"))
        db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("a1#L1", "a1", "L1", "[\"李四\"]", "李四",
            characterId = peer, resolution = "RESOLVED")))
        db.raBuildDao.upsertSegments(listOf(RaSegmentEntity("s1", "a1", "b", 1, 0, 0, 5, 0, "打铁", "Character",
            seq = 1, localSpeakerId = "a1#L1", characterId = peer, sliceNoStart = 1, sliceNoEnd = 1, sliceNosJson = "[1]")))
        val proof = RaEvidenceEntity("ey1", "b", "a1", 2, 0, 0, 5, "张三本是铁匠", "ATTRIBUTE",
            subjectLocalId = "a1#L1", objectText = "铁匠", grade = "A", subKind = "职业身份", groupKey = "IDENTITY", refsJson = "[1]")
        db.raBuildDao.upsertEvidence(listOf(proof))
        val key = proof.toDomain().semanticOverrideKeys().first { !it.startsWith("retract:") }
        planA.applyUserOverride("b", x, key, "铁匠", deleted = true, locked = true, reason = "甲不是铁匠")

        val p = RaArchiveProposalEntity("prop_y", "b", y, peer, "DISGUISE_MIGRATE", 1, 1,
            "REUSE_PEER_VOICE", "伪装：李四", "男", "中年", "核心", "[\"ey1\"]", "张三扮李四")
        db.raArchiveDao.upsertProposal(p)
        val res = executor.applyProposal("b", p.id)
        assertTrue("Override on unrelated character X must NOT block proposal on character Y: ${res.exceptionOrNull()}", res.isSuccess)
    }

    /** R1-P1-3b: Suppressing an attribute override on Character X must NOT strip Character Y's proof in S4B processPendingCorrections. */
    @Test fun adv06b_otherCharacterOverrideMustNotStripProofInS4B() = runBlocking {
        val x = chars.ensureCharacter("b", "无关甲", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        val y = chars.ensureCharacter("b", "张三", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity("a1", "b", "src", 1, "h1", "v", "RESOLVED"))
        db.raBuildDao.upsertBuild(RaChapterBuildEntity("b", "src", 1, "h1", "IDENTITY_READY", "a1"))
        db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("a1#L1", "a1", "L1", "[\"张三\"]", "张三",
            characterId = y, resolution = "RESOLVED")))
        val proof = RaEvidenceEntity("ey1", "b", "a1", 2, 0, 0, 5, "张三本是铁匠", "ATTRIBUTE",
            subjectLocalId = "a1#L1", objectText = "铁匠", grade = "A", subKind = "职业身份", groupKey = "IDENTITY", refsJson = "[1]")
        db.raBuildDao.upsertEvidence(listOf(proof))
        val key = proof.toDomain().semanticOverrideKeys().first { !it.startsWith("retract:") }
        planA.applyUserOverride("b", x, key, "铁匠", deleted = true, locked = true, reason = "甲不是铁匠")

        archives.enqueueManualCorrection("b", y)
        var httpCalled = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            httpCalled = true
            ex.requestBody.use { it.readBytes() }
            val reply = """{"choices":[{"message":{"content":"{\"chapters\":{\"c1\":{\"proposals\":[]}}}"}}]}""".toByteArray()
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
            archives.processPendingCorrections()
        } finally {
            server.stop(0)
        }
        val task = db.raArchiveDao.correctionTask("b", y)!!
        assertTrue("Unrelated character X override must NOT cause S4B to treat Y as having no valid A/B proof (lastError=${task.lastError})", httpCalled)
    }

    /** Positive control: Slicer v3 + Version constants + clean contracts pass. */
    @Test fun adv07_positiveControlPasses() {
        val realSentence = "男主看到把自己从头到尾变成栾芊芊的替身女配，在“眸中闪过三分阴狠，四分怀念，二点五分嘲讽和零点五分复杂”后，把替身女配留在了身边，开始“心灰意冷”的跟替身女配日夜爆炒。"
        val units = QuoteSpeechRules.splitToUnits(realSentence).map { realSentence.substring(it.start, it.end) }
        assertEquals(4, units.size)
        assertEquals("slicer_v3", ChapterSlicer.VERSION)
        assertEquals("v4.6-fourstage.2", SpeechAnalysisPipelineV4.RESOLVER_VERSION)
    }
}
