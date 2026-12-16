package io.legado.app.help.readaloud.audio

import android.app.Application
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AudioPlanHotAttachTest {
    @Test fun deferredPlanCatchesUpAtLineTenWithoutReplayingSfx() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val missed = mutableListOf<String>()
            val engine = AudioLaneEngine(f.app, this, { false }) { _, name, _ -> missed.add(name) }
            val book = f.bookKey
            val url = f.book.bookUrl
            val music = AudioPlanItem(7, "bgm", theme = "古风", scene = "夜晚", mood = "紧张", speed = "中速", hold = 8)
            val plan = AudioPlan(scriptHash = "hash", directorRevision = 2,
                ambience = listOf(AudioPlanItem(1, "amb", "雨夜")), bgm = listOf(music),
                sfx = listOf(AudioPlanItem(5, "sfx", "旧铃"), AudioPlanItem(12, "sfx", "新铃")))
            try {
                engine.onChapterPlan(null)
                engine.onCue(9, AudioLaneEngine.CueInfo("。", para = 10))
                val receiver = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(5000) { AudioPlanStore.updates.first { it.matches(book, url, 0, "hash", 1) } }
                }
                assertFalse(AudioPlanStore.saveIfCurrent(book, url, 0, plan) { false })
                assertTrue(AudioPlanStore.save(book, url, 1, plan))
                assertTrue(AudioPlanStore.save(book, url, 0, plan.copy(scriptHash = "old")))
                assertTrue(AudioPlanStore.saveIfCurrent(book, url, 0, plan) { true })
                val event = receiver.await()
                assertEquals(plan, event.plan)
                assertEquals(0, event.chapterIndex)
                assertFalse(event.matches(book, url, 0, "hash", 2))
                assertFalse(event.matches(book, "other", 0, "hash", 0))
                assertFalse(event.matches("other", url, 0, "hash", 0))
                engine.onChapterPlan(event.plan, currentPara = 10)
                assertEquals(Triple("雨夜", AudioBgmPicker.queryOf(music), 5), engine.activeLanes())
                assertEquals("旧铃",engine.effectsAt(5).single().tag)
                assertFalse("旧铃" in missed)
                assertFalse("新铃" in missed)
                engine.onCue(10, AudioLaneEngine.CueInfo("空", para = 11))
                engine.onCue(11, AudioLaneEngine.CueInfo("空", para = 12))
                assertEquals(3, engine.activeLanes().third)
                assertTrue("新铃" in missed)
                assertFalse("旧铃" in missed)
                engine.onCue(4, AudioLaneEngine.CueInfo("回听", para = 5))
                assertTrue("旧铃" in missed)
                engine.onChapterPlan(plan, currentPara = 15)
                assertNull(engine.activeLanes().second)
            } finally {
                engine.release()
                AudioPlanStore.deleteBook(book)
            }
            Unit
        }
    }
}
