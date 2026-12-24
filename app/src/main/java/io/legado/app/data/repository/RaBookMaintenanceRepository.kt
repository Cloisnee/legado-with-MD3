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
import io.legado.app.help.readaloud.voice.VoiceDesignService
import com.github.jing332.compat.fs.TtsDirProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.legado.app.help.readaloud.voice.VoiceRefAudioProcessor
import java.io.OutputStream

/** 书籍资产的删除、v7 ZIP 快照与整包事务恢复。 */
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
    private val designs: VoiceDesignService,
) {

    private val base get() = TtsDirProvider.baseDir(app).canonicalFile
    /** Cold start and fault recovery use the same lock as publication, not a new generation. */
    internal suspend fun recoverRemovals() = withContext(Dispatchers.IO) {
        val journals = File(base,"data/.asset-removal")
        var count = 0
        for (dir in journals.listFiles().orEmpty()) {
            val key = dir.name
            if (!dir.isDirectory || !BookMedia.validBook(key) || dir.canonicalFile != dir.absoluteFile) continue
            generationGate.withPublication(key,generationGate.generation()) {
                count += RemovalJournal(base,key,database).recover()
            }
        }
        if (count > 0) AppLog.putAnalysis("【资产维护】$count 项资源待清理，请检查存储权限")
        count
    }

    internal val images get() = ImageRemoval(database,base,imageTasks,generationGate)
    private fun ActorRemoval.caches() = cacheChapters.map { audioCache.chapterDir(data.bookKey,it).canonicalFile }.filter(File::isDirectory)

    suspend fun previewDelete(book: String, actors: List<String>): DeleteImpact = withContext(Dispatchers.IO) {
        // Catalog lookup switches to IO. Never carry a Room transaction over that dispatcher hop.
        val titles = raVisual.chapterLabels(book)
        database.withTransaction { impact(snapshot(book), actors.sorted(), titles) }
    }

    private suspend fun impact(data: ExportBookV7, request: List<String>, titles: Map<Int, String>): DeleteImpact {
        data.checkRuntime()
        val book = data.bookKey
        val removal = ActorRemoval(database,data,data.identityClosure(request))
        val files = removal.files(base)
        val audio = removal.caches().flatMap { it.listFiles().orEmpty().filter(File::isFile) }.sortedBy { it.path }
        val slots = removal.slots()
        val tasks = imageTasks.taskCount(book)+designs.count(book)
        val events = planADao.events(book,Int.MAX_VALUE).filterNot { it.op=="ASSET_COMMIT" }.sortedBy { it.id }
        val token = RaPlanARepository.digest(buildString {
            append(RaJsonCodec.encode(request));append(RaJsonCodec.encode(data));append(RaJsonCodec.encode(events))
            append(slots);append(tasks)
            for (file in files+audio) append("${file.path}:${file.length()}:${file.lastModified()};")
        })
        val labels = removal.chapters.map { chapter ->
            "${titles[chapter] ?: io.legado.app.utils.ChapterLabels.of(null, chapter)} · ${removal.lines.count { it.chapterIndex==chapter }} 条对白 · ${removal.shots.count { it.chapterIndex==chapter }} 个分镜"
        }
        val extra = data.cards.filter { it.internalId in removal.ids && it.internalId !in request }.map { it.displayName }
        return with(removal) {
            DeleteImpact(book,request,ids.sorted(),token,lines.size,images.count { it.kind=="portrait_base" },
                images.count { it.kind=="portrait_appearance" },images.count { it.kind=="portrait_emotion" },
                data.cardVoices.count { it.internalCardId in ids },shots.size,files.size-move.size,audio.size,slots.size,
                foreign.size,tasks,labels,extra,move.keys.count { !File(base,it).isFile },
                data.cards.filter { it.internalId in request }.sortedBy { it.cardNumber }.map { it.displayName })
        }
    }

    suspend fun confirmDelete(preview: DeleteImpact): String = withContext(Dispatchers.IO) {
        val book=preview.book
        val journal=RemovalJournal(base,book,database)
        val titles = raVisual.chapterLabels(book)
        suspend fun validateSnapshot(data: ExportBookV7) {
            val current = impact(data, preview.requested, titles)
            if (current != preview) throw StaleDeletion(current)
        }
        generationGate.withConfirmedDeletion(book,validate={
            database.withTransaction { validateSnapshot(snapshot(book)) }
        }) {
            lateinit var removal: ActorRemoval
            var slots = emptyList<Pair<String,String>>()
            var committed=false
            try {
                database.withTransaction {
                    val data=snapshot(book)
                    validateSnapshot(data)
                    removal=ActorRemoval(database,data,data.identityClosure(preview.requested))
                    slots=removal.slots()
                    val transfer=removal.move.mapValues { (path,owner) ->
                        BookMedia.inspectReference(File(base,path))
                        VoiceRefAudioProcessor.path(book,"${owner}_${java.util.UUID.randomUUID()}",path.substringAfterLast('.'))
                    }
                    val files=removal.files(base)+removal.caches()
                    chapterCards.preserveNumber(book,data.cardNumberHighWaterMark)
                    removal.apply(transfer)
                    snapshot(book).checkRuntime()
                    journal.stage(files,transfer)
                    journal.mark()
                    currentCoroutineContext().ensureActive()
                }
                committed=true
            } finally {
                if (!committed) withContext(NonCancellable) { journal.rollback() }
            }
            withContext(NonCancellable) {
                imageTasks.revoke(book)
                designs.cancelBook(book); coordinator.stopBook(book); soundscape.cancelBook(book); AudioSynthRegistry.cancelBook(book)
                val urls=removal.data.identities.mapTo(hashSetOf()) { it.bookUrl }
                var pending=journal.recover()
                if (removal.planChapters.isNotEmpty()) runCatching { AudioPlanStore.delete(book,urls,removal.planChapters) }.onFailure { pending++ }
                for (url in urls) for (chapter in removal.cacheChapters) runCatching { audioDownloads.delete(url,chapter) }.onFailure { pending++ }
                for ((owner,id) in slots) runCatching { designs.deleteCloudVoiceBestEffort(owner,id) }.onFailure { pending++ }
                if(pending==0) "已删除 ${removal.ids.size} 个角色" else "人物已删除，$pending 项资源待清理"
            }
        }
    }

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
        imageTasks.revoke(bookKey)
        coordinator.stopBook(bookKey)
        designs.cancelBook(bookKey)
        soundscape.cancelBook(bookKey)
        AudioSynthRegistry.cancelBook(bookKey)
        val journal=RemovalJournal(base,bookKey,database)
        var slots=emptyList<Pair<String,String>>()
        try {
            database.withTransaction {
                val before=snapshot(bookKey)
                val dead=if (rollbackFrom==null) emptySet() else before.cards.filter { c ->
                    before.cardVersions.none { it.isCurrent && it.internalCardId==c.internalId && it.chapterIndex<rollbackFrom } &&
                        before.userOverrides.none { it.subjectKey==c.internalId && !it.deleted && it.value.isNotBlank() } &&
                        before.cardVoices.none { it.internalCardId==c.internalId && it.locked } &&
                        c.cardDocumentJson.cardDoc().let { it.base.name.reason!="用户手动添加" && it.voiceSource!="手动" && it.portraitSource!="手动" }
                }.map { it.internalId }.toSet()
                val removal=if (dead.isEmpty()) null else ActorRemoval(database,before,dead)
                val transfer=removal?.move.orEmpty().mapValues { (path,id) -> VoiceRefAudioProcessor.path(bookKey,"${id}_${java.util.UUID.randomUUID()}",path.substringAfterLast('.')) }
                chapterCards.preserveNumber(bookKey,before.cardNumberHighWaterMark)
                slots=removal?.slots().orEmpty()
                removal?.apply(transfer)
                val files=raVisual.deleteChapters(bookKey,chapterIndexes,rollbackFrom)
                val caches=targetChapters.map { audioCache.chapterDir(bookKey,it) }.filter(File::isDirectory)
                chapterCards.deleteChapters(bookKey,sourceKey,chapterIndexes,rollbackFrom,deferPlanRemoval=true)
                snapshot(bookKey).checkRuntime()
                journal.stage((files.filter(File::isFile) + removal?.files(base).orEmpty() + caches).distinct(),transfer)
                journal.mark()
            }
        } catch (e:Throwable) { journal.rollback();throw e }
        releaseCloud(slots)
        var failed=journal.recover()>0
        AudioPlanStore.delete(bookKey,urls,if (rollbackFrom==null) targetChapters.toSet() else null,rollbackFrom)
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
        designs.cancelBook(bookKey)
        require(BookMedia.validBook(bookKey))
        val journal=RemovalJournal(base,bookKey,database)
        imageTasks.revoke(bookKey)
        coordinator.stopBook(bookKey)
        soundscape.cancelBook(bookKey)
        AudioSynthRegistry.cancelBook(bookKey)
        val cloud = try {
            database.withTransaction {
                val slots = cloudSlots(bookKey)
                val directories = listOf(audioCache.bookDir(bookKey),portraits.dir(bookKey),File(base,"data/visual/$bookKey"))
                journal.stage(directories.map { it.absoluteFile }.filter(File::exists),emptyMap())
                clearBook(bookKey)
                urls.forEach { audioDownloads.deleteForBook(it) }
                journal.mark()
                slots
            }
        } catch (e:Throwable) { journal.rollback();throw e }
        withContext(NonCancellable) {
            releaseCloud(cloud)
            val clean=journal.recover()==0
            val plans=AudioPlanStore.deleteBook(bookKey)
            if (!clean || !plans) AppLog.putAnalysis("【资产维护】${bookName.ifBlank { bookKey }} 删除未完全清理，可重试")
            clean && plans
        }
        }
    }

    private suspend fun cloudSlots(book: String) = cardDao.voicesOfBook(book)
        .filter { it.cloudVoiceId.isNotBlank() }.map { it.designProviderId to it.cloudVoiceId }.distinct()

    private suspend fun releaseCloud(slots: List<Pair<String, String>>) {
        for ((provider, id) in slots) runCatching { designs.deleteCloudVoiceBestEffort(provider, id) }
            .onFailure { AppLog.putAnalysis("【云端清槽】待清理记录写入失败，请检查存储") }
    }

    private val app get() = audioCache.appContext()
    internal suspend fun snapshot(bookKey: String): ExportBookV7 {
        val cards = cardDao.allCards(bookKey)
        return ExportBookV7(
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
            segmentOverrides = buildDao.overridesOfBook(bookKey),
            userOverrides = planADao.overridesOfBook(bookKey),
        )
    }

    private suspend fun snapshots(keys: List<String>, options: BookZipExportOptions): List<BookZipSnapshot> {
        val root = TtsDirProvider.baseDir(app)
        return keys.distinct().map { bookKey ->
            val data = snapshot(bookKey)
            data.checkRuntime()
            val files = BookMedia.collect(root, data, options)
            BookZipSnapshot(BookMedia.portable(data, files, options), files)
        }
    }

    suspend fun estimateExportSizeBytes(bookKeys: List<String>, options: BookZipExportOptions) = withContext(Dispatchers.IO) {
        if (bookKeys.isEmpty()) ExportSizeBreakdown() else database.withTransaction { snapshots(bookKeys, options) }.estimate()
    }

    suspend fun exportBooksZip(books: List<String>, out: OutputStream, options: BookZipExportOptions = BookZipExportOptions()): Int =
        withContext(Dispatchers.IO) {
            require(books.isNotEmpty()) { "请选择要导出的书籍" }
            val keys = books.distinct().sorted()
            val generation = generationGate.generation()
            suspend fun write(index: Int) {
                if (index < keys.size) {
                    checkNotNull(generationGate.withPublication(keys[index],generation) { write(index+1) }) { "书籍已变更，请重新导出" }
                    return
                }
                val data = database.withTransaction { snapshots(keys, options) }
                data.forEach { it.book.validateForImport()?.let { reason -> error("${it.book.bookKey}：$reason") } }
                data.writeZip(out)
            }
            write(0)
            keys.size
        }

    suspend fun importBooksZip(input: InputStream): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            BookZipImport(TtsDirProvider.baseDir(app), app.cacheDir).use { staged ->
                val books = staged.prepare(input)
                // 先检查再停任务；锁内重验一次，防止并行导入或新发布造成跨书覆盖。
                database.withTransaction { validateOwners(books) }
                withBookLocks(books, 0) {
                    books.forEach { book ->
                        val key = book.bookKey
                        designs.cancelBook(key)
                        imageTasks.revoke(key)
                        coordinator.stopBook(key)
                        soundscape.cancelBook(key)
                        AudioSynthRegistry.cancelBook(key)
                    }
                    withContext(NonCancellable) {
                        val discarded = books.flatMap { cloudSlots(it.bookKey) }.distinct()
                        try {
                            database.withTransaction {
                                validateOwners(books)
                                books.forEach { book ->
                                    buildDao.identitiesOf(book.bookKey).forEach { audioDownloads.deleteForBook(it.bookUrl) }
                                    clearBook(book.bookKey)
                                    insertBook(book)
                                }
                                books.forEach { staged.swap(it.bookKey) }
                            }
                        } catch (e: Throwable) {
                            staged.rollback()
                            throw e
                        }
                        books.forEach { AudioPlanStore.deleteBook(it.bookKey) }
                        releaseCloud(discarded)
                    }
                }
                true to "已导入 ${books.size} 本书资产"
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            false to "书籍资产包导入失败，请检查文件完整性、格式与可用空间。\n${e.localizedMessage ?: e.javaClass.simpleName}"
        }
    }

    private suspend fun withBookLocks(books: List<ExportBookV7>, index: Int, block: suspend () -> Unit) {
        val book = books.getOrNull(index) ?: return block()
        val urls = (buildDao.identitiesOf(book.bookKey) + book.identities).mapTo(HashSet()) { it.bookUrl }
        generationGate.withDeletion(book.bookKey, urls) { withBookLocks(books, index + 1, block) }
    }

    private suspend fun validateOwners(books: List<ExportBookV7>) {
        val owners = HashMap<String, String>()
        books.forEach { book ->
            book.cards.forEach { card ->
                check(owners.put(card.internalId, book.bookKey).let { it == null || it == book.bookKey }) { "内部ID跨书重复" }
                check(cardDao.cardByInternalId(card.internalId)?.bookKey.let { it == null || it == book.bookKey }) { "内部ID与其他书冲突" }
            }
            book.identities.forEach { row ->
                check(owners.put("url/${row.bookUrl}", book.bookKey) == null) { "书籍 URL 跨书重复" }
                check(buildDao.getIdentity(row.bookUrl)?.bookKey.let { it == null || it == book.bookKey }) { "书籍URL已属于其他书" }
            }
            book.slices.map { it.analysisId }.distinct().forEach { id ->
                check(owners.put("slice/$id", book.bookKey) == null) { "切片 ID 跨书重复" }
                database.openHelper.writableDatabase.query("SELECT bookKey FROM ra_chapter_slice WHERE analysisId=? AND bookKey<>? LIMIT 1",
                    arrayOf(id, book.bookKey)).use { check(!it.moveToFirst()) { "切片 ID 与其他书冲突" } }
            }
            val ids = book.cardVersions.map { "ra_card_version" to it.id } + book.chapterCards.map { "ra_chapter_cards" to it.id } +
                book.cardLinks.map { "ra_card_link" to it.id } + book.cardChanges.map { "ra_card_change" to it.id } +
                book.analyses.map { "ra_chapter_analysis" to it.id } + book.segments.map { "ra_segment" to it.id } +
                book.directionPlans.map { "ra_direction_plan" to it.id } +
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
        directionDao.deletePlansOfBook(bookKey)
    }

    private suspend fun insertBook(book: ExportBookV7) {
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
        if (book.directionLines.isNotEmpty()) directionDao.upsertLines(book.directionLines)
        book.segmentOverrides.forEach { buildDao.upsertOverride(it) }
        book.userOverrides.forEach { planADao.upsertOverride(it) }
    }
}
