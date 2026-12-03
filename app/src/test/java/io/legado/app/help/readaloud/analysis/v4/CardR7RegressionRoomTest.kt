package io.legado.app.help.readaloud.analysis.v4

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.repository.*
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.gateway.RaBuildInput
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import io.legado.app.domain.model.settings.OtherSettings
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.domain.usecase.BlockReason
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.domain.usecase.PlanOutcome
import io.legado.app.domain.usecase.PrepareChapterSpeechPlanUseCase
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.playback.SpeechVoiceSource
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 第 7 轮审核 AC7-1～AC7-4 的仓内回归：真实 Room + loopback 严格答题卡模型。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@Ignore("方案A已把旧「1A+单张发言卡」替换为 1A/1B/2 三阶段；这些夹具按旧两请求协议计数并会等待不存在的第三响应。语义由 PlanAProtocolTest 与后续 Room 三阶段夹具覆盖，勿用旧响应冒充新协议通过。")
class CardR7RegressionRoomTest {

    private class Env(
        val app: Application,
        val db: io.legado.app.data.AppDatabase,
        val book: Book,
        val chapters: List<BookChapter>,
        val read: ReadSettingsGateway,
    ) {
        val source = sourceKeyOf(book)
        val planA = io.legado.app.data.repository.RaPlanARepository(db, db.raPlanADao)
        val builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        val ids = RaBookIdentityRepository(db, db.raBuildDao, db.bookDao, builds)
        private val words = WordLibraryRepository(app)
        val people = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        val direction = RaDirectionRepository(db.raDirectionDao)
        val catalog = ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds)
        val texts = ChapterTextProvider(db.bookChapterDao, read)
        private val casting = VoiceCastingService(ReadAloudVoicePoolRepository(app), people)
        private val resolver = IdentityResolver(people, words)
        val config = AnalysisConfigStore(app)
        val models = AiModelRepository(app)
        private val ai = AiSpeechClient(models, config, AiRequestScheduler())
        private val aloud = object : ReadAloudSettingsGateway {
            override val currentSettings = ReadAloudSettings(audioPreDownloadNum = 0)
            override val settings = flowOf(currentSettings)
            override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) = Unit
        }
        lateinit var key: String

        fun pipeline() = SpeechAnalysisPipelineV4(
            ids, builds, people, direction, catalog, resolver, casting, words, models, ai, config, planA,
        )

        fun runner() = BatchAnalysisRunner(
            builds, people, resolver, casting, models, ai, config, words, pipeline(), catalog, planA,
        )

        fun coordinator() = ReadAloudBuildCoordinator(
            pipeline(), runner(), texts, builds, ids, db.bookDao, db.bookChapterDao,
            aloud, config, ChapterJobRegistry(), catalog,
        )

        fun prepare() = PrepareChapterSpeechPlanUseCase(
            BuildSpeechPlanUseCase(people, object : SpeechVoiceSource {
                override suspend fun byTag(tag: String) = ReadAloudVoice(tag, "tts_server", "f", tag, tag)
                override suspend fun narrator() = byTag("n")
                override suspend fun defaultDialog(gender: String, seed: Int) = byTag("d")
            }),
            builds, direction, catalog, pipeline(), config,
        )

        suspend fun asBatch(index: Int, gen: Long): BatchAnalysisRunner.ChapterText {
            val text = requireNotNull(texts.load(book, index, false))
            return BatchAnalysisRunner.ChapterText(
                text.chapterIndex, catalog.chapterShortLabel(book.bookUrl, index),
                text.paragraphs, text.prevText, text.nextText, text.contentHash, text.loadedAt,
                RaBuildInput(gen, text.matchesContent), text.cachedBody,
            )
        }
    }

    private suspend fun withEnv(
        tag: String,
        bodies: List<String>,
        handler: (JSONObject, HttpExchange) -> Unit,
        block: suspend (Env, Int) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.injectAsAppCtx()
        AudioPlanStore.remember(app)
        val read = object : ReadSettingsGateway {
            override val currentSettings = ReadSettings(tocCountWords = false)
            override val settings = flowOf(currentSettings)
            override suspend fun update(transform: (ReadSettings) -> ReadSettings) = Unit
        }
        val other = object : OtherSettingsGateway {
            override val currentSettings = OtherSettings()
            override val settings = flowOf(currentSettings)
            override suspend fun update(transform: (OtherSettings) -> OtherSettings) = Unit
        }
        startKoin {
            modules(module {
                single<ReadSettingsGateway> { read }
                single<OtherSettingsGateway> { other }
            })
        }
        try {
            InMemoryAppDatabaseFixture(app).use { storage ->
                val db = storage.database
                val style = ReadStyleConfigStore(ReadStyleRepository(HighlightRuleRepository(db.highlightRuleDao, app)))
                ReadBookConfig.initialize(style, read)
                val book = Book(bookUrl = "https://fixture.invalid/r7-$tag", name = "r7-$tag", origin = "fixture-src")
                val chapters = bodies.indices.map { index ->
                    BookChapter(
                        url = "${book.bookUrl}/$index", bookUrl = book.bookUrl,
                        index = index, title = "第${index + 1}章",
                    )
                }
                db.bookDao.insert(book)
                db.bookChapterDao.insert(*chapters.toTypedArray())
                bodies.forEachIndexed { index, body ->
                    BookHelp.getChapterContentFile(book, chapters[index]).apply {
                        parentFile!!.mkdirs()
                        writeText(body)
                    }
                }
                val env = Env(app, db, book, chapters, read)
                env.key = requireNotNull(env.ids.keyOf(book.bookUrl, env.source, env.builds.generation()))
                val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
                val pool = Executors.newCachedThreadPool()
                server.executor = pool
                server.createContext("/chat/completions") { exchange ->
                    try {
                        val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                        AnswerCardHttpFixture.withRequest(request) { handler(request, exchange) }
                    } finally {
                        exchange.close()
                    }
                }
                server.start()
                try {
                    block(env, server.address.port)
                } finally {
                    server.stop(0)
                    pool.shutdownNow()
                    BookHelp.clearCache(book)
                }
            }
        } finally {
            stopKoin()
        }
    }

    private fun person(key: String, name: String, vararg aliases: String) = JSONObject()
        .put("key", key).put("name", name).put("roleType", "核心")
        .put("aliases", JSONArray(aliases.toList()))
        .put("gender", "未知").put("age", "未知")
        .put("genderSource", "default").put("ageSource", "default")

    private fun answer(name: String, ref: String, basis: String, at: String, quote: String) = JSONObject()
        .put("name", name).put("ref", ref).put("basis", basis).put("at", at).put("quote", quote)

    private fun card(
        people: List<JSONObject>,
        answers: Map<String, JSONObject>,
        evidence: List<JSONObject> = emptyList(),
    ) = JSONObject()
        .put("people", JSONArray(people))
        .put("answers", JSONObject(answers))
        .put("mentions", JSONArray())
        .put("evidence", JSONArray(evidence))

    private fun replyRaw(exchange: HttpExchange, json: String) {
        // 历史固定回包交给夹具按请求阶段转译成 1B/2 协议；无法转译时保持原样以触发真实协议失败。
        AnswerCardHttpFixture.reply(exchange, json)
    }

    /** AC7-1：同批同伴章节重答后分两个 scope 收敛，事务内不得再调阻塞 DAO。 */
    @Test
    fun `batch convergence with a retaken peer keeps room transactions valid`() = runBlocking {
        val stage2Calls = AtomicInteger()
        withEnv(
            tag = "ac7-1",
            bodies = listOf(
                "张三说：“第一句。”",
                "原来张三就是青衣客。\n青衣客说：“第二句。”",
                "李四说：“第三句。”",
                "青衣客说：“第四句。”",
            ),
            handler = { request, exchange ->
                if (AnswerCardHttpFixture.isSelection(request)) {
                    AnswerCardHttpFixture.reply(exchange, AnswerCardHttpFixture.selection(request))
                } else {
                    val call = AnswerCardHttpFixture.pairedCall(stage2Calls.incrementAndGet(), request)
                    val chapters = AnswerCardHttpFixture.chapters(request)
                    val out = JSONObject()
                    if (call == 1 && chapters == listOf(1)) {
                        out.put("c1", card(listOf(person("B1", "张三")),
                            mapOf("s1" to answer("张三", "B1", "direct", "p1", "张三说"))))
                    } else if (chapters.size > 1) {
                        out.put("c2", card(
                            listOf(person("B1", "青衣客", "张三")),
                            mapOf("s1" to answer("青衣客", "B1", "direct", "p2", "青衣客说")),
                            listOf(JSONObject().put("type", "ALIAS_EQUAL").put("subject", "B1")
                                .put("object", "张三").put("detail", "就是")
                                .put("at", "p1").put("quote", "原来张三就是青衣客")),
                        ))
                        // c3 引文不存在 → EVIDENCE → 单独重答，使 c2/c4 与 c3 分属两个 scope。
                        out.put("c3", card(listOf(person("B1", "李四")),
                            mapOf("s1" to answer("李四", "B1", "direct", "p1", "不存在的引文"))))
                        out.put("c4", card(listOf(person("B1", "青衣客")),
                            mapOf("s1" to answer("青衣客", "B1", "direct", "p1", "青衣客说"))))
                    } else if (chapters == listOf(3)) {
                        out.put("c3", card(listOf(person("B1", "李四")),
                            mapOf("s1" to answer("李四", "B1", "direct", "p1", "李四说"))))
                    }
                    replyRaw(exchange, out.toString())
                }
            },
        ) { env, port ->
            val provider = AiProvider("p", "p", "http://127.0.0.1:$port", "k", maxConcurrency = 1)
            val s1 = AiModelEntry("s1", provider.id, "s1", "s1", requestAttempts = 1, validateRetries = 1)
            val s2 = AiModelEntry("s2", provider.id, "s2", "s2", requestAttempts = 1, validateRetries = 1)
            AnswerCardHttpFixture.approve(env.models, provider, s1, s2)
            assertTrue(env.models.save(AiModelsConfig(
                listOf(provider), listOf(s1, s2),
                AiStageAssignments(stage1 = listOf("s1"), stage1b = listOf("s2"), stage2 = listOf("s2")),
            )))
            assertTrue(env.config.save(AnalysisConfigStore.Config(
                prevLimit = 0, nextLimit = 0, bgSessionBudget = 10, bgBatchMaxChapters = 10,
            )))

            val generation = env.builds.generation()
            assertNotNull(env.pipeline().run(
                env.book.bookUrl, env.book.name, env.key, env.source, 0,
                env.asBatch(0, generation).paragraphs, "", "", input = RaBuildInput(generation),
            ))
            val outcome = env.runner().run(
                env.key, env.source, listOf(1, 2, 3).map { env.asBatch(it, generation) }, "bg-1",
            )
            println("AC7-1 outcome=$outcome")
            assertEquals(listOf(1, 2, 3), outcome.ready)
            assertTrue("不能有章节滞留在 EXTRACTED", outcome.extracted.isEmpty())
            assertTrue("不能有章节失败", outcome.failed.isEmpty())
            val zhang = env.builds.segmentsOfChapter(env.key, env.source, 0).single { it.seq == 1 }.characterId
            val peer = env.builds.segmentsOfChapter(env.key, env.source, 1).single { it.seq == 1 }.characterId
            val later = env.builds.segmentsOfChapter(env.key, env.source, 3).single { it.seq == 1 }.characterId
            assertEquals("第2章青衣客必须并入张三", zhang, peer)
            assertEquals("第4章青衣客必须并入张三", zhang, later)
        }
    }

    /** AC7-2：多模型轮换不得把 Model1 的 retake 指令或 split 状态带给 Model2。 */
    @Test
    fun `multi model fallback does not leak the first model retake`() = runBlocking {
        val m2Requests = CopyOnWriteArrayList<Pair<String, List<Int>>>()
        val m2Calls = AtomicInteger()
        withEnv(
            tag = "ac7-2",
            bodies = listOf("张三说：“甲。”", "李四说：“乙。”"),
            handler = { request, exchange ->
                if (AnswerCardHttpFixture.isSelection(request)) {
                    AnswerCardHttpFixture.reply(exchange, AnswerCardHttpFixture.selection(request))
                } else {
                    val model = request.getString("model")
                    val system = request.getJSONArray("messages").getJSONObject(0).getString("content")
                    val chapters = AnswerCardHttpFixture.chapters(request)
                    if (model == "m1") {
                        val out = JSONObject()
                        if (1 in chapters) out.put("c1", card(listOf(person("B1", "张三")),
                            mapOf("s1" to answer("张三", "B1", "direct", "p1", "错引文"))))
                        if (2 in chapters) out.put("c2", card(listOf(person("B1", "李四")),
                            mapOf("s1" to answer("李四", "B1", "direct", "p1", "李四说"))))
                        replyRaw(exchange, out.toString())
                    } else {
                        m2Requests.add(system to chapters)
                        val call = m2Calls.incrementAndGet()
                        val out = JSONObject()
                        if (1 in chapters) out.put("c1", card(listOf(person("B1", "张三")),
                            mapOf("s1" to answer("张三", "B1", "direct", "p1",
                                if (call == 1) "错引文" else "张三说"))))
                        if (2 in chapters) out.put("c2", card(listOf(person("B1", "李四")),
                            mapOf("s1" to answer("李四", "B1", "direct", "p1", "李四说"))))
                        replyRaw(exchange, out.toString())
                    }
                }
            },
        ) { env, port ->
            val provider = AiProvider("p", "p", "http://127.0.0.1:$port", "k", maxConcurrency = 1)
            val s1 = AiModelEntry("s1", provider.id, "s1", "s1", requestAttempts = 1, validateRetries = 1)
            val m1 = AiModelEntry("m1", provider.id, "m1", "m1", requestAttempts = 1, validateRetries = 1)
            val m2 = AiModelEntry("m2", provider.id, "m2", "m2", requestAttempts = 1, validateRetries = 1)
            AnswerCardHttpFixture.approve(env.models, provider, s1, m1, m2)
            assertTrue(env.models.save(AiModelsConfig(
                listOf(provider), listOf(s1, m1, m2),
                AiStageAssignments(stage1 = listOf("s1"), stage1b = listOf("m1", "m2"), stage2 = listOf("m1", "m2")),
            )))
            assertTrue(env.config.save(AnalysisConfigStore.Config(prevLimit = 0, nextLimit = 0)))

            val generation = env.builds.generation()
            val outcome = env.runner().run(
                env.key, env.source, listOf(0, 1).map { env.asBatch(it, generation) }, "bg-mm",
            )
            println("AC7-2 m2Calls=${m2Calls.get()} firstSystem=${m2Requests.firstOrNull()?.first} outcome=$outcome")
            assertFalse("Model2 首答不得继承 Model1 的 retake 指令",
                m2Requests.first().first.contains("重新独立填写"))
            assertEquals("Model2 必须拥有自己的拆分与重答权", 2, m2Calls.get())
            assertEquals(listOf(0, 1), outcome.ready)
        }
    }

    /** AC7-3：sizeRetryModel 失格后必须清除拆批状态并回退队列后续模型。 */
    @Test
    fun `disqualified size retry model falls back to the next model`() = runBlocking {
        val m1Calls = AtomicInteger()
        val m2Calls = AtomicInteger()
        withEnv(
            tag = "ac7-3",
            bodies = listOf("张三说：“甲。”", "李四说：“乙。”"),
            handler = { request, exchange ->
                if (AnswerCardHttpFixture.isSelection(request)) {
                    AnswerCardHttpFixture.reply(exchange, AnswerCardHttpFixture.selection(request))
                } else if (request.getString("model") == "m1") {
                    m1Calls.incrementAndGet()
                    exchange.sendResponseHeaders(400, 0)
                } else {
                    m2Calls.incrementAndGet()
                    val chapters = AnswerCardHttpFixture.chapters(request)
                    val out = JSONObject()
                    if (1 in chapters) out.put("c1", card(listOf(person("B1", "张三")),
                        mapOf("s1" to answer("张三", "B1", "direct", "p1", "张三说"))))
                    if (2 in chapters) out.put("c2", card(listOf(person("B1", "李四")),
                        mapOf("s1" to answer("李四", "B1", "direct", "p1", "李四说"))))
                    replyRaw(exchange, out.toString())
                }
            },
        ) { env, port ->
            val provider = AiProvider("p", "p", "http://127.0.0.1:$port", "k", maxConcurrency = 1)
            val s1 = AiModelEntry("s1", provider.id, "s1", "s1", requestAttempts = 1, validateRetries = 1)
            val m1 = AiModelEntry("m1", provider.id, "m1", "m1", requestAttempts = 1, validateRetries = 1)
            val m2 = AiModelEntry("m2", provider.id, "m2", "m2", requestAttempts = 1, validateRetries = 1)
            AnswerCardHttpFixture.approve(env.models, provider, s1, m1, m2)
            assertTrue(env.models.save(AiModelsConfig(
                listOf(provider), listOf(s1, m1, m2),
                AiStageAssignments(stage1 = listOf("s1"), stage1b = listOf("m1", "m2"), stage2 = listOf("m1", "m2")),
            )))
            assertTrue(env.config.save(AnalysisConfigStore.Config(prevLimit = 0, nextLimit = 0)))

            // m1 一旦发出拆批请求就失去资格，模拟“指定重试模型不可用”。
            val route1 = requireNotNull(AnswerCardModels.route(AiSpeechClient.ModelRef(m1, provider)))
            val watcher = launch {
                while (m1Calls.get() == 0) delay(5)
                env.models.answerCards.verify(route1, false)
            }
            val generation = env.builds.generation()
            val outcome = env.runner().run(
                env.key, env.source, listOf(0, 1).map { env.asBatch(it, generation) }, "bg-disq",
            )
            watcher.cancel()
            println("AC7-3 m1Calls=${m1Calls.get()} m2Calls=${m2Calls.get()} outcome=$outcome")
            assertTrue("m1 失格后必须尝试 m2", m2Calls.get() > 0)
            assertEquals(listOf(0, 1), outcome.ready)
        }
    }

    /** AC7-4：前台首次失败（非终局）必须立即阻断，而不是干等满 waitAnalysisSec。 */
    @Test
    fun `foreground failure blocks playback instead of waiting the timeout`() = runBlocking {
        withEnv(
            tag = "ac7-4",
            bodies = listOf("张三说：“甲。”"),
            handler = { _, exchange ->
                Thread.sleep(500)
                exchange.sendResponseHeaders(500, 0)
            },
        ) { env, port ->
            val provider = AiProvider("p", "p", "http://127.0.0.1:$port", "k", maxConcurrency = 1)
            val s1 = AiModelEntry("s1", provider.id, "s1", "s1", requestAttempts = 1, validateRetries = 1)
            val s2 = AiModelEntry("s2", provider.id, "s2", "s2", requestAttempts = 1, validateRetries = 1)
            AnswerCardHttpFixture.approve(env.models, provider, s1, s2)
            assertTrue(env.models.save(AiModelsConfig(
                listOf(provider), listOf(s1, s2),
                AiStageAssignments(stage1 = listOf("s1"), stage1b = listOf("s2"), stage2 = listOf("s2")),
            )))
            assertTrue(env.config.save(AnalysisConfigStore.Config(
                prevLimit = 0, nextLimit = 0, fallbackDefaultVoice = false, waitAnalysisSec = 30,
            )))

            val coordinator = env.coordinator()
            try {
                coordinator.startSession(env.book, 0, paused = false)
                val text = requireNotNull(env.texts.load(env.book, 0, false))
                val started = System.currentTimeMillis()
                val outcome = env.prepare()(env.book.bookUrl, env.key, env.source, 0, text.paragraphs)
                val elapsed = System.currentTimeMillis() - started
                val build = env.builds.getBuild(env.key, env.source, 0)
                println("AC7-4 elapsed=${elapsed}ms outcome=$outcome build=${build?.state}/${build?.attempts} " +
                    "reason=${build?.failReason}")
                assertTrue(
                    "必须立即返回 Blocked(ANALYSIS_FAILED)，不能等满 30s（实际 ${elapsed}ms）",
                    outcome is PlanOutcome.Blocked && outcome.reason == BlockReason.ANALYSIS_FAILED &&
                        elapsed < 10_000,
                )
                assertTrue("阻断文案必须带失败原因", (outcome as PlanOutcome.Blocked).message.contains("HTTP"))
            } finally {
                withContext(NonCancellable) { coordinator.stopSession().joinAll() }
            }
        }
    }

    /** AC7-4：bookKey 为空时多角色模式必须立即阻断。 */
    @Test
    fun `missing book key blocks playback immediately`() = runBlocking {
        withEnv(
            tag = "ac7-empty",
            bodies = listOf("张三说：“甲。”"),
            handler = { _, exchange -> exchange.sendResponseHeaders(500, 0) },
        ) { env, _ ->
            assertTrue(env.config.save(AnalysisConfigStore.Config(
                prevLimit = 0, nextLimit = 0, fallbackDefaultVoice = false, waitAnalysisSec = 30,
            )))
            val text = requireNotNull(env.texts.load(env.book, 0, false))
            val started = System.currentTimeMillis()
            val outcome = env.prepare()(env.book.bookUrl, "", env.source, 0, text.paragraphs)
            val elapsed = System.currentTimeMillis() - started
            println("AC7-4 empty bookKey elapsed=${elapsed}ms outcome=$outcome")
            assertTrue(
                "bookKey 为空必须立即 Blocked(ANALYSIS_FAILED)（实际 ${elapsed}ms）",
                outcome is PlanOutcome.Blocked && outcome.reason == BlockReason.ANALYSIS_FAILED &&
                    elapsed < 5_000,
            )
            assertTrue((outcome as PlanOutcome.Blocked).message.contains("bookKey"))
        }
    }

    /** AC7-4：胶囊点播重试同一失败章必须重新入队前台分析。 */
    @Test
    fun `capsule restart re-enqueues the same failed chapter`() = runBlocking {
        val failing = AtomicBoolean(true)
        withEnv(
            tag = "ac7-retry",
            bodies = listOf("张三说：“甲。”"),
            handler = { request, exchange ->
                if (AnswerCardHttpFixture.isSelection(request)) {
                    AnswerCardHttpFixture.reply(exchange, AnswerCardHttpFixture.selection(request))
                } else if (failing.get()) {
                    Thread.sleep(300)
                    exchange.sendResponseHeaders(500, 0)
                } else {
                    val chapters = AnswerCardHttpFixture.chapters(request)
                    val out = JSONObject()
                    out.put("c${chapters.first()}", card(listOf(person("B1", "张三")),
                        mapOf("s1" to answer("张三", "B1", "direct", "p1", "张三说"))))
                    replyRaw(exchange, out.toString())
                }
            },
        ) { env, port ->
            val provider = AiProvider("p", "p", "http://127.0.0.1:$port", "k", maxConcurrency = 1)
            val s1 = AiModelEntry("s1", provider.id, "s1", "s1", requestAttempts = 1, validateRetries = 1)
            val s2 = AiModelEntry("s2", provider.id, "s2", "s2", requestAttempts = 1, validateRetries = 1)
            AnswerCardHttpFixture.approve(env.models, provider, s1, s2)
            assertTrue(env.models.save(AiModelsConfig(
                listOf(provider), listOf(s1, s2),
                AiStageAssignments(stage1 = listOf("s1"), stage1b = listOf("s2"), stage2 = listOf("s2")),
            )))
            // 后台额度 0：只验证前台重入队，不让后台 worker 抢跑补做。
            assertTrue(env.config.save(AnalysisConfigStore.Config(prevLimit = 0, nextLimit = 0, bgSessionBudget = 0)))

            val coordinator = env.coordinator()
            try {
                coordinator.startSession(env.book, 0, paused = false)
                val failed = withTimeout(30_000) {
                    while (env.builds.getBuild(env.key, env.source, 0)?.state != RaChapterState.FAILED) delay(50)
                    requireNotNull(env.builds.getBuild(env.key, env.source, 0))
                }
                assertEquals(1, failed.attempts)
                failing.set(false)
                coordinator.startSession(env.book, 0, paused = false)
                println("AC7-4 capsule restart status=${coordinator.status.value}")
                withTimeout(30_000) {
                    while (env.builds.getBuild(env.key, env.source, 0)?.state != RaChapterState.IDENTITY_READY) delay(50)
                }
                println("AC7-4 capsule retry: ${env.builds.getBuild(env.key, env.source, 0)}")
            } finally {
                withContext(NonCancellable) { coordinator.stopSession().joinAll() }
            }
        }
    }

    /** AC7-4：恢复播放不能把后台的 WAITING_MODELS 改写成 RUNNING。 */
    @Test
    fun `resume from pause keeps waiting for models`() = runBlocking {
        withEnv(
            tag = "ac7-wait",
            bodies = listOf("室内一片安静。"),
            handler = { _, exchange -> exchange.sendResponseHeaders(500, 0) },
        ) { env, port ->
            val provider = AiProvider("p", "p", "http://127.0.0.1:$port", "k", maxConcurrency = 1)
            // 只落配置、不验证：严格答题卡模型不可用。
            val s1 = AiModelEntry("s1", provider.id, "s1", "s1", requestAttempts = 1, validateRetries = 1)
            val s2 = AiModelEntry("s2", provider.id, "s2", "s2", requestAttempts = 1, validateRetries = 1)
            assertTrue(env.models.save(AiModelsConfig(
                listOf(provider), listOf(s1, s2),
                AiStageAssignments(stage1 = listOf("s1"), stage1b = listOf("s2"), stage2 = listOf("s2")),
            )))
            assertTrue(env.config.save(AnalysisConfigStore.Config(prevLimit = 0, nextLimit = 0, bgSessionBudget = 1)))

            val coordinator = env.coordinator()
            try {
                coordinator.startSession(env.book, 0, paused = false)
                withTimeout(30_000) {
                    coordinator.status.first { it.state == ReadAloudBuildCoordinator.BackgroundState.WAITING_MODELS }
                }
                coordinator.pauseBackground()
                withTimeout(5_000) {
                    coordinator.status.first { it.state == ReadAloudBuildCoordinator.BackgroundState.PAUSED }
                }
                coordinator.resumeBackground()
                delay(300)
                assertEquals(
                    "恢复播放必须保持 WAITING_MODELS",
                    ReadAloudBuildCoordinator.BackgroundState.WAITING_MODELS,
                    coordinator.status.value.state,
                )
            } finally {
                withContext(NonCancellable) { coordinator.stopSession().joinAll() }
            }
        }
    }
}
