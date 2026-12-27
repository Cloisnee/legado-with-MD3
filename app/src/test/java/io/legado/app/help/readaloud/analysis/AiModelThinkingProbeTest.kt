package io.legado.app.help.readaloud.analysis

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.cardfirst.ScriptOutcome
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AiModelThinkingProbeTest {
    private val model = AiModelEntry("m", "p", "探测模型", "fixture", requestAttempts = 1, validateRetries = 0, timeoutMs = 5_000L)
    private val fields = listOf("enable_thinking", "reasoning_effort", "thinking", "chat_template_kwargs", "thinking_budget")
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val repo by lazy { app.injectAsAppCtx(); AiModelRepository(app) }
    private val client by lazy { AiSpeechClient(repo, AiRequestScheduler()) }
    private val ctx = AiSchedulerContext(AiTaskKind.DIRECTOR, AiPriority.P4_DIRECTOR, "book", listOf(0), true)
    private fun MockWebServer.provider() = AiProvider("p", "本机", url("/v1").toString(), "mock-only")
    private fun MockWebServer.reply(content: String, thought: String = "", code: Int = 200) {
        val chunk = """{"choices":[{"delta":{"content":"$content","reasoning_content":"$thought"},"finish_reason":"stop"}]}"""
        enqueue(MockResponse.Builder().code(code).addHeader("Content-Type", "text/event-stream")
            .body(if (code == 200) ": keepalive\n\ndata: $chunk\n\ndata: [DONE]\n\n" else content).build())
    }
    private fun MockWebServer.body() = JSONObject(requireNotNull(takeRequest(2, TimeUnit.SECONDS)?.body).utf8())
    private suspend fun complete(m: AiModelEntry, p: AiProvider, exhausted: (String) -> Unit = {}): String? =
        client.completeValidated(listOf(AiSpeechClient.ModelRef(m, p)), "系统", { "正文" }, "测试",
            context = ctx, onExhausted = exhausted) { ValidateOutcome(it) }

    @Test fun idleTimeoutRoundTripsFromZeroThroughOneHourWithoutCallDeadline() = runBlocking {
        val provider = AiProvider("p", "本机", "http://localhost", "mock-only")
        for (ms in listOf(0L, 5_000L, 360_000L, 3_600_000L)) {
            assertTrue(repo.save(AiModelsConfig(listOf(provider), listOf(model.copy(timeoutMs = ms)))))
            val entry = AiModelRepository(app).load().models.single()
            assertEquals(ms, entry.timeoutMs)
            assertEquals(if (ms == 0L) "不限时" else "${ms / 1000}s", entry.timeoutLabel)
            val http = client.streamClient(entry.timeoutMs)
            assertEquals(ms.toInt(), http.readTimeoutMillis)
            assertEquals(ms.toInt(), http.writeTimeoutMillis)
            assertEquals(0, http.callTimeoutMillis)
            assertEquals(minOf(60_000, ms.toInt()), http.connectTimeoutMillis)
            assertEquals(20_000, http.pingIntervalMillis)
        }
        assertEquals("auto", AiThinkingMode.normalize("reasoning_object_none"))
        assertEquals("none", AiThinkingMode.normalize("none"))
    }

    /** 端到端穿过旧 120s 闸门。真实 HTTP 及 IO 调度不受协程虚拟时间控制。 */
    @Test(timeout = 200_000L)
    fun directorWith360SecondsPublishesAfterOld120SecondBoundary() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.configureModels(director = true)
            val director = f.models.load().models.single { it.id == "director" }
            assertTrue(f.models.upsertModel(director.copy(timeoutMs = 360_000L)))
            assertEquals(360_000L, f.models.queueRefs("audioDirector").single().model.timeoutMs)
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val id = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.analysisId)
            f.response = { request ->
                check(request.getString("model") == "director")
                java.util.concurrent.CountDownLatch(1).await(121, TimeUnit.SECONDS)
                f.visualResponse(request)
            }
            f.soundscape.rerun(f.book.bookUrl, f.bookKey, f.sourceKey, 0)
            assertEquals(1, f.requests.count { it.optString("model") == "director" })
            val cues = f.visual.cues(id)
            assertEquals(1, cues.shots.size)
            assertTrue(cues.audio.isNotEmpty())
        }
    }

    @Test fun realSseDetectsIgnoredParameterPersistsSecondAndNoneSendsNothing() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val p = server.provider()
            assertTrue(repo.save(AiModelsConfig(listOf(p), listOf(model), AiStageAssignments(stage1 = listOf("m")))))
            val revision = AiModelRepository.cardRevision.value
            server.reply("1", "仍在思考")
            server.reply("1")
            assertTrue(repo.testModel(model, p).ok)
            assertEquals(2, server.requestCount)
            val first = server.body(); val second = server.body()
            for (body in listOf(first, second)) {
                assertTrue(body.getBoolean("stream")); assertEquals(0, body.getInt("temperature"))
                assertFalse(body.has("max_tokens"))
                assertEquals("只回复1", body.getJSONArray("messages").getJSONObject(0).getString("content"))
            }
            assertFalse(first.getBoolean("enable_thinking"))
            assertFalse(second.has("enable_thinking")); assertEquals("none", second.getString("reasoning_effort"))
            val cached = AiModelRepository(app).load().models.single()
            assertEquals("reasoning_effort_none", cached.detectedThinkingParam)
            assertEquals(revision, AiModelRepository.cardRevision.value)
            server.reply("回复")
            assertEquals("回复", complete(cached, p))
            assertEquals("none", server.body().getString("reasoning_effort"))
            val manual = cached.copy(thinkingMode = AiThinkingMode.NONE)
            assertTrue(repo.upsertModel(manual))
            server.reply("1", "允许")
            assertTrue(repo.testModel(manual, p).ok)
            server.reply("回答", "允许")
            assertEquals("回答", complete(repo.load().models.single(), p))
            repeat(2) {
                val body = server.body()
                assertTrue(fields.none(body::has)); assertFalse(body.has("max_tokens"))
            }
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun forcedReasoningFallsThroughInOrderAndHardHttpFailuresStopImmediately() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val p = server.provider()
            assertTrue(repo.save(AiModelsConfig(listOf(p), listOf(model))))
            server.reply("参数无效", code = 400); server.reply("参数无效", code = 422)
            repeat(4) { server.reply("正文", "必须思考") }
            assertTrue(repo.testModel(model, p).ok)
            assertEquals("none", repo.load().models.single().detectedThinkingParam)
            assertEquals(6, server.requestCount)
            fields.forEach { expected -> assertEquals(listOf(expected), fields.filter(server.body()::has)) }
            assertTrue(fields.none(server.body()::has))
            for (code in listOf(401, 403, 404, 429)) {
                val before = server.requestCount
                server.reply("错误", code = code)
                assertFalse(repo.testModel(model, p).ok)
                assertEquals(before + 1, server.requestCount)
            }
        }
    }

    @Test fun runtimeRepairsOnceEvenWithOnlyOneOrdinaryAttempt() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val p = server.provider()
            for (code in listOf(200, 400, 422)) {
                assertTrue(repo.save(AiModelsConfig(listOf(p), listOf(model))))
                server.reply("", "仅思考", code); server.reply("1", "仍在思考"); server.reply("1"); server.reply("完整")
                assertEquals("完整", complete(model, p))
                assertFalse(server.body().getBoolean("enable_thinking"))
                repeat(2) { assertEquals("只回复1", server.body().getJSONArray("messages").getJSONObject(0).getString("content")) }
                val retry = server.body()
                assertEquals("正文", retry.getJSONArray("messages").getJSONObject(1).getString("content"))
                assertEquals("none", retry.getString("reasoning_effort"))
                assertEquals("reasoning_effort_none", repo.load().models.single().detectedThinkingParam)
            }
            server.reply("", "仅思考"); server.reply("1"); server.reply("", "仅思考")
            val failures = mutableListOf<String>()
            assertNull(complete(model, p) { failures.add(it) })
            assertEquals(15, server.requestCount)
            val summary = failures.single()
            for (part in listOf("探测模型", "尝试 2", "限流 0", "模型仅输出思考过程、正文为空（finish=stop）", "队列耗尽")) {
                assertTrue(summary, summary.contains(part))
            }
        }
    }

    @Test fun nativeProtocolsHaveFixedAutoAndNoInterventionModesAndThoughtOnlyIsNotText() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (protocol in listOf("google", "claude")) for (mode in listOf("auto", "none")) {
                val payload = if (protocol == "google") """{"candidates":[{"content":{"parts":[{"thought":true,"text":"仅思考"}]},"finishReason":"STOP"}]}"""
                    else """{"content":[{"type":"thinking","thinking":"仅思考"}],"stop_reason":"end_turn"}"""
                server.enqueue(MockResponse.Builder().body(payload).build())
                var reason = ""
                assertNull(complete(model.copy(thinkingMode = mode), server.provider().copy(protocol = protocol)) { reason = it })
                assertTrue(reason, "模型仅输出思考过程、正文为空" in reason)
                val body = server.body()
                if (protocol == "google") {
                    assertFalse(body.has("max_tokens"))
                    val config = body.getJSONObject("generationConfig")
                    assertEquals(mode == "auto", config.has("thinkingConfig"))
                    if (mode == "auto") assertEquals(0, config.getJSONObject("thinkingConfig").getInt("thinkingBudget"))
                } else {
                    assertEquals(32768, body.getInt("max_tokens"))
                    assertEquals(mode == "auto", body.has("thinking"))
                    if (mode == "auto") assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
                }
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun textQuotaDenialAndTemporaryLimitsUseModelBudgetWithoutLeakingPayload() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val p = server.provider()
            val noRetry = model.copy(validateRetries = 2)
            val refusal = """{"error":{"code":"insufficient_quota","message":"private-echo"},"request_id":"quota-id"}"""
            for (status in listOf(403, 429, 200, 503)) {
                val before = server.requestCount
                server.enqueue(MockResponse.Builder().code(status).body(refusal).build())
                var diagnostic = ""
                assertNull(complete(noRetry.copy(requestAttempts = 3), p) { diagnostic = it })
                assertEquals(before + 1, server.requestCount)
                for (part in listOf("HTTP $status", "code=insufficient_quota", "request_id=quota-id", "校验失败 0"))
                    assertTrue(diagnostic, part in diagnostic)
                assertFalse("private-echo" in diagnostic)
            }
            server.enqueue(MockResponse.Builder().body("data: $refusal\n\n").build())
            assertNull(complete(noRetry.copy(requestAttempts = 3), p))
            assertEquals(5, server.requestCount)
            var diagnostic = ""
            server.enqueue(MockResponse.Builder().body("""data: {"choices":[{"delta":{"content":"答"},"finish_reason":"private-echo"}]}

""").build())
            assertNull(complete(noRetry, p) { diagnostic = it })
            assertTrue(diagnostic, "未识别的终止标记" in diagnostic); assertFalse("private-echo" in diagnostic)
            assertEquals(6, server.requestCount)
            server.reply("{}", code = 429)
            assertNull(complete(noRetry, p) { diagnostic = it })
            assertTrue(diagnostic, "响应失败 1、校验失败 0、限流 1" in diagnostic)
            assertEquals(7, server.requestCount)
        }
    }
}
