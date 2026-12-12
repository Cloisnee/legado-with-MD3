package io.legado.app.help.readaloud.cardfirst

import io.legado.app.data.entities.readaloud.RaChapterCardsEntity
import io.legado.app.help.readaloud.analysis.AiPriority
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class CardBuildOwnersTest {
    private fun row(chapter: Int) = RaChapterCardsEntity(
        id = "id-$chapter", bookKey = "book", sourceKey = "source", chapterIndex = chapter,
        contentHash = "hash", cardBuildId = "build-$chapter", status = "CARDS_READY",
    )

    @Test fun sameChapterSharesOneOwnerAndForegroundClaimLivesUntilLastJoinerLeaves() = runBlocking {
        val owners = CardBuildOwners()
        val key = CardBuildOwners.Key("book", "source", 4, "hash", 7)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val executions = AtomicInteger()
        var ownerControl: io.legado.app.help.readaloud.analysis.AiRequestControl? = null
        val background = async(start = CoroutineStart.UNDISPATCHED) {
            owners.cards(key, foreground = false) { control ->
                ownerControl = control
                executions.incrementAndGet()
                entered.complete(Unit)
                release.await()
                CardsOutcome.Ready(row(4))
            }
        }
        entered.await()
        val foreground = async(start = CoroutineStart.UNDISPATCHED) {
            owners.cards(key, foreground = true) { error("same key must join existing owner") }
        }
        assertEquals(AiPriority.P0_CURRENT, ownerControl?.priority)
        assertTrue(ownerControl?.protected == true)
        assertEquals(1, executions.get())
        release.complete(Unit)
        val first = background.await()
        val second = foreground.await()
        assertEquals(first, second)
        assertEquals(1, executions.get())
    }

    @Test fun failedOwnerIsRemovedAndNextCallerCanRetry() = runBlocking {
        val owners = CardBuildOwners()
        val key = CardBuildOwners.Key("book", "source", 5, "hash", 1)
        var attempts = 0
        val first = runCatching {
            owners.cards(key, foreground = true) {
                attempts++
                throw IllegalStateException("first attempt fails")
            }
        }
        assertTrue(first.isFailure)
        val second = owners.cards(key, foreground = false) {
            attempts++
            CardsOutcome.Ready(row(5))
        }
        assertTrue(second is CardsOutcome.Ready)
        assertEquals(2, attempts)
    }

    @Test fun cancelledOwnerIsRemovedAndNextRequestCanRetry() = runBlocking {
        val owners = CardBuildOwners()
        val key = CardBuildOwners.Key("book", "source", 6, "hash", 2)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val executions = AtomicInteger()
        val owner = async(start = CoroutineStart.UNDISPATCHED) {
            owners.cards(key, foreground = false) {
                executions.incrementAndGet()
                entered.complete(Unit)
                release.await()
                CardsOutcome.Ready(row(6))
            }
        }
        entered.await()
        owner.cancelAndJoin()
        release.complete(Unit)
        val retry = withTimeout(1_000) {
            owners.cards(key, foreground = true) {
                executions.incrementAndGet()
                CardsOutcome.Ready(row(6))
            }
        }
        assertTrue(retry is CardsOutcome.Ready)
        assertEquals(2, executions.get())
    }

}
