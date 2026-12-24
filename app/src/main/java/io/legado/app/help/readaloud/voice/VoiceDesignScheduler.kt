package io.legado.app.help.readaloud.voice

import io.legado.app.data.repository.AiProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

class VoiceDesignScheduler {
    data class Key(val book: String, val id: String, val generation: Long = 0, val target: String = "")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = mutableMapOf<Key, Deferred<Result<Unit>>>()
    private val limits = VoiceSynthLimiter()
    private val completed = MutableSharedFlow<Key>(extraBufferCapacity = 64)
    val events = completed.asSharedFlow()

    fun schedule(key: Key, provider: AiProvider, block: suspend () -> Unit): Deferred<Result<Unit>> = synchronized(active) {
        active[key]?.let { return@synchronized it }
        val task = scope.async(start = CoroutineStart.LAZY) {
            try {
                limits.limited(provider) { block() }
                completed.emit(key)
                Result.success(Unit)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
        }
        active[key] = task
        task.invokeOnCompletion { synchronized(active) { active.remove(key, task) } }
        task.start()
        task
    }
    internal fun count(book: String) = synchronized(active) { active.keys.count { it.book == book } }
    fun cancelBook(book: String) {
        synchronized(active) { active.filterKeys { it.book == book }.values.toList() }.forEach { it.cancel() }
    }
    internal fun launch(block: suspend () -> Unit) = scope.launch { block() }
    internal fun close() = scope.cancel()
}
