package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.analysis.queueRefs
import io.legado.app.ui.ttssrv.quotaLabel
import io.legado.app.ui.ttssrv.voiceAssignmentLabel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.net.InetSocketAddress

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12AiModelRepositoryTest {
    private lateinit var repo: AiModelRepository
    private val provider = AiProvider("p", "测试厂商", "http://localhost", "fixture-secret-key")
    private val a = AiModelEntry("a", "p", "A", "chat-a", enabled = false)
    private val b = AiModelEntry("b", "p", "B", "chat-b", enabled = false)

    @Before fun setup() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.injectAsAppCtx()
        repo = AiModelRepository(app)
        check(repo.save(AiModelsConfig(listOf(provider), listOf(a, b))))
    }

    @Test fun V07_nullAndDirtyNullSurviveOtherModelRetest() = runBlocking {
        val raw = JSONObject(repo.exportJson())
        raw.getJSONArray("models").getJSONObject(0).put("testMessage", JSONObject.NULL)
        raw.getJSONArray("models").getJSONObject(1).put("testMessage", "NuLl")
        assertTrue(repo.importJson(raw.toString()).first)
        assertTrue(repo.load().models.all { it.testMessage == null })
        assertTrue(repo.updateModelTest("a", true, 10, ""))
        assertTrue(repo.updateModelTest("b", false, 20, "quota exhausted", AiModelTestCategory.QUOTA))
        val first = repo.load().models.first { it.id == "a" }
        assertNull(first.testMessage)
        assertTrue(first.enabled)
        assertFalse(repo.load().models.first { it.id == "b" }.enabled)
        assertTrue(JSONObject(repo.exportJson()).getJSONArray("models").getJSONObject(0).isNull("testMessage"))
    }

    @Test fun V07_allNullableStringsAreNotLiteralNull() = runBlocking {
        val raw = JSONObject(repo.exportJson())
        val p = raw.getJSONArray("providers").getJSONObject(0)
        listOf("id", "name", "baseUrl", "apiKey", "protocol", "kind", "platform").forEach { p.put(it, JSONObject.NULL) }
        val m = raw.getJSONArray("models").getJSONObject(0)
        listOf("id", "providerId", "name", "modelId", "thinkingMode").forEach { m.put(it, JSONObject.NULL) }
        assertTrue(repo.importJson(raw.toString()).first)
        val cfg = repo.load()
        assertEquals("", cfg.providers.first().id)
        assertEquals("openai", cfg.providers.first().protocol)
        assertEquals("chat", cfg.providers.first().kind)
        assertEquals("", cfg.models.first().modelId)
        assertEquals(AiThinkingMode.AUTO, cfg.models.first().thinkingMode)
    }

    private fun <T> http(code: Int, body: String, run: (AiProvider) -> T): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            ex.requestBody.use { it.readBytes() }
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        server.start()
        return try { run(provider.copy(baseUrl = "http://127.0.0.1:${server.address.port}")) }
        finally { server.stop(0) }
    }

    @Test fun V08_realHttpStatusMatrixAndFullError() = runBlocking {
        for ((code, detail, category) in listOf(
            Triple(200, "ok", "pass"), Triple(402, "quota exhausted", "quota"),
            Triple(403, "insufficient balance", "quota"), Triple(429, "too many requests", "rate_limit"),
            Triple(401, "unauthorized", "auth"), Triple(404, "model_not_found", "bad_model"),
            Triple(400, "This is image model", "bad_model"), Triple(500, "server broken", "other"),
        )) {
            http(code, JSONObject().apply {
                if (code == 200) put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", detail))))
                else put("error", JSONObject().put("message", detail))
            }.toString()) { p ->
                val result = runBlocking { repo.testModel(a, p) }
                assertEquals("HTTP $code", category, result.category)
                assertEquals(code == 200, result.ok)
            }
        }
        val full = "完整报错".repeat(100) + "结尾可见"
        http(400, JSONObject().put("error", JSONObject().put("message", full)).toString()) { p ->
            val result = runBlocking { repo.testModel(a, p) }
            assertTrue(result.message.contains(full))
            assertTrue(result.message.contains("结尾可见"))
        }
        http(403, "quota exceeded fixture-secret-key") { p ->
            assertFalse(runBlocking { repo.testModel(a, p) }.message.contains("fixture-secret-key"))
        }
    }

    @Test fun V09_modalityMetadataHasPriorityAndUnknownModelsDefaultToChat() {
        assertEquals("image", AiModelModalityClassifier.classify("agnes-image-2.1-flash"))
        assertEquals("video", AiModelModalityClassifier.classify("agnes-video-2.5"))
        assertEquals("audio", AiModelModalityClassifier.classify("stepaudio-3-gen"))
        assertEquals("chat", AiModelModalityClassifier.classify("qwen3"))
        assertEquals("chat", AiModelModalityClassifier.classify("qwen-omni-audio"))
        assertEquals("chat", AiModelModalityClassifier.classify("agnes-image-2", "chat"))
        assertEquals("chat", AiModelModalityClassifier.classify("custom-model", providerKind = "audio"))
        assertEquals("chat", AiModelModalityClassifier.classify("agnes-3.0-pro", providerKind = "image"))
        assertEquals("image", AiModelModalityClassifier.classify("agnes-image-2.1-flash", providerKind = "image"))
        assertEquals("video", AiModelModalityClassifier.classify("agnes-video-2.5", providerKind = "image"))
        assertEquals("image", AiModelModalityClassifier.classify("nano-banana-pro", providerKind = "image"))
        assertEquals("image", AiModelModalityClassifier.serverHint(JSONObject("""{"type":"text","architecture":{"output_modalities":["image"]}}""")))
        assertEquals("chat", AiModelModalityClassifier.serverHint(JSONObject("""{"capabilities":{"image":false,"chat":true}}""")))
        assertEquals("chat", AiModelModalityClassifier.serverHint(JSONObject("""{"supportedGenerationMethods":["generateContent"]}""")))
    }

    @Test fun V09_fetchPersistsServerModality() = runBlocking {
        http(200, """{"data":[{"id":"opaque-model","modality":"image"},{"id":"chat-a","modality":"chat"}]}""") { p ->
            val fetched = runBlocking { repo.fetchProviderModels(p).getOrThrow() }
            assertEquals("image", fetched.first().modalityHint)
            runBlocking { assertEquals(1, repo.addModelsFromProvider("p", fetched)) }
            assertEquals("image", runBlocking { repo.load() }.models.first { it.modelId == "opaque-model" }.modality)
        }
    }

    @Test fun V10_queueAllowsImportedPassButNeverFailedEnabledModel() = runBlocking {
        repo.save(AiModelsConfig(listOf(provider), listOf(a.copy(testOk = true), b.copy(enabled = true, testOk = false)),
            AiStageAssignments(stage1 = listOf("a", "b"))))
        assertEquals(listOf("a"), repo.queueRefs("stage1").map { it.model.id })
    }

    @Test fun V08_successPayloadAndEmptyErrorsNeverUseFailureKeywords() {
        val text = "unauthorized not found insufficient quota balance credit"
        for (body in listOf(
            JSONObject().put("choices", org.json.JSONArray()).put("error", text).toString(),
            JSONObject().put("candidates", org.json.JSONArray()).put("usage", text).toString(),
            JSONObject().put("content", text).put("error", JSONObject.NULL).toString(),
            "{\"error\":null}", "{\"error\":\"\"}", "{\"error\":{}}", text,
        )) for (code in listOf(200, 201, 204, 299)) {
            val result = AiModelTestCategory.response(code, body, 7)
            assertTrue("$code $body", result.ok)
            assertEquals(AiModelTestCategory.PASS, result.category)
            assertEquals("", result.message)
        }
        val unknown = AiModelTestCategory.response(200, """{"error":{"message":"upstream unavailable"}}""", 9)
        assertFalse(unknown.ok); assertEquals(AiModelTestCategory.OTHER, unknown.category)
        for ((error, category) in listOf("unauthorized" to AiModelTestCategory.AUTH,
            "quota exhausted" to AiModelTestCategory.QUOTA, "too many requests" to AiModelTestCategory.RATE_LIMIT)) {
            val result = AiModelTestCategory.response(200, JSONObject().put("error", error).toString(), 9)
            assertFalse(result.ok); assertEquals(category, result.category)
        }
    }

    @Test fun V08_stepfunFalseParameterPassNeverOverridesAuthQuotaRateOrServerError() = runBlocking {
        for ((code, body, category) in listOf(
            Triple(401, "unauthorized", AiModelTestCategory.AUTH),
            Triple(400, "invalid_api_key", AiModelTestCategory.AUTH),
            Triple(402, "balance", AiModelTestCategory.QUOTA),
            Triple(404, "quota exhausted", AiModelTestCategory.QUOTA),
            Triple(429, "too many requests", AiModelTestCategory.RATE_LIMIT),
            Triple(400, "rate_limit", AiModelTestCategory.RATE_LIMIT),
            Triple(503, "server unavailable", AiModelTestCategory.OTHER),
        )) http(code, body) { p -> runBlocking {
            val result = AudioSynthPlatforms.probe(AudioSynthPlatforms.PLATFORM_STEPFUN, p.baseUrl, "key")
            assertFalse("$code $body", result.ok); assertEquals(category, result.category)
        } }
        http(404, "task not found") { p -> runBlocking {
            val result = AudioSynthPlatforms.probe(AudioSynthPlatforms.PLATFORM_SENSEAUDIO, p.baseUrl, "key")
            assertFalse(result.ok); assertEquals(AiModelTestCategory.BAD_MODEL, result.category)
        } }
    }

    @Before fun setupAudioHttpDependency() {
        runCatching { org.koin.core.context.stopKoin() }
        org.koin.core.context.startKoin { modules(org.koin.dsl.module {
            single<io.legado.app.domain.gateway.DownloadCacheSettingsGateway> {
                object : io.legado.app.domain.gateway.DownloadCacheSettingsGateway {
                    private val flow = kotlinx.coroutines.flow.MutableStateFlow(io.legado.app.domain.model.settings.DownloadCacheSettings())
                    override val currentSettings get() = flow.value
                    override val settings: kotlinx.coroutines.flow.Flow<io.legado.app.domain.model.settings.DownloadCacheSettings> = flow
                    override suspend fun update(transform: (io.legado.app.domain.model.settings.DownloadCacheSettings) -> io.legado.app.domain.model.settings.DownloadCacheSettings) { flow.value = transform(flow.value) }
                }
            }
        }) }
    }
    @org.junit.After fun stopAudioHttpDependency() { org.koin.core.context.stopKoin() }

    @Test fun imageProviderRoundTripsAndDeletesBothQueuesWithoutLosingDirector() = runBlocking {
        val old = JSONObject().put("stages", JSONObject("""{"audioDirector":["a"]}"""))
        assertTrue(repo.importJson(old.toString()).first)
        val legacy = repo.load().stages
        assertEquals(listOf("a"), legacy.audioDirector)
        assertTrue(legacy.synthPortrait.isEmpty() && legacy.synthStoryboard.isEmpty())
        val image = provider.copy(id = "im", kind = "image", platform = "openai_image", maxConcurrency = 8, supportsImg2Img = false)
        val model = b.copy(providerId = image.id, modelId = "flux", modality = "image")
        assertTrue(repo.save(AiModelsConfig(listOf(provider, image), listOf(a, model), legacy)))
        assertFalse(repo.updateStage("stage1", listOf("b")))
        assertFalse(repo.updateStage("synthPortrait", listOf("a")))
        assertTrue(repo.updateStage("synthPortrait", listOf("b")))
        assertTrue(repo.updateStage("synthStoryboard", listOf("b")))
        val json = repo.exportJson()
        assertTrue(repo.importJson(json).first)
        assertEquals(image, repo.load().providers.single { it.kind == "image" })
        assertEquals(legacy.copy(synthPortrait = listOf("b"), synthStoryboard = listOf("b")), repo.load().stages)
        assertTrue(repo.deleteModel("b"))
        assertEquals(legacy, repo.load().stages)
        assertTrue(repo.importJson(json).first)
        assertTrue(repo.deleteProvider("im"))
        assertEquals(legacy, repo.load().stages)
        assertTrue(repo.deleteModel("a"))
        assertEquals(AiStageAssignments(), repo.load().stages)
    }

    @Test fun imageProbeUsesOnlyModelsGetAndClassifiesFailure() {
        val templates = ImageSynthPlatforms.templates
        val ids = templates.map { it.id }
        assertEquals(8, ids.size)
        assertEquals(8, ids.distinct().size)
        assertEquals(
            setOf(
                "openai_image", "agnes_image", "gemini_image", "volc_seedream",
                "siliconflow_image", "dashscope_wanx", "custom", "sensenova_image",
            ),
            ids.toSet(),
        )
        fun platform(url:String,protocol:String="openai")=AiProvider("p","p",url,"key",protocol=protocol,kind="image",platform="openai_image")
        val senseNova = templates.single { it.id == "sensenova_image" }
        assertEquals("https://token.sensenova.cn/v1", senseNova.baseUrl)
        assertTrue(senseNova.img2Img)
        assertEquals("sensenova_image", ImageSynthPlatforms.effectivePlatform(platform(senseNova.baseUrl)))
        assertEquals("openai_image", ImageSynthPlatforms.effectivePlatform(platform("https://not-sensenova.cn/v1")))
        assertEquals("agnes_image",ImageSynthPlatforms.effectivePlatform(platform("https://api.agnes-ai.cn/v1")))
        assertEquals("agnes_image",ImageSynthPlatforms.effectivePlatform(platform("https://api.agnes-ai.com/v1")))
        assertEquals("gemini_image",ImageSynthPlatforms.effectivePlatform(platform("https://generativelanguage.googleapis.com/v1beta")))
        assertEquals("gemini_image",ImageSynthPlatforms.effectivePlatform(platform("https://custom.test/v1","google")))
        assertEquals("volc_seedream",ImageSynthPlatforms.effectivePlatform(platform("https://ark.cn-beijing.volces.com/api/v3")))
        assertEquals("siliconflow_image",ImageSynthPlatforms.effectivePlatform(platform("https://api.siliconflow.cn/v1")))
        assertEquals("dashscope_wanx",ImageSynthPlatforms.effectivePlatform(platform("https://dashscope.aliyuncs.com/api/v1")))
        assertEquals("openai_image",ImageSynthPlatforms.effectivePlatform(platform("https://dashscope.aliyuncs.com/compatible-mode/v1")))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        server.createContext("/") { exchange ->
            calls.add("${exchange.requestMethod} ${exchange.requestURI}")
            exchange.sendResponseHeaders(if (exchange.requestHeaders.containsKey("x-goog-api-key")) 200 else 401, 0)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
            exchange.close()
        }
        server.start()
        try {
            val platform = provider.copy(kind = "image", baseUrl = "http://127.0.0.1:${server.address.port}/v1")
            val noKey = runBlocking { ImageSynthPlatforms.probeProvider(platform.copy(apiKey="")) }
            assertEquals(AiModelTestCategory.AUTH,noKey.category)
            assertTrue("blank key must not issue HTTP",calls.isEmpty())
            assertEquals(AiModelTestCategory.AUTH, runBlocking { repo.testModel(a, platform) }.category)
            assertTrue(runBlocking { repo.testModel(a, platform.copy(protocol = "google")) }.ok)
            assertEquals(listOf("GET /v1/models", "GET /v1/models"), calls)
        } finally { server.stop(0) }
    }

    @Test fun allModelKindsPersistIndependentResponseValidationAndIdleBudgets() = runBlocking {
        val kinds = listOf("chat", "voice_design", "voice_clone", "image", "audio", "audio")
        val providers = kinds.mapIndexed { i, kind -> provider.copy(id = "r3p$i", kind = kind) }
        val models = providers.mapIndexed { i, p -> a.copy(id = "r3m$i", providerId = p.id, modelId = "model-$i",
            requestAttempts = 1 + (i % 5), validateRetries = i, timeoutMs = listOf(0L, 5000L, 3600000L, 7000L, 12000L, 19000L)[i]) }
        assertTrue(repo.save(AiModelsConfig(providers, models)))
        val exported = repo.exportJson()
        repeat(2) {
            val fresh = AiModelRepository(ApplicationProvider.getApplicationContext<Application>()).load()
            models.forEachIndexed { i, expected ->
                val actual = fresh.models.single { it.id == expected.id }
                assertEquals(kinds[i], fresh.providers.single { it.id == actual.providerId }.kind)
                assertEquals(expected.requestAttempts, actual.requestAttempts)
                assertEquals(expected.validateRetries, actual.validateRetries)
                assertEquals(expected.timeoutMs, actual.timeoutMs)
                val idle = if (i == 0) "不限时" else "${expected.timeoutMs / 1000}s"
                assertEquals("尝试${1 + i % 5}/校验$i · 空闲$idle", actual.quotaLabel())
            }
            if (it == 0) {
                assertTrue(repo.save(AiModelsConfig(listOf(provider), listOf(a))))
                assertTrue(repo.importJson(exported).first)
            }
        }
    }

    @Test fun voiceLabelKeepsModelAndDistinctProtocolWithoutDuplicatingPlatform() {
        assertEquals("MiMo · mimo-v2", voiceAssignmentLabel(" MiMo ", "mimo", "mimo-v2"))
        assertEquals("Fish Audio · s3", voiceAssignmentLabel("Fish Audio", "Fish", "s3"))
        assertEquals("Fish Audio · s3", voiceAssignmentLabel("Fish", "Fish Audio", "s3"))
        assertEquals("中转 · Fish · s3", voiceAssignmentLabel("中转", "Fish", "s3"))
        assertEquals("mimo", voiceAssignmentLabel("", "", "mimo"))
    }
}
