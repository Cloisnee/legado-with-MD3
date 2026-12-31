package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.v4.ChapterRerun
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.support.CardFirstIntegrationFixture
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ChapterBarrierRoomTest {
    private val front = AiPriority.P0_CURRENT
    private val back = AiPriority.P3_BACKGROUND

    @Test fun sparsePreviewStopsAtSecondScriptAndDoesNotChargeTheCardOnlyTail() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val indices = listOf(0,1,3,4,6)
            f.cacheChapters(indices)
            for (index in indices) {
                val text = requireNotNull(f.textProvider.load(f.book,index,false))
                val input = f.input(index).copy(contentHash=text.contentHash,paragraphs=text.paragraphs)
                if (index <= 3) assertTrue(f.pipeline.ensureScript(input,front) is ScriptOutcome.Ready)
                else assertTrue(f.pipeline.ensureCards(input,back) is CardsOutcome.Ready)
            }
            val book = f.bookKey
            val before = f.room.builds.builds(book,f.sourceKey)
            fun plan(extra: Boolean) = ChapterRerun.preview(f.book.bookUrl,book,f.sourceKey,before,listOf(4,1,4),true,extra)
            assertEquals(listOf(1,4),plan(false).parents.map { it.chapterIndex })
            val full = plan(true)
            assertEquals(listOf(1,3,4,6),full.parents.map { it.chapterIndex })
            assertEquals(1,full.addedScripts)
            assertEquals(2,full.added.size)
            assertFalse(ChapterRerun.preview(f.book.bookUrl,book,f.sourceKey,before,listOf(1),false,true).extend)
            val steps = mutableListOf<Pair<Int,Int>>()
            f.requests.clear()
            f.status = { req -> if (req.getString("model") == "stage3" && f.requests.count { it.getString("model") == "stage3" } == 2) 401 else 200 }
            val error = runCatching { f.coordinator.reanalyzeChapters(full) { ch, n -> steps += ch to n } }.exceptionOrNull()
            assertTrue(error.toString(),error is IllegalStateException)
            assertEquals(listOf(1 to 0,3 to 1),steps)
            assertEquals(listOf("stage1","stage3","stage1","stage3"), f.requests.map { it.getString("model") })
            for (row in before) {
                val now = requireNotNull(f.room.chapters.build(book,f.sourceKey,row.chapterIndex))
                assertEquals(row.chapterIndex == 1,now.publicationId != row.publicationId)
                if (row.chapterIndex != 1) {
                    assertEquals(row.analysisId,now.analysisId)
                    assertEquals(row.cardBuildId,now.cardBuildId)
                }
            }
            assertEquals("预览已变化，请重新确认", runCatching { f.coordinator.reanalyzeChapters(full) }.exceptionOrNull()?.message)
            assertEquals(4,f.requests.size)
            f.maintenance.snapshot(book).checkRuntime()
        }
    }

    @Test fun cancellingEitherStagePreservesThePublicationAndReleasesTheBookOwner() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val input = f.input(2)
            assertTrue(f.pipeline.ensureScript(input,front) is ScriptOutcome.Ready)
            val before = f.maintenance.snapshot(f.bookKey)
            val request = input.copy(rebuildCards=true,rebuildScript=true)
            for (stage in listOf("stage1","stage3")) {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                f.status = { req ->
                    if (req.getString("model") == stage) {
                        entered.countDown()
                        release.await(15,TimeUnit.SECONDS)
                    }
                    200
                }
                val task = async(Dispatchers.IO) { f.pipeline.ensureScript(request,front) }
                try {
                    assertTrue(entered.await(10,TimeUnit.SECONDS))
                    val waiter = async(Dispatchers.IO) { f.pipeline.ensureCards(input,back) }
                    before.ledger().requireMatches(f.maintenance.snapshot(f.bookKey).ledger())
                    val archive = ByteArrayOutputStream()
                    assertEquals(1,f.maintenance.exportBooksZip(listOf(f.bookKey),archive))
                    assertTrue(archive.size()>0)
                    assertFalse(waiter.isCompleted)
                    task.cancel()
                    release.countDown()
                    withTimeout(10000) { task.join(); assertTrue(waiter.await() is CardsOutcome.Ready) }
                    assertTrue(task.isCancelled)
                } finally { release.countDown() }
                before.ledger().requireMatches(f.maintenance.snapshot(f.bookKey).ledger())
            }
        }
    }

    @Test fun publicationWriteFailuresLeaveNoCardHalfLinkOrNewPerformance() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val input = f.input(0,"林砚与秦音一同出现。")
            assertTrue(f.pipeline.ensureScript(input,front) is ScriptOutcome.Ready)
            val book = f.bookKey
            val before = f.maintenance.snapshot(book)
            val sample = JSONObject(requireNotNull(javaClass.getResourceAsStream("/task25/disguise.json")).bufferedReader().use { it.readText() })
            val scene = sample.getJSONArray("cases").getJSONObject(0).getJSONObject("s1").toString()
            val body = sample.getJSONArray("chapter")
            val paragraphs = List(2) { io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph(it,body.getString(it),it*80) }
            val candidate = input.copy(rebuildCards=true,rebuildScript=true,paragraphs=paragraphs,
                contentHash=io.legado.app.domain.model.readaloud.SpeechIdentity.chapterContentHash(paragraphs))
            f.response = { if (it.getString("model") == "stage1") scene else f.defaultResponse(it) }
            val db = f.db.openHelper.writableDatabase
            for (table in listOf("ra_card_version","ra_card_link","ra_direction_line","ra_chapter_build")) {
                val guard = if (table == "ra_chapter_build") " WHEN NEW.state='SCRIPT_READY'" else ""
                db.execSQL("CREATE TRIGGER reject_test BEFORE INSERT ON $table$guard BEGIN SELECT RAISE(ABORT,'break_$table'); END")
                val error = try { runCatching { f.pipeline.ensureScript(candidate,front) }.exceptionOrNull() }
                    finally { db.execSQL("DROP TRIGGER reject_test") }
                assertTrue("$table $error",error?.message.orEmpty().contains("break_$table"))
                before.ledger().requireMatches(f.maintenance.snapshot(book).ledger())
            }
            assertTrue(f.pipeline.ensureScript(candidate,front) is ScriptOutcome.Ready)
            val after = f.maintenance.snapshot(book)
            assertEquals(1,after.cardLinks.size)
            assertEquals(2,after.cardVersions.count { it.isCurrent })
            assertNotEquals(before.builds.single().publicationId,after.builds.single().publicationId)
        }
    }

    @Test fun identicalRebuildDoesNotFlagLaterChapterOrStealAnotherSpeakersVoice() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            fun answer(names: List<String>) = JSONObject().put("newCards",JSONArray(names.mapIndexed { n, name ->
                JSONObject(f.newCardResponse(name)).getJSONArray("newCards").getJSONObject(0).put("tempId","临时编号_${n+1}")
            })).toString()
            val names = listOf("沈雪舟","方砚宁")
            val input = f.input(0,"沈雪舟和方砚宁一同出现。")
            f.response = { if (it.getString("model")=="stage1") answer(names) else f.defaultResponse(it) }
            assertTrue(f.pipeline.ensureScript(input,front) is ScriptOutcome.Ready)
            val saved = f.room.cards.cards(f.bookKey).associate { it.displayName to it.internalId }
            for ((name,id) in saved) RaCharacterRepository(f.room.cards).setDefaultVoice(id,"锁定-$name","entry-$name")
            f.response = { f.defaultResponse(it) }
            assertTrue(f.pipeline.ensureCards(f.input(1),back) is CardsOutcome.Ready)
            val old = f.maintenance.snapshot(f.bookKey)
            f.response = { if (it.getString("model")=="stage1") answer(names.reversed()) else f.defaultResponse(it) }
            val result = f.pipeline.ensureScript(input.copy(rebuildCards=true,rebuildScript=true),front)
            assertTrue(result.toString(),result is ScriptOutcome.Ready)
            val now = f.maintenance.snapshot(f.bookKey)
            assertEquals(saved,now.cards.associate { it.displayName to it.internalId })
            assertEquals(old.cardVoices.toSet(),now.cardVoices.toSet())
            assertEquals(old.builds.single { it.chapterIndex==1 },now.builds.single { it.chapterIndex==1 })
            now.checkRuntime()
        }
    }
}
