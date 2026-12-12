package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.help.readaloud.analysis.ReadAloudBuildCoordinator
import io.legado.app.support.CardFirstIntegrationFixture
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
            f.coordinator.startSession(f.book,0)
            withTimeout(20_000) { f.coordinator.status.first { it.state==ReadAloudBuildCoordinator.BackgroundState.WAITING_CACHE } }
            assertEquals("CARDS_READY",f.room.chapters.build(f.bookKey,f.sourceKey,6)?.state)
            assertNull(f.room.chapters.build(f.bookKey,f.sourceKey,7));assertNull(f.room.chapters.build(f.bookKey,f.sourceKey,8))
            assertEquals(7,f.requests.count { it.getString("model")=="stage1" })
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
}
