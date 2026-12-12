package io.legado.app.help.readaloud.analysis

import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiProvider
import io.legado.app.help.readaloud.cardfirst.CardBuildOwners
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class AiRequestSchedulerTest {

    private fun ref(maxConcurrency: Int): AiSpeechClient.ModelRef {
        val provider = AiProvider(
            id = "p_test",
            name = "test",
            baseUrl = "http://127.0.0.1",
            apiKey = "k",
            maxConcurrency = maxConcurrency,
        )
        return AiSpeechClient.ModelRef(
            AiModelEntry(id = "m1", providerId = provider.id, name = "m", modelId = "m"),
            provider,
        )
    }

    private fun ctx(
        priority: AiPriority,
        preemptible: Boolean = false,
    ) = AiSchedulerContext(
        kind = AiTaskKind.STAGE2,
        priority = priority,
        bookKey = "bk",
        chapters = listOf(0),
        preemptible = preemptible,
    )

    @Test
    fun `provider concurrency is respected`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val current = AtomicInteger()
        val max = AtomicInteger()
        val tasks = (1..4).map {
            launch {
                scheduler.withPermit(ref(2), ctx(AiPriority.P3_BACKGROUND, preemptible = true)) {
                    val now = current.incrementAndGet()
                    max.updateAndGet { old -> maxOf(old, now) }
                    delay(60)
                    current.decrementAndGet()
                }
            }
        }
        tasks.forEach { it.join() }
        assertTrue(max.get() <= 2)
    }

    @Test
    fun `foreground preempts running background`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val bgStarted = CompletableDeferred<Unit>()
        val bg = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND, preemptible = true)) {
                bgStarted.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(1_000) { bgStarted.await() }
        var foregroundRan = false
        withTimeout(2_000) {
            scheduler.withPermit(ref(1), ctx(AiPriority.P0_CURRENT)) {
                foregroundRan = true
            }
        }
        assertTrue(foregroundRan)
        withTimeout(1_000) { bg.join() }
        assertTrue(bg.isCancelled)
    }

    @Test
    fun `higher priority waiter runs first`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val gate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val blocker = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND)) {
                gate.await()
            }
        }
        delay(50)
        val low = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P4_DIRECTOR)) { order.add("low") }
        }
        delay(50)
        val high = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P0_CURRENT)) { order.add("high") }
        }
        delay(50)
        gate.complete(Unit)
        blocker.join()
        high.join()
        low.join()
        assertEquals(listOf("high", "low"), order)
    }

    @Test
    fun `cancelled waiter does not run`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val gate = CompletableDeferred<Unit>()
        val blocker = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND)) { gate.await() }
        }
        delay(50)
        val ran = AtomicInteger()
        val waiter: Job = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND)) { ran.incrementAndGet() }
        }
        delay(50)
        waiter.cancel()
        gate.complete(Unit)
        blocker.join()
        waiter.join()
        delay(50)
        assertEquals(0, ran.get())
    }

    @Test
    fun `429 pauses provider lane`() = runBlocking {
        val scheduler = AiRequestScheduler()
        scheduler.reportRateLimited("p_test", 1)
        val started = AtomicInteger()
        val job = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND)) {
                started.incrementAndGet()
            }
        }
        delay(200)
        assertEquals(0, started.get())
        job.cancel()
        job.join()
    }

    @Test
    fun `permit is released after cancellation`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val started = CompletableDeferred<Unit>()
        val first = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND, preemptible = true)) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(1_000) { started.await() }
        first.cancel()
        first.join()
        var secondRan = false
        withTimeout(1_000) {
            scheduler.withPermit(ref(1), ctx(AiPriority.P0_CURRENT)) { secondRan = true }
        }
        assertTrue(secondRan)
        assertFalse(first.isActive)
    }
    @Test
    fun `new low priority request cannot barge ahead of queued current chapter`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val gate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val first = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND)) { gate.await() }
            scheduler.withPermit(ref(1), ctx(AiPriority.P4_DIRECTOR)) { order.add("P4") }
        }
        val current = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            scheduler.withPermit(ref(1), ctx(AiPriority.P0_CURRENT)) { order.add("P0") }
        }
        gate.complete(Unit)
        withTimeout(1_000) { first.join(); current.join() }
        assertEquals(listOf("P0", "P4"), order)
    }

    @Test
    fun `different providers have independent permits`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val started = CompletableDeferred<Unit>()
        val first = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND)) {
                started.complete(Unit); awaitCancellation()
            }
        }
        started.await()
        val other = ref(1).let { it.copy(provider = it.provider.copy(id = "other")) }
        withTimeout(500) { scheduler.withPermit(other, ctx(AiPriority.P3_BACKGROUND)) { } }
        first.cancel(); first.join()
    }

    @Test
    fun `foreground joining queued owner promotes it without cancellation`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val gate = CompletableDeferred<Unit>()
        val holderStarted = CompletableDeferred<Unit>()
        val ownerStarted = CompletableDeferred<Unit>()
        val holder = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND)) {
                holderStarted.complete(Unit)
                gate.await()
            }
        }
        holderStarted.await()
        val control = AiRequestControl()
        val queued = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND, true).copy(control = control)) {
                ownerStarted.complete(Unit)
            }
        }
        assertFalse(ownerStarted.isCompleted)
        control.foreground()
        assertTrue(queued.isActive)
        assertTrue(control.protected)
        gate.complete(Unit)
        withTimeout(1_000) { ownerStarted.await(); queued.join(); holder.join() }
        assertFalse(queued.isCancelled)
        control.leaveForeground()
        assertFalse(control.protected)
    }

    @Test
    fun `promoted running batch keeps next phase foreground and protected`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val control = AiRequestControl()
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val context = ctx(AiPriority.P3_BACKGROUND, true).copy(control = control)
        val batch = launch {
            scheduler.withPermit(ref(1), context) { started.complete(Unit); gate.await() }
            scheduler.withPermit(ref(1), context.copy(kind = AiTaskKind.STAGE2)) { }
        }
        started.await()
        control.foreground()
        gate.complete(Unit)
        withTimeout(1_000) { batch.join() }
        assertFalse(batch.isCancelled)
        assertTrue(control.protected)
        assertEquals(AiPriority.P0_CURRENT, context.effectivePriority)
    }

    @Test
    fun `last foreground claim releases a protected stream to an already queued jump`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val owners = CardBuildOwners()
        val key = CardBuildOwners.Key("bk", "src", 0, "hash", 1)
        val started = CompletableDeferred<AiRequestControl>()
        val entered = CompletableDeferred<Unit>()
        val active = AtomicInteger()
        var ownerContext: AiSchedulerContext? = null
        val background = launch {
            owners.cards(key, foreground = false) { control ->
                val context = ctx(AiPriority.P3_BACKGROUND, true).copy(control = control)
                ownerContext = context
                scheduler.withPermit(ref(1), context) {
                    active.incrementAndGet()
                    started.complete(control)
                    try { awaitCancellation() } finally { active.decrementAndGet() }
                }
            }
        }
        val control = withTimeout(1_000) { started.await() }
        val first = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            owners.cards(key, foreground = true) { error("must join the existing owner") }
        }
        val second = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            owners.cards(key, foreground = true) { error("must join the existing owner") }
        }
        val jump = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            scheduler.withPermit(ref(1), ctx(AiPriority.P0_CURRENT).copy(chapters = listOf(8))) {
                assertEquals(0, active.get())
                entered.complete(Unit)
            }
        }
        try {
            assertTrue(control.protected)
            assertFalse(entered.isCompleted)
            second.cancelAndJoin()
            assertTrue(control.protected)
            assertEquals(AiPriority.P0_CURRENT, ownerContext?.effectivePriority)
            assertTrue(background.isActive)
            assertFalse(entered.isCompleted)
            first.cancelAndJoin()
            withTimeout(2_000) { entered.await(); jump.join(); background.join() }
            assertFalse(control.protected)
            assertEquals(AiPriority.P3_BACKGROUND, ownerContext?.effectivePriority)
            assertTrue(background.isCancelled)
        } finally {
            first.cancelAndJoin();second.cancelAndJoin();jump.cancelAndJoin();background.cancelAndJoin()
        }
    }

    @Test
    fun `same provider foreground joins protected owner and waits for its permit`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val control = AiRequestControl()
        val reference = ref(1)
        val running = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val enteredForeground = CompletableDeferred<Unit>()
        val inNetwork = AtomicInteger()
        val background = launch {
            scheduler.withPermit(reference, ctx(AiPriority.P3_BACKGROUND, true).copy(control = control)) {
                inNetwork.incrementAndGet()
                running.complete(Unit)
                try { release.await() } finally { inNetwork.decrementAndGet() }
            }
        }
        withTimeout(1_000) { running.await() }
        control.foreground()
        val foreground = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            scheduler.withPermit(reference, ctx(AiPriority.P0_CURRENT).copy(control = control, kind = AiTaskKind.STAGE3)) {
                assertEquals(0, inNetwork.get())
                enteredForeground.complete(Unit)
            }
        }
        assertTrue(background.isActive)
        assertFalse(enteredForeground.isCompleted)
        release.complete(Unit)
        withTimeout(1_000) { enteredForeground.await(); foreground.join(); background.join() }
        assertFalse(background.isCancelled)
        control.leaveForeground()
        assertFalse(control.protected)
    }

    @Test
    fun `foreground director does not cancel protected owner sharing provider lane`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val control = AiRequestControl()
        val reference = ref(1)
        val running = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val enteredDirector = CompletableDeferred<Unit>()
        val network = AtomicInteger()
        val background = launch {
            scheduler.withPermit(reference, ctx(AiPriority.P3_BACKGROUND, true).copy(
                control = control, sourceKey = "src",
            )) {
                network.incrementAndGet()
                running.complete(Unit)
                try { release.await() } finally { network.decrementAndGet() }
            }
        }
        withTimeout(1_000) { running.await() }
        control.foreground()
        val director = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            scheduler.withPermit(reference, ctx(AiPriority.P0_CURRENT).copy(
                kind = AiTaskKind.DIRECTOR, sourceKey = "src", control = control,
            )) {
                assertEquals(0, network.get())
                enteredDirector.complete(Unit)
            }
        }
        assertTrue(background.isActive)
        assertFalse(enteredDirector.isCompleted)
        release.complete(Unit)
        withTimeout(1_000) { enteredDirector.await(); director.join(); background.join() }
        assertFalse(background.isCancelled)
        control.leaveForeground()
        assertFalse(control.protected)
    }

    @Test
    fun `foreground joining a running owner promotes without cancelling it`() = runBlocking {
        val scheduler = AiRequestScheduler()
        val control = AiRequestControl()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND, true).copy(control = control)) {
                started.complete(Unit)
                release.await()
            }
        }
        withTimeout(1_000) { started.await() }
        control.foreground()
        assertTrue(holder.isActive)
        assertTrue(control.protected)
        assertEquals(AiPriority.P0_CURRENT, ctx(AiPriority.P3_BACKGROUND, true).copy(control = control).effectivePriority)
        release.complete(Unit)
        withTimeout(1_000) { holder.join() }
        assertFalse(holder.isCancelled)
        control.leaveForeground()
        assertFalse(control.protected)
    }

    @Test
    fun `cancelled owner returns permit when lane lock is contended`() = runBlocking {
        val blockNext = java.util.concurrent.atomic.AtomicBoolean(false)
        val locked = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val scheduler = AiRequestScheduler(clock = {
            if (blockNext.compareAndSet(true, false)) {
                locked.countDown()
                check(release.await(3, java.util.concurrent.TimeUnit.SECONDS))
            }
            System.currentTimeMillis()
        })
        val started = CompletableDeferred<Unit>()
        val owner = launch(kotlinx.coroutines.Dispatchers.Default) {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND)) {
                started.complete(Unit); awaitCancellation()
            }
        }
        started.await()
        blockNext.set(true)
        val next = async(kotlinx.coroutines.Dispatchers.IO) {
            scheduler.withPermit(ref(1), ctx(AiPriority.P3_BACKGROUND)) { "granted" }
        }
        try {
            assertTrue(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                locked.await(1, java.util.concurrent.TimeUnit.SECONDS)
            })
            owner.cancel()
        } finally {
            release.countDown()
        }
        withTimeout(1_000) { owner.join() }
        assertEquals("granted", withTimeout(1_000) { next.await() })
    }

}
