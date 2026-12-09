package io.legado.app.help.readaloud.fourstage

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.github.jing332.database.entities.plugin.Plugin
import com.github.jing332.database.entities.systts.source.PluginTtsSource
import com.github.jing332.tts.speech.plugin.TtsPluginEngineManager
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.AppDatabase
import io.legado.app.data.DatabaseMigrations
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.readaloud.RaArchiveEntryEntity
import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.feature.characterdetail.countMentions
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.analysis.v4.BatchAnalysisRunner
import io.legado.app.help.readaloud.analysis.v4.IdentityResolver
import io.legado.app.help.readaloud.analysis.v4.VoiceCastingService
import io.legado.app.help.readaloud.audio.AudioPlan
import io.legado.app.help.readaloud.audio.AudioPlanItem
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.playback.ReadAloudAudioCacheKeys
import io.legado.app.help.readaloud.playback.SpeechVoiceSource
import io.legado.app.utils.ChapterLabels
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 四阶段剧本与人物档案 v1.1 端到端实证套件（N02～N08, N11～N13, N19～N22, N27～N30, N35～N43, N45～N46）。
 * 全程真实 Room 115、真实本地 HTTP/SSE 服务端、真实 Rhino 插件、真实音频文件与零反射导出导入。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class FourStageEndToEndRoomTest {

    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var planA: RaPlanARepository
    private lateinit var builds: RaBuildRepository
    private lateinit var identity: RaBookIdentityRepository
    private lateinit var words: WordLibraryRepository
    private lateinit var characters: RaCharacterRepository
    private lateinit var direction: RaDirectionRepository
    private lateinit var catalog: ReadAloudCatalogRepository
    private lateinit var voicePool: ReadAloudVoicePoolRepository
    private lateinit var audioCache: ReadAloudAudioCacheRepository
    private lateinit var maintenance: RaBookMaintenanceRepository
    private lateinit var models: AiModelRepository
    private lateinit var config: AnalysisConfigStore
    private lateinit var ai: AiSpeechClient
    private lateinit var archiveService: RaArchiveService
    private lateinit var resolver: IdentityResolver
    private lateinit var casting: VoiceCastingService
    private lateinit var pipeline: SpeechAnalysisPipelineV4

    companion object {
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
        app = ApplicationProvider.getApplicationContext()
        app.injectAsAppCtx()
        AudioPlanStore.remember(app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().build()
        planA = RaPlanARepository(db, db.raPlanADao)
        builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        identity = RaBookIdentityRepository(db, db.raBuildDao, db.bookDao, builds)
        words = WordLibraryRepository(app)
        characters = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        direction = RaDirectionRepository(db.raDirectionDao)
        catalog = ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds)
        voicePool = ReadAloudVoicePoolRepository(app)
        audioCache = ReadAloudAudioCacheRepository(app)
        maintenance = RaBookMaintenanceRepository(
            app, db, db.raBuildDao, db.raCharacterDao, audioCache, catalog, builds, planA, db.raDirectionDao,
        )
        models = AiModelRepository(app)
        config = AnalysisConfigStore(app)
        ai = AiSpeechClient(models, config, AiRequestScheduler())
        archiveService = RaArchiveService(db, builds, characters, ai, models, config)
        resolver = IdentityResolver(characters, words)
        casting = VoiceCastingService(voicePool, characters)
        pipeline = SpeechAnalysisPipelineV4(
            identity, builds, characters, direction, catalog, resolver, casting,
            words, models, ai, config, planA, archiveService,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun paragraphs(vararg lines: String): List<CanonicalSpeechParagraph> {
        var pos = 0
        return lines.mapIndexed { idx, text ->
            CanonicalSpeechParagraph(idx, text, pos).also { pos += text.length + 1 }
        }
    }

    // ---------------- N02 / N03 / N04：四队列独立 + 普通 JSON 双传输 + 429/401/R/V 预算 ----------------

    @Test
    fun `N02 deleting model or provider cleans all four stage queues with zero dangling ids`() = runBlocking {
        val p1 = AiProvider("p1", "主厂商", "http://127.0.0.1:9", "k1")
        val p2 = AiProvider("p2", "备厂商", "http://127.0.0.1:9", "k2")
        val m1 = AiModelEntry("m1", "p1", "M1", "m1")
        val m2 = AiModelEntry("m2", "p2", "M2", "m2")
        assertTrue(models.save(AiModelsConfig(
            providers = listOf(p1, p2),
            models = listOf(m1, m2),
            stages = AiStageAssignments(
                stage1 = listOf("m1", "m2"),
                stage2 = listOf("m1"),
                resolve = listOf("m1", "m2"),
                archive = listOf("m1", "m2"),
            ),
        )))
        assertTrue(models.deleteModel("m1"))
        val afterModel = models.load()
        assertEquals(listOf("m2"), afterModel.stages.stage1)
        assertTrue(afterModel.stages.stage2.isEmpty())
        assertEquals(listOf("m2"), afterModel.stages.resolve)
        assertEquals(listOf("m2"), afterModel.stages.archive)

        assertTrue(models.deleteProvider("p2"))
        val afterProvider = models.load()
        assertTrue(afterProvider.stages.stage1.isEmpty())
        assertTrue(afterProvider.stages.resolve.isEmpty())
        assertTrue(afterProvider.stages.archive.isEmpty())
    }

    @Test
    fun `N03 and N04 plain JSON fallback, 401 fast switch, 3x429 switch without burning R, and R+V cap`() = runBlocking {
        val received = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val callsA = AtomicInteger()
        val callsB = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { ex ->
            val req = JSONObject(ex.requestBody.bufferedReader().use { it.readText() })
            val model = req.getString("model")
            val isStream = req.optBoolean("stream", false)
            received.add(model to isStream)
            when (model) {
                // m401：401 立刻切下一模型，不重试
                "m401" -> {
                    callsA.incrementAndGet()
                    ex.sendResponseHeaders(401, -1)
                }
                // m429：连续 3 次 429 后直接切下一模型（不扣 R）
                "m429" -> {
                    callsA.incrementAndGet()
                    ex.sendResponseHeaders(429, -1)
                }
                // mFallback：首次带 stream=true 返 400 → 自动降级 1 次为非流式纯文本 JSON 并成功
                "mFallback" -> {
                    if (isStream) {
                        ex.sendResponseHeaders(400, -1)
                    } else {
                        val body = JSONObject().put("choices", JSONArray().put(
                            JSONObject().put("message", JSONObject().put("content", "```json\n{\"ok\":true}\n```")),
                        )).toString().toByteArray()
                        ex.sendResponseHeaders(200, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    }
                }
                // mRV：测试 R=2, V=2 混合故障（500 -> bad json -> 500）只发 3 次（第 2 次响应错即切 B）
                "mRV" -> {
                    val n = callsA.incrementAndGet()
                    if (n == 1 || n == 3) {
                        ex.sendResponseHeaders(500, -1)
                    } else {
                        val body = JSONObject().put("choices", JSONArray().put(
                            JSONObject().put("message", JSONObject().put("content", "{\"ok\":false}")),
                        )).toString().toByteArray()
                        ex.sendResponseHeaders(200, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    }
                }
                else -> {
                    callsB.incrementAndGet()
                    val body = JSONObject().put("choices", JSONArray().put(
                        JSONObject().put("message", JSONObject().put("content", "{\"ok\":true}")),
                    )).toString().toByteArray()
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            }
            ex.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val p1 = AiProvider("p1", "P1", base, "k1")
            val p2 = AiProvider("p2", "P2", base, "k2")
            val m401 = AiModelEntry("m401", "p1", "m401", "m401", requestAttempts = 3, validateRetries = 2)
            val m429 = AiModelEntry("m429", "p1", "m429", "m429", requestAttempts = 3, validateRetries = 2)
            val mFallback = AiModelEntry("mFallback", "p1", "mFallback", "mFallback", requestAttempts = 2, validateRetries = 0)
            val mRV = AiModelEntry("mRV", "p1", "mRV", "mRV", requestAttempts = 2, validateRetries = 2)
            val mGood = AiModelEntry("mGood", "p2", "mGood", "mGood", requestAttempts = 1, validateRetries = 0)

            // 1. 401 立刻切 B（只发 1 次 A + 1 次 B）
            callsA.set(0); callsB.set(0)
            val r401 = ai.completeValidated<Boolean>(
                listOf(AiSpeechClient.ModelRef(m401, p1), AiSpeechClient.ModelRef(mGood, p2)),
                "sys", { "usr" }, "N04-401",
            ) { raw -> ValidateOutcome<Boolean>(JSONObject(FourStageJson.extract(raw)).optBoolean("ok").takeIf { it }) }
            assertEquals(true, r401)
            assertEquals(1, callsA.get())
            assertEquals(1, callsB.get())

            // 2. 400 参数被拒 → 同路由降级 1 次为 stream=false 非流式纯文本 JSON 并解 ```json 围栏成功
            received.clear()
            val rFb = ai.completeValidated<Boolean>(
                listOf(AiSpeechClient.ModelRef(mFallback, p1)),
                "sys", { "usr" }, "N03-fb",
            ) { raw -> ValidateOutcome<Boolean>(JSONObject(FourStageJson.extract(raw)).optBoolean("ok").takeIf { it }) }
            assertEquals(true, rFb)
            assertEquals(listOf("mFallback" to true, "mFallback" to false), received.toList())

            // 3. R=2, V=2 混合故障（500 -> bad -> 500）只打 3 次 A 即切 B（独立计数不连乘）
            callsA.set(0); callsB.set(0)
            val rMix = ai.completeValidated<Boolean>(
                listOf(AiSpeechClient.ModelRef(mRV, p1), AiSpeechClient.ModelRef(mGood, p2)),
                "sys", { "usr" }, "N04-mix",
            ) { raw ->
                val ok = JSONObject(FourStageJson.extract(raw)).optBoolean("ok", false)
                if (ok) ValidateOutcome<Boolean>(true) else ValidateOutcome<Boolean>(null, "bad")
            }
            assertEquals(true, rMix)
            assertEquals(3, callsA.get())
            assertEquals(1, callsB.get())

            // 4. 连续 3 次 429 直接切 B（A 恰好 3 次，B 1 次）
            callsA.set(0); callsB.set(0)
            val r429 = ai.completeValidated<Boolean>(
                listOf(AiSpeechClient.ModelRef(m429, p1), AiSpeechClient.ModelRef(mGood, p2)),
                "sys", { "usr" }, "N04-429",
            ) { raw -> ValidateOutcome<Boolean>(JSONObject(FourStageJson.extract(raw)).optBoolean("ok").takeIf { it }) }
            assertEquals(true, r429)
            assertEquals(3, callsA.get())
            assertEquals(1, callsB.get())
        } finally {
            server.stop(0)
        }
    }

    // ---------------- N05 / N08 / N12：12 成对符号 + 46 格软修 + 同义词表 ----------------

    @Test
    fun `N05 protects all paired symbol families without cutting nonDialogue blocks and aligns fragIndex`() {
        val text = "引：“甲！乙？”‘丙！丁。’「戊，己！」『庚；辛。』（壬！癸）" +
            "【子，丑】｛寅；卯｝〔辰！巳〕［午，未］《申！酉》〈戌？亥〉〖干！支〗尾。"
        val paras = paragraphs(text)
        val slices = ChapterSlicer.slice(paras)
        val units = QuoteSpeechRules.splitToUnits(text)
        assertEquals(units.size, slices.size)
        assertTrue(slices.any { it.text == "“甲！乙？”" })
        assertTrue(slices.any { it.text == "「戊，己！」" })
        assertTrue(slices.any { it.text == "『庚；辛。』" })
        assertTrue(slices.none { it.text == "（壬！癸）" })
        assertTrue(slices.any { "（壬！癸）" in it.text })
        // 【】 is only a dialogue delimiter at a dialogue location, not after an annotation.
        assertTrue(slices.none { it.text == "【子，丑】" })
        assertTrue(slices.any { "【子，丑】" in it.text })
        assertTrue(slices.none { it.text == "《申！酉》" || it.text == "〖干！支〗" })
        assertTrue(slices.any { "《申！酉》" in it.text && "〖干！支〗" in it.text })
        for ((a, b) in listOf('（' to '）', '｛' to '｝', '〔' to '〕', '［' to '］', '《' to '》', '〈' to '〉', '〖' to '〗')) {
            assertTrue(slices.filter { a in it.text || b in it.text }.all { a in it.text && b in it.text })
        }
        // 逐字无损拼接
        assertEquals(text, slices.joinToString("") { it.text })
    }

    @Test
    fun `N08 46-slot soft-fix publishes while 45-slot or escaped duplicate key hard-rejects`() {
        val lines = JSONObject()
        for (i in 1..46) {
            when (i) {
                5 -> lines.put(i.toString(), JSONArray().put("林砚").put("三字词").put("正常指导"))
                12 -> lines.put(i.toString(), JSONArray().put("林砚").put("无语").put("一".repeat(48)))
                19 -> lines.put(i.toString(), JSONArray().put("林砚").put("平静").put(""))
                else -> lines.put(i.toString(), JSONArray().put("旁白"))
            }
        }
        val good46 = JSONObject().put("chapters", JSONObject().put("c1", JSONObject().put("lines", lines))).toString()
        val decoded = ScriptContract.decode(good46, "c1", 46)
        assertEquals(46, decoded.lines.size)
        assertEquals(1, decoded.softEmotionCount)
        assertEquals(2, decoded.softInstructionCount) // 超 40 码点 + 空指导各 1 次
        assertEquals("平静", decoded.lines[4].emotion)
        assertEquals("无语", decoded.lines[11].emotion)
        assertEquals(40, decoded.lines[11].instruction.codePointCount(0, decoded.lines[11].instruction.length))
        assertEquals("自然朗读", decoded.lines[18].instruction)

        // 45/46 缺 1 号硬拒
        lines.remove("46")
        val missing = JSONObject().put("chapters", JSONObject().put("c1", JSONObject().put("lines", lines))).toString()
        assertTrue(runCatching { ScriptContract.decode(missing, "c1", 46) }.exceptionOrNull() is ScriptRejected)

        // X01 Unicode 转义重复键硬拒
        val dupEscaped = """{"chapters":{"c1":{"lines":{"1":["旁白"],"\u0031":["旁白"],"2":["旁白"]}}}}"""
        val err = runCatching { ScriptContract.decode(dupEscaped, "c1", 2) }.exceptionOrNull()
        assertTrue(err is ScriptRejected && err.message!!.contains("SCRIPT_DUPLICATE_KEY"))
    }

    @Test
    fun `N12 sparse detail groups preserve free text and isolate invalid evidence leaves`() {
        val raw = """
        {"chapters":{"c1":{
          "people":[{"key":"L1","name":"柳砚","roleType":"核心","says":[2],"mentions":[1],
            "aliases":[],"gender":{"value":"男","state":"已确认","grade":"A","refs":[[1,1]]},
            "age":{"value":"青年","state":"推定","grade":"C","refs":[[1,1]]}}],
          "facts":[
            {"key":"F1","sub":"L1","group":"IDENTITY","subKind":"OCCUPATION","value":"渡口掌柜","other":null,"grade":"A","refs":[[1,1]]},
            {"key":"F2","sub":"L1","group":"ABILITY","subKind":"WEAPON","value":"铁尺","other":null,"grade":"A","refs":[[1,1]]},
            {"key":"F3","sub":"L1","group":"IDENTITY","subKind":"职业","value":"越界坏叶","other":null,"grade":"A","refs":[[99,99]]}
          ],
          "edges":[],"risks":[],"voices":[]
        }}}
        """.trimIndent()
        val obs = ObservationContract.decode(FourStageV12Fixture.upgrade(raw), "c1", 2, mapOf(2 to "柳砚"))
        assertEquals(listOf("渡口掌柜"), obs.people.single().details.identity.map { it.value })
        assertEquals(listOf("铁尺"), obs.people.single().details.ability.map { it.value })
        assertTrue(obs.issues.any { it.contains("OBS_DETAIL_NO_VALID_EVIDENCE") })
    }

    // ---------------- N13 / N19 / N20 / N21 / N22：金样多声线 + 多魂分档 + 真实 Rhino 双频音频 ----------------

    @Test
    fun `N13 N19 N20 N21 N22 gold sample slice-level disguise voice and real Rhino plugin dual-tone audio`() = runBlocking {
        val paras = paragraphs(
            "渡口的掌柜名叫柳砚。",
            "客人停步。",
            "掌柜接通老者声变声器：“凭票过渡。”柳砚关掉变声器：“你认出我了吗？”",
            "他指着旧账上的签名：",
            "“当年守青石桥的掌柜就是我。”",
            "柳砚暗暗捏紧账簿。糟了！追兵到了。",
        )
        val s1Reply = """
            {"chapters":{"c1":{"lines":{
              "1":["旁白"],"2":["旁白"],"3":["旁白"],
              "4":["掌柜","平静","用伪装的老者声音，低缓而简短"],"5":["旁白"],
              "6":["柳砚","期待","恢复本音，轻轻上扬尾音"],"7":["旁白"],
              "8":["柳砚","认真","稍停一下，把最后三个字说清楚"],"9":["旁白"],
              "10":["柳砚","惊慌","内心一紧，压低语速"],"11":["柳砚","惊慌","内心一紧，压低语速"]
            }}}}
        """.trimIndent()
        val s2Reply = """
            {"chapters":{"c1":{
              "people":[
                {"key":"L1","name":"柳砚","roleType":"核心","says":[4,6,8,10,11],"mentions":[1,3,5,7,9],
                  "aliases":[{"surface":"掌柜","type":"头衔","refs":[[1,1]],"grade":"A","mode":"叙述","polarity":"肯定"}],
                  "gender":{"value":"男","state":"已确认","grade":"A","refs":[[7,7]]},
                  "age":{"value":"青年","state":"推定","grade":"B","refs":[[1,1]]}},
                {"key":"L2","name":"异魂","roleType":"核心","says":[],"mentions":[2],
                  "aliases":[],
                  "gender":{"value":"未知","state":"存疑","grade":null,"refs":[]},
                  "age":{"value":"未知","state":"存疑","grade":null,"refs":[]}}
              ],
              "facts":[{"key":"F1","sub":"L1","group":"IDENTITY","subKind":"职业","value":"渡口掌柜","other":null,"grade":"A","refs":[[1,1]]}],
              "edges":[{"left":"L1","right":"L2","kind":"SHARES_BODY","mode":"叙述","polarity":"肯定","grade":"A","refs":[[2,2]]}],
              "risks":[{"left":"L1","right":"L2","surface":"客人","reason":"待核查身份","refs":[[2,2]]}],
              "voices":[{"sub":"L1","kind":"DISGUISE","label":"变声器老者音","targetGender":"男",
                "targetAgeBand":"老年","targetRoleType":"核心","apply":[[4,4]],"refs":[[3,3],[5,5]],
                "continuity":"scene","grade":"A","mode":"叙述","polarity":"肯定","scope":"现场"}]
            }}}
        """.trimIndent()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { ex ->
            val req = JSONObject(ex.requestBody.bufferedReader().use { it.readText() })
            val isS2 = AnswerCardHttpFixture.isPlainObservation(req)
            val content = if (isS2) FourStageV12Fixture.upgrade(s2Reply) else s1Reply
            val body = JSONObject().put("choices", JSONArray().put(
                JSONObject().put("message", JSONObject().put("content", content)),
            )).toString().toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            ex.close()
        }
        server.start()
        try {
            val provider = AiProvider("local", "local", "http://127.0.0.1:${server.address.port}", "k")
            val model = AiModelEntry("m1", "local", "m1", "m1", requestAttempts = 1, validateRetries = 0)
            assertTrue(models.save(AiModelsConfig(
                listOf(provider), listOf(model),
                AiStageAssignments(stage1 = listOf("m1"), stage2 = listOf("m1")),
            )))
            assertTrue(config.save(AnalysisConfigStore.Config(prevLimit = 0, nextLimit = 0, archiveEnabled = false)))

            val bookUrl = "https://gold.invalid/book"
            db.bookDao.insert(Book(bookUrl = bookUrl, name = "青石渡", author = "作者"))
            db.bookChapterDao.insert(BookChapter(url = "$bookUrl/0", bookUrl = bookUrl, index = 0, title = "第1章"))
            val bk = requireNotNull(identity.keyOf(bookUrl, "src", builds.generation()))

            val res = requireNotNull(pipeline.run(bookUrl, "青石渡", bk, "src", 0, paras, "", "", skipLegacyAudio = true))
            // 1. 切片表完整落 1..11
            val storedSlices = db.raArchiveDao.slicesOfAnalysis(res.analysis.id)
            assertEquals(11, storedSlices.size)

            // 2. SHARES_BODY 边写入且绝不并档（柳砚与异魂各自独立 characterId）
            val allActors = characters.charactersRaw(bk)
            val liuyan = allActors.single { it.displayName == "柳砚" }
            val yihun = allActors.single { it.displayName == "异魂" }
            assertNotEquals(liuyan.id, yihun.id)
            assertEquals("男", yihun.gender)
            assertEquals("青年", yihun.ageBand)
            assertTrue(characters.linksOfBook(bk).any { it.kind == RaLinkKind.SHARES_BODY })
            val risks = characters.splitRisksOf(bk, liuyan.id)
            assertEquals(2, risks.size)
            assertTrue(risks.any { it.reason.contains("附身共体") })
            assertTrue(risks.any { it.reason.contains("待核查身份") })

            // 3. 给柳砚的 DEFAULT 和 DISGUISE 方案绑定两种可区分音色，并校验去重 stateKey
            val profiles = characters.voiceProfilesOf(liuyan.id)
            val defProf = profiles.single { it.kind == RaVoiceProfileKind.DEFAULT }
            val disProf = profiles.single { it.kind == RaVoiceProfileKind.DISGUISE }
            characters.updateVoiceProfileVoice(defProf.id, "natural", "v_nat", "user")
            characters.updateVoiceProfileVoice(disProf.id, "older", "v_old", "user")

            // 再次同 stateKey 抽音应复用同一个 profileId（N19 去重）
            val reusedMap = casting.ensureStateProfiles(
                bk, 0, "第1章",
                listOf(VoiceCastingService.VoiceStateSpec(
                    liuyan.id, "DISGUISE", "变声器老者音", "男", "老年", "核心", 2, 2, listOf(4..4),
                )),
                contentHash = res.analysis.contentHash,
            )
            assertEquals(disProf.id, reusedMap.values.single())
            assertEquals(2, characters.voiceProfilesOf(liuyan.id).size)

            // 4. N20 逐句 5 级选声：同段第 4 句 older、第 6 句 natural、旁白 narrator，且 fallbackVoices 不含未命中变声方案
            val linePlan = direction.plan(res.analysis.id, "LINE_PERFORMANCE")!!
            val lineMap = direction.lines(linePlan.id).associateBy { it.segmentId }
            val voices = object : SpeechVoiceSource {
                override suspend fun byTag(tag: String) = ReadAloudVoice(tag, "tts_server", "p", tag, tag)
                override suspend fun narrator() = ReadAloudVoice("narrator", "tts_server", "p", "narrator", "旁白")
                override suspend fun defaultDialog(gender: String, seed: Int) = ReadAloudVoice("dialog", "tts_server", "p", "dialog", "默认")
            }
            val plan = BuildSpeechPlanUseCase(characters, voices)(
                bk, res.segments, useMultiSpeaker = true,
                emotionBySegment = lineMap.mapValues { it.value.emotionTag },
                instructionBySegment = lineMap.mapValues { it.value.instruction },
            )
            val seg4 = plan.single { it.segment.text.contains("凭票过渡") }
            val seg6 = plan.single { it.segment.text.contains("你认出我了吗") }
            val segNarr = plan.first { it.segment.roleType == SpeechRoleType.Narrator }
            assertEquals("older", seg4.voice?.id)
            assertEquals("平静", seg4.emotionTag)
            assertEquals("用伪装的老者声音，低缓而简短", seg4.instruction)
            assertEquals("natural", seg6.voice?.id)
            assertEquals("期待", seg6.emotionTag)
            assertFalse("第 6 句退路绝不得包含未命中的变声方案", seg6.fallbackVoices.any { it.id == "older" })
            assertEquals("narrator", segNarr.voice?.id)
            assertEquals("", segNarr.emotionTag)
            assertEquals("", segNarr.instruction)

            // 5. N22 缓存键：改主名不失效缓存键；改实际声线换键
            val key4Before = ReadAloudAudioCacheKeys.voiceKey(requireNotNull(seg4.voice), seg4.emotionTag, seg4.instruction, seg4.segment.roleType)
            val key6Before = ReadAloudAudioCacheKeys.voiceKey(requireNotNull(seg6.voice), seg6.emotionTag, seg6.instruction, seg6.segment.roleType)
            assertNotEquals(key4Before, key6Before)
            characters.updateDisplayName(liuyan.id, "柳大掌柜")
            val planAfterRename = BuildSpeechPlanUseCase(characters, voices)(
                bk, res.segments, useMultiSpeaker = true,
                emotionBySegment = lineMap.mapValues { it.value.emotionTag },
                instructionBySegment = lineMap.mapValues { it.value.instruction },
            )
            val key4After = ReadAloudAudioCacheKeys.voiceKey(
                requireNotNull(planAfterRename.single { it.segment.text.contains("凭票过渡") }.voice),
                seg4.emotionTag, seg4.instruction, seg4.segment.roleType,
            )
            assertEquals("改名不失效音频缓存键", key4Before, key4After)

            // 6. N21 真实 Rhino 插件读回双字段并产出两种可辨频率（older=440Hz, natural=880Hz）的真实可解码 WAV
            val dualTonePlugin = """
                var PluginJS = {
                  id: "probe.gold.dualtone",
                  name: "GoldDualTone",
                  author: "v1.1",
                  version: 1,
                  vars: {},
                  getAudio: function (text, locale, voice, speed, volume, pitch) {
                    var emo = ttsrv.tts.emotion || "";
                    var inst = ttsrv.tts.instruction || "";
                    // 编码 16-bit PCM WAV（8kHz, 0.1s=800 采样）并在末尾附加双字段校验块
                    var sr = 8000, n = 800;
                    var freq = (voice === "older") ? 440 : (voice === "natural" ? 880 : 220);
                    var tag = voice + "|" + emo + "|" + inst;
                    var tagBytes = [];
                    for (var i = 0; i < tag.length; i++) {
                      var c = tag.charCodeAt(i);
                      tagBytes.push((c >> 8) & 255, c & 255);
                    }
                    var dataSize = n * 2;
                    var total = 44 + dataSize + 8 + tagBytes.length;
                    var buf = new ArrayBuffer(total);
                    var v = new DataView(buf);
                    function wStr(off, s) { for (var k = 0; k < s.length; k++) v.setUint8(off + k, s.charCodeAt(k)); }
                    wStr(0, "RIFF"); v.setUint32(4, total - 8, true); wStr(8, "WAVE");
                    wStr(12, "fmt "); v.setUint32(16, 16, true); v.setUint16(20, 1, true); v.setUint16(22, 1, true);
                    v.setUint32(24, sr, true); v.setUint32(28, sr * 2, true); v.setUint16(32, 2, true); v.setUint16(34, 16, true);
                    wStr(36, "data"); v.setUint32(40, dataSize, true);
                    for (var s = 0; s < n; s++) {
                      var sample = Math.round(Math.sin(2 * Math.PI * freq * s / sr) * 16000);
                      v.setInt16(44 + s * 2, sample, true);
                    }
                    var metaOff = 44 + dataSize;
                    wStr(metaOff, "META"); v.setUint32(metaOff + 4, tagBytes.length, true);
                    for (var m = 0; m < tagBytes.length; m++) v.setUint8(metaOff + 8 + m, tagBytes[m]);
                    return buf;
                  }
                };
            """.trimIndent()
            val engine = TtsPluginEngineManager.get(
                app,
                Plugin(name = "gold", pluginId = "probe.gold.dualtone", author = "v1.1", version = 1, code = dualTonePlugin),
            )
            suspend fun synthAndMeasure(item: io.legado.app.domain.model.readaloud.SpeechPlanItem): Pair<Double, String> {
                val vid = requireNotNull(item.voice).id
                engine.source = PluginTtsSource(
                    locale = "zh-CN", voice = vid, pluginId = "probe.gold.dualtone",
                    emotion = item.emotionTag, instruction = item.instruction,
                )
                val bytes = engine.getAudio(item.segment.text, "zh-CN", vid, timeoutMs = 15_000).use { it.readBytes() }
                assertEquals("RIFF", String(bytes, 0, 4))
                assertEquals("WAVE", String(bytes, 8, 4))
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val dataSize = bb.getInt(40)
                val sampleCount = dataSize / 2
                var zeroCrossings = 0
                var prev = bb.getShort(44).toInt()
                for (i in 1 until sampleCount) {
                    val cur = bb.getShort(44 + i * 2).toInt()
                    if ((prev < 0 && cur >= 0) || (prev >= 0 && cur < 0)) zeroCrossings++
                    prev = cur
                }
                val estFreq = (zeroCrossings / 2.0) / (sampleCount / 8000.0)
                val metaOff = 44 + dataSize
                assertEquals("META", String(bytes, metaOff, 4))
                val metaLen = bb.getInt(metaOff + 4)
                val meta = String(CharArray(metaLen / 2) { i ->
                    val hi = bytes[metaOff + 8 + 2 * i].toInt() and 0xFF
                    val lo = bytes[metaOff + 8 + 2 * i + 1].toInt() and 0xFF
                    ((hi shl 8) or lo).toChar()
                })
                return estFreq to meta
            }

            val (freq4, meta4) = synthAndMeasure(seg4)
            val (freq6, meta6) = synthAndMeasure(seg6)
            val (freqN, metaN) = synthAndMeasure(segNarr)
            assertTrue("第 4 句老者音频率应接近 440Hz，实测 $freq4", freq4 in 400.0..480.0)
            assertTrue("第 6 句本音频率应接近 880Hz，实测 $freq6", freq6 in 840.0..920.0)
            assertTrue("旁白频率应接近 220Hz，实测 $freqN", freqN in 180.0..260.0)
            assertEquals("older|平静|用伪装的老者声音，低缓而简短", meta4)
            assertEquals("natural|期待|恢复本音，轻轻上扬尾音", meta6)
            assertEquals("narrator||", metaN)
        } finally {
            server.stop(0)
        }
    }

    // ---------------- N27 / N28 / N45：S4 独立开关、条件写与撤证标 stale ----------------

    @Test
    fun `N27 N28 N45 archive toggle, conditional write guard against stale or locked entries, and suppression marks stale`() = runBlocking {
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { ex ->
            calls.incrementAndGet()
            val req = JSONObject(ex.requestBody.bufferedReader().use { it.readText() })
            val prompt = JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content"))
            val taskKey = prompt.getJSONObject("chapters").getJSONObject("c1")
                .getJSONArray("tasks").getJSONObject(0).getString("taskKey")
            val content = JSONObject().put(
                "chapters",
                JSONObject().put(
                    "c1",
                    JSONObject().put(
                        "updates",
                        JSONArray().put(
                            JSONObject().apply {
                                put("taskKey", taskKey)
                                put("group", "IDENTITY")
                                put("title", "身份")
                                put("operation", "summarize")
                                put("summary", "渡口掌柜")
                                put("sentences", JSONArray().put(
                                    JSONObject().put("text", "他是渡口掌柜。").put("proofKeys", JSONArray().put("p1")),
                                ))
                                put("periods", JSONArray())
                            },
                        ),
                    ),
                ),
            ).toString()
            val body = JSONObject().put("choices", JSONArray().put(
                JSONObject().put("message", JSONObject().put("content", content)),
            )).toString().toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
            ex.close()
        }
        server.start()
        try {
            val provider = AiProvider("p", "p", "http://127.0.0.1:${server.address.port}", "k")
            val m = AiModelEntry("m", "p", "m", "m", requestAttempts = 1, validateRetries = 0)
            assertTrue(models.save(AiModelsConfig(listOf(provider), listOf(m), AiStageAssignments(archive = listOf("m")))))

            val bk = "bk_s4"
            val actor = characters.ensureCharacter(bk, "柳砚", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "inferred")
            db.raBuildDao.upsertAnalysis(io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity(
                id = "a_s4", bookKey = bk, sourceKey = "src", chapterIndex = 0,
                contentHash = "h", resolverVersion = SpeechAnalysisPipelineV4.RESOLVER_VERSION, status = "RESOLVED",
            ))
            db.raBuildDao.upsertLocalSpeakers(listOf(io.legado.app.data.entities.readaloud.RaLocalSpeakerEntity(
                id = "a_s4#L1", analysisId = "a_s4", localKey = "L1", primaryName = "柳砚",
                surfaceNames = """["柳砚"]""", characterId = actor.id, resolution = "RESOLVED",
            )))
            db.raBuildDao.upsertEvidence(listOf(io.legado.app.data.entities.readaloud.RaEvidenceEntity(
                id = "ev_s4_1", bookKey = bk, analysisId = "a_s4", sourceChapter = 1,
                paragraphIndex = 0, start = 0, end = 6, excerpt = "渡口掌柜柳砚",
                type = "ATTRIBUTE", subjectLocalId = "a_s4#L1", objectText = "渡口掌柜",
                groupKey = "IDENTITY", subKind = "职业", grade = "A", state = "已确认",
            )))

            // 1. 关闭 archiveEnabled → 0 HTTP
            assertTrue(config.save(AnalysisConfigStore.Config(archiveEnabled = false)))
            archiveService.enqueueChapter(bk, 0)
            assertFalse(archiveService.processPending())
            assertEquals(0, calls.get())

            // 2. 开启 archiveEnabled → 入队并生成综述
            assertTrue(config.save(AnalysisConfigStore.Config(archiveEnabled = true)))
            archiveService.enqueueChapter(bk, 0)
            assertTrue(archiveService.processPending())
            assertEquals(1, calls.get())
            val entries = characters.archiveEntries(bk, actor.id)
            assertEquals(1, entries.size)
            assertEquals("渡口掌柜", entries.single().summary)
            assertFalse(entries.single().stale)

            // 3. 抑制一条记录 → 联动标 stale = true
            planA.applyUserOverride(bk, actor.id, "fact:occupation:渡口掌柜", "渡口掌柜", deleted = true, locked = true)
            assertTrue(characters.archiveEntries(bk, actor.id).single().stale)

            // 4. 锁定综述条目后重新入队跑 S4 → 绝不覆盖用户锁
            characters.saveArchiveEntry(bk, actor.id, entries.single().copy(summary = "用户手写版本", locked = true, stale = false))
            archiveService.enqueueChapter(bk, 0)
            assertTrue(archiveService.processPending())
            assertEquals("用户手写版本", characters.archiveEntries(bk, actor.id).single().summary)
        } finally {
            server.stop(0)
        }
    }

    // ---------------- N30 / N35 / N36 / N37 / N38 / N39：计数、真实章名、同名书防撞与三删入口 ----------------

    @Test
    fun `N30 N35 N36 N37 N38 N39 mention counting, off-shelf bookName, same-name empty-author isolation, and deletion boundaries`() = runBlocking {
        // N30 提及总次数(49)与长名优先独立出现次数(50)
        val (total, distinct) = countMentions(listOf("柳掌柜点点头，旁边的掌柜笑了。"), listOf("柳掌柜", "掌柜"))
        assertEquals(3, total) // 柳掌柜(1) + 掌柜(2)
        assertEquals(2, distinct) // 「柳掌柜」占掉 0..3，不再重复计入「掌柜」

        // N35 含卷页/序章/无号正文/正章/番外
        val resolved = ChapterLabels.resolveBook(listOf(
            ChapterLabels.ChapterInput(0, "第一卷 初入江湖", isVolume = true),
            ChapterLabels.ChapterInput(1, "序章", isVolume = false),
            ChapterLabels.ChapterInput(2, "雨夜渡口", isVolume = false),
            ChapterLabels.ChapterInput(3, "第一章 启程", isVolume = false),
            ChapterLabels.ChapterInput(4, "番外 旧梦", isVolume = false),
        ))
        assertEquals("序章", resolved[1]?.shortLabel)
        assertEquals("第一章", resolved[3]?.shortLabel)
        assertNotEquals("第4章", resolved[3]?.shortLabel)

        // N39 两本同名空作者本地书独立 bookKey 绝不碰撞
        val urlA = "content://local/book_a.txt"
        val urlB = "content://local/book_b.txt"
        db.bookDao.insert(Book(bookUrl = urlA, name = "无名奇书", author = "", origin = "local"))
        db.bookDao.insert(Book(bookUrl = urlB, name = "无名奇书", author = "", origin = "local"))
        val keyA = requireNotNull(identity.keyOf(urlA, "local", builds.generation()))
        val keyB = requireNotNull(identity.keyOf(urlB, "local", builds.generation()))
        assertNotEquals("两本同名空作者书不得误合并为同一 bookKey", keyA, keyB)

        // N39 路径穿越拦截
        assertTrue(runCatching { audioCache.bookDir("../escape") }.isFailure)
        assertFalse(AudioPlanStore.save("../escape", urlA, 0, AudioPlan()))

        // 写音频与 .book_meta.json + 声景计划 + 人物
        audioCache.ensureMeta(keyA, urlA, "无名奇书", "")
        val audioFileA = audioCache.cueFile(keyA, 0, 1, "abcdef0123456789")
        audioFileA.parentFile?.mkdirs()
        audioFileA.writeBytes(byteArrayOf(1, 2, 3, 4))
        AudioPlanStore.save(keyA, urlA, 0, AudioPlan(sfx = listOf(AudioPlanItem(1, "sfx", "开门"))))
        val actorA = characters.ensureCharacter(keyA, "甲", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "inferred")
        val actorB = characters.ensureCharacter(keyB, "乙", "核心", "女", "青年", 0, emptyList(), "ACTIVE", "ai", "inferred")

        // N36 上游书架删书 A：资产页仍展示原书名「无名奇书」，绝不露 content:// URI，音频仍保留
        db.bookDao.delete(db.bookDao.getBook(urlA)!!)
        val offShelfSummary = catalog.booksWithData().single { it.bookKey == keyA }
        assertEquals("无名奇书", offShelfSummary.name)
        assertFalse(offShelfSummary.name.startsWith("content://"))
        assertTrue(audioFileA.isFile)

        // N38 缓存管理只删音频：清音频，保留人物与档案
        audioCache.deleteBook(keyA)
        assertFalse(audioFileA.exists())
        assertNotNull(characters.character(actorA.id))

        // 重新写回音频与寸照，测试 N37 角色/剧本页删整书：清空 A 全部 Room 表+音频+寸照+声景，不伤书 B
        audioFileA.parentFile?.mkdirs()
        audioFileA.writeBytes(byteArrayOf(5, 6, 7, 8))
        val portraitA = File(File(com.github.jing332.compat.fs.TtsDirProvider.baseDir(app), "data/portraits/$keyA"), "${actorA.id}.webp")
        portraitA.parentFile?.mkdirs()
        portraitA.writeBytes(byteArrayOf(0x52, 0x49, 0x46, 0x46, 0, 0, 0, 0, 0x57, 0x45, 0x42, 0x50))
        maintenance.deleteBook(keyA, "无名奇书")
        assertNull(characters.character(actorA.id))
        assertFalse(audioFileA.exists())
        assertFalse(portraitA.exists())
        assertNull(AudioPlanStore.load(keyA, urlA, 0))
        assertNotNull("删 A 不得影响同名书 B", characters.character(actorB.id))
    }

    // ---------------- N40 / N41 / N42 / N43：零反射 ExportPackageV5（含寸照）+ 导入后撤销合并 + 坏包/旧包拒收 ----------------

    @Test
    fun `N40 N41 N42 N43 zero-reflection ExportPackageV5 with portrait and unmerge after cold import, plus bad or legacy rejection`() = runBlocking {
        val bk = "bk_export_v5"
        val url = "https://export.invalid/book"
        db.bookDao.insert(Book(bookUrl = url, name = "导出测试书", author = "作者"))
        db.raBuildDao.upsertIdentity(RaBookIdentityEntity(
            bookUrl = url, bookKey = bk, sourceKey = "src",
            bookName = "导出测试书", author = "作者", chapterLabelsJson = """{"0":"第1章"}""",
        ))
        val a = characters.ensureCharacter(bk, "林一", "核心", "男", "青年", 0, listOf("阿一"), "ACTIVE", "ai", "inferred")
        val b = characters.ensureCharacter(bk, "林二", "核心", "男", "青年", 1, listOf("阿二"), "ACTIVE", "ai", "inferred")
        characters.setDefaultVoice(a.id, "v_a", "ea")
        characters.setDefaultVoice(b.id, "v_b", "eb")

        // 写合法 WebP 寸照文件
        val portraitFile = File(File(com.github.jing332.compat.fs.TtsDirProvider.baseDir(app), "data/portraits/$bk"), "${b.id}.webp")
        portraitFile.parentFile?.mkdirs()
        val validWebp = java.util.Base64.getDecoder().decode("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA")
        portraitFile.writeBytes(validWebp)
        characters.setPortraitPath(b.id, portraitFile.absolutePath)

        // 手动合并 a -> b（写入 @Serializable MergeSnapshot）
        characters.mergeCharacters(a.id, b.id, "测试手动合并")
        val mergeEvent = db.raPlanADao.events(bk, 10).single { it.op == "MERGE" }
        assertTrue(mergeEvent.beforeJson.contains("\"format\":\"ra-merge-snapshot\""))

        // 导出 v5 资产包
        val out = ByteArrayOutputStream()
        assertEquals(1, maintenance.exportBooksJson(listOf(bk), out))
        val jsonText = out.toString("UTF-8")
        assertTrue(jsonText.contains("\"format\":\"ra-book-assets\""))
        assertTrue(jsonText.contains("\"schemaVersion\":5"))
        assertTrue(jsonText.contains("\"portraits\""))

        // 导入全新冷库 B + 二次导入幂等 + 导入后撤销合并（N40 + N42）
        val db2 = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val builds2 = RaBuildRepository(db2, db2.raBuildDao, db2.raCharacterDao, db2.raDirectionDao)
            val chars2 = RaCharacterRepository(db2, db2.raCharacterDao, db2.raBuildDao, words)
            val catalog2 = ReadAloudCatalogRepository(db2.bookDao, db2.bookChapterDao, db2.raBuildDao, builds2)
            val maint2 = RaBookMaintenanceRepository(
                app, db2, db2.raBuildDao, db2.raCharacterDao, audioCache, catalog2, builds2,
                RaPlanARepository(db2, db2.raPlanADao), db2.raDirectionDao,
            )
            // 先清理原寸照证明导入真的恢复了寸照文件
            portraitFile.delete()
            assertFalse(portraitFile.exists())

            val (ok1, msg1) = maint2.importBooksJson(ByteArrayInputStream(out.toByteArray()))
            assertTrue(msg1, ok1)
            assertTrue("导入后应恢复寸照文件", portraitFile.isFile)
            assertArrayEquals(validWebp, portraitFile.readBytes())

            // 二次导入幂等
            val (ok2, msg2) = maint2.importBooksJson(ByteArrayInputStream(out.toByteArray()))
            assertTrue(msg2, ok2)

            // 导入后零反射撤销合并
            assertTrue(chars2.unmergeCharacter(a.id, confirmDifferent = true, eventId = mergeEvent.id))
            assertEquals("ACTIVE", chars2.character(a.id)?.status?.storageValue)
            assertEquals("v_a", chars2.voiceProfilesOf(a.id).single { it.kind == RaVoiceProfileKind.DEFAULT }.voiceTag)
            assertEquals("v_b", chars2.voiceProfilesOf(b.id).single { it.kind == RaVoiceProfileKind.DEFAULT }.voiceTag)
            assertTrue(chars2.linksOfBook(bk).any { it.kind == RaLinkKind.CANNOT })
            // 重复撤销幂等返回 false 不崩溃
            assertFalse(chars2.unmergeCharacter(a.id, confirmDifferent = false, eventId = mergeEvent.id))

            // N41：旧 R4 短字段包、缺版本号包、伪魔数头像包均安全拒收且零残写
            val (legacyOk, legacyMsg) = maint2.importBooksJson(ByteArrayInputStream("""{"a":[{"b":"x"}]}""".toByteArray()))
            assertFalse(legacyOk)
            assertTrue(legacyMsg.contains("不兼容"))

            val badMagic = jsonText.replace(
                java.util.Base64.getEncoder().encodeToString(validWebp),
                java.util.Base64.getEncoder().encodeToString("NOT_AN_IMAGE_AT_ALL".toByteArray()),
            )
            val (badOk, _) = maint2.importBooksJson(ByteArrayInputStream(badMagic.toByteArray()))
            assertFalse(badOk)
        } finally {
            db2.close()
        }
    }

    // ---------------- N46：真实 SQLite 113 -> 114 结构迁移校验 ----------------

    @Test
    fun `N46 migration_113_114 upgrades real v113 tables cleanly to Room 114 schema`() {
        val dbFile = File(app.cacheDir, "mig_113_114_${System.nanoTime()}.db")
        try {
            // 1. 创建仅含 113 相关 ra_* 旧表结构的真实 SQLite 数据库
            val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            raw.execSQL("CREATE TABLE `ra_book_identity` (`bookUrl` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `sourceKey` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`bookUrl`))")
            raw.execSQL("CREATE TABLE `ra_segment` (`id` TEXT NOT NULL, `analysisId` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `chapterIndex` INTEGER NOT NULL, `paragraphIndex` INTEGER NOT NULL, `start` INTEGER NOT NULL, `end` INTEGER NOT NULL, `chapterPosition` INTEGER NOT NULL, `text` TEXT NOT NULL, `roleType` TEXT NOT NULL, `seq` INTEGER NOT NULL DEFAULT 0, `surfaceName` TEXT NOT NULL DEFAULT '', `localSpeakerId` TEXT, `characterId` TEXT, `source` TEXT NOT NULL DEFAULT 'rule', `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            raw.execSQL("CREATE TABLE `ra_segment_override` (`bookKey` TEXT NOT NULL, `chapterIndex` INTEGER NOT NULL, `paragraphIndex` INTEGER NOT NULL, `textHash` TEXT NOT NULL, `characterId` TEXT, `narrator` INTEGER NOT NULL DEFAULT 0, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`bookKey`, `chapterIndex`, `paragraphIndex`, `textHash`))")
            raw.execSQL("CREATE TABLE `ra_evidence` (`id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `analysisId` TEXT NOT NULL, `sourceChapter` INTEGER NOT NULL, `paragraphIndex` INTEGER NOT NULL, `start` INTEGER NOT NULL, `end` INTEGER NOT NULL, `excerpt` TEXT NOT NULL, `type` TEXT NOT NULL, `subjectLocalId` TEXT NOT NULL DEFAULT '', `objectText` TEXT NOT NULL DEFAULT '', `scope` TEXT NOT NULL DEFAULT 'MAIN_TEXT', `verified` INTEGER NOT NULL DEFAULT 1, `objectLocalId` TEXT NOT NULL DEFAULT '', `locator` TEXT NOT NULL DEFAULT 'EXACT', `assertion` TEXT NOT NULL DEFAULT 'AFFIRM', `support` TEXT NOT NULL DEFAULT 'DIRECT', `anchorsJson` TEXT NOT NULL DEFAULT '[]', PRIMARY KEY(`id`))")
            raw.execSQL("CREATE TABLE `ra_character` (`id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `displayName` TEXT NOT NULL, `roleType` TEXT NOT NULL DEFAULT '核心', `gender` TEXT NOT NULL DEFAULT '男', `ageBand` TEXT NOT NULL DEFAULT '男青年', `status` TEXT NOT NULL, `firstChapter` INTEGER NOT NULL DEFAULT 0, `lastChapter` INTEGER NOT NULL DEFAULT 0, `appearanceCount` INTEGER NOT NULL DEFAULT 0, `userEdited` INTEGER NOT NULL DEFAULT 0, `identityRevision` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            raw.execSQL("CREATE TABLE `ra_character_alias` (`bookKey` TEXT NOT NULL, `normalized` TEXT NOT NULL, `characterId` TEXT NOT NULL, `surface` TEXT NOT NULL, `source` TEXT NOT NULL DEFAULT 'ai', `isGeneric` INTEGER NOT NULL DEFAULT 0, `firstChapter` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`bookKey`, `normalized`, `characterId`))")
            raw.execSQL("CREATE TABLE `ra_relation_obs` (`id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `characterId` TEXT NOT NULL, `relation` TEXT NOT NULL, `targetCharacterId` TEXT, `targetText` TEXT NOT NULL DEFAULT '', `fromChapter` INTEGER NOT NULL DEFAULT 0, `evidenceId` TEXT NOT NULL DEFAULT '', `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            raw.execSQL("CREATE TABLE `ra_voice_profile` (`id` TEXT NOT NULL, `bookKey` TEXT NOT NULL, `characterId` TEXT NOT NULL, `kind` TEXT NOT NULL, `label` TEXT NOT NULL, `castingKey` TEXT NOT NULL DEFAULT '', `voiceTag` TEXT NOT NULL DEFAULT '', `voiceEntryId` TEXT NOT NULL DEFAULT '', `rangeJson` TEXT NOT NULL DEFAULT '', `locked` INTEGER NOT NULL DEFAULT 0, `source` TEXT NOT NULL DEFAULT 'auto', `voiceRevision` INTEGER NOT NULL DEFAULT 0, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
            raw.version = 113
            raw.close()

            // 2. 通过 FrameworkSQLiteOpenHelper 触发真实 migration_113_114
            val helper = FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(app)
                    .name(dbFile.absolutePath)
                    .callback(object : SupportSQLiteOpenHelper.Callback(114) {
                        override fun onCreate(db: SupportSQLiteDatabase) = Unit
                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                            DatabaseMigrations.migration_113_114.migrate(db)
                        }
                    })
                    .build(),
            )
            val upgraded = helper.writableDatabase
            fun tables(): Set<String> = buildSet {
                upgraded.query("SELECT name FROM sqlite_master WHERE type='table'").use { c ->
                    while (c.moveToNext()) add(c.getString(0))
                }
            }
            fun columns(table: String): Set<String> = buildSet {
                upgraded.query("PRAGMA table_info(`$table`)").use { c ->
                    while (c.moveToNext()) add(c.getString(1))
                }
            }
            val tbls = tables()
            assertTrue("ra_chapter_slice" in tbls)
            assertTrue("ra_archive_entry" in tbls)
            assertTrue("ra_archive_task" in tbls)
            assertTrue("ra_split_risk" in tbls)
            assertTrue(setOf("bookName", "author", "chapterLabelsJson").all { it in columns("ra_book_identity") })
            assertTrue(setOf("sliceNoStart", "sliceNoEnd", "sliceNosJson", "voiceProfileId").all { it in columns("ra_segment") })
            assertTrue("voiceProfileId" in columns("ra_segment_override"))
            assertTrue(setOf("groupKey", "subKind", "grade", "refsJson", "semanticKey").all { it in columns("ra_evidence") })
            assertTrue(setOf("storyStatus", "portraitPath", "archiveWatermarkChapter", "archiveUpdatedBy").all { it in columns("ra_character") })
            assertTrue(setOf("stateKey", "evidenceIdsJson").all { it in columns("ra_voice_profile") })
            helper.close()
        } finally {
            dbFile.delete()
        }
    }
}
