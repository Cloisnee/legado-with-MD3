package io.legado.app.help.readaloud.cardfirst

import io.legado.app.data.repository.RaBuildGenerationGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** NC34/41：用协程栅栏固定交错顺序，不用 sleep 赌删除竞态。 */
class CardGenerationGateTest {
    @Test fun deletingOneBookRevokesItsUrlsWithoutBlockingOtherBooks() = runBlocking {
        val gate = RaBuildGenerationGate()
        val before = gate.generation()
        gate.withDeletion("book-a", setOf("url-a", "url-a-mirror")) {
            assertFalse(gate.canResolve("url-a", before))
            assertFalse(gate.canResolve("url-a-mirror", gate.generation()))
            assertTrue(gate.canResolve("url-b", before))
            assertTrue(gate.isCurrent("book-b", before))
        }
        assertFalse(gate.canResolve("url-a", before))
        assertTrue(gate.canResolve("url-a", gate.generation()))
        assertTrue(gate.canResolve("url-b", before))
    }

    @Test fun deletionInvalidatesLatePublicationAndFreshGenerationWorks() = runBlocking {
        val gate = RaBuildGenerationGate()
        val before = gate.generation()
        gate.withDeletion("book") {
            assertFalse(gate.isCurrent("book", before))
            assertNull(gate.withPublication("book", before) { error("late write") })
        }
        assertFalse(gate.isCurrent("book", before))
        assertEquals("fresh", gate.withPublication("book", gate.generation()) { "fresh" })
    }

    @Test fun deletionWaitsForAlreadyEnteredPublicationThenRemovesIt() = runBlocking {
        val gate = RaBuildGenerationGate()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var row = false
        val writer = async(start = CoroutineStart.UNDISPATCHED) {
            gate.withPublication("book", gate.generation()) {
                entered.complete(Unit)
                release.await()
                row = true
            }
        }
        entered.await()
        val deletion = async(start = CoroutineStart.UNDISPATCHED) {
            gate.withDeletion("book") { row = false }
        }
        assertFalse(deletion.isCompleted)
        release.complete(Unit)
        writer.await()
        deletion.await()
        assertFalse(row)
    }

    @Test fun cancellingQueuedDeletionAlwaysReleasesDeletionMarker() = runBlocking {
        val gate = RaBuildGenerationGate()
        val release = CompletableDeferred<Unit>()
        val writer = async(start = CoroutineStart.UNDISPATCHED) {
            gate.withPublication("book", gate.generation()) { release.await() }
        }
        val deletion = async(start = CoroutineStart.UNDISPATCHED) {
            gate.withDeletion("book") { error("must remain queued") }
        }
        deletion.cancelAndJoin()
        release.complete(Unit)
        writer.await()
        assertTrue(gate.isCurrent("book", gate.generation()))
    }

    @Test fun concurrentDeletesKeepBookClosedUntilLastDeleteFinishes() = runBlocking {
        val gate = RaBuildGenerationGate()
        val firstRelease = CompletableDeferred<Unit>()
        val secondRelease = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            gate.withDeletion("book") { firstRelease.await() }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            gate.withDeletion("book") { secondEntered.complete(Unit); secondRelease.await() }
        }

        // 第二个删除已执行 invalidate 并在同书 Mutex 前排队，但它的清理体尚未进入。
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)
        assertFalse(gate.isCurrent("book", gate.generation()))

        firstRelease.complete(Unit)
        first.await()
        secondEntered.await()
        // 第一段删除结束不能把第二段删除窗口提前解封。
        assertFalse(gate.isCurrent("book", gate.generation()))

        secondRelease.complete(Unit)
        second.await()
        assertTrue(gate.isCurrent("book", gate.generation()))
    }
}
