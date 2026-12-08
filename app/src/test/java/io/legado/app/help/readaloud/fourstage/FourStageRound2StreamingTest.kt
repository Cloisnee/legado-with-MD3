package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.analysis.v4.BatchAnalysisRunner
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.net.InetSocketAddress

/** 两阶段真实 SSE：坏后槽零抢先提交，合法前缀在截断后保留，异常 finish 不得被 DONE 洗白。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class FourStageRound2StreamingTest {
    private fun stream(chunks: List<String>, finish: String = "stop") = buildString {
        chunks.forEach { content ->
            append("data: ").append(JSONObject().put("choices", JSONArray().put(JSONObject().put("delta",
                JSONObject().put("content", content))))).append("\n\n")
        }
        append("data: ").append(JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject())
            .put("finish_reason", finish)))).append("\n\ndata: [DONE]\n\n")
    }
    private fun serve(response: String, action: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { ex ->
            ex.requestBody.use { it.readBytes() }
            val bytes = response.toByteArray()
            ex.responseHeaders.set("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }; ex.close()
        }
        server.start()
        try { action("http://127.0.0.1:${server.address.port}") } finally { server.stop(0) }
    }
    private fun runner(url: String): Pair<FourStageRunner, List<AiSpeechClient.ModelRef>> {
        val app: Application = ApplicationProvider.getApplicationContext(); app.injectAsAppCtx()
        val ai = AiSpeechClient(AiModelRepository(app), AnalysisConfigStore(app), AiRequestScheduler())
        return FourStageRunner(ai) to listOf(AiSpeechClient.ModelRef(
            AiModelEntry("m", "p", "m", "m", requestAttempts = 1, validateRetries = 0),
            AiProvider("p", "fixture", url, "test")))
    }
    private fun chapters() = (0..1).map { index ->
        BatchAnalysisRunner.ChapterText(index, "第${index + 1}章", listOf(CanonicalSpeechParagraph(0, "正文。", 0)), "", "", "h$index")
    }
    private fun context() = AiSchedulerContext(AiTaskKind.STAGE1, AiPriority.P0_CURRENT, "bk", listOf(0, 1), preemptible = false)

    @Test fun `流式当前闭合槽不是前缀重复后槽即使未闭合也立即判坏`() {
        val first = """{"chapters":{"c1":{"lines":{"1":["旁白"]}}"""
        assertFalse(FourStageJson.scanClosedSlots(first).slots.getValue("c1").prefix)
        val bad = FourStageJson.scanClosedSlots(first + ""","c1":{"lines":{"1":""")
        assertEquals(setOf("c1"), bad.duplicateSlots)
        assertFalse(bad.slots.getValue("c1").prefix)
        val escaped = FourStageJson.scanClosedSlots(first + ",\"\\u00631\":{")
        assertEquals(setOf("c1"), escaped.duplicateSlots)
        assertTrue(FourStageJson.scanClosedSlots(first + ",\"c2\":{").slots.getValue("c1").prefix)
    }
    @Test fun `S1两章重复c1坏卷零提交`() {
        val first = """{"chapters":{"c1":{"lines":{"1":["旁白"]}}"""
        val tail = ""","c1":{"lines":{"1":["旁白"]}},"c2":{"lines":{"1":["旁白"]}}}}"""
        serve(stream(listOf(first, tail))) { url -> runBlocking {
            val (runner, refs) = runner(url); val commits = ArrayList<Int>()
            runner.scripts(chapters(), refs, "system", context()) { commits.add(it.text.chapterIndex) }
            assertEquals(emptyList<Int>(), commits)
        } }
    }
    @Test fun `S1合法c1前缀后c2截断只保留c1`() {
        val first = """{"chapters":{"c1":{"lines":{"1":["旁白"]}}"""
        serve(stream(listOf(first, ",\"c2\":{\"lines\":"))) { url -> runBlocking {
            val (runner, refs) = runner(url); val commits = ArrayList<Int>()
            val result = runner.scripts(chapters(), refs, "system", context()) { commits.add(it.text.chapterIndex) }
            assertEquals(listOf(0), commits)
            assertEquals(setOf(0), result.keys)
        } }
    }
    @Test fun `异常finish后DONE不得发布末槽`() {
        val body = """{"chapters":{"c1":{"lines":{"1":["旁白"]}}}}"""
        for (finish in listOf("length", "content_filter", "error")) {
            serve(stream(listOf(body), finish)) { url -> runBlocking {
                val (runner, refs) = runner(url); var commits = 0
                val result = runner.scripts(chapters().take(1), refs, "system", context()) { commits++ }
                assertEquals("finish=$finish", 0, commits)
                assertTrue(result.isEmpty())
            } }
        }
    }
    @Test fun `S2重复后槽零提交合法前缀截断只保留c1`() {
        val body = "{\"people\":[],\"facts\":[],\"edges\":[],\"risks\":[],\"voices\":[]}"
        val first = "{\"chapters\":{\"c1\":$body"
        for (duplicate in listOf(true, false)) {
            val tail = if (duplicate) ",\"c1\":$body,\"c2\":$body}}" else ",\"c2\":{"
            serve(stream(listOf(first, tail))) { url -> runBlocking {
                val (runner, refs) = runner(url)
                val texts = chapters()
                val scripts = texts.associate { text ->
                    val slices = ChapterSlicer.slice(text.paragraphs)
                    val lines = listOf(ScriptLine(1, "旁白", "", ""))
                    text.chapterIndex to FourStageRunner.ScriptChapter(text, slices, lines,
                        ScriptAssembly.assemble(text.paragraphs, slices, lines), 0, 0, 0, "fixture")
                }
                val commits = ArrayList<Int>()
                val result = runner.observations(texts, scripts, emptyMap(), refs, "system", context()) {
                    commits.add(it.text.chapterIndex)
                }
                assertEquals(if (duplicate) emptyList<Int>() else listOf(0), commits)
                assertEquals(if (duplicate) emptySet<Int>() else setOf(0), result.keys)
            } }
        }
    }

}
