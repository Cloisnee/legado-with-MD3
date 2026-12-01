package io.legado.app.help.readaloud.analysis

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.AiThinkingMode
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.io.StringReader

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class AnswerCardStreamTest {
    @Test fun `one frozen shape rejects missing extra repeated escaped and wrongly typed keys`() {
        val fields = (1..46).associate { "p1u$it" to CardShape.Text(listOf("T", "F")) }
        val shape = mapOf("c12" to CardShape.Fields(fields, countAnswers = true))
        fun document(body: JSONObject) = JSONObject().put("c12", body).toString()
        val good = JSONObject(fields.mapValues { "F" })
        val bad = listOf(
            document(JSONObject(good.toString()).apply { listOf(8, 23, 41).forEach { remove("p1u$it") } }),
            document(JSONObject(good.toString()).put("p1u1", true)),
            document(JSONObject(good.toString()).put("p1u1", "t")),
            document(JSONObject(good.toString()).put("p1u1", " ")),
            document(JSONObject(good.toString()).put("p1u1", JSONObject.NULL)),
            document(JSONObject(good.toString()).put("offset", 1)),
            document(good).replace("c12", "c13"),
            "[${document(good)}]",
            document(good).replace("\"p1u1\":\"F\"", "\"p1u1\":\"F\",\"p1u\\u0031\":\"T\""),
        )
        for (value in bad) {
            var delivered = false
            assertThrows(CardRejected::class.java) {
                AnswerCardStream(shape) { 4096 }.read(StringReader(value)) { _, _ -> delivered = true }
            }
            assertFalse(delivered)
        }
        val reader = AnswerCardStream(shape) { 4096 }
        reader.read(StringReader(document(good))) { key, content ->
            assertEquals("c12", key)
            assertEquals(46, content.length())
        }
        assertEquals(46, reader.fieldsRead)
    }

    @Test fun `SSE permits an empty message envelope and metering frame after stop`() {
        val quoted = "句子 [p1u1] 内有 }、\"、\\ 和 🐳"
        val response = JSONObject().put("c2", JSONObject().put("quote", quoted))
            .put("c1", JSONObject().put("quote", "后读取前章")).toString()
        val stream = response.codePoints().toArray().toList().chunked(3).joinToString("") { codePoints ->
            val points = codePoints.toIntArray()
            AnswerCardHttpFixture.event(String(points, 0, points.size))
        }
            .replace("\"index\":0", "\"index\":0,\"message\":{\"content\":\"\"}") +
            AnswerCardHttpFixture.end().replace("data: [DONE]",
                "data: {\"choices\":[{\"delta\":{}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":7}}\n\ndata: [DONE]")
        val events = ArrayList<Pair<String, String>>()
        val responseReader = sse(stream.replace("\n", "\r\n"), readSize = 1)
        AnswerCardStream(quoteShapes(1, 2)) { 1024 }.read(responseReader) { key, obj -> events.add(key to obj.getString("quote")) }
        assertEquals(listOf("c2" to quoted, "c1" to "后读取前章"), events)
        assertEquals(7, responseReader.outputTokens)
    }

    @Test fun `broken tail preserves closed chapter and rejects duplicate roots`() {
        val prefix = "{\"c1\":{\"quote\":\"第一章}\"},"
        val tails = listOf(
            AnswerCardHttpFixture.event("\"c1\":{\"quote\":\"duplicate\"}}") + AnswerCardHttpFixture.end() to CardFailure.SHAPE,
            AnswerCardHttpFixture.event("\"c2\":{\"quote\":\"half") + AnswerCardHttpFixture.end("length") to CardFailure.LENGTH,
            "event: error\ndata: {\"error\":{\"code\":500}}\n\n" to CardFailure.STREAM_ERROR,
            "data: [DONE]\n\n" to CardFailure.INCOMPLETE,
            "" to CardFailure.INCOMPLETE,
            "data: {\"choices\":[{\"delta\":{\"refusal\":\"no\"}}]}\n\n" to CardFailure.REFUSAL,
        )
        for ((tail, failure) in tails) {
            val chapters = ArrayList<String>()
            val problem = assertThrows(CardRejected::class.java) {
                AnswerCardStream(quoteShapes(1, 2)) { 1024 }.read(sse(AnswerCardHttpFixture.event(prefix) + tail)) { key, _ ->
                    chapters.add(key)
                }
            }
            assertEquals(failure, problem.reason)
            assertEquals(listOf("c1"), chapters)
        }
    }

    @Test fun `single chapter requires a normal finish and never takes body from snapshots or multiple choices`() {
        val doc = "{\"c1\":{\"quote\":\"短句\"}}"
        val event = AnswerCardHttpFixture.event(doc)
        val wrong = listOf(
            event,
            event + AnswerCardHttpFixture.end("length"),
            event + AnswerCardHttpFixture.end().replace("data: [DONE]", "data: {\"error\":{\"code\":500}}\n\ndata: [DONE]"),
            event.replace("\"delta\"", "\"message\"") + AnswerCardHttpFixture.end(),
            event.replace("\"index\":0", "\"index\":0,\"message\":{\"content\":\"delta equivocation\"}") + AnswerCardHttpFixture.end(),
            "data: {\"choices\":[{\"delta\":{}},{\"delta\":{}}]}\n\n" + AnswerCardHttpFixture.end(),
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[]}}]}\n\n" + AnswerCardHttpFixture.end(),
        )
        for (wire in wrong) {
            assertThrows(CardRejected::class.java) {
                AnswerCardStream(quoteShapes(1)) { 1024 }.read(sse(wire)) { _, _ -> fail("published a bad single card") }
            }
        }
    }

    @Test fun `qualification is tied to path case sensitive model account and effective thinking`() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        val file = java.io.File(app.filesDir, "capability-fixture")
        val cache = AnswerCardQualifications(file) { }
        val provider = AiProvider("x", "x", "https://api.agnes-ai.cn/v1/", "fixture-key")
        val model = AiModelEntry("x", "x", "x", "agnes-3.0-flash", thinkingMode = AiThinkingMode.NONE)
        fun route(m: AiModelEntry = model, p: AiProvider = provider) = AnswerCardModels.route(AiSpeechClient.ModelRef(m, p))
        val approved = requireNotNull(route())
        assertEquals(4096, approved.maxTokens)
        assertFalse(cache.accepts(approved))
        cache.verify(approved, true)
        assertTrue(AnswerCardQualifications(file) { }.accepts(approved))
        for (candidate in listOf(route(p = provider.copy(baseUrl = "https://api.agnes-ai.cn/other/v1")),
            route(m = model.copy(modelId = "Agnes-3.0-Flash")), route(m = model.copy(thinkingMode = AiThinkingMode.AUTO)),
            route(p = provider.copy(apiKey = "different-fixture")))) {
            assertFalse(cache.accepts(requireNotNull(candidate)))
        }
        assertNull(route(model.copy(modelId = "Qwen/Qwen3.8-27B"), provider.copy(baseUrl = "https://api-inference.modelscope.cn/v1")))
        assertNull(route(model.copy(modelId = "u2-flash"), provider.copy(baseUrl = "https://maas-api.unisound.com/v1")))
        assertNotNull(route(model.copy(modelId = "qwen3.8-27b"), provider.copy(baseUrl = "https://discovery-api.intern-ai.org.cn/v1")))
        for (transient in listOf(CardFailure.AUTH, CardFailure.RATE_LIMIT, CardFailure.TIMEOUT)) cache.report(approved, transient)
        assertTrue(cache.accepts(approved))
        cache.report(approved, CardFailure.SHAPE)
        assertTrue(cache.accepts(approved))
        cache.report(approved, CardFailure.SSE)
        assertFalse(cache.accepts(approved))
    }

    @Test fun `explicit probe accepts a disabled model and shares the enabled route key`() {
        val provider = AiProvider("x", "x", "https://api.agnes-ai.cn/v1", "fixture-key")
        val model = AiModelEntry("x", "x", "x", "agnes-3.0-flash",
            thinkingMode = AiThinkingMode.NONE, enabled = false)
        val ref = AiSpeechClient.ModelRef(model, provider)
        // 业务路由仍然排除未启用模型；显式“测试”入口必须能验证并写入同一份能力缓存。
        assertNull(AnswerCardModels.route(ref))
        val probe = requireNotNull(AnswerCardModels.route(ref, forProbe = true))
        val enabled = requireNotNull(AnswerCardModels.route(AiSpeechClient.ModelRef(model.copy(enabled = true), provider)))
        assertEquals(enabled.key, probe.key)
    }

    @Test fun `qualification uses a fixed shape and requires actual schema rejection without content`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val models = AiModelRepository(app)
        val client = AiSpeechClient(models, AnalysisConfigStore(app), AiRequestScheduler())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val provider = AiProvider("probe", "probe", "http://127.0.0.1:${server.address.port}/v1", "fixture-key")
        val model = AiModelEntry("probe", provider.id, "probe", "model")
        val ref = AiSpeechClient.ModelRef(model, provider)
        val status = AtomicInteger(500)
        val partial = AtomicBoolean()
        server.createContext("/v1/chat/completions") { exchange ->
            try {
                val request = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                val schema = requireNotNull(AnswerCardHttpFixture.schema(request))
                val reply = if (schema.getString("type") == "object") {
                    val defs = schema.getJSONObject("\$defs")
                    val response = JSONObject()
                    for (i in 1..2) {
                        val def = defs.getJSONObject("receipt$i").getJSONArray("anyOf").getJSONObject(0)
                        val receipt = def.getJSONObject("properties").getJSONObject("receipt").getJSONArray("enum").getString(0)
                        response.put("c$i", JSONObject().put("answer", JSONObject().put("mode", "known").put("receipt", receipt)))
                    }
                    AnswerCardHttpFixture.event(response.toString()) + AnswerCardHttpFixture.end()
                } else {
                    val prefix = if (partial.get()) AnswerCardHttpFixture.event("{\"c1\":{") else ""
                    prefix + "event: error\ndata: {\"error\":{\"code\":${status.get()}}}\n\n"
                }
                val bytes = reply.toByteArray()
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } finally { exchange.close() }
        }
        server.start()
        try {
            assertTrue(client.verifyAnswerCards(ref).contains("暂未验证"))
            assertTrue(client.cardModels(listOf(ref)).isEmpty())
            status.set(400)
            assertEquals("严格答题卡已验证", client.verifyAnswerCards(ref))
            assertEquals(1, client.cardModels(listOf(ref)).size)
            status.set(500)
            assertTrue(client.verifyAnswerCards(ref).contains("暂未验证"))
            assertEquals(1, client.cardModels(listOf(ref)).size)
            status.set(422)
            partial.set(true)
            assertTrue(client.verifyAnswerCards(ref).contains("暂未验证"))
            assertTrue(client.cardModels(listOf(ref)).isEmpty())
        } finally { server.stop(0) }
    }

    private fun quoteShapes(vararg chapters: Int) = chapters.associate { "c$it" to CardShape.Fields(mapOf("quote" to CardShape.Text())) }

    private fun sse(text: String, readSize: Int = 1024): CardSseBody {
        val bytes = Buffer().writeUtf8(text)
        val stream = object : Source {
            override fun read(sink: Buffer, byteCount: Long) = bytes.read(sink, minOf(readSize.toLong(), byteCount))
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }.buffer()
        val body = stream.asResponseBody("text/event-stream".toMediaType())
        return CardSseBody(Response.Builder().request(Request.Builder().url("https://fixture.invalid").build())
            .protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body).build(), maxTokens = 4096)
    }
}
