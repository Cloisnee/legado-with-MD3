package io.legado.app.help.readaloud.audio

import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiProvider
import io.legado.app.help.readaloud.analysis.FailureKind
import io.legado.app.help.readaloud.analysis.ModelFailure
import io.legado.app.help.readaloud.analysis.UnconfirmedMediaTask
import kotlinx.coroutines.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class AudioSynthClientsR3Test {
    private val quiet = requireNotNull(javaClass.getResourceAsStream("/r3/quiet.mp3")).use { it.readBytes() }
    private val echo = "PRIVATE_TEXT_NOT_FOR_DISK"
    private fun MockWebServer.reply(body: String, status: Int = 200) = enqueue(MockResponse.Builder()
        .code(status).addHeader("Content-Type", "application/json").body(body).build())
    private suspend fun MockWebServer.send(platform: String, music: Boolean, v: Int = 1): Result<AudioSynthClients.GenResult> {
        val p = AiProvider("p", "回环", url("/").toString(), "fixture-key", kind = "audio", platform = platform)
        val m = AiModelEntry("m", p.id, "回环", if (music) "fixture-music" else "fixture-fx",
            requestAttempts = 2, validateRetries = v, timeoutMs = 5000)
        return AudioSynthClients.generate(p, m, if (music) SynthLane.BGM else SynthLane.SFX, "门环", echo)
    }

    @Test fun temporaryFailureInvalidAudioAndSuccessShareOneBudgetButBusinessRefusalNeverRetries() = runBlocking {
        MockWebServer().use { s ->
            s.start()
            for (platform in listOf("elevenlabs", "senseaudio", "stepfun")) {
                s.reply("""{"error":{"code":"insufficient_quota","message":"$echo"},"request_id":"mock-id"}""")
                val failure = s.send(platform, false).exceptionOrNull() as ModelFailure
                assertEquals(FailureKind.TERMINAL, failure.kind)
                assertFalse(failure.message.orEmpty().contains(echo)); assertTrue("mock-id" in failure.message.orEmpty())
            }
            assertEquals(3, s.requestCount)
            s.reply("{}", 429)
            repeat(2) { s.enqueue(MockResponse.Builder().body("bad").build()) }
            s.enqueue(MockResponse.Builder().body(Buffer().write(quiet)).build())
            val result = s.send("elevenlabs", false, 2).getOrThrow()
            assertArrayEquals(quiet, result.bytes); assertEquals(7, s.requestCount)
            assertTrue(result.detail.contains("响应失败 1、校验失败 2、重试 3 次"))
            repeat(2) { s.reply("{}", 429) }
            assertEquals(FailureKind.RESPONSE, (s.send("elevenlabs", false, 2).exceptionOrNull() as ModelFailure).kind)
            assertEquals(9, s.requestCount)
        }
    }

    @Test fun asyncRetriesReuseTaskAndTerminalStatusNeverLoopsOrEchoesBody() = runBlocking {
        suspend fun scenario(platform: String, responses: List<String>, kind: FailureKind?) {
            MockWebServer().use { s ->
                s.start(); s.reply("""{"task_id":"original"}""")
                responses.forEach { s.reply(it) }
                val result = withTimeout(25_000) { s.send(platform, true) }
                if (kind == null) assertArrayEquals(quiet, result.getOrThrow().bytes) else {
                    val failure = result.exceptionOrNull() as ModelFailure
                    assertEquals(kind, failure.kind); assertFalse(echo in failure.message.orEmpty())
                }
                assertEquals(1 + responses.size, s.requestCount)
                val step = platform == "stepfun"
                assertEquals(if (step) "/v1/audio/music/submit" else "/v2/music/song/create", s.takeRequest().target)
                repeat(responses.size) {
                    val q = s.takeRequest()
                    if (step) {
                        assertEquals("/v1/audio/music/query", q.target)
                        assertEquals("original", JSONObject(q.body!!.utf8()).getString("task_id"))
                    } else assertEquals("/v1/music/song/pending/original", q.target)
                }
            }
        }
        val missing = """{"status":"SUCCESS"}"""
        val good = """{"status":"SUCCESS","audio":"${Base64.getEncoder().encodeToString(quiet)}"}"""
        listOf(
            async(Dispatchers.IO) { scenario("stepfun", listOf("""{"status":"SUCCESS","audio":"YWJj"}""", good), null) },
            async(Dispatchers.IO) { scenario("stepfun", listOf(missing, missing), FailureKind.VALIDATION) },
            async(Dispatchers.IO) { scenario("senseaudio", listOf("""{"status":"FAILED","fail_reason":"$echo"}"""), FailureKind.TERMINAL) },
            async(Dispatchers.IO) { scenario("senseaudio", listOf("""{"error":{"code":"PermissionDenied","message":"$echo"}}"""), FailureKind.TERMINAL) },
        ).awaitAll()
        Unit
    }

    @Test fun uncertainSubmitStopsAndCancellationAfterCreationDoesNotStartAnotherJob() = runBlocking {
        for (platform in listOf("stepfun", "senseaudio")) MockWebServer().use { s ->
            s.start()
            for ((body, status) in listOf("{}" to 503, "{}" to 200, "broken" to 200)) {
                s.reply(body, status)
                assertTrue(s.send(platform, true).exceptionOrNull() is UnconfirmedMediaTask)
                assertNotNull(s.takeRequest(2, TimeUnit.SECONDS))
            }
            s.reply("""{"task_id":"cancelled"}""")
            val task = async(Dispatchers.IO) { s.send(platform, true) }
            assertNotNull(s.takeRequest(3, TimeUnit.SECONDS)); task.cancelAndJoin()
            assertTrue(task.isCancelled); assertEquals(4, s.requestCount)
        }
    }
}
