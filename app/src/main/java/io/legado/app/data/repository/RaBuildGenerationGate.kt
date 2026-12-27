package io.legado.app.data.repository

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 删除先使旧任务失效；Room 发布与清理共用每书串行门，文件 rename 同步重验代次。 */
class RaBuildGenerationGate {
    private val stateLock = Any()
    private val serial = ConcurrentHashMap<String, Mutex>()
    private var currentGeneration = 0L
    private val invalidatedAt = HashMap<String, Long>()
    private val deletingBooks = HashMap<String, Int>()
    private val invalidatedUrls = HashMap<String, Long>()
    private val deletingUrls = HashMap<String, Int>()

    fun generation(): Long = synchronized(stateLock) { currentGeneration }

    fun isCurrent(bookKey: String, generation: Long): Boolean = synchronized(stateLock) {
        generation <= currentGeneration && generation >= (invalidatedAt[bookKey] ?: 0L) &&
            bookKey !in deletingBooks
    }

    fun canResolve(bookUrl: String, generation: Long): Boolean = synchronized(stateLock) {
        generation <= currentGeneration && generation >= (invalidatedUrls[bookUrl] ?: 0L) &&
            bookUrl !in deletingUrls
    }

    private fun invalidate(bookKey: String, bookUrls: Set<String>) = synchronized(stateLock) {
        currentGeneration++
        invalidatedAt[bookKey] = currentGeneration
        deletingBooks[bookKey] = (deletingBooks[bookKey] ?: 0) + 1
        bookUrls.forEach { url ->
            invalidatedUrls[url] = currentGeneration
            deletingUrls[url] = (deletingUrls[url] ?: 0) + 1
        }
    }

    private fun finishDeletion(bookKey: String, bookUrls: Set<String>) = synchronized(stateLock) {
        val count = (deletingBooks[bookKey] ?: 1) - 1
        if (count == 0) deletingBooks.remove(bookKey) else deletingBooks[bookKey] = count
        bookUrls.forEach { url ->
            val remaining = (deletingUrls[url] ?: 1) - 1
            if (remaining == 0) deletingUrls.remove(url) else deletingUrls[url] = remaining
        }
    }

    fun publishFileIfCurrent(bookKey: String, generation: Long, publish: () -> Boolean): Boolean =
        synchronized(stateLock) { isCurrent(bookKey, generation) && publish() }

    suspend fun <T> withPublication(bookKey: String, generation: Long, block: suspend () -> T): T? {
        if (!isCurrent(bookKey, generation)) return null
        return serial.getOrPut(bookKey) { Mutex() }.withLock {
            if (!isCurrent(bookKey, generation)) return@withLock null
            block()
        }
    }

    /** A stale preview must not cancel work. Validate inside the book mutex, before invalidation. */
    internal suspend fun <T> withConfirmedDeletion(bookKey: String, validate: suspend () -> Unit, block: suspend () -> T): T =
        serial.getOrPut(bookKey) { Mutex() }.withLock {
            validate()
            invalidate(bookKey, emptySet())
            try { block() } finally { finishDeletion(bookKey, emptySet()) }
        }

    suspend fun <T> withDeletion(bookKey: String, bookUrls: Set<String> = emptySet(), block: suspend () -> T): T {
        invalidate(bookKey, bookUrls)
        try {
            return serial.getOrPut(bookKey) { Mutex() }.withLock { block() }
        } finally {
            // 包含尚在等待锁时取消的删除；不能永久封死该书。
            finishDeletion(bookKey, bookUrls)
        }
    }

    /** 多书在同一全序上锁；最后一次校验通过前，连第一本的代次也不改变。 */
    internal suspend fun <T> withConfirmedReplacement(
        books: Map<String, Set<String>>, validate: suspend () -> Unit, block: suspend () -> T,
    ): T {
        val keys = books.keys.sorted()
        suspend fun enter(i: Int): T {
            if (i < keys.size) return serial.getOrPut(keys[i]) { Mutex() }.withLock { enter(i + 1) }
            validate()
            books.forEach { (key, urls) -> invalidate(key, urls) }
            return try { block() } finally { books.forEach { (key, urls) -> finishDeletion(key, urls) } }
        }
        return enter(0)
    }

}
