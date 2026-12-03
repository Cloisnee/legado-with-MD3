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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** 第 8 轮审核 AC8-1/AC8-3 的仓内回归：真实 Room + 真实前台管线。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class CardR8RegressionRoomTest {

    private class Env(
        val app: Application,
        val db: io.legado.app.data.AppDatabase,
        val book: Book,
        val chapters: List<BookChapter>,
        read: ReadSettingsGateway,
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
    }

    private suspend fun withEnv(
        tag: String,
        bodies: List<String>,
        titles: List<String>? = null,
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
                val book = Book(bookUrl = "https://fixture.invalid/r8-$tag", name = "r8-$tag", origin = "fixture-src")
                val chapters = bodies.indices.map { index ->
                    BookChapter(
                        url = "${book.bookUrl}/$index", bookUrl = book.bookUrl,
                        index = index, title = titles?.get(index) ?: "第${index + 1}章",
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

    private fun person(key: String, name: String, roleType: String) = JSONObject()
        .put("key", key).put("name", name).put("roleType", roleType)
        .put("aliases", JSONArray())
        .put("gender", "男").put("age", "男青年")
        .put("genderSource", "default").put("ageSource", "default")

    private fun answer(name: String, ref: String) = JSONObject()
        .put("name", name).put("ref", ref).put("basis", "direct")
        .put("at", "p1").put("quote", "${name}说")

    private fun card(people: List<JSONObject>, answers: Map<String, JSONObject>) = JSONObject()
        .put("people", JSONArray(people))
        .put("answers", JSONObject(answers))
        .put("mentions", JSONArray())
        .put("evidence", JSONArray())

    private fun replyRaw(exchange: HttpExchange, json: String) {
        val bytes = (AnswerCardHttpFixture.event(json) + AnswerCardHttpFixture.end()).toByteArray()
        exchange.responseHeaders.set("Content-Type", "text/event-stream")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private suspend fun approveModels(env: Env, port: Int) {
        val provider = AiProvider("p", "p", "http://127.0.0.1:$port", "k", maxConcurrency = 1)
        val s1 = AiModelEntry("s1", provider.id, "s1", "s1", requestAttempts = 1, validateRetries = 1)
        val s2 = AiModelEntry("s2", provider.id, "s2", "s2", requestAttempts = 1, validateRetries = 1)
        AnswerCardHttpFixture.approve(env.models, provider, s1, s2)
        assertTrue(env.models.save(AiModelsConfig(
            listOf(provider), listOf(s1, s2),
            AiStageAssignments(stage1 = listOf("s1"), stage1b = listOf("s2"), stage2 = listOf("s2")),
        )))
    }

    /** AC8-1：真实前台管线必须用整书解析出的短号给路人命名（序章/无编号章不得错位）。 */
    @Test
    fun `pipeline passerby labels use the resolved short label`() = runBlocking {
        withEnv(
            tag = "ac8-1",
            bodies = listOf("门卫说：“止步。”", "更夫说：“天干物燥。”"),
            titles = listOf("序章 雪夜", "盛夏"),
            handler = { request, exchange ->
                if (AnswerCardHttpFixture.isSelection(request)) {
                    AnswerCardHttpFixture.reply(exchange, AnswerCardHttpFixture.selection(request))
                } else {
                    val chapters = AnswerCardHttpFixture.chapters(request)
                    val out = JSONObject()
                    if (1 in chapters) {
                        out.put("c1", card(
                            listOf(person("B1", "门卫", "路人")),
                            mapOf("s1" to answer("门卫", "B1")),
                        ))
                    }
                    if (2 in chapters) {
                        out.put("c2", card(
                            listOf(person("B1", "更夫", "路人")),
                            mapOf("s1" to answer("更夫", "B1")),
                        ))
                    }
                    replyRaw(exchange, out.toString())
                }
            },
        ) { env, port ->
            approveModels(env, port)
            assertTrue(env.config.save(AnalysisConfigStore.Config(prevLimit = 0, nextLimit = 0)))
            val generation = env.builds.generation()
            val first = requireNotNull(env.texts.load(env.book, 0, false))
            val second = requireNotNull(env.texts.load(env.book, 1, false))
            assertNotNull(env.pipeline().run(
                env.book.bookUrl, env.book.name, env.key, env.source, 0,
                first.paragraphs, "", "", input = RaBuildInput(generation),
            ))
            assertNotNull(env.pipeline().run(
                env.book.bookUrl, env.book.name, env.key, env.source, 1,
                second.paragraphs, "", "", input = RaBuildInput(generation),
            ))
            val names = env.people.charactersRaw(env.key).map { it.displayName }.sorted()
            println("AC8-1 passerby names=$names")
            assertEquals(listOf("更夫【第1章】", "门卫【序章】"), names)
        }
    }

    /** AC8-3：前台本次尝试在 prepare 之前已失败落库时，开播必须立即阻断而不是干等满超时。 */
    @Test
    fun `failure persisted before prepare blocks immediately`() = runBlocking {
        withEnv(
            tag = "ac8-3",
            bodies = listOf("张三说：“甲。”"),
            handler = { _, exchange -> exchange.sendResponseHeaders(500, 0) },
        ) { env, port ->
            approveModels(env, port)
            assertTrue(env.config.save(AnalysisConfigStore.Config(
                prevLimit = 0, nextLimit = 0, fallbackDefaultVoice = false, waitAnalysisSec = 30,
            )))
            val coordinator = env.coordinator()
            try {
                // 真实时序：采集开播起点 → 前台会话启动并秒败 → 才轮到 prepare（identity/catalog/配置读盘）。
                val attemptStartedAt = System.currentTimeMillis()
                coordinator.startSession(env.book, 0, paused = false)
                withTimeout(10_000) {
                    while ((env.builds.getBuild(env.key, env.source, 0)?.attempts ?: 0) < 1) delay(20)
                }
                delay(100)
                val text = requireNotNull(env.texts.load(env.book, 0, false))
                val started = System.currentTimeMillis()
                val outcome = env.prepare()(
                    env.book.bookUrl, env.key, env.source, 0, text.paragraphs,
                    attemptStartedAt = attemptStartedAt,
                )
                val elapsed = System.currentTimeMillis() - started
                val build = env.builds.getBuild(env.key, env.source, 0)
                println("AC8-3 elapsed=${elapsed}ms outcome=$outcome build=${build?.state}/${build?.attempts} " +
                    "updatedAt=${build?.updatedAt} attemptStartedAt=$attemptStartedAt")
                assertTrue(
                    "必须立即返回 Blocked(ANALYSIS_FAILED)，不能等满 30s（实际 ${elapsed}ms，$outcome）",
                    outcome is PlanOutcome.Blocked && outcome.reason == BlockReason.ANALYSIS_FAILED &&
                        elapsed < 5_000,
                )
                assertTrue("阻断文案必须带失败原因", (outcome as PlanOutcome.Blocked).message.contains("HTTP"))
                assertEquals(RaChapterState.FAILED, build?.state)
            } finally {
                withContext(NonCancellable) { coordinator.stopSession().joinAll() }
            }
        }
    }

    /** AC8-3：旧会话（updatedAt 早于本次开播）的非终局失败仍按等待重析兼容，不误杀。 */
    @Test
    fun `stale failure still waits for reanalysis`() = runBlocking {
        withEnv(
            tag = "ac8-3-stale",
            bodies = listOf("张三说：“甲。”"),
            handler = { _, exchange -> exchange.sendResponseHeaders(500, 0) },
        ) { env, port ->
            approveModels(env, port)
            assertTrue(env.config.save(AnalysisConfigStore.Config(
                prevLimit = 0, nextLimit = 0, fallbackDefaultVoice = false, waitAnalysisSec = 30,
            )))
            val coordinator = env.coordinator()
            try {
                coordinator.startSession(env.book, 0, paused = false)
                withTimeout(10_000) {
                    while ((env.builds.getBuild(env.key, env.source, 0)?.attempts ?: 0) < 1) delay(20)
                }
            } finally {
                withContext(NonCancellable) { coordinator.stopSession().joinAll() }
            }
            delay(50)
            val text = requireNotNull(env.texts.load(env.book, 0, false))
            val attemptStartedAt = System.currentTimeMillis()
            val started = System.currentTimeMillis()
            val early = runCatching {
                // 旧失败（updatedAt < attemptStartedAt）必须继续等待重析，3s 内不得秒杀。
                withTimeout(3_000) {
                    env.prepare()(
                        env.book.bookUrl, env.key, env.source, 0, text.paragraphs,
                        attemptStartedAt = attemptStartedAt,
                    )
                }
            }.exceptionOrNull()
            val elapsed = System.currentTimeMillis() - started
            println("AC8-3-stale elapsed=${elapsed}ms early=$early")
            assertTrue(
                "旧失败不得被当作本轮失败（应继续等待重析，实际提前返回）：$early",
                early is kotlinx.coroutines.TimeoutCancellationException,
            )
        }
    }
}
