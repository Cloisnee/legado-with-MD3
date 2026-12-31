package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.data.repository.BookZipExportOptions
import io.legado.app.data.repository.ledger
import io.legado.app.data.repository.requireMatches
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PublicationIsolationTest {
    private val front = AiPriority.P0_CURRENT
    private val back = AiPriority.P3_BACKGROUND

    private suspend fun CardFirstIntegrationFixture.tenChapters() {
        for (i in 0..9) {
            if (i < 5) assertTrue(pipeline.ensureScript(input(i), front) is ScriptOutcome.Ready)
            else assertTrue(pipeline.ensureCards(input(i), back) is CardsOutcome.Ready)
        }
        val state = maintenance.snapshot(bookKey)
        assertEquals(10, state.chapterCards.size)
        assertEquals(5, state.builds.count { it.state == "SCRIPT_READY" })
        assertTrue(state.segments.isNotEmpty())
        state.checkRuntime()
    }

    private suspend fun CardFirstIntegrationFixture.share(i: Int): ChapterCardInput {
        val b = input(i).copy(sourceKey = "https://b.test/src", bookUrl = "https://b.test/url")
        identities.onSourceChanged(book.bookUrl, b.bookUrl, b.sourceKey)
        val n = requests.size
        assertTrue(pipeline.ensureScript(b, front) is ScriptOutcome.Ready)
        assertEquals(n, requests.size)
        val a = requireNotNull(room.chapters.build(bookKey, sourceKey, i)?.analysisId)
        assertEquals(a, room.chapters.build(bookKey, b.sourceKey, i)?.analysisId)
        return b
    }

    private fun CardFirstIntegrationFixture.many(n: Int): ChapterCardInput {
        val paragraphs = List(n) { CanonicalSpeechParagraph(it,"林砚第${it}句话。",it * 20) }
        assertEquals(n, ChapterSlicer.slice(paragraphs).size)
        return input().copy(paragraphs = paragraphs, contentHash = SpeechIdentity.chapterContentHash(paragraphs))
    }

    @Test fun cardsAloneNeverDemoteAPlayableChapterAndScriptAloneNeverBuildsCards() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(), front) is ScriptOutcome.Ready)
            assertTrue(f.pipeline.ensureCards(f.input(1), back) is CardsOutcome.Ready)
            val old = f.maintenance.snapshot(f.bookKey)
            val count = f.requests.size
            assertEquals(CardsOutcome.Failed("已有剧本，须完整重析"),
                f.pipeline.ensureCards(f.input().copy(rebuildCards = true), back))
            for (i in 1..2) assertEquals(ScriptOutcome.Failed("仅剧本模式要求本源同正文的剧本与名册"),
                f.pipeline.ensureScript(f.input(i).copy(rebuildScript = true), front))
            assertEquals(count, f.requests.size)
            old.ledger().requireMatches(f.maintenance.snapshot(f.bookKey).ledger())
        }
    }

    @Test fun failedRebuildIsInvisibleBeforeAndAfterS3() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.tenChapters()
            val enter = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val generation = f.room.chapters.invalidateInFlight(f.bookKey)
            val before = f.maintenance.snapshot(f.bookKey)
            f.status = { if (it.getString("model") == "stage3") {
                enter.countDown(); resume.await(20, TimeUnit.SECONDS); 401
            } else 200 }
            val task = async(Dispatchers.IO) {
                f.pipeline.ensureScript(f.input(2).copy(rebuildScript = true, rebuildCards = true, generation = generation),front)
            }
            val during = try {
                assertTrue(enter.await(20,TimeUnit.SECONDS))
                withTimeout(5000) { f.maintenance.snapshot(f.bookKey) }
            } finally { resume.countDown() }
            val result = task.await()
            assertTrue(result.toString(),result is ScriptOutcome.WaitingForModel)
            val after = f.maintenance.snapshot(f.bookKey)
            for (x in listOf(during,after)) {
                assertEquals(before.builds.sortedBy { it.chapterIndex },x.builds.sortedBy { it.chapterIndex })
                assertEquals(before.cards,x.cards)
                assertEquals(before.cardVersions.toSet(),x.cardVersions.toSet())
                assertEquals(before.cardChanges.toSet(),x.cardChanges.toSet())
                assertEquals(before.cardVoices,x.cardVoices)
                assertEquals(before.segments.toSet(),x.segments.toSet())
                assertEquals(before.directionPlans.toSet(),x.directionPlans.toSet())
                assertEquals(before.directionLines.toSet(),x.directionLines.toSet())
                assertEquals(before.slices.toSet(),x.slices.toSet())
                x.checkRuntime()
            }
        }
    }

    @Test fun twoBooksCannotReplaceEachOthers201Slices() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val a = f.many(201)
            val url = "https://second.test/b"
            val key = requireNotNull(f.identities.keyOf(url,a.sourceKey,a.generation))
            assertNotEquals(key,a.bookKey)
            val b = a.copy(bookUrl=url, bookKey=key)
            assertTrue(f.pipeline.ensureCards(a,back) is CardsOutcome.Ready)
            val dao = f.db.chapterCardDao
            val original = dao.slicesOfBook(a.bookKey)
            assertEquals(201,original.size)
            assertTrue(f.pipeline.ensureCards(b,back) is CardsOutcome.Ready)
            assertEquals(original.toSet(),dao.slicesOfBook(a.bookKey).toSet())
            val other = dao.slicesOfBook(key).sortedBy { it.sliceNo }
            assertEquals((1..201).toList(),other.map { it.sliceNo })
            assertEquals(a.paragraphs.map { it.text },other.map { it.text })
            assertTrue(other.none { it.analysisId == original.first().analysisId })
        }
    }

    @Test fun sharedPublicationSurvivesSourceScopedLightDelete() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(),front) is ScriptOutcome.Ready)
            val b = f.share(0)
            val original = f.maintenance.snapshot(f.bookKey)
            f.maintenance.deleteChapters(f.bookKey,b.sourceKey,listOf(0))
            val now = f.maintenance.snapshot(f.bookKey)
            assertEquals(original.builds.single { it.sourceKey == f.sourceKey }, now.builds.single { it.sourceKey == f.sourceKey })
            assertEquals("CARDS_READY",now.builds.single { it.sourceKey == b.sourceKey }.state)
            assertEquals(original.segments,now.segments)
            assertEquals(original.directionLines,now.directionLines)
            assertEquals(original.slices.toSet(),now.slices.toSet())
            now.checkRuntime()
        }
    }

    @Test fun aliasSnapshotsRoundTripAtEveryStep() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(),front) is ScriptOutcome.Ready)
            val id=f.room.cards.cards(f.bookKey).single().internalId
            for ((old,new) in listOf(null to "阿砚","阿砚" to "小砚","小砚" to null)) {
                f.room.cards.editAlias(f.bookKey,id,old,new)
                val snapshot = f.maintenance.snapshot(f.bookKey)
                snapshot.checkRuntime()
                val bytes = ByteArrayOutputStream()
                f.maintenance.exportBooksZip(listOf(f.bookKey),bytes)
                val preview = f.maintenance.previewBooksZip(bytes.toByteArray().inputStream())
                f.maintenance.cancelImportPreview(preview.token)
                assertEquals(snapshot,f.maintenance.snapshot(f.bookKey))
            }
        }
    }

    @Test fun missing91SegmentsAndTheirPlansAreNotAnEmptyScript() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.many(509),front) is ScriptOutcome.Ready)
            val good=f.maintenance.snapshot(f.bookKey)
            good.checkRuntime()
            assertEquals(509,good.segments.size)
            val kept=good.segments.take(418)
            val ids=kept.map { it.id }.toSet()
            val damaged=good.copy(segments=kept,directionLines=good.directionLines.filter { it.segmentId in ids })
            assertEquals(509,damaged.slices.count { it.analysisId == good.analyses.single().id })
            assertNotNull("509 → 418 passed preflight",damaged.validateForImport())
            assertEquals(good,f.maintenance.snapshot(f.bookKey))
        }
    }

    @Test fun sharedSourceMustEstimateAndWriteWithoutMutation() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.tenChapters()
            f.share(2)
            val state=f.maintenance.snapshot(f.bookKey)
            val keys=listOf(f.bookKey)
            f.maintenance.estimateExportSizeBytes(keys,BookZipExportOptions())
            val out=ByteArrayOutputStream()
            f.maintenance.exportBooksZip(keys,out)
            assertTrue(out.size()>0)
            assertEquals(state,f.maintenance.snapshot(f.bookKey))
        }
    }
}
