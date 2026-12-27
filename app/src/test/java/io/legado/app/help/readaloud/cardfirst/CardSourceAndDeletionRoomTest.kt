package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.data.repository.WordLibraryRepository
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiTaskKind
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real HTTP boundaries: source identity and every late publication after deleting book assets. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class CardSourceAndDeletionRoomTest {
    @Test fun sameBodyAcrossSourcesReusesIdsAndScriptButDifferentBodyRequiresNewAnalysis() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val original = f.input()
            assertTrue(f.pipeline.ensureScript(original, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val cardId = f.room.cards.cards(f.bookKey).single().internalId
            val analysis = f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.analysisId
            val count = f.requests.size
            val source2 = original.copy(sourceKey = "https://second.test/source")
            assertTrue(f.pipeline.ensureScript(source2, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            assertEquals(count, f.requests.size)
            assertEquals(analysis, f.room.chapters.build(f.bookKey, source2.sourceKey, 0)?.analysisId)
            assertEquals(listOf(cardId), f.room.cards.cards(f.bookKey).map { it.internalId })
            val different = f.input(text = "完全不同的正文。").copy(sourceKey = "https://third.test/source")
            f.response = { request -> if (request.getString("model") == "stage1")
                """{"newCards":[],"revisions":[]}""" else f.defaultResponse(request) }
            assertTrue(f.pipeline.ensureScript(different, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            assertTrue(f.requests.size > count)
            assertNotEquals(analysis, f.room.chapters.build(f.bookKey, different.sourceKey, 0)?.analysisId)
            assertEquals(listOf(cardId), f.room.cards.cards(f.bookKey).map { it.internalId })
        }
    }

    @Test fun s3UsesItsRosterBuildEvenWhenAnotherSnapshotAtSameChapterBecomesCurrent() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val input = f.input()
            assertTrue(f.pipeline.ensureCards(input, AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            val original = f.db.characterCardDao.versionsOfBook(f.bookKey).single()
            val document = f.room.cards.decode(original.cardDocumentJson)!!
            f.db.characterCardDao.retireVersionsAt(f.bookKey, 0)
            f.db.characterCardDao.upsertVersion(original.copy(id = "different-source-version", cardBuildId = "different-build",
                displayName = "其他源未来名", cardDocumentJson = f.room.cards.encode(document.copy(base = document.base.copy(
                    name = document.base.name.copy(value = "其他源未来名")))), isCurrent = true))
            assertTrue(f.pipeline.ensureScript(input, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val payload = f.user(f.requests.last { it.getString("model") == "stage3" })
            assertEquals("林砚", payload.getJSONArray("cards").getJSONObject(0).getString("name"))
        }
    }

    @Test fun differentSourceOrContentCannotJoinAnotherOwnersWork() = runBlocking {
        val owners = CardBuildOwners()
        val firstKey = CardBuildOwners.Key("book", "source-a", 0, "hash-a", 0)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            owners.cards(firstKey, false) { entered.complete(Unit); release.await(); CardsOutcome.Failed("first") }
        }
        entered.await()
        val different = async(start = CoroutineStart.UNDISPATCHED) {
            owners.cards(firstKey.copy(sourceKey = "source-b", hash = "hash-b"), true) { CardsOutcome.Failed("different") }
        }
        assertFalse(different.isCompleted)
        release.complete(Unit)
        assertEquals(CardsOutcome.Failed("first"), first.await())
        assertEquals(CardsOutcome.Failed("different"), different.await())
    }

    @Test fun s2AndS3ResponsesAfterBookDeletionCannotRestoreAnyRowsOrAudioDirectory() = runBlocking {
        for (stage in listOf("stage2", "stage3")) CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureCards(f.input(), AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            val input = if (stage == "stage2") f.input(1, "可能改名的另一称呼从门口走来。") else f.input()
            if (stage == "stage2") f.config.save(f.config.load().copy(coreHistoryChapters = 0))
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.response = { request ->
                if (request.getString("model") == stage) {
                    arrived.countDown()
                    check(release.await(12, TimeUnit.SECONDS))
                }
                if (stage == "stage2" && request.getString("model") == "stage1") f.newCardResponse("另一称呼", true)
                else f.defaultResponse(request)
            }
            val task = async(Dispatchers.IO) {
                if (stage == "stage2") f.pipeline.ensureCards(input, AiPriority.P0_CURRENT)
                else f.pipeline.ensureScript(input, AiPriority.P0_CURRENT)
            }
            assertTrue(stage, withContext(Dispatchers.IO) { arrived.await(8, TimeUnit.SECONDS) })
            try { assertTrue(f.maintenance.deleteBook(f.bookKey, "删除竞态")) } finally { release.countDown() }
            val result = withTimeout(15_000) { task.await() }
            assertTrue("$stage: $result", result == CardsOutcome.Stale || result == ScriptOutcome.Stale)
            assertTrue(f.room.cards.allCards(f.bookKey).isEmpty())
            assertTrue(f.room.chapters.chapterCardsOfBook(f.bookKey).isEmpty())
            assertTrue(f.db.raBuildDao.allAnalysesOf(f.bookKey).isEmpty())
            assertTrue(f.db.raDirectionDao.plansOfBook(f.bookKey).isEmpty())
            assertFalse(File(f.base, "data/books/${f.bookKey}").exists())
        }
    }

    @Test fun directorLateResponseAfterBookDeletionCannotRestorePlanOrFile() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val input = f.input()
            assertTrue(f.pipeline.ensureScript(input, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val config = f.models.load()
            f.models.save(config.copy(
                models = config.models + AiModelEntry("director", "fixture", "director", "director", requestAttempts = 1, validateRetries = 0, timeoutMs = 10_000),
                stages = config.stages.copy(audioDirector = listOf("director")),
            ))
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.response = { request ->
                if (request.getString("model") == "director") {
                    arrived.countDown()
                    check(release.await(12, TimeUnit.SECONDS))
                    f.visualResponse(request)
                } else f.defaultResponse(request)
            }
            val analysisId = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.analysisId)
            val segments = f.room.chapters.scripts(analysisId)
            f.soundscape.schedule(f.book.bookUrl, f.bookKey, f.sourceKey, 0,
                input.contentHash, analysisId, segments, input.generation,
                AiSchedulerContext(AiTaskKind.DIRECTOR, AiPriority.P4_DIRECTOR, f.bookKey, listOf(0), preemptible = true))
            assertTrue(withContext(Dispatchers.IO) { arrived.await(8, TimeUnit.SECONDS) })
            val jobsField = f.soundscape.javaClass.getDeclaredField("deferredJobs").apply { isAccessible = true }
            val entry = (jobsField.get(f.soundscape) as Map<*, *>).values.single()!!
            val jobField = entry.javaClass.getDeclaredField("job").apply { isAccessible = true }
            val directorJob = jobField.get(entry) as Job
            try { assertTrue(f.maintenance.deleteBook(f.bookKey, "导演删除")) } finally { release.countDown() }
            withTimeout(10_000) { directorJob.join() }
            assertTrue(directorJob.isCancelled)
            assertTrue(f.db.raDirectionDao.plansOfBook(f.bookKey).isEmpty())
            assertFalse(File(f.base, "data/books/${f.bookKey}").exists())
        }
    }
    @Test fun customBareWordIsMatchedAfterChapterAndLetterSuffixNormalization() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertEquals(1, f.wordLibrary.append(WordLibraryRepository.BARE_WORDS_FILE, listOf("巡夜人")))
            assertTrue(f.wordLibrary.isGeneric("巡夜人【第一章】"))
            assertTrue(f.wordLibrary.isGeneric("巡夜人B【第2章】"))
            listOf("路人A", "员工B", "保安C【第一章】").forEach {
                assertTrue("$it must be a modern generic name", f.wordLibrary.isGeneric(it))
            }
            assertFalse(f.wordLibrary.isGeneric("林砚A"))
            assertFalse(f.wordLibrary.isGeneric("小A"))
        }
    }

    @Test fun customBareWordSkipsDetailFreePasserbyButDoesNotFilterS1ExistingOfficialId() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val bare = "巡夜人"
            assertEquals(1, f.wordLibrary.append(WordLibraryRepository.BARE_WORDS_FILE, listOf(bare)))
            assertTrue(f.genericClassifier.isGeneric(bare))
            val passerby = f.newCardResponse(bare).replace("\"value\":\"核心\"", "\"value\":\"路人\"")
            val parsed = CardExtractionContract.decode(passerby, 1, emptyList()).extraction.newCards.single()
            assertTrue(CandidateRetriever.shouldSkip(parsed, f.genericClassifier))
            val builtinOnly = object : io.legado.app.domain.gateway.GenericNameClassifier {
                override suspend fun isGeneric(name: String) = CardTextUtils.isGeneric(name)
            }
            assertFalse(CandidateRetriever.shouldSkip(parsed, builtinOnly))

            val existing = f.room.cards.createCard(f.bookKey, bare, "核心", "男", "青年", 0, emptyList())
            f.witnessed(0, existing)
            val next = f.input(1, "巡夜人走进门来。")
            f.response = { """{"revisions":[{"id":"${existing.cardId}","appearanceEv":[{"kind":"出场","slices":[1],"reason":"巡夜人走进门来"}]}]}""" }
            val result = f.pipeline.ensureCards(next, AiPriority.P3_BACKGROUND)
            assertTrue(result.toString(), result is CardsOutcome.Ready)
            assertEquals(existing.cardId, f.user(f.requests.single()).getJSONArray("historyCards").getJSONObject(0).getString("id"))
            val roster = requireNotNull(f.room.chapters.chapterCards(f.bookKey, f.sourceKey, 1, next.contentHash))
            assertEquals(listOf(existing.internalId), JSONArray(roster.cardIdsJson).let { a -> (0 until a.length()).map { a.getString(it) } })
            assertEquals(existing.internalId, f.room.cards.cardByOfficialId(f.bookKey, "正式编号_1")?.internalId)
        }
    }

}
