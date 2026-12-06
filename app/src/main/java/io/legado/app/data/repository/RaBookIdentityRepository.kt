package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.BookDao
import io.legado.app.data.dao.readaloud.RaBuildDao
import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.domain.gateway.RaBookIdentityGateway
import io.legado.app.domain.gateway.RaBookIdentityRow
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.model.readaloud.v4.RaIds
import io.legado.app.utils.ChapterLabels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class RaBookIdentityRepository(
    private val database: AppDatabase,
    private val dao: RaBuildDao,
    private val bookDao: BookDao,
    private val builds: RaBuildGateway,
) : RaBookIdentityGateway {

    override suspend fun keyOf(bookUrl: String, sourceKey: String, generation: Long): String? = withContext(Dispatchers.IO) {
        database.withTransaction {
            if (!builds.canResolveBookUrl(bookUrl, generation)) return@withTransaction null
            val book = bookDao.getBook(bookUrl)
            val labels = chapterLabelsJson(bookUrl)
            val existing = dao.getIdentity(bookUrl)
            if (existing != null) {
                dao.upsertIdentity(
                    existing.copy(
                        sourceKey = sourceKey,
                        bookName = book?.name?.takeIf { it.isNotBlank() } ?: existing.bookName,
                        author = book?.author?.takeIf { it.isNotBlank() } ?: existing.author,
                        chapterLabelsJson = labels.takeIf { it != "{}" } ?: existing.chapterLabelsJson,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                return@withTransaction existing.bookKey
            }
            // 换源复用只允许在显式 onSourceChanged 或强同书指纹下发生；
            // 同书名同空作者的两本本地书绝不可共享 bookKey。
            val siblingIdentity = book?.let { current ->
                if (current.author.isBlank()) null else bookDao.getAll()
                    .filter { it.bookUrl != bookUrl && it.name == current.name && it.author == current.author }
                    .firstNotNullOfOrNull { dao.getIdentity(it.bookUrl) }
            }
            val key = siblingIdentity?.bookKey ?: RaIds.book()
            dao.upsertIdentity(
                RaBookIdentityEntity(
                    bookUrl = bookUrl,
                    bookKey = key,
                    sourceKey = sourceKey,
                    bookName = book?.name.orEmpty(),
                    author = book?.author.orEmpty(),
                    chapterLabelsJson = labels,
                ),
            )
            key
        }
    }

    override suspend fun bookKeyOf(bookUrl: String): String? = withContext(Dispatchers.IO) {
        dao.getIdentity(bookUrl)?.bookKey
    }

    override suspend fun sourceKeyOf(bookUrl: String): String? = withContext(Dispatchers.IO) {
        dao.getIdentity(bookUrl)?.sourceKey
    }

    override suspend fun onSourceChanged(
        oldBookUrl: String,
        newBookUrl: String,
        newSourceKey: String,
    ) = withContext(Dispatchers.IO) {
        database.withTransaction {
            if (oldBookUrl.isBlank() || newBookUrl.isBlank() || oldBookUrl == newBookUrl) return@withTransaction
            val old = dao.getIdentity(oldBookUrl)
            if (old != null) {
                dao.upsertIdentity(
                    RaBookIdentityEntity(
                        bookUrl = newBookUrl,
                        bookKey = old.bookKey,
                        sourceKey = newSourceKey,
                        bookName = old.bookName,
                        author = old.author,
                        chapterLabelsJson = old.chapterLabelsJson,
                        createdAt = old.createdAt,
                    ),
                )
            } else {
                val existingNew = dao.getIdentity(newBookUrl)
                if (existingNew == null) {
                    dao.upsertIdentity(
                        RaBookIdentityEntity(
                            bookUrl = newBookUrl,
                            bookKey = RaIds.book(),
                            sourceKey = newSourceKey,
                        ),
                    )
                }
            }
        }
    }

    override suspend fun identitiesOf(bookKey: String): List<RaBookIdentityRow> =
        withContext(Dispatchers.IO) {
            dao.identitiesOf(bookKey).map {
                RaBookIdentityRow(it.bookUrl, it.bookKey, it.sourceKey)
            }
        }

    override suspend fun deleteBookIdentity(bookUrl: String) = withContext(Dispatchers.IO) {
        dao.deleteIdentity(bookUrl)
    }

    /** 整书目录一次解析并序列化为 {index:{full,short}}，随身份行持久化。 */
    private fun chapterLabelsJson(bookUrl: String): String {
        val chapters = runCatching { database.bookChapterDao.getChapterList(bookUrl) }.getOrDefault(emptyList())
        if (chapters.isEmpty()) return "{}"
        val resolved = ChapterLabels.resolveBook(
            chapters.map { ChapterLabels.ChapterInput(it.index, it.title, it.isVolume) },
        )
        return org.json.JSONObject().apply {
            resolved.forEach { (index, row) ->
                put(index.toString(), org.json.JSONObject().apply {
                    put("full", row.fullTitle)
                    put("short", row.shortLabel)
                })
            }
        }.toString()
    }
}
