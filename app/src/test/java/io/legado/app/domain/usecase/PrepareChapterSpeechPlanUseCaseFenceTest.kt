package io.legado.app.domain.usecase

import io.legado.app.support.importBooksZip
import android.app.Application
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.cardfirst.ScriptOutcome
import io.legado.app.help.readaloud.playback.SpeechVoiceSource
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise the production playback entry, including its already-ready and freshly-built branches. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PrepareChapterSpeechPlanUseCaseFenceTest {
    private val voices = object : SpeechVoiceSource {
        override suspend fun byTag(tag: String): ReadAloudVoice? = null
        override suspend fun narrator(): ReadAloudVoice? = null
        override suspend fun defaultDialog(gender: String, seed: Int): ReadAloudVoice? = null
    }
    private fun useCase(f: CardFirstIntegrationFixture) = PrepareChapterSpeechPlanUseCase(
        BuildSpeechPlanUseCase(f.room.cards, voices, f.aiVoice, f.designs), f.room.chapters, f.pipeline, f.catalog, f.soundscape, f.room.builds,
    )
    private fun deferredJob(f: CardFirstIntegrationFixture, analysisId: String): Job {
        val field = f.soundscape.javaClass.getDeclaredField("deferredJobs").apply { isAccessible = true }
        val entries = field.get(f.soundscape) as Map<*, *>
        val entry = requireNotNull(entries[analysisId])
        return entry.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(entry) as Job
    }
    private fun delayedDirectorIsCancelled(prebuild: Boolean, stopPlayback: Boolean) = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.configureModels(director = true)
            if (prebuild) assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.response = { request ->
                if (request.getString("model") == "director") {
                    arrived.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                    f.visualResponse(request)
                } else f.defaultResponse(request)
            }
            val fence = AnalysisDispatchFence()
            val context = AiSchedulerContext(AiTaskKind.STAGE3, AiPriority.P0_CURRENT, f.bookKey, listOf(0), false,
                canDispatch = { true }, fence = fence)
            try {
                val result = useCase(f)(f.book.bookUrl, f.bookKey, f.sourceKey, 0, f.input().paragraphs,
                    bookName = f.book.name, analysisContext = context)
                assertTrue(result.toString(), result is PlanOutcome.Ready)
                assertTrue("playback must start the deferred director", arrived.await(10, TimeUnit.SECONDS))
                val analysisId = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.analysisId)
                val job = deferredJob(f, analysisId)
                val before = f.db.raDirectionDao.plansOfBook(f.bookKey)
                assertTrue(before.isNotEmpty())
                if (stopPlayback) f.soundscape.cancelDeferredAudio(f.bookKey, fence) else fence.close("测试关闭播放 fence")
                withTimeout(5_000) { job.join() }
                assertTrue("the playback fence must own the deferred job / HTTP call", job.isCancelled)
                release.countDown()
                delay(150)
                assertEquals("late AI response must not replace local playback plan", before, f.db.raDirectionDao.plansOfBook(f.bookKey))
                assertEquals(1, f.requests.count { it.optString("model") == "director" })
            } finally { release.countDown() }
        }
    }
    @Test fun readyScriptDirectorStopsWithPlaybackFence() = delayedDirectorIsCancelled(prebuild = true, stopPlayback = true)
    @Test fun newlyBuiltScriptDirectorCancelsWhenFenceCloses() = delayedDirectorIsCancelled(prebuild = false, stopPlayback = false)

    @Test fun readyScriptDoesNotDispatchDirectorWhenPlaybackIsNoLongerAllowed() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.configureModels(director = true)
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val context = AiSchedulerContext(AiTaskKind.STAGE3, AiPriority.P0_CURRENT, f.bookKey, listOf(0), false,
                canDispatch = { false }, fence = AnalysisDispatchFence())
            val result = useCase(f)(f.book.bookUrl, f.bookKey, f.sourceKey, 0, f.input().paragraphs, analysisContext = context)
            assertTrue(result is PlanOutcome.Ready)
            delay(250)
            assertEquals(0, f.requests.count { it.optString("model") == "director" })
        }
    }

    @Test fun localPlaybackAndPreloadIgnorePublishedAiAndUseTwoStableVoices() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.configureModels(director = true)
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            f.requests.clear()
            val narrator = ReadAloudVoice("n", "tts_server", "n", "n", "旁白")
            val dialog = narrator.copy(id = "d", speakerId = "d", displayName = "对白")
            var selected: ReadAloudVoice? = dialog
            val source = object : SpeechVoiceSource {
                override suspend fun byTag(tag: String): ReadAloudVoice = error("不应读取人物声线")
                override suspend fun narrator() = narrator
                override suspend fun defaultDialog(gender: String, seed: Int): ReadAloudVoice? {
                    assertEquals(f.bookKey.hashCode(), seed)
                    return selected
                }
            }
            val prepare = PrepareChapterSpeechPlanUseCase(BuildSpeechPlanUseCase(f.room.cards, source),
                f.room.chapters, f.pipeline, f.catalog, f.soundscape, f.room.builds)
            suspend fun local(ch: Int, preload: Boolean) = (prepare(f.book.bookUrl, f.bookKey, f.sourceKey, ch,
                f.input(ch).paragraphs, useMultiSpeaker = false, readyOnly = preload) as PlanOutcome.Ready).items
            for (chapter in 0..1) for (preload in listOf(false, true)) {
                val items = local(chapter, preload)
                assertEquals(listOf("林砚说道：", "“你好。”"), items.map { it.segment.text })
                assertEquals(listOf(narrator, dialog), items.map { it.voice })
                assertEquals(listOf(narrator), items.last().fallbackVoices)
                assertTrue(items.all { it.segment.characterId == null && it.emotionTag.isEmpty() })
            }
            selected = null
            assertEquals(listOf(narrator, narrator), local(1, false).map { it.voice })
            assertNull(f.room.chapters.build(f.bookKey, f.sourceKey, 1))
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun multiSpeakerRequiresModelAndPreloadNeverStartsAnAnalysis() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val prepare = useCase(f)
            suspend fun run(preload: Boolean) = prepare(f.book.bookUrl, f.bookKey, f.sourceKey, 0, f.input().paragraphs,
                useMultiSpeaker = true, readyOnly = preload) as PlanOutcome.Blocked
            assertEquals(BlockReason.ANALYSIS_FAILED, run(true).reason)
            f.configureModels(s1 = false)
            assertEquals(BlockReason.NO_VERIFIED_MODEL, run(false).reason)
            assertTrue(f.requests.isEmpty())
            f.configureModels()
            f.status = { 401 }
            assertEquals(BlockReason.ANALYSIS_FAILED, run(false).reason)
            assertEquals(1, f.requests.size)
        }
    }
    @Test fun zipRestoredScriptRebuildsOnlyTheMissingVoiceWithoutReanalysisOrOverridingUserPool() = runBlocking {
        mockwebserver3.MockWebServer().use { server ->
            server.start()
            CardFirstIntegrationFixture().use { f ->
                val input = f.input()
                assertTrue(f.pipeline.ensureScript(input, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
                val id = f.room.cards.cards(f.bookKey).single().internalId
                val row = requireNotNull(f.room.cards.voice(id))
                f.room.cards.bindVoice(row.copy(voiceMode = "design_cloud", cloudVoiceId = "old-cloud",
                    designProviderId = "old-provider", locked = true, source = "user-design"))
                val out = java.io.ByteArrayOutputStream()
                assertEquals(1, f.maintenance.exportBooksZip(listOf(f.bookKey), out))
                val imported = f.maintenance.importBooksZip(out.toByteArray().inputStream())
                assertTrue(imported.second, imported.first)
                val reset = requireNotNull(f.room.cards.voice(id))
                assertEquals("pool", reset.voiceMode)
                assertFalse(reset.locked)
                assertEquals("", reset.cloudVoiceId)
                f.requests.clear()
                f.enableDesign(server.url("/v1").toString())
                val data = java.util.Base64.getEncoder().encodeToString(ByteArray(192).apply {
                    this[0] = -1; this[1] = 0xf3.toByte(); this[2] = 0x84.toByte()
                })
                server.enqueue(mockwebserver3.MockResponse.Builder()
                    .body("""{"choices":[{"message":{"audio":{"data":"$data"}}}]}""").build())
                val prepare = useCase(f)
                suspend fun play(preload: Boolean) = (prepare(f.book.bookUrl, f.bookKey, f.sourceKey, 0,
                    input.paragraphs, readyOnly = preload) as PlanOutcome.Ready).items
                for (preload in listOf(false, true)) {
                    val items = play(preload)
                    assertTrue(items.isNotEmpty())
                    assertTrue(items.all { it.voice?.engineType == ReadAloudVoice.ENGINE_AI_VOICE })
                    assertEquals(1, server.requestCount)
                }
                f.designs.usePool(f.bookKey, id, "男青年01", "pool-id")
                assertTrue(play(false).none { it.voice?.engineType == ReadAloudVoice.ENGINE_AI_VOICE })
                assertTrue(requireNotNull(f.room.cards.voice(id)).locked)
                assertEquals(1, server.requestCount)
                assertTrue(f.requests.isEmpty())
            }
        }
    }
}
