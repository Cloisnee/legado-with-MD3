package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.constant.AppLog
import io.legado.app.data.dao.ReadAloudAudioDownloadDao
import io.legado.app.help.readaloud.analysis.ReadAloudBuildCoordinator
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.audio.SoundscapeDirectorService
import io.legado.app.help.readaloud.playback.AudioSynthRegistry
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.readaloud.ChapterCardDao
import io.legado.app.data.dao.readaloud.CharacterCardDao
import io.legado.app.data.dao.readaloud.RaBuildDao
import io.legado.app.data.dao.readaloud.RaDirectionDao
import io.legado.app.data.dao.readaloud.RaPlanADao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64

/**
 * 书资产维护：删章/删书、v6 导入导出。
 * v6 只读；旧 v5 明确拒绝并提示重建，不创建转换兼容层。
 */
class RaBookMaintenanceRepository(
    private val database: AppDatabase,
    private val chapterCards: ChapterCardRepository,
    private val cardDao: CharacterCardDao,
    private val chapterCardDao: ChapterCardDao,
    private val buildDao: RaBuildDao,
    private val directionDao: RaDirectionDao,
    private val planADao: RaPlanADao,
    private val portraits: RaPortraitRepository,
    private val audioCache: ReadAloudAudioCacheRepository,
    private val audioDownloads: ReadAloudAudioDownloadDao,
    private val generationGate: RaBuildGenerationGate,
    private val coordinator: ReadAloudBuildCoordinator,
    private val soundscape: SoundscapeDirectorService,
    private val raVisual: RaVisualRepository,
    private val imageTasks: io.legado.app.help.readaloud.visual.ImageSynthScheduler,
) {

    suspend fun deleteChapters(
        bookKey: String,
        sourceKey: String,
        chapterIndexes: List<Int>,
        rollbackFrom: Int? = null,
        bookName: String = "",
    ) = withContext(Dispatchers.IO) {
        generationGate.withDeletion(bookKey) {
        val urls = buildDao.identitiesOf(bookKey).mapTo(LinkedHashSet()) { it.bookUrl }
        val targetChapters = if (rollbackFrom != null) {
            (chapterCardDao.ofBook(bookKey).map { it.chapterIndex } +
                buildDao.allBuildsOf(bookKey).map { it.chapterIndex } +
                audioCache.listChapters(bookKey) + raVisual.visualChaptersOfBook(bookKey))
                .filter { it >= rollbackFrom }.distinct().sorted()
        } else chapterIndexes.distinct()
        targetChapters.forEach { imageTasks.cancelChapter(bookKey,it) }
        coordinator.stopBook(bookKey)
        soundscape.cancelBook(bookKey)
        AudioSynthRegistry.cancelBook(bookKey)
        val obsolete = database.withTransaction {
            val files = raVisual.deleteChapters(bookKey, chapterIndexes, rollbackFrom)
            chapterCards.deleteChapters(bookKey, sourceKey, chapterIndexes, rollbackFrom)
            files
        }
        var failed = false
        obsolete.forEach { if (it.isFile && !it.delete()) failed = true }
        targetChapters.forEach { chapter ->
            val dir = audioCache.chapterDir(bookKey, chapter)
            if (dir.exists() && !audioCache.deleteChapter(bookKey, chapter)) failed = true
            urls.forEach { url ->
                runCatching {
                    if (rollbackFrom != null) audioDownloads.deleteFromChapter(url, chapter)
                    else audioDownloads.delete(url, chapter)
                }.onFailure { failed = true }
            }
        }
        if (failed) AppLog.putAnalysis("【资产维护】删章资产清理失败：${bookName.ifBlank { bookKey }}，可重试")
        }
    }

    suspend fun deleteBook(bookKey: String, bookName: String): Boolean = withContext(Dispatchers.IO) {
        val urls = buildDao.identitiesOf(bookKey).mapTo(LinkedHashSet()) { it.bookUrl }
        generationGate.withDeletion(bookKey, urls) {
        imageTasks.cancelBook(bookKey)
        coordinator.stopBook(bookKey)
        soundscape.cancelBook(bookKey)
        AudioSynthRegistry.cancelBook(bookKey)
        var failed = false
        runCatching { if (!raVisual.deleteBook(bookKey)) failed = true }.onFailure { failed = true }
        runCatching { chapterCards.deleteBook(bookKey) }.onFailure { failed = true }
        runCatching { if (!audioCache.deleteBook(bookKey)) failed = true }.onFailure { failed = true }
        runCatching { if (!AudioPlanStore.deleteBook(bookKey)) failed = true }.onFailure { failed = true }
        urls.forEach { url -> runCatching { audioDownloads.deleteForBook(url) }.onFailure { failed = true } }
        runCatching {
            val dir = portraits.dir(bookKey)
            if (dir.exists() && !dir.deleteRecursively()) failed = true
        }.onFailure { failed = true }
        runCatching { urls.forEach { buildDao.deleteIdentity(it) } }.onFailure { failed = true }
        if (failed) AppLog.putAnalysis("【资产维护】${bookName.ifBlank { bookKey }} 删除未完全清理，可重试")
        !failed
        }
    }

    suspend fun exportBooksJson(books: List<String>, out: OutputStream): Int = withContext(Dispatchers.IO) {
        val exported = books.distinct().map { bookKey ->
            val cards = cardDao.allCards(bookKey)
            val portraitRows = cards.mapNotNull { card ->
                val file = portraits.fileOf(bookKey, card.internalId)
                if (!file.isFile) null else ExportPortraitV6(
                    cardId = card.internalId,
                    sha256 = sha256(file.readBytes()),
                    base64 = Base64.getEncoder().encodeToString(file.readBytes()),
                )
            }
            ExportBookV6(
                bookKey = bookKey,
                cardNumberHighWaterMark = chapterCards.nextCardNumber(bookKey) - 1,
                identities = buildDao.identitiesOf(bookKey),
                cards = cards,
                cardVersions = cardDao.versionsOfBook(bookKey),
                chapterCards = chapterCardDao.ofBook(bookKey),
                cardLinks = cardDao.linksOfBook(bookKey),
                cardRedirects = cardDao.redirectsOfBook(bookKey),
                cardVoices = cardDao.voicesOfBook(bookKey),
                cardChanges = cardDao.allChangesOfBook(bookKey),
                builds = buildDao.allBuildsOf(bookKey),
                analyses = buildDao.allAnalysesOf(bookKey),
                slices = chapterCardDao.slicesOfBook(bookKey),
                segments = buildDao.allSegmentsOf(bookKey),
                visualStyles = database.raVisualDao.stylesOfBook(bookKey),
                storyboardShots = database.raVisualDao.shotsOfBook(bookKey),
                visualAssets = raVisual.assetsOfBook(bookKey),
                directionPlans = directionDao.plansOfBook(bookKey),
                directionLines = directionDao.linesOfBook(bookKey),
                directionAudio = directionDao.plansOfBook(bookKey).flatMap { directionDao.audio(it.id) },
                directionScenes = directionDao.plansOfBook(bookKey).flatMap { directionDao.scenes(it.id) },
                scenes = directionDao.sceneEntities(bookKey),
                segmentOverrides = buildDao.overridesOfBook(bookKey),
                userOverrides = planADao.overridesOfBook(bookKey),
                portraits = portraitRows,
            )
        }
        val packageJson = ExportPackageV6(books = exported)
        out.write(RaJsonCodec.encode(packageJson).toByteArray(Charsets.UTF_8))
        out.flush()
        exported.size
    }

    suspend fun importBooksJson(input: InputStream): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        runCatching {
            val text = input.readBytes().toString(Charsets.UTF_8)
            val version = runCatching { JSONObject(text).optInt("schemaVersion", 0) }.getOrDefault(0)
            if (version != 6) {
                return@runCatching false to "旧资产包不兼容当前人物卡协议，请重建（当前只读 schemaVersion=6）"
            }
            val pkg = runCatching { RaJsonCodec.decode<ExportPackageV6>(text) }.getOrElse {
                return@runCatching false to "资产包解析失败：${it.localizedMessage ?: it.javaClass.simpleName}"
            }
            if (pkg.format != "ra-book-assets" || pkg.books.map { it.bookKey }.toSet().size != pkg.books.size) {
                return@runCatching false to "资产格式非法或书键重复"
            }
            pkg.books.forEach { book ->
                book.validateForImport()?.let { return@runCatching false to "资产包校验失败：$it" }
            }
            database.withTransaction {
                val owners = HashMap<String, String>()
                pkg.books.forEach { book ->
                    book.cards.forEach { card ->
                        check(owners.put(card.internalId, book.bookKey).let { it == null || it == book.bookKey }) { "内部ID跨书重复" }
                        check(cardDao.cardByInternalId(card.internalId)?.bookKey.let { it == null || it == book.bookKey }) { "内部ID与其他书冲突" }
                    }
                    book.identities.forEach { row ->
                        check(buildDao.getIdentity(row.bookUrl)?.bookKey.let { it == null || it == book.bookKey }) { "书籍URL已属于其他书" }
                    }
                    val ids = book.cardVersions.map { "ra_card_version" to it.id } + book.chapterCards.map { "ra_chapter_cards" to it.id } +
                        book.cardLinks.map { "ra_card_link" to it.id } + book.cardChanges.map { "ra_card_change" to it.id } +
                        book.analyses.map { "ra_chapter_analysis" to it.id } + book.segments.map { "ra_segment" to it.id } +
                        book.directionPlans.map { "ra_direction_plan" to it.id } + book.scenes.map { "ra_scene" to it.id } +
                        book.visualStyles.map { "ra_book_visual_style" to it.id } +
                        book.storyboardShots.map { "ra_storyboard_shot" to it.id } +
                        book.visualAssets.map { "ra_visual_asset" to it.id } +
                        book.userOverrides.map { "ra_user_override" to it.id }
                    ids.forEach { (table,id) ->
                        check(owners.put("$table/$id", book.bookKey) == null) { "资产ID跨书重复" }
                        database.openHelper.writableDatabase.query("SELECT bookKey FROM `$table` WHERE id = ?",arrayOf(id)).use { cursor ->
                            check(!cursor.moveToFirst() || cursor.getString(0) == book.bookKey) { "资产ID与其他书冲突" }
                        }
                    }
                }
                pkg.books.forEach { book -> clearBook(book.bookKey); insertBook(book) }
            }
            true to "已导入：书 ${pkg.books.size}"
        }.getOrElse { false to "导入失败：${it.localizedMessage ?: it.javaClass.simpleName}" }
    }

    private suspend fun clearBook(bookKey: String) {
        raVisual.clear(bookKey)
        buildDao.identitiesOf(bookKey).forEach { buildDao.deleteIdentity(it.bookUrl) }
        cardDao.deleteChangesOfBook(bookKey)
        cardDao.deleteRedirectsOfBook(bookKey)
        cardDao.deleteLinksOfBook(bookKey)
        cardDao.deleteVoicesOfBook(bookKey)
        cardDao.deleteVersionsOfBook(bookKey)
        cardDao.deleteCardsOfBook(bookKey)
        chapterCardDao.deleteOfBook(bookKey)
        chapterCardDao.deleteSlicesOfBook(bookKey)
        val builds = buildDao.allBuildsOf(bookKey)
        if (builds.isNotEmpty()) {
            buildDao.deleteBuildsAllSources(bookKey, builds.map { it.chapterIndex }.distinct())
        }
        buildDao.deleteSegmentsOfBook(bookKey)
        buildDao.deleteAnalysesOfBook(bookKey)
        buildDao.deleteOverridesOfBook(bookKey)
        planADao.deleteBookCheckpoints(bookKey)
        planADao.deleteOverridesOfBook(bookKey)
        planADao.deleteEventsOfBook(bookKey)
        directionDao.deleteLinesOfBook(bookKey)
        directionDao.deleteAudioOfBook(bookKey)
        directionDao.deleteScenesOfBook(bookKey)
        directionDao.deletePlansOfBook(bookKey)
        directionDao.deleteScenesOfBookEntities(bookKey)
    }

    private suspend fun insertBook(book: ExportBookV6) {
        book.identities.forEach { buildDao.upsertIdentity(it) }
        if (book.cards.isNotEmpty()) cardDao.insertCards(book.cards)
        val watermark = maxOf(book.cardNumberHighWaterMark, book.cards.maxOfOrNull { it.cardNumber } ?: 0)
        if (watermark > 0) database.raPlanADao.upsertEvent(io.legado.app.data.entities.readaloud.RaIdentityEventEntity(
            id = java.util.UUID.nameUUIDFromBytes("${book.bookKey}|card-number-watermark".toByteArray(Charsets.UTF_8)).toString(),
            bookKey = book.bookKey, op = "CARD_NUMBER", afterJson = watermark.toString(), source = "SYSTEM",
            reason = "导入已发布正式编号水位",
        ))
        if (book.cardVersions.isNotEmpty()) cardDao.upsertVersions(book.cardVersions)
        book.chapterCards.forEach { chapterCardDao.upsert(it) }
        if (book.cardLinks.isNotEmpty()) cardDao.upsertLinks(book.cardLinks)
        if (book.cardRedirects.isNotEmpty()) cardDao.upsertRedirects(book.cardRedirects)
        book.cardVoices.forEach { cardDao.upsertVoice(it) }
        if (book.cardChanges.isNotEmpty()) cardDao.insertChanges(book.cardChanges)
        book.builds.forEach { buildDao.upsertBuild(it) }
        book.analyses.forEach { buildDao.upsertAnalysis(it) }
        if (book.slices.isNotEmpty()) chapterCardDao.upsertSlices(book.slices)
        if (book.segments.isNotEmpty()) buildDao.upsertSegments(book.segments)
        book.visualStyles.forEach { database.raVisualDao.saveStyle(it) }
        database.raVisualDao.saveShots(book.storyboardShots)
        database.raVisualDao.saveAssets(book.visualAssets)
        book.directionPlans.forEach { directionDao.upsertPlan(it) }
        if (book.directionAudio.isNotEmpty()) directionDao.upsertAudio(book.directionAudio)
        if (book.directionScenes.isNotEmpty()) directionDao.upsertScenes(book.directionScenes)
        if (book.scenes.isNotEmpty()) directionDao.upsertSceneEntities(book.scenes)
        if (book.directionLines.isNotEmpty()) directionDao.upsertLines(book.directionLines)
        book.segmentOverrides.forEach { buildDao.upsertOverride(it) }
        book.userOverrides.forEach { planADao.upsertOverride(it) }
        book.portraits.forEach { portrait ->
            runCatching {
                val dir = portraits.dir(book.bookKey).apply { mkdirs() }
                java.io.File(dir, "${portrait.cardId}.webp")
                    .writeBytes(Base64.getDecoder().decode(portrait.base64))
            }
        }
    }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
