package io.legado.app.help.readaloud.cardfirst

import io.legado.app.help.readaloud.analysis.AiRequestControl
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** 同章共用 owner；建卡逐书串行，S3 可在已冻结名册上独立完成。 */
class CardBuildOwners {
    data class Key(val bookKey: String, val sourceKey: String, val chapter: Int, val hash: String, val generation: Long, val intent: String = "auto", val parent: String? = null)
    private class Owner<T>(val control: AiRequestControl, val result: CompletableDeferred<T> = CompletableDeferred())
    private val lock = Any()
    private val cardOwners = HashMap<Key, Owner<CardsOutcome>>()
    private val scriptOwners = HashMap<Key, Owner<ScriptOutcome>>()
    private val books = ConcurrentHashMap<String, Mutex>()

    suspend fun cards(key: Key, foreground: Boolean, block: suspend (AiRequestControl) -> CardsOutcome): CardsOutcome =
        run(key, foreground, cardOwners) { control -> books.getOrPut(key.bookKey) { Mutex() }.withLock { block(control) } }

    suspend fun script(key: Key, foreground: Boolean, block: suspend (AiRequestControl) -> ScriptOutcome): ScriptOutcome =
        run(key, foreground, scriptOwners) { control -> books.getOrPut(key.bookKey) { Mutex() }.withLock { block(control) } }

    private suspend fun <T> run(
        key: Key,
        foreground: Boolean,
        owners: MutableMap<Key, Owner<T>>,
        block: suspend (AiRequestControl) -> T,
    ): T {
        while (true) {
            val (owner, created) = synchronized(lock) {
                owners[key]?.let { it to false } ?: Owner<T>(AiRequestControl()).also { owners[key] = it }.let { it to true }
            }
            if (foreground) owner.control.foreground()
            try {
                if (!created) {
                    try { return owner.result.await() } catch (error: CancellationException) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        continue
                    }
                }
                try {
                    return block(owner.control).also { owner.result.complete(it) }
                } catch (error: Throwable) {
                    owner.result.completeExceptionally(error)
                    throw error
                } finally {
                    synchronized(lock) { if (owners[key] === owner) owners.remove(key) }
                }
            } finally {
                if (foreground) owner.control.leaveForeground()
            }
        }
    }
}
