package io.legado.app.data.repository

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.help.readaloud.playback.ReadAloudAudioCacheKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File

data class AudioChapterStats(
    val chapterIndex: Int,
    val cached: Int,
    val total: Int,
    val sizeBytes: Long,
) {
    val missing: Int get() = (total - cached).coerceAtLeast(0)
}

@Serializable
data class AudioBookMeta(
    @SerialName("bookKey") val bookKey: String,
    @SerialName("bookUrl") val bookUrl: String = "",
    @SerialName("bookName") val bookName: String = "",
    @SerialName("author") val author: String = "",
)

/**
 * 朗读音频缓存仓库（持久化于 `<数据根>/data/audio/<safeBookKey>/<章序号+1>/…`）。
 *
 * ROOM114：目录归属从书名迁移到稳定 `bookKey`，目录内维护 `.book_meta.json`
 * （bookKey/bookUrl/bookName/author），同名书与下架书不再互相污染。
 */
class ReadAloudAudioCacheRepository(private val app: Application) {

    fun appContext(): Application = app

    companion object {
        private const val DIR_NAME = "audio"
        private const val META_NAME = ".book_meta.json"
        private val SAFE_KEY = Regex("^[A-Za-z0-9_-]+$")
    }

    fun rootDir(): File = File(File(TtsDirProvider.baseDir(app), "data"), DIR_NAME)

    private fun safeKey(bookKey: String): String {
        require(SAFE_KEY.matches(bookKey)) { "非法 bookKey：$bookKey" }
        return bookKey
    }

    fun bookDir(bookKey: String): File = File(rootDir(), safeKey(bookKey))

    fun metaFile(bookKey: String): File = File(bookDir(bookKey), META_NAME)

    fun chapterDir(bookKey: String, chapterIndex: Int): File =
        File(bookDir(bookKey), (chapterIndex + 1).toString())

    fun cueFile(bookKey: String, chapterIndex: Int, segIndex: Int, hash: String): File =
        File(chapterDir(bookKey, chapterIndex), ReadAloudAudioCacheKeys.cueFileName(segIndex, hash))

    fun titleFile(bookKey: String, chapterIndex: Int, hash: String): File =
        File(chapterDir(bookKey, chapterIndex), ReadAloudAudioCacheKeys.titleFileName(hash))

    /** 目录内已合成条目序号（不含标题） */
    fun cachedSegIndices(bookKey: String, chapterIndex: Int): Set<Int> {
        val files = chapterDir(bookKey, chapterIndex).listFiles() ?: return emptySet()
        return files.asSequence()
            .filter { it.isFile }
            .mapNotNull { ReadAloudAudioCacheKeys.parseSegIndex(it.name) }
            .filter { it != ReadAloudAudioCacheKeys.TITLE_SEG_INDEX }
            .toSet()
    }

    /** 扫描缓存根下的 bookKey 列表 */
    fun listBooks(): List<String> =
        rootDir().listFiles()
            ?.filter { dir -> dir.isDirectory && SAFE_KEY.matches(dir.name) &&
                dir.listFiles()?.any { it.isDirectory && (it.name.toIntOrNull() ?: 0) > 0 } == true }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    fun readMeta(bookKey: String): AudioBookMeta? = runCatching {
        val f = metaFile(bookKey)
        if (!f.isFile) return@runCatching null
        RaJsonCodec.decode<AudioBookMeta>(f.readText().removePrefix("\uFEFF"))
    }.getOrNull()

    /** 写入音频时确保 `.book_meta.json` 存在且书名最新；原子替换。 */
    fun ensureMeta(bookKey: String, bookUrl: String, bookName: String, author: String) {
        val key = safeKey(bookKey)
        if (bookUrl.isBlank() && bookName.isBlank()) return
        val current = readMeta(key)
        val next = AudioBookMeta(
            bookKey = key,
            bookUrl = bookUrl.ifBlank { current?.bookUrl.orEmpty() },
            bookName = bookName.ifBlank { current?.bookName.orEmpty() },
            author = author.ifBlank { current?.author.orEmpty() },
        )
        if (current == next) return
        runCatching {
            val dir = bookDir(key)
            dir.mkdirs()
            val f = metaFile(key)
            val tmp = File(dir, META_NAME + ".tmp")
            tmp.writeText(RaJsonCodec.encode(next))
            if (!tmp.renameTo(f)) tmp.copyTo(f, overwrite = true)
            tmp.delete()
        }
    }

    fun chapterSizeBytes(bookKey: String, chapterIndex: Int): Long =
        chapterDir(bookKey, chapterIndex).listFiles()
            ?.filter { it.isFile && it.name != META_NAME }
            ?.sumOf { it.length() }
            ?: 0L

    fun chapterStats(bookKey: String, chapterIndex: Int, total: Int): AudioChapterStats {
        val cached = cachedSegIndices(bookKey, chapterIndex).count { it in 0 until total }
        return AudioChapterStats(
            chapterIndex = chapterIndex,
            cached = cached,
            total = total,
            sizeBytes = chapterSizeBytes(bookKey, chapterIndex),
        )
    }

    fun listChapters(bookKey: String): List<Int> =
        bookDir(bookKey).listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { it.name.toIntOrNull()?.minus(1) }
            ?.sorted()
            .orEmpty()

    suspend fun deleteChapter(bookKey: String, chapterIndex: Int): Boolean =
        withContext(Dispatchers.IO) {
            val dir = chapterDir(bookKey, chapterIndex)
            if (dir.exists()) dir.deleteRecursively() else false
        }

    /** 清朗读缓存只删数字章节目录；voices 属于人物卡资产，不能随缓存清掉。 */
    suspend fun clearChapterAudio(bookKey: String): Boolean = withContext(Dispatchers.IO) {
        val dir = bookDir(bookKey)
        if (!dir.exists()) return@withContext true
        val children = dir.listFiles() ?: return@withContext false
        var cleared = true
        for (child in children) {
            if (child.isDirectory && (child.name.toIntOrNull() ?: 0) > 0 && !child.deleteRecursively()) cleared = false
        }
        if (cleared) {
            metaFile(bookKey).delete()
            dir.delete() // 仅删除空目录；不递归，避免误删并发新建的 voices。
        }
        cleared
    }

    /** 仅完整删除书籍资产时使用，含参考音。 */
    suspend fun deleteBook(bookKey: String): Boolean = withContext(Dispatchers.IO) {
        val dir = bookDir(bookKey)
        // 目录不存在视为已清理；只有真实删除失败才是 false（可重试）。
        if (!dir.exists()) true else dir.deleteRecursively()
    }

    /**
     * 过期清理：删除非当前章节、且最后修改早于 [keepMinutes] 的章节目录。
     * keepMinutes <= 0 表示不清理（持久化缓存由音频管理页负责删除）。
     */
    suspend fun cleanupExpired(
        bookKey: String,
        keepChapterIndex: Int,
        keepMinutes: Int,
    ): List<Int> = withContext(Dispatchers.IO) {
        if (keepMinutes <= 0) return@withContext emptyList()
        val deadline = System.currentTimeMillis() - keepMinutes * 60_000L
        val removed = ArrayList<Int>()
        bookDir(bookKey).listFiles()?.forEach { dir ->
            if (!dir.isDirectory) return@forEach
            val chapterIndex = dir.name.toIntOrNull()?.minus(1) ?: return@forEach
            if (chapterIndex == keepChapterIndex) return@forEach
            if (dir.lastModified() < deadline) {
                if (dir.deleteRecursively()) removed += chapterIndex
            }
        }
        removed
    }
}
