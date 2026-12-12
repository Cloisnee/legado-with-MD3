package io.legado.app.domain.usecase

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
        BuildSpeechPlanUseCase(f.room.cards, voices), f.room.chapters, f.pipeline, f.config, f.catalog, f.soundscape, f.room.builds,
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
                    """{"items":[{"para":1,"frag":1,"type":"sfx","tag":"脚步声","desc":"脚步"}]}"""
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
}
