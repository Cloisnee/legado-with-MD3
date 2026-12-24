package io.legado.app.help.readaloud.playback

import io.legado.app.domain.gateway.RaBuildGateway
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

/** 播放/预合成共用：在途登记、临时文件、取消清理、与删除代次互斥的原子发布。 */
internal object AudioCachePublisher {
    suspend fun synthesize(
        build: RaBuildGateway,
        bookKey: String,
        chapterIndex: Int,
        generation: Long,
        destination: File,
        stillCurrent: suspend () -> Boolean = { true },
        produce: suspend (File) -> String?,
    ): String? = coroutineScope {
        val owner = requireNotNull(currentCoroutineContext()[Job])
        AudioSynthRegistry.register(bookKey, owner)
        val part = File(destination.parentFile, "${destination.name}.part_${java.util.UUID.randomUUID()}")
        try {
            currentCoroutineContext().ensureActive()
            if (!build.publishIfGeneration(bookKey, chapterIndex, generation) {
                    part.parentFile?.mkdirs()
                    true
                }) return@coroutineScope "书籍已删除或重新分析"
            val failure = produce(part)
            currentCoroutineContext().ensureActive()
            if (failure != null) return@coroutineScope failure
            if (!part.isFile || part.length() == 0L) return@coroutineScope "合成结果为空"
            if (!stillCurrent()) return@coroutineScope "声线已变更，请重新播放"
            currentCoroutineContext().ensureActive()
            val published = build.publishIfGeneration(bookKey, chapterIndex, generation) {
                destination.parentFile?.mkdirs()
                part.renameTo(destination)
            }
            if (published) null else "删除代次已失效或缓存发布失败"
        } finally {
            part.delete()
            AudioSynthRegistry.unregister(bookKey, owner)
        }
    }
}
