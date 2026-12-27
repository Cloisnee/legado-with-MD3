package io.legado.app.help.readaloud.visual

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.repository.*
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ImageSynthSchedulerTest {
    private val png=java.util.Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    )
    private class TestClients(private val handler:suspend (AiProvider,ImageGenRequest)->Unit):ImageSynthClient {
        override suspend fun synthesize(provider:AiProvider,model:AiModelEntry,input:ImageGenRequest):ImageGenResult {
            handler(provider,input)
            return ImageGenResult(byteArrayOf(1),"image/png",1,"fixture")
        }
    }
    private suspend fun configure(repo:AiModelRepository,port:Int,concurrency:Int,ids:List<String> = listOf("img1","img2")) {
        val provider=AiProvider("img","image","http://127.0.0.1:$port/v1","key",kind="image",maxConcurrency=concurrency)
        val models=ids.mapIndexed { index,id->AiModelEntry(id,"img",id,"model-$id",enabled=true,testOk=true) }
        assertTrue(repo.save(AiModelsConfig(listOf(provider),models,AiStageAssignments(synthStoryboard=ids))))
    }
    private fun okServer():HttpServer=HttpServer.create(InetSocketAddress("127.0.0.1",0),0).apply {
        createContext("/") { ex -> val b="{}".toByteArray();ex.sendResponseHeaders(200,b.size.toLong());ex.responseBody.use{it.write(b)} }
        start()
    }

    @Test fun providerNeverExceedsConfiguredConcurrencyAndReachesIt()=runBlocking {
        val app=ApplicationProvider.getApplicationContext<Application>();app.injectAsAppCtx();val repo=AiModelRepository(app)
        val server=okServer();val cap=3
        try {
            configure(repo,server.address.port,cap,listOf("img1"))
            val active=AtomicInteger();val maximum=AtomicInteger();val firstThree=CountDownLatch(cap);val release=CountDownLatch(1)
            val scheduler=ImageSynthScheduler(repo,TestClients { _,_->
                val now=active.incrementAndGet();maximum.updateAndGet{maxOf(it,now)};firstThree.countDown()
                withContext(Dispatchers.IO){release.await(5,TimeUnit.SECONDS)}
                active.decrementAndGet()
            })
            repeat(8) { n -> scheduler.submit("book|1|$n","book",1,ImageTaskPriority.P2_CHAPTER,"synthStoryboard",ImageGenRequest("$n"),{_,_->}) }
            assertTrue(firstThree.await(3,TimeUnit.SECONDS))
            assertEquals(cap,maximum.get())
            release.countDown();withTimeout(4000){while(scheduler.queuedCount()!=0)delay(20)}
            scheduler.cancelBook("book");scheduler.close()
        } finally {server.stop(0)}
    }

    @Test fun fallbackUsesNextModelAndTaskKeysAreIdempotentAndManualJumpsQueue()=runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val one=AiProvider("p1","primary","http://127.0.0.1:${f.server.address.port}","key",kind="image",maxConcurrency=1)
            val two=one.copy(id="p2",name="backup")
            val m1=AiModelEntry("im1","p1","p1","one",enabled=true,testOk=true)
            val m2=AiModelEntry("im2","p2","p2","two",enabled=true,testOk=true)
            assertTrue(f.models.save(AiModelsConfig(listOf(one,two),listOf(m1,m2),AiStageAssignments(synthStoryboard=listOf("im1","im2")))))
            val calls=java.util.Collections.synchronizedList(mutableListOf<String>())
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val done = CompletableDeferred<Unit>()
            val scheduler = ImageSynthScheduler(f.models, TestClients { provider, _ ->
                calls += provider.id
                if (provider.id == "p1") {
                    entered.complete(Unit)
                    release.await()
                    throw ImageSynthException(AiModelTestCategory.RATE_LIMIT, 429)
                }
            })
            try {
                val key = "${f.bookKey}|1|dup"
                assertTrue(scheduler.submit(key, f.bookKey, 1, ImageTaskPriority.P2_CHAPTER, "synthStoryboard",
                    ImageGenRequest("normal"), { _, _ -> done.complete(Unit) }))
                // 去重仅针对在途任务。明确保持首请求未完成，重复提交后再放行 429 回退。
                withTimeout(3_000) { entered.await() }
                assertTrue(scheduler.submit(key, f.bookKey, 1, ImageTaskPriority.P2_CHAPTER, "synthStoryboard",
                    ImageGenRequest("duplicate"), { _, _ -> fail("duplicate callback") }))
                assertEquals(1, scheduler.taskCount(f.bookKey))
                release.complete(Unit)
                withTimeout(3_000) {
                    done.await()
                    while (scheduler.taskCount(f.bookKey) != 0) delay(10)
                }
                // 429 counts as one response attempt (R=2 by default), then falls back to the next model.
                assertEquals(listOf("p1", "p1", "p2"), calls)
            } finally {
                scheduler.close()
            }
        }
    }

    @Test fun manualPriorityPreemptsChapterAndUnconfiguredQueueMakesNoRequests()=runBlocking {
        CardFirstIntegrationFixture().use { f ->
            var requestCount=0
            val empty=ImageSynthScheduler(f.models,TestClients { _,_->requestCount++ })
            empty.submit("${f.bookKey}|1|none",f.bookKey,1,ImageTaskPriority.P2_CHAPTER,"synthStoryboard",ImageGenRequest("x"),{_,_->})
            delay(150)
            assertEquals(0,requestCount)
            empty.close()

            val provider=AiProvider("image","image","http://127.0.0.1:${f.server.address.port}","key",kind="image",maxConcurrency=1)
            val model=AiModelEntry("im","image","im","image",enabled=true,testOk=true)
            assertTrue(f.models.save(AiModelsConfig(listOf(provider),listOf(model),AiStageAssignments(synthStoryboard=listOf("im")))))
            val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val order=java.util.Collections.synchronizedList(mutableListOf<String>())
            val scheduler=ImageSynthScheduler(f.models,TestClients { _,req->
                order+=req.prompt
                if(req.prompt=="first") { entered.complete(Unit);release.await() }
            })
            scheduler.submit("${f.bookKey}|1|first",f.bookKey,1,ImageTaskPriority.P3_PRELOAD,"synthStoryboard",ImageGenRequest("first"),{_,_->})
            entered.await()
            scheduler.submit("${f.bookKey}|1|chapter",f.bookKey,1,ImageTaskPriority.P2_CHAPTER,"synthStoryboard",ImageGenRequest("chapter"),{_,_->})
            scheduler.submit("${f.bookKey}|1|manual",f.bookKey,1,ImageTaskPriority.P0_MANUAL,"synthStoryboard",ImageGenRequest("manual"),{_,_->})
            release.complete(Unit)
            withTimeout(3000){while(order.size<3)delay(10)}
            assertEquals(listOf("first","manual","chapter"),order)
            scheduler.cancelBook(f.bookKey);scheduler.close()
        }
    }

    @Test fun completionCallbackFailureMarksTaskFailedAndNotifiesListenersOnlyAfterSuccess()=runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val provider=AiProvider("image","image","http://127.0.0.1:${f.server.address.port}","key",kind="image")
            val model=AiModelEntry("im","image","im","image",enabled=true,testOk=true)
            assertTrue(f.models.save(AiModelsConfig(listOf(provider),listOf(model),AiStageAssignments(synthStoryboard=listOf("im")))))
            val scheduler=ImageSynthScheduler(f.models,TestClients { _,_-> })
            var failed=""
            var readyListenerCalls=0
            val observed=java.util.Collections.synchronizedList(mutableListOf<ImageTaskEvent>())
            val collector=launch(start=CoroutineStart.UNDISPATCHED){scheduler.events.collect{observed+=it}}
            val failedKey="${f.bookKey}|0|callback-fails"
            scheduler.submit(failedKey,f.bookKey,0,ImageTaskPriority.P2_CHAPTER,"synthStoryboard",ImageGenRequest("x"),{_,_->error("persist failed")},{failed=it})
            withTimeout(3000){while(failed.isBlank())delay(10)}
            assertTrue(failed.contains("保存生成结果失败"))
            assertFalse(observed.any{it.taskKey==failedKey&&it.state=="READY"})
            withTimeout(3_000) {
                while (observed.none { it.taskKey == failedKey && it.state == "FAILED" }) delay(10)
            }
            assertTrue(observed.any{it.taskKey==failedKey&&it.state=="FAILED"})

            val readyKey="${f.bookKey}|0|listener-race"
            scheduler.afterReady(readyKey){readyListenerCalls++}
            scheduler.submit(readyKey,f.bookKey,0,ImageTaskPriority.P2_CHAPTER,"synthStoryboard",ImageGenRequest("ok"),{_,_->})
            withTimeout(3000){while(readyListenerCalls==0)delay(10)}
            assertEquals(1,readyListenerCalls)
            collector.cancelAndJoin()
            scheduler.close()
        }
    }

    @Test fun startupFailureReleasesPermitAndEmitsOneFailureBeforeFollowingTaskRuns()=runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val provider=AiProvider("image","image","http://127.0.0.1:${f.server.address.port}","key",kind="image",maxConcurrency=1)
            val model=AiModelEntry("im","image","im","image",enabled=true,testOk=true)
            assertTrue(f.models.save(AiModelsConfig(listOf(provider),listOf(model),AiStageAssignments(synthStoryboard=listOf("im")))))
            val calls=java.util.Collections.synchronizedList(mutableListOf<String>())
            val scheduler=ImageSynthScheduler(f.models,TestClients { _,request->calls+=request.prompt })
            val observed=java.util.Collections.synchronizedList(mutableListOf<ImageTaskEvent>())
            val collector=launch(start=CoroutineStart.UNDISPATCHED){scheduler.events.collect{observed+=it}}
            val failed=CompletableDeferred<String>();val completed=CompletableDeferred<Unit>()
            val bad="${f.bookKey}|0|startup-fails"
            try {
                scheduler.submit(bad,f.bookKey,0,ImageTaskPriority.P2_CHAPTER,"synthStoryboard",ImageGenRequest("must-not-send"),
                    {_,_->fail("startup failure must prevent image request")},
                    {failed.complete(it)},{error("asset was replaced")})
                withTimeout(3_000){failed.await()}
                scheduler.submit("${f.bookKey}|0|following",f.bookKey,0,ImageTaskPriority.P2_CHAPTER,"synthStoryboard",ImageGenRequest("following"),
                    {_,_->completed.complete(Unit)})
                withTimeout(3_000){completed.await();while(observed.none{it.taskKey==bad&&it.state=="FAILED"})delay(10)}
                assertEquals(listOf("following"),calls)
                assertTrue(failed.await().contains("图像任务启动失败"))
                assertEquals(1,observed.count{it.taskKey==bad&&it.state=="FAILED"})
                assertFalse(observed.any{it.taskKey==bad&&it.state in setOf("RUNNING","READY")})
            } finally {
                collector.cancelAndJoin();scheduler.cancelBook(f.bookKey);scheduler.close()
            }
        }
    }

    @Test fun cancelBookWaitsForInFlightCallbacksToStop()=runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val provider=AiProvider("image","image","http://127.0.0.1:${f.server.address.port}","key",kind="image",maxConcurrency=1)
            val model=AiModelEntry("im","image","im","image",enabled=true,testOk=true)
            assertTrue(f.models.save(AiModelsConfig(listOf(provider),listOf(model),AiStageAssignments(synthStoryboard=listOf("im")))))
            val started=CompletableDeferred<Unit>();val blocked=CompletableDeferred<Unit>();var completed=false
            val scheduler=ImageSynthScheduler(f.models,TestClients { _,_->started.complete(Unit);blocked.await() })
            scheduler.submit("${f.bookKey}|1|cancel",f.bookKey,1,ImageTaskPriority.P2_CHAPTER,"synthStoryboard",ImageGenRequest("blocked"),{_,_->completed=true})
            started.await()
            scheduler.cancelBook(f.bookKey)
            assertFalse(completed)
            assertEquals(0,scheduler.queuedCount())
            scheduler.close()
        }
    }

    @Test fun finishedListenersReceiveFailureBeforeAndAfterTerminalButReadyListenersDoNot()=runBlocking {
        CardFirstIntegrationFixture().use { f ->
            configure(f.models,f.server.address.port,1)
            val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
            val scheduler=ImageSynthScheduler(f.models,TestClients { _,_->entered.complete(Unit);release.await();error("portrait failed") })
            val key="${f.bookKey}|0|portrait|failure-listener"
            val before=CompletableDeferred<Boolean>();val after=CompletableDeferred<Boolean>()
            val readyCalls=AtomicInteger()
            try {
                scheduler.afterFinished(key){before.complete(it)}
                scheduler.afterReady(key){readyCalls.incrementAndGet()}
                scheduler.submit(key,f.bookKey,0,ImageTaskPriority.P2_CHAPTER,"synthStoryboard",ImageGenRequest("failure"),{_,_->fail("must fail")})
                withTimeout(3_000){entered.await()};release.complete(Unit)
                assertFalse(withTimeout(3_000){before.await()})
                scheduler.afterFinished(key){after.complete(it)}
                assertFalse(withTimeout(3_000){after.await()})
                withTimeout(3_000){while(scheduler.taskCount(f.bookKey)>0)delay(10)}
                assertEquals(0,readyCalls.get())
            } finally {scheduler.close()}
        }
    }

    @Test fun oneTerminalLogCarriesWholeFallbackChainRouteAndActualReferenceCount() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            configure(f.models, f.server.address.port, 1)
            val scheduler = ImageSynthScheduler(f.models, ImageSynthClient { _, model, request ->
                if (model.id == "img1") error("first unavailable")
                val count = if (request.prompt == "edit") 2 else 0
                ImageGenResult(png, "image/png", 1, if (count == 2) "openai_edits" else "openai_gen", count,
                    referenceLimit = if (count == 2) "未知" else "0")
            })
            try {
                for (name in listOf("edit", "fallback")) {
                    val key = "book|3|log-r2-$name"
                    scheduler.submit(key, "book", 3, ImageTaskPriority.P0_MANUAL, "synthStoryboard",
                        ImageGenRequest(name, referenceImages = listOf(png, png)), { _, _ -> })
                    val entries = withTimeout(4000) {
                        io.legado.app.constant.AppLog.logsFlow.first { rows -> rows.any { key in it.message } }
                    }
                    val line = entries.single { key in it.message }.message
                    assertTrue(line, "image/model-img1（" in line && "→ image/model-img2（" in line &&
                        "最终模型 image/model-img2" in line)
                    if (name == "edit") assertTrue(line, "路由 openai_edits" in line &&
                        "requested=2/available=2/sent=2/cap=未知" in line && "跳过原因=无" in line && "服务端计数=未知" in line && "降级" !in line)
                    else assertTrue(line, "路由 openai_gen" in line &&
                        "requested=2/available=2/sent=0/cap=0" in line && "跳过原因=当前路由未采用参考图" in line && "/降级文生图" in line)
                }
            } finally { scheduler.close() }
        }
    }

    @Test fun longShotKeysStayDistinctAndBackupCanSendAllFiveImages() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            configure(f.models, f.server.address.port, 1)
            val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
            val scheduler = ImageSynthScheduler(f.models, ImageSynthClient { _, model, request ->
                calls += "${model.id}:${request.referenceImages.size}"
                if (model.id == "img1") error("first unavailable")
                ImageGenResult(png, "image/png", 1, "openai_edits", request.referenceImages.size, referenceLimit = "5")
            })
            try {
                for (n in 1..2) {
                    val key = "${f.bookKey}|0|shot|${"x".repeat(96)}-$n"
                    val label = "镜$n·行${2*n-1}-${2*n}"
                    assertTrue(scheduler.submit(key, f.bookKey, 0, ImageTaskPriority.P2_CHAPTER, "synthStoryboard",
                        ImageGenRequest("正文不可记录", referenceImages = List(5) { png }, taskLabel = label), { _, _ -> }))
                    val line = withTimeout(4_000) { io.legado.app.constant.AppLog.logsFlow
                        .first { entries -> entries.any { key in it.message } }.single { key in it.message }.message }
                    assertTrue(label in line); assertFalse("正文不可记录" in line)
                    assertTrue("requested=5/available=5/sent=5/cap=5" in line)
                    assertTrue("服务端计数=未知" in line); assertTrue("最终模型 image/model-img2" in line)
                }
                assertEquals(listOf("img1:5", "img2:5", "img1:5", "img2:5"), calls)
            } finally { scheduler.close() }
        }
    }

    @Test fun taskLogUsesResolvedChapterLabelBeforeOrdinal() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            configure(f.models, f.server.address.port, 1)
            val scheduler = ImageSynthScheduler(f.models, TestClients { _, _ -> })
            try {
                val key = "book|3|label-check"
                scheduler.submit(key, "book", 3, ImageTaskPriority.P2_CHAPTER, "synthStoryboard",
                    ImageGenRequest("空镜"), { _, _ -> }, chapterLabel = "第3章")
                val log = withTimeout(4000) {
                    io.legado.app.constant.AppLog.logsFlow.first { entries -> entries.any { key in it.message } }
                        .first { key in it.message }.message
                }
                assertTrue(log, log.startsWith("【视听·分镜·第3章】"))
                assertFalse(log.contains("第4章"))
            } finally { scheduler.close() }
        }
    }

    @Test fun uncertainCreationDoesNotInvokeBackupOrExposeUnexpectedExceptionText() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            configure(f.models, f.server.address.port, 1)
            val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
            val scheduler = ImageSynthScheduler(f.models, ImageSynthClient { _, model, request ->
                calls += model.id + ":" + request.taskKey
                if (request.prompt == "lost") throw io.legado.app.help.readaloud.analysis.UnconfirmedMediaTask()
                error("private-echo")
            })
            try {
                for (name in listOf("lost", "invalid")) {
                    val failed = CompletableDeferred<String>()
                    val key = "${f.bookKey}|1|$name"
                    assertTrue(scheduler.submit(key, f.bookKey, 1, ImageTaskPriority.P2_CHAPTER, "synthStoryboard",
                        ImageGenRequest(name), { _, _ -> fail("unexpected publication") }, { failed.complete(it) }))
                    val message = withTimeout(5_000) { failed.await() }
                    assertFalse("private-echo" in message)
                    assertEquals(name == "lost", "未确认" in message)
                    val expected = if (name == "lost") listOf("img1") else listOf("img1", "img2")
                    assertEquals(expected.map { "$it:$key" }, calls.toList()); calls.clear()
                }
            } finally { scheduler.close() }
        }
    }
}
