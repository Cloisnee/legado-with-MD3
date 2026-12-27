package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.help.readaloud.analysis.ReadAloudBuildCoordinator
import io.legado.app.support.CardFirstIntegrationFixture
import io.legado.app.help.book.BookHelp
import io.legado.app.constant.AppLog
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35])
class CardFirstCoordinatorRoomTest {
    private suspend fun waitBuild(f:CardFirstIntegrationFixture,chapter:Int,state:String) = withTimeout(20_000) {
        while(f.room.chapters.build(f.bookKey,f.sourceKey,chapter)?.state!=state) { yield();delay(10) }
    }
    @Test fun foreground123ThenBackground4Through13UsesNoBackgroundS3AndSlidingOnlyAdds14() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.cacheChapters(0..14)
            f.coordinator.startSession(f.book,0)
            waitBuild(f,12,"CARDS_READY")
            val first=f.requests.toList()
            assertEquals(listOf("stage1","stage3","stage1","stage3","stage1","stage3"),first.take(6).map { it.getString("model") })
            assertEquals(3,first.count { it.getString("model")=="stage3" })
            assertEquals(13,first.count { it.getString("model")=="stage1" })
            f.coordinator.onChapterChanged(f.book.bookUrl,1)
            waitBuild(f,13,"CARDS_READY")
            assertEquals(14,f.requests.count { it.getString("model")=="stage1" })
            assertEquals(4,f.requests.count { it.getString("model")=="stage3" })
            for(ch in 4..12) assertEquals("CARDS_READY",f.room.chapters.build(f.bookKey,f.sourceKey,ch)?.state)
        }
    }
    @Test fun cacheGapStopsBackgroundWithoutSkippingAheadOrDownloading() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.cacheChapters((0..6).toList()+8)
            f.db.bookChapterDao.insert(io.legado.app.data.entities.BookChapter(
                bookUrl=f.book.bookUrl, url="chapter-7", index=7, title="第8章",
            ))
            f.coordinator.startSession(f.book,0)
            waitBuild(f,2,"SCRIPT_READY")
            withTimeout(20_000) { f.coordinator.status.first { it.state==ReadAloudBuildCoordinator.BackgroundState.WAITING_CACHE } }
            assertEquals("CARDS_READY",f.room.chapters.build(f.bookKey,f.sourceKey,6)?.state)
            assertNull(f.room.chapters.build(f.bookKey,f.sourceKey,7));assertNull(f.room.chapters.build(f.bookKey,f.sourceKey,8))
            assertEquals(7,f.requests.count { it.getString("model")=="stage1" })
            val requestCount = f.requests.size
            val pending = f.coordinator.status.value.cachedPending
            delay(2_200)
            assertEquals(ReadAloudBuildCoordinator.BackgroundState.WAITING_CACHE, f.coordinator.status.value.state)
            assertEquals(pending, f.coordinator.status.value.cachedPending)
            assertEquals(requestCount, f.requests.size)
        }
    }
    @Test fun backgroundDistanceZeroThenTwoThenTenDoesNotDeletePublishedCards() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.cacheChapters(0..12);f.config.save(f.config.load().copy(backgroundAheadChapters=0))
            f.coordinator.startSession(f.book,0);waitBuild(f,2,"SCRIPT_READY")
            withTimeout(10_000) { f.coordinator.status.first { it.state==ReadAloudBuildCoordinator.BackgroundState.BUFFER_READY } }
            assertNull(f.room.chapters.build(f.bookKey,f.sourceKey,3))
            f.config.save(f.config.load().copy(backgroundAheadChapters=2));f.coordinator.wake();waitBuild(f,4,"CARDS_READY")
            f.config.save(f.config.load().copy(backgroundAheadChapters=10));f.coordinator.wake();waitBuild(f,12,"CARDS_READY")
            f.config.save(f.config.load().copy(backgroundAheadChapters=0));f.coordinator.wake()
            assertEquals("CARDS_READY",f.room.chapters.build(f.bookKey,f.sourceKey,12)?.state)
            assertEquals(13,f.requests.count { it.getString("model")=="stage1" })
        }
    }
    @Test fun currentReadyEventArrivesWhileNextPreloadIsStillBlocked() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.cacheChapters(0..2)
            val nextArrived=CountDownLatch(1);val release=CountDownLatch(1)
            f.response={ request ->
                if(request.getString("model")=="stage1" && f.user(request).getString("chapter").contains("2")) {
                    nextArrived.countDown();check(release.await(12,TimeUnit.SECONDS))
                }
                f.defaultResponse(request)
            }
            val ready=async(start=CoroutineStart.UNDISPATCHED) { withTimeout(15_000) { f.coordinator.events.first { it.chapterIndex==0 } } }
            f.coordinator.startSession(f.book,0)
            assertEquals(0,ready.await().chapterIndex)
            assertTrue(withContext(Dispatchers.IO) { nextArrived.await(8,TimeUnit.SECONDS) })
            assertEquals("SCRIPT_READY",f.room.chapters.build(f.bookKey,f.sourceKey,0)?.state)
            assertNotEquals("SCRIPT_READY",f.room.chapters.build(f.bookKey,f.sourceKey,1)?.state)
            release.countDown()
        }
    }
    @Test fun noS2ModelIsNeededForAllLocalSkipsAndStoppingPreventsFurtherRequests() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.cacheChapters(0..12);f.configureModels(s2=false)
            f.config.save(f.config.load().copy(backgroundAheadChapters=2))
            f.coordinator.startSession(f.book,0);waitBuild(f,4,"CARDS_READY")
            f.coordinator.stopSession().forEach { it.join() }
            val count=f.requests.size
            f.coordinator.wake();yield()
            assertEquals(count,f.requests.size);assertFalse(f.requests.any { it.getString("model")=="stage2" })
            assertNull(f.room.chapters.build(f.bookKey,f.sourceKey,5))
        }
    }
    @Test fun waitingForBackgroundModelsDoesNotPollOrOverwriteStatusAfterTwoSeconds() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.cacheChapters(0..3)
            f.config.save(f.config.load().copy(backgroundAheadChapters = 10))
            f.status = { request ->
                if (request.getString("model") == "stage1" &&
                    f.requests.count { it.getString("model") == "stage1" } > 3
                ) 503 else 200
            }
            f.coordinator.startSession(f.book, 0)
            waitBuild(f, 2, "SCRIPT_READY")
            withTimeout(15_000) {
                f.coordinator.status.first { it.state == ReadAloudBuildCoordinator.BackgroundState.WAITING_MODELS }
            }
            val before = f.requests.size
            delay(2_200)
            assertEquals(ReadAloudBuildCoordinator.BackgroundState.WAITING_MODELS, f.coordinator.status.value.state)
            assertEquals("后台失败请求不得因前台死轮询重复", before, f.requests.size)
            assertEquals(3, f.requests.count { it.getString("model") == "stage3" })
        }
    }

    @Test fun threeChapterBookAtAnchorsOneAndTwoFinishesWithoutFourthChapterPending() = runBlocking {
        for (anchor in 1..2) CardFirstIntegrationFixture().use { f ->
            f.book.totalChapterNum = 3
            f.db.bookDao.update(f.book)
            f.cacheChapters(0..2)
            f.config.save(f.config.load().copy(backgroundAheadChapters = 10))
            f.coordinator.startSession(f.book, anchor)
            withTimeout(20_000) {
                f.coordinator.status.first {
                    it.bookUrl == f.book.bookUrl && it.state == ReadAloudBuildCoordinator.BackgroundState.BUFFER_READY
                }
            }
            for (chapter in anchor..2) assertEquals("SCRIPT_READY", f.room.chapters.build(f.bookKey, f.sourceKey, chapter)?.state)
            assertEquals(0, f.coordinator.status.value.cachedPending)
            val requests = f.requests.size
            delay(2_100)
            assertEquals("书末之后不应继续探测虚构章节", requests, f.requests.size)
            assertEquals(0, f.coordinator.status.value.cachedPending)
            assertEquals(3 - anchor, f.requests.count { it.getString("model") == "stage1" })
        }
    }

    @Test fun repeatedResumeAndSameAnchorStartDoNotWakeOrEmitStatusJitter() = runBlocking {
        AppLog.clear()
        CardFirstIntegrationFixture().use { f ->
            f.cacheChapters(0..2)
            f.config.save(f.config.load().copy(backgroundAheadChapters=0))
            f.coordinator.startSession(f.book,0)
            waitBuild(f,2,"SCRIPT_READY")
            withTimeout(10_000) { f.coordinator.status.first { it.state==ReadAloudBuildCoordinator.BackgroundState.BUFFER_READY } }
            val count=f.requests.size
            val analysisLogs=AppLog.logs.filter { it.category==AppLog.Category.ANALYSIS }.map { it.message }
            f.coordinator.resumeBackground()
            f.coordinator.resumeBackground()
            f.coordinator.startSession(f.book,0)
            delay(500)
            assertEquals(count,f.requests.size)
            assertEquals(ReadAloudBuildCoordinator.BackgroundState.BUFFER_READY,f.coordinator.status.value.state)
            assertEquals(analysisLogs,AppLog.logs.filter { it.category==AppLog.Category.ANALYSIS }.map { it.message })
        }
    }

    @Test fun successfulBackgroundWindowLogsChineseReadyStageWithoutEnumTransitions() = runBlocking {
        AppLog.clear()
        CardFirstIntegrationFixture().use { f ->
            f.book.totalChapterNum = 4
            f.db.bookDao.update(f.book)
            f.cacheChapters(0..3)
            f.config.save(f.config.load().copy(backgroundAheadChapters=1))
            f.coordinator.startSession(f.book,0)
            waitBuild(f,2,"SCRIPT_READY")
            waitBuild(f,3,"CARDS_READY")
            withTimeout(10_000) {
                while (AppLog.logs.none { it.category==AppLog.Category.ANALYSIS &&
                    (it.message.contains("【后台预建】缓冲已就绪（已预建至 第4章，已达全书末章）") ||
                        it.message.contains("【朗读分析】当前窗口已就绪")) }) delay(10)
            }
            val logs=AppLog.logs.filter { it.category==AppLog.Category.ANALYSIS }.map { it.message }
            assertTrue(logs.any { it.contains("【朗读分析】管线启动：当前 第1章") })
            assertTrue(logs.any { it.contains("【后台预建】前台窗口就绪，开始预建 第4章（阶段1～2）") })
            assertTrue(logs.any { it.contains("【后台预建】缓冲已就绪（已预建至 第4章，已达全书末章）") })
            assertFalse(logs.any { it.contains("BUFFER_READY→RUNNING") || it.contains("RUNNING→BUFFER_READY") })
        }
    }

    @Test fun backgroundStartRangeUsesFirstPendingChapterAfterReadyOnes() = runBlocking {
        AppLog.clear()
        CardFirstIntegrationFixture().use { f ->
            f.book.totalChapterNum = 5
            f.db.bookDao.update(f.book)
            f.cacheChapters(0..4)
            f.config.save(f.config.load().copy(backgroundAheadChapters = 2))
            suspend fun canonicalInput(chapter: Int): ChapterCardInput {
                val text = requireNotNull(f.textProvider.load(f.book, chapter, allowDownload = false))
                return f.input(chapter).copy(
                    contentHash = text.contentHash,
                    paragraphs = text.paragraphs,
                    prevText = text.prevText,
                    nextText = text.nextText,
                    matchesContent = text.matchesContent,
                )
            }
            assertTrue(f.pipeline.ensureCards(canonicalInput(0), io.legado.app.help.readaloud.analysis.AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            assertTrue(f.pipeline.ensureCards(canonicalInput(3), io.legado.app.help.readaloud.analysis.AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            f.coordinator.startSession(f.book, 0)
            withTimeout(25_000) {
                while (AppLog.logs.none { it.category == AppLog.Category.ANALYSIS && it.message.contains("前台窗口就绪，开始预建") }) delay(10)
            }
            val line = AppLog.logs.last { it.category == AppLog.Category.ANALYSIS && it.message.contains("前台窗口就绪，开始预建") }.message
            assertTrue(line, line.contains("开始预建 第5章（阶段1～2）"))
            assertFalse(line, line.contains("开始预建 第4章"))
        }
    }

    @Test fun failedBackgroundPublicationSleepsAndLogsChineseStagesWithoutEnumTransitions() = runBlocking {
        AppLog.clear()
        CardFirstIntegrationFixture().use { f ->
            f.cacheChapters(0..3)
            f.config.save(f.config.load().copy(backgroundAheadChapters=1))
            for (n in 0..3) BookHelp.saveText(f.book, requireNotNull(f.db.bookChapterDao.getChapter(f.book.bookUrl, n)),
                if (n == 3) "旧卡甲自称本名就是旧卡乙。" else "旧卡甲和旧卡乙一起说道：“你好。”")
            val firstChapter = org.json.JSONObject().put("newCards", org.json.JSONArray(listOf("旧卡甲","旧卡乙").mapIndexed { i, name ->
                org.json.JSONObject(f.newCardResponse(name)).getJSONArray("newCards").getJSONObject(0).put("tempId", "临时编号_${i+1}")
            })).toString()
            f.response={ request -> if (request.getString("model") == "stage1") firstChapter else f.defaultResponse(request) }
            // Use exactly the cached source, offsets and content hash the coordinator will see.
            val body = requireNotNull(f.textProvider.load(f.book, 0, allowDownload = false))
            val input = f.input(0).copy(contentHash = body.contentHash, paragraphs = body.paragraphs,
                prevText = body.prevText, nextText = body.nextText, matchesContent = body.matchesContent)
            assertTrue(f.pipeline.ensureCards(input,
                io.legado.app.help.readaloud.analysis.AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            val (first, second) = f.room.cards.cards(f.bookKey).sortedBy { it.cardNumber }
            f.planA.setOverride(f.bookKey,first.internalId,"cannotMergeWith",second.cardId,deleted=false,locked=false)
            f.response={ request ->
                val chapter = f.user(request).optString("chapter")
                when {
                    request.getString("model") != "stage1" -> f.defaultResponse(request)
                    chapter.contains("第1章") -> firstChapter
                    chapter.contains("第4章") -> """{"revisions":[{"id":"${first.cardId}","appearanceEv":[{"kind":"出场","slices":[1],"reason":"旧卡甲在本章说话"}],"mergeInto":{"id":"${second.cardId}","reason":"自称本名就是旧卡乙","ev":[1]}}]}"""
                    else -> """{"revisions":[{"id":"${first.cardId}","appearanceEv":[{"kind":"出场","slices":[1],"reason":"旧卡甲在本章说话"}]},{"id":"${second.cardId}","appearanceEv":[{"kind":"出场","slices":[1],"reason":"旧卡乙在本章说话"}]}]}"""
                }
            }
            f.coordinator.startSession(f.book,0)
            withTimeout(25_000) {
                while(f.requests.none { it.getString("model")=="stage1" && f.user(it).optString("chapter").contains("第4章") }) delay(20)
            }
            withTimeout(10_000) {
                f.coordinator.status.first { it.state==ReadAloudBuildCoordinator.BackgroundState.RUNNING }
            }
            val count=f.requests.size
            delay(1_800)
            assertEquals("CardsOutcome.Failed 必须休眠等待明确唤醒",count,f.requests.size)
            assertTrue(f.db.characterCardDao.redirectsOfBook(f.bookKey).isEmpty())
            assertEquals(1, f.requests.count { it.getString("model")=="stage1" && f.user(it).optString("chapter").contains("第1章") })
            assertEquals(2, f.room.cards.cards(f.bookKey).size)
            val logs=AppLog.logs.filter { it.category==AppLog.Category.ANALYSIS }.map { it.message }
            assertTrue(logs.any { it=="【朗读分析】管线启动：当前 第1章（前台 3 章 / 后台预建 1 章）" })
            assertTrue(logs.any { it.contains("【后台预建】前台窗口就绪，开始预建 第4章（阶段1～2）") })
            assertFalse(logs.any { it.contains("BUFFER_READY→RUNNING") || it.contains("RUNNING→BUFFER_READY") })
        }
    }

    @Test fun changedChapterBodyHashForcesCoordinatorToReanalyzeReadyScript() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.cacheChapters(0..2)
            f.config.save(f.config.load().copy(backgroundAheadChapters = 0))
            f.coordinator.startSession(f.book, 0)
            waitBuild(f, 2, "SCRIPT_READY")
            withTimeout(15_000) {
                f.coordinator.status.first { it.state == ReadAloudBuildCoordinator.BackgroundState.BUFFER_READY }
            }
            val before = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, 0)).contentHash
            val chapter = requireNotNull(f.db.bookChapterDao.getChapter(f.book.bookUrl, 0))
            BookHelp.saveText(f.book, chapter, "林砚推门而入，窗边的灯忽然熄灭。")
            withTimeout(20_000) {
                while (f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.contentHash == before) delay(20)
            }
            waitBuild(f, 0, "SCRIPT_READY")
            assertEquals("SCRIPT_READY", f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.state)
            assertTrue(f.requests.count { it.getString("model") == "stage1" } > 3)
        }
    }

}
