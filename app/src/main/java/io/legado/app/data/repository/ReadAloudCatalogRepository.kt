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
        private const val KEY_CURRENT_SOURCE = "ra_current_source_key"
        const val KEY_CHARACTER_FILTER = "ra_character_filter"
        const val DEFAULT_BOOK_LABEL = "默认"
    }

    /** 浏览不建身份。同一来源的多个旧 URL 只展示一次，优先在架地址；不按书名合并。 */
    suspend fun cinemaSources(): List<RaBookSummary> = withContext(Dispatchers.IO) {
        val identities = identityDao.allIdentities()
        val shelf = identities.map { it.bookUrl }.chunked(800).flatMap { bookDao.getBooksByUrls(it.toSet()) }
            .associateBy { it.bookUrl }
        val entries = identities.groupBy { it.bookKey to it.sourceKey }.values.map { rows ->
            val source = rows.firstOrNull { it.bookUrl in shelf } ?: rows.first()
            val book = shelf[source.bookUrl]
            RaBookSummary(source.bookKey, source.bookUrl, source.sourceKey,
                book?.name?.takeIf(String::isNotBlank) ?: source.bookName.ifBlank { "已下架书籍" },
                book?.author?.takeIf(String::isNotBlank) ?: source.author, book?.totalChapterNum ?: 0,
                onShelf = book != null)
        }.sortedWith(compareBy({ it.name }, { it.bookKey }, { it.sourceKey }))
        val bookNumbers = entries.map { it.bookKey }.distinct().sorted().withIndex().associate { it.value to it.index + 1 }
        val sourceNumbers = entries.groupBy { it.bookKey }.values.flatMap { rows ->
            rows.mapIndexed { i, row -> (row.bookKey to row.sourceKey) to (i + 1) }
        }.toMap()
        val duplicates = entries.groupingBy { it.name }.eachCount()
        entries.map { row ->
            val label = buildString {
                append(row.name)
                if (duplicates.getValue(row.name) > 1) {
                    append(" · 书${bookNumbers.getValue(row.bookKey)} / 源${sourceNumbers.getValue(row.bookKey to row.sourceKey)}")
                }
                if (!row.onShelf && row.name != "已下架书籍") append(" · 已下架")
            }
            row.copy(selectionLabel = label)
        }
    }

    /** 书籍资产仍按书键去重；影视中心则明确选源。 */
    suspend fun booksWithData(): List<RaBookSummary> = cinemaSources().groupBy { it.bookKey }.values.map { rows ->
        rows.firstOrNull { it.onShelf } ?: rows.first()
    }

    fun selectedCinemaBook(list: List<RaBookSummary>, book: String = currentBookKey()): RaBookSummary? {
        if (book.isBlank()) return list.singleOrNull()
        val rows = list.filter { it.bookKey == book }
        val source = if (book == currentBookKey()) AppConfigStore.getString(KEY_CURRENT_SOURCE) else null
        if (source != null) return rows.singleOrNull { it.sourceKey == source }
        return rows.singleOrNull() ?: rows.singleOrNull { it.onShelf }
    }

    fun selectCinemaBook(row: RaBookSummary) {
        AppConfigStore.putAll(mapOf(KEY_CURRENT_BOOK to row.bookKey, KEY_CURRENT_SOURCE to row.sourceKey))
    }

    /** 嵌入页固定使用传入 URL，不能因为同源的另一个 URL 在架就改绑。 */
    suspend fun cinemaBook(list: List<RaBookSummary>, url: String?): RaBookSummary? {
        if (url == null) return selectedCinemaBook(list)
        val row = identityDao.getIdentity(url) ?: return null
        return list.singleOrNull { it.bookKey == row.bookKey && it.sourceKey == row.sourceKey }?.copy(bookUrl = url)
    }

    fun selectionProblem(list: List<RaBookSummary>, row: RaBookSummary?, embedded: Boolean): String? = when {
        row != null -> if (row.sourceKey.isBlank()) "没有可用的书源，请重新选择" else null
        embedded -> "此书源尚无分析记录"
        currentBookKey().isBlank() -> if (list.isEmpty()) "暂无已分析书籍" else "请选择书籍和来源"
        list.none { it.bookKey == currentBookKey() } -> "书籍记录失效，请重新选择"
        else -> "请重新选择本书的来源"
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
            ChapterLabels.resolveBook(
                bookChapterDao.getChapterList(bookUrl).map { chapter ->
                    ChapterLabels.ChapterInput(chapter.index, chapter.title, chapter.isVolume)
                },
            )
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
        return snapshotLabels(snapshot)
    }

    suspend fun sourceLabels(url: String): Map<Int, ChapterLabels.Resolved> = resolvedChapters(url).ifEmpty {
        identityDao.getIdentity(url)?.chapterLabelsJson?.let(::snapshotLabels).orEmpty()
    }

    private fun snapshotLabels(snapshot: String): Map<Int, ChapterLabels.Resolved> {
        val root = org.json.JSONObject(snapshot)
        return buildMap {
            root.keys().forEach { key ->
                val index = key.toIntOrNull() ?: return@forEach
                val row = root.optJSONObject(key) ?: return@forEach
                put(index, ChapterLabels.Resolved(index,
                    row.optString("full", "第${index + 1}章"),
                    row.optString("short", "第${index + 1}章")))
            }
        }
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
        AppConfigStore.putAll(mapOf(KEY_CURRENT_BOOK to bookKey, KEY_CURRENT_SOURCE to null))
    }

    fun characterFilter(): String =
        AppConfigStore.getString(KEY_CHARACTER_FILTER)?.ifBlank { "全部" } ?: "全部"

    fun setCharacterFilter(value: String) {
        AppConfigStore.putString(KEY_CHARACTER_FILTER, value)
    }
}
