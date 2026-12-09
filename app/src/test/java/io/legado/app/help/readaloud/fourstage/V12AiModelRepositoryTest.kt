package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.analysis.queueRefs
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
            http(code, JSONObject().put("error", JSONObject().put("message", detail)).toString()) { p ->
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

    @Test fun V09_modalityMetadataHasPriorityAndUnknownUsesProviderKind() {
        assertEquals("image", AiModelModalityClassifier.classify("agnes-image-2.1-flash"))
        assertEquals("video", AiModelModalityClassifier.classify("agnes-video-2.5"))
        assertEquals("audio", AiModelModalityClassifier.classify("stepaudio-3-gen"))
        assertEquals("chat", AiModelModalityClassifier.classify("qwen3"))
        assertEquals("chat", AiModelModalityClassifier.classify("qwen-omni-audio"))
        assertEquals("chat", AiModelModalityClassifier.classify("agnes-image-2", "chat"))
        assertEquals("audio", AiModelModalityClassifier.classify("custom-model", providerKind = "audio"))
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
}
