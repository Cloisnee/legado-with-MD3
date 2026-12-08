package io.legado.app.help.readaloud.playback

import kotlinx.coroutines.Job
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * 批量音频合成的在途 owner 注册表。
 * 删书/删整本缓存时先取消在途合成，避免“删除后仍继续写临时文件/发布正式缓存”。
 * 正确性仍由 generation 重验兜底；这里是主动取消，不是唯一屏障。
 */
object AudioSynthRegistry {

    private val inFlight = ConcurrentHashMap<String, MutableSet<Job>>()

    fun register(bookKey: String, job: Job) {
        inFlight.computeIfAbsent(bookKey) { Collections.synchronizedSet(HashSet()) }.add(job)
    }

    fun unregister(bookKey: String, job: Job) {
        inFlight[bookKey]?.let { jobs ->
            jobs.remove(job)
            if (jobs.isEmpty()) inFlight.remove(bookKey, jobs)
        }
    }

    fun cancelBook(bookKey: String) {
        inFlight.remove(bookKey)?.let { jobs ->
            val snapshot = synchronized(jobs) { jobs.toList() }
            snapshot.forEach { job -> runCatching { job.cancel() } }
        }
    }
}
