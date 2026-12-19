package io.legado.app.data.repository

import io.legado.app.constant.BookType
import io.legado.app.data.dao.BookChapterDao
import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.readaloud.RaBuildDao
import io.legado.app.data.entities.Book
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.model.readaloud.v4.RaBookSummary
import io.legado.app.help.book.isLocal
import io.legado.app.help.config.AppConfigStore
import io.legado.app.utils.ChapterLabels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 书籍身份键对应的书源标识。 */
fun sourceKeyOf(book: Book): String = if (book.isLocal) BookType.localTag else book.origin

/**
 * 朗读分析 UI 的书籍目录层：当前书、书列表、章节标题/行数。
 * 所有朗读分析数据仍由 [RaBuildGateway] 提供。
 */
class ReadAloudCatalogRepository(
    private val bookDao: BookDao,
    private val bookChapterDao: BookChapterDao,
    private val identityDao: RaBuildDao,
    private val buildGateway: RaBuildGateway,
) {

    companion object {
        const val KEY_CURRENT_BOOK = "ra_current_book_key"
        const val KEY_CHARACTER_FILTER = "ra_character_filter"
        const val DEFAULT_BOOK_LABEL = "默认"
    }

    suspend fun booksWithData(): List<RaBookSummary> = withContext(Dispatchers.IO) {
        val identities = identityDao.allIdentities()
        if (identities.isEmpty()) return@withContext emptyList()
        val byKey = identities.groupBy { it.bookKey }
        byKey.mapNotNull { (bookKey, rows) ->
            val book = rows.firstNotNullOfOrNull { bookDao.getBook(it.bookUrl) }
            val source = rows.firstOrNull { bookDao.getBook(it.bookUrl) != null } ?: rows.first()
            RaBookSummary(
                bookKey = bookKey,
                bookUrl = source.bookUrl,
                sourceKey = source.sourceKey,
                name = book?.name?.takeIf { it.isNotBlank() }
                    ?: source.bookName.takeIf { it.isNotBlank() } ?: "已下架书籍",
                author = book?.author?.takeIf { it.isNotBlank() } ?: source.author,
                chapterCount = book?.totalChapterNum ?: 0,
            )
        }.sortedBy { it.name }
    }

    suspend fun bookByKey(bookKey: String): Book? = withContext(Dispatchers.IO) {
        identityDao.identitiesOf(bookKey).firstNotNullOfOrNull { bookDao.getBook(it.bookUrl) }
    }

    suspend fun bookBySource(bookKey: String, sourceKey: String): Book? = withContext(Dispatchers.IO) {
        identityDao.identitiesOf(bookKey).asSequence().filter { it.sourceKey == sourceKey }
            .mapNotNull { bookDao.getBook(it.bookUrl) }.firstOrNull()
    }

    suspend fun bookKeyByBookUrl(bookUrl: String): String? = withContext(Dispatchers.IO) {
        identityDao.getIdentity(bookUrl)?.bookKey
    }

    suspend fun sourceKeyByBookUrl(bookUrl: String): String? = withContext(Dispatchers.IO) {
        identityDao.getIdentity(bookUrl)?.sourceKey
    }

    suspend fun bookUrlsOfBookKey(bookKey: String): Set<String> = withContext(Dispatchers.IO) {
        identityDao.identitiesOf(bookKey).mapTo(LinkedHashSet()) { it.bookUrl }
    }

    /** 整书目录一次解析：卷名页/序章/番外不占正章号，无编号正文顺次补全。 */
    suspend fun resolvedChapters(bookUrl: String): Map<Int, ChapterLabels.Resolved> =
        withContext(Dispatchers.IO) {
            runCatching {
                ChapterLabels.resolveBook(
                    bookChapterDao.getChapterList(bookUrl).map { chapter ->
                        ChapterLabels.ChapterInput(chapter.index, chapter.title, chapter.isVolume)
                    },
                )
            }.getOrDefault(emptyMap())
        }

    suspend fun visualChapterLabel(bookKey: String, index: Int, bookUrl: String = ""): String {
        val url = bookUrl.ifBlank {
            bookByKey(bookKey)?.bookUrl.orEmpty().ifBlank {
                identityDao.identitiesOf(bookKey).firstOrNull()?.bookUrl.orEmpty()
            }
        }
        return chapterShortLabel(url, index)
    }

    suspend fun chapterShortLabel(bookUrl: String, chapterIndex: Int): String =
        resolvedChapters(bookUrl)[chapterIndex]?.shortLabel ?: ChapterLabels.of(null, chapterIndex)

    suspend fun chapterFullTitle(bookUrl: String, chapterIndex: Int): String =
        resolvedChapters(bookUrl)[chapterIndex]?.fullTitle ?: ChapterLabels.of(null, chapterIndex)

    /** 只有 bookKey 的人物/解析场景：一次查库返回整书章节显示名（事务外调用）。 */
    suspend fun resolvedChaptersByBookKey(bookKey: String): Map<Int, ChapterLabels.Resolved> {
        val book = bookByKey(bookKey)
        if (book != null) {
            val live = resolvedChapters(book.bookUrl)
            if (live.isNotEmpty()) return live
        }
        // 书已下架：使用 ra_book_identity 的章名快照，绝不显示 content:// URI 或 index+1。
        val snapshot = identityDao.identitiesOf(bookKey).firstOrNull { it.chapterLabelsJson != "{}" }
            ?.chapterLabelsJson ?: return emptyMap()
        return runCatching {
            val root = org.json.JSONObject(snapshot)
            buildMap {
                root.keys().forEach { key ->
                    val index = key.toIntOrNull() ?: return@forEach
                    val row = root.optJSONObject(key) ?: return@forEach
                    put(index, ChapterLabels.Resolved(index,
                        row.optString("full", "第${index + 1}章"),
                        row.optString("short", "第${index + 1}章")))
                }
            }
        }.getOrDefault(emptyMap())
    }

    /** 收敛用的整书章号短标；必须在 Room 挂起事务之外取好，再以纯内存 Map 传入。 */
    suspend fun chapterShortLabelsByBookKey(bookKey: String): Map<Int, String> =
        resolvedChaptersByBookKey(bookKey).mapValues { it.value.shortLabel }

    suspend fun firstScriptLine(bookKey: String, sourceKey: String, index: Int) =
        buildGateway.segmentsOfChapter(bookKey, sourceKey, index).firstOrNull { it.text.isNotBlank() }

    suspend fun lineCounts(bookKey: String, sourceKey: String): Map<Int, Int> =
        buildGateway.lineCounts(bookKey, sourceKey)

    fun currentBookKey(): String = AppConfigStore.getString(KEY_CURRENT_BOOK) ?: ""

    fun setCurrentBookKey(bookKey: String) {
        AppConfigStore.putString(KEY_CURRENT_BOOK, bookKey)
    }

    fun characterFilter(): String =
        AppConfigStore.getString(KEY_CHARACTER_FILTER)?.ifBlank { "全部" } ?: "全部"

    fun setCharacterFilter(value: String) {
        AppConfigStore.putString(KEY_CHARACTER_FILTER, value)
    }
}
