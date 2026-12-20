package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.AiProvider
import io.legado.app.help.readaloud.analysis.AiRequestScheduler
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.ValidateOutcome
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
import java.util.concurrent.atomic.AtomicInteger

/** R3-P0-01：真实 Android JSONObject.NULL、三协议 SSE/普通 JSON 与异常终态保护。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class FourStageRound3ProtocolTest {
    private lateinit var ai: AiSpeechClient
    private val answer = """{"chapters":{"c1":{"lines":{"1":["旁白"]}}}}"""
    private val quoted get() = JSONObject.quote(answer)

    @Before fun setup() {
        val app: Application = ApplicationProvider.getApplicationContext()
        app.injectAsAppCtx()
        ai = AiSpeechClient(AiModelRepository(app), AiRequestScheduler())
    }

    private data class Reply(val value: String?, val validated: List<String>, val progress: List<String>)

    private fun reply(protocol: String, body: String, sse: Boolean = true, expectedProbes: Int = 0): Reply {
        val calls = AtomicInteger()
        val probes = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            calls.incrementAndGet()
            try {
                val request = JSONObject(ex.requestBody.bufferedReader().use { it.readText() })
                if (request.optJSONArray("messages")?.optJSONObject(0)?.optString("content") == "只回复1") {
                    probes += listOf("enable_thinking", "reasoning_effort", "thinking", "chat_template_kwargs", "thinking_budget")
                        .singleOrNull(request::has) ?: "none"
                }
                val bytes = body.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.set("Content-Type", if (sse) "text/event-stream" else "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            } finally { ex.close() }
        }
        server.start()
        try {
            val validated = ArrayList<String>()
            val progress = ArrayList<String>()
            val ref = AiSpeechClient.ModelRef(
                AiModelEntry("m", "p", "m", "m", requestAttempts = 1, validateRetries = 0),
                AiProvider("p", "fixture", "http://127.0.0.1:${server.address.port}", "test", protocol = protocol),
            )
            val value = runBlocking {
                ai.completeValidated(listOf(ref), "sys", { "usr" }, "r3-protocol", onProgress = { progress.add(it) }) {
                    validated.add(it)
                    ValidateOutcome(it)
                }
            }
            assertEquals("每个协议样本只允许一次正式请求", 1, calls.get() - probes.size)
            assertEquals(expectedProbes, probes.size)
            if (expectedProbes > 0) assertEquals(listOf("enable_thinking", "reasoning_effort", "thinking",
                "chat_template_kwargs", "thinking_budget", "none"), probes)
            return Reply(value, validated, progress)
        } finally { server.stop(0) }
    }

    private fun events(vararg payloads: String) = payloads.joinToString("") { "data: $it\n\n" }
    private fun openAi(content: String, finish: String = "null") =
        """{"choices":[{"delta":{"content":$content},"finish_reason":$finish}]}"""
    private fun google(parts: String, finish: String = "null") =
        """{"candidates":[{"content":{"parts":$parts},"finishReason":$finish}]}"""

    @Test fun `OpenAI显式null终态与内容不污染正文`() {
        val result = reply("openai", events(
            openAi("null"), openAi(quoted), openAi("null", "\"stop\""), "[DONE]",
        ))
        assertEquals(answer, result.value)
        assertEquals(listOf(answer), result.validated)
        assertEquals(listOf("", answer, answer), result.progress)
    }

    @Test fun `OpenAI仅null终态和usage尾包仍正常完成`() {
        val result = reply("openai", events(
            openAi(quoted), openAi("\"\"", "\"stop\""),
            """{"choices":[],"usage":{"completion_tokens":7}}""", "[DONE]",
        ))
        assertEquals(answer, result.value)
        assertEquals(listOf(answer), result.validated)
    }

    @Test fun `OpenAI整段message为null不得清空已有delta`() {
        val result = reply("openai", events(
            openAi(quoted),
            """{"choices":[{"message":{"content":null},"delta":{"content":null},"finish_reason":"stop"}]}""",
            "[DONE]",
        ))
        assertEquals(answer, result.value)
        assertEquals(answer, result.progress.last())
    }

    @Test fun `Claude显式null文本和stop_reason后end_turn成功`() {
        val result = reply("claude", events(
            """{"type":"message_start","message":{"stop_reason":null}}""",
            """{"type":"content_block_delta","delta":{"text":null,"stop_reason":null}}""",
            """{"type":"content_block_delta","delta":{"text":$quoted,"stop_reason":null}}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
            """{"type":"message_stop"}""",
        ))
        assertEquals(answer, result.value)
        assertEquals(listOf(answer), result.validated)
        assertTrue(result.progress.all { it.isEmpty() || it == answer })
    }

    @Test fun `Google显式null与思考块过滤并拼接全部可见parts`() {
        val first = JSONObject.quote(answer.take(12))
        val last = JSONObject.quote(answer.drop(12))
        val result = reply("google", events(
            google("""[{"text":null},{"thought":true,"text":"secret thinking"},{"text":$first}]"""),
            google("""[{"thought":true,"text":null},{"text":$last},{"text":null}]""", "\"STOP\""),
        ))
        assertEquals(answer, result.value)
        assertEquals(listOf(answer), result.validated)
        assertEquals(listOf(answer.take(12), answer), result.progress)
    }

    @Test fun `三协议普通JSON的null正文不得进入校验器`() {
        val samples = mapOf(
            "openai" to """{"choices":[{"message":{"content":null,"reasoning_content":"secret"}}]}""",
            "claude" to """{"content":[{"type":"text","text":null}]}""",
            "google" to google("""[{"text":null}]""", "\"STOP\""),
        )
        for ((protocol, body) in samples) {
            val result = reply(protocol, body, sse = false, expectedProbes = if (protocol == "openai") 6 else 0)
            assertNull(protocol, result.value)
            assertTrue(protocol, result.validated.isEmpty())
        }
    }

    @Test fun `Google普通JSON跳过思考和null并拼接多个正文块`() {
        val body = google("""[{"thought":true,"text":"secret"},{"text":null},{"text":"可见"},{"text":"正文"}]""")
        val result = reply("google", body, sse = false)
        assertEquals("可见正文", result.value)
        assertEquals(listOf("可见正文"), result.validated)
    }

    @Test fun `Google普通JSON只有思考块时不得冒充正文`() {
        val result = reply("google", google("""[{"thought":true,"text":"secret"}]"""), sse = false)
        assertNull(result.value)
        assertTrue(result.validated.isEmpty())
    }

    @Test fun `JSON字符串null仍是正文而非JSON空值`() {
        val result = reply("openai", """{"choices":[{"message":{"content":"null"}}]}""", sse = false)
        assertEquals("null", result.value)
        assertEquals(listOf("null"), result.validated)
    }

    @Test fun `显式error空值不误报三协议错误`() {
        val samples = mapOf(
            "openai" to events("""{"error":null,"type":null}""", openAi(quoted, "\"stop\""), "[DONE]"),
            "claude" to events("""{"error":null,"type":null}""",
                """{"type":"content_block_delta","delta":{"text":$quoted}}""", """{"type":"message_stop"}"""),
            "google" to events("""{"error":null,"type":null}""", google("""[{"text":$quoted}]""", "\"STOP\"")),
        )
        for ((protocol, body) in samples) assertEquals(protocol, answer, reply(protocol, body).value)
    }

    @Test fun `真实异常终态粘性保留不被正常尾标记或DONE洗白`() {
        val samples = buildList {
            for (reason in listOf("length", "content_filter", "error")) add("openai" to events(
                openAi(quoted, JSONObject.quote(reason)), openAi("null", "\"stop\""), "[DONE]",
            ))
            add("claude" to events(
                """{"type":"content_block_delta","delta":{"text":$quoted,"stop_reason":null}}""",
                """{"type":"message_delta","delta":{"stop_reason":"max_tokens"}}""",
                """{"type":"message_stop"}""", "[DONE]",
            ))
            for (reason in listOf("MAX_TOKENS", "SAFETY")) add("google" to events(
                google("""[{"text":$quoted}]""", JSONObject.quote(reason)),
                google("""[{"text":null}]""", "\"STOP\""), "[DONE]",
            ))
        }
        for ((protocol, body) in samples) {
            val result = reply(protocol, body)
            assertNull(protocol, result.value)
            assertTrue(protocol, result.validated.isEmpty())
        }
    }

    @Test fun `真实error不被error空值及DONE洗白`() {
        val result = reply("openai", events(
            openAi(quoted), """{"error":{"code":"server_error","message":"real failure"}}""",
            """{"error":null}""", openAi("null", "\"stop\""), "[DONE]",
        ))
        assertNull(result.value)
        assertTrue(result.validated.isEmpty())
    }

    @Test fun `只有null终态随后EOF仍须拒收`() {
        for ((protocol, body) in listOf(
            "openai" to events(openAi(quoted)),
            "claude" to events("""{"type":"content_block_delta","delta":{"text":$quoted,"stop_reason":null}}"""),
            "google" to events(google("""[{"text":$quoted}]""")),
        )) {
            val result = reply(protocol, body)
            assertNull(protocol, result.value)
            assertTrue(protocol, result.validated.isEmpty())
        }
    }
}
