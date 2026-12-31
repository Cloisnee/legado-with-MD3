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
        recoverImportOrphans()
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

    private suspend fun impact(data: ExportBookV8, request: List<String>, titles: Map<Int, String>): DeleteImpact {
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
        suspend fun validateSnapshot(data: ExportBookV8) {
            val current = impact(data, preview.requested, titles)
            if (current != preview) throw StaleDeletion(current)
        }
        generationGate.withConfirmedDeletion(book,validate={
            check(journal.recover() == 0) { "状态待核对：仍有未完成的文件操作" }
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

    data class RemovalPreview(val affected: Int, val exclusive: List<Int>, val message: String, val stamp: String)

    suspend fun previewChapters(book: String, source: String, chapters: List<Int>, tail: Int?): RemovalPreview = database.withTransaction {
        val roots = buildDao.allBuildsOf(book)
        val selected = roots.filter { if (tail != null) it.chapterIndex >= tail else
            it.chapterIndex in chapters && it.sourceKey == source && it.state == "SCRIPT_READY" }
        val other = roots - selected.toSet()
        val exclusive = (selected.map { it.chapterIndex }.toSet() - other.map { it.chapterIndex }.toSet()).sorted()
        val selectedScripts = selected.mapNotNullTo(hashSetOf()) { it.analysisId }
        val overrides = buildDao.overridesOfBook(book).filter { if (tail == null) it.sourceKey == source && it.analysisId in selectedScripts else it.chapterIndex >= tail }
        val stamp = PublicationProof("delete").apply {
            add(book,source,tail,RaJsonCodec.encode(chapters.sorted()),RaJsonCodec.encode(roots.sortedBy { it.publicationId }),
                RaJsonCodec.encode(overrides),RaJsonCodec.encode(cardDao.voicesOfBook(book)),RaJsonCodec.encode(planADao.overridesOfBook(book)))
        }.finish()
        val message = if (tail == null) {
            "删除本来源所选 ${selected.size} 章的剧本及对应演绎、规划、分镜和可独占缓存；保留人物卡和其他来源。\n共享保留 ${selected.size-exclusive.size} 章，移除人工台词修改 ${overrides.size} 条；卡层待复核标记保留。"
        } else {
            val indexes = roots.filter { it.sourceKey == source && it.chapterIndex >= tail }.map { it.chapterIndex }.sorted()
            require(indexes.isNotEmpty() && indexes.first() == tail && indexes.zipWithNext().all { (a,b) -> b == a+1 }) { "仅可回滚连续尾章" }
            "全书尾部回滚（所有来源），移除 ${overrides.size} 条人工修改：\n" + selected.groupBy { it.sourceKey }.values.mapIndexed { index, rows ->
                "来源 ${index+1}${if(rows.first().sourceKey == source) "（当前）" else ""}：第${rows.minOf { it.chapterIndex }+1}–${rows.maxOf { it.chapterIndex }+1}章，共 ${rows.size} 章"
            }.joinToString("\n")
        }
        RemovalPreview(selected.size,exclusive,message,stamp)
    }

    suspend fun deleteChapters(
        bookKey: String,
        sourceKey: String,
        chapterIndexes: List<Int>,
        rollbackFrom: Int? = null,
        bookName: String = "",
        preview: RemovalPreview? = null,
    ): String = withContext(Dispatchers.IO) {
        val scope = preview ?: previewChapters(bookKey, sourceKey, chapterIndexes, rollbackFrom)
        if (scope.affected == 0) return@withContext "仅有名册或无有效剧本，未删除"
        val journal = RemovalJournal(base, bookKey, database)
        generationGate.withConfirmedDeletion(bookKey, validate = {
            check(journal.recover() == 0) { "状态待核对：仍有未完成的文件操作" }
            check(scope == previewChapters(bookKey,sourceKey,chapterIndexes,rollbackFrom)) { "章节已变化，请重新确认" }
        }) {
        val urls = buildDao.identitiesOf(bookKey).filter { rollbackFrom != null || it.sourceKey == sourceKey }.mapTo(LinkedHashSet()) { it.bookUrl }
        val targetChapters = if (rollbackFrom != null) {
            (chapterCardDao.ofBook(bookKey).map { it.chapterIndex } +
                buildDao.allBuildsOf(bookKey).map { it.chapterIndex } +
                audioCache.listChapters(bookKey) + raVisual.visualChaptersOfBook(bookKey))
                .filter { it >= rollbackFrom }.distinct().sorted()
        } else scope.exclusive
        imageTasks.revoke(bookKey)
        coordinator.stopBook(bookKey)
        designs.cancelBook(bookKey)
        soundscape.cancelBook(bookKey)
        AudioSynthRegistry.cancelBook(bookKey)
        var slots=emptyList<Pair<String,String>>()
        try {
            database.withTransaction {
                val before=snapshot(bookKey)
                before.checkRuntime()
                check(scope == previewChapters(bookKey,sourceKey,chapterIndexes,rollbackFrom)) { "章节已变化，请重新确认" }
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
                val files=if (targetChapters.isEmpty()) emptyList() else raVisual.deleteChapters(bookKey,targetChapters,rollbackFrom)
                val caches=targetChapters.map { audioCache.chapterDir(bookKey,it) }.filter(File::isDirectory)
                chapterCards.deleteChapters(bookKey,sourceKey,chapterIndexes,rollbackFrom,deferPlanRemoval=true)
                snapshot(bookKey).checkRuntime()
                journal.stage((files.filter(File::isFile) + removal?.files(base).orEmpty() + caches).distinct(),transfer)
                journal.mark()
            }
        } catch (e: Throwable) {
            val committed = withContext(NonCancellable) {
                try {
                    if (journal.committed()) true else { journal.rollback(); false }
                } catch (recovery: Throwable) {
                    e.addSuppressed(recovery)
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    throw IllegalStateException("状态待核对：保留恢复清单，禁止重复删除", e)
                }
            }
            if (!committed || e is kotlinx.coroutines.CancellationException) throw e
        }
        withContext(NonCancellable) {
        var failed = runCatching { releaseCloud(slots) }.isFailure
        if (journal.recover() > 0) failed = true
        if (targetChapters.isNotEmpty()) runCatching { AudioPlanStore.delete(bookKey,urls,if (rollbackFrom==null) targetChapters.toSet() else null,rollbackFrom) }.onFailure { failed = true }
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
        val result = if (failed) "已删除 ${scope.affected} 章，仍有资源待清理" else "已${if (rollbackFrom != null) "回滚" else "删除本来源剧本"} ${scope.affected} 章"
        AppLog.putAnalysis("【资产维护】$result")
        result
        }
        }
    }

    suspend fun deleteBook(bookKey: String, bookName: String): Boolean = withContext(Dispatchers.IO) {
        val urls = buildDao.identitiesOf(bookKey).mapTo(LinkedHashSet()) { it.bookUrl }
        generationGate.withDeletion(bookKey, urls) {
        designs.cancelBook(bookKey)
        require(BookMedia.validBook(bookKey))
        val journal=RemovalJournal(base,bookKey,database)
        check(journal.recover() == 0) { "状态待核对：仍有未完成的文件操作" }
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
        designs.reconcileClones()
        for ((provider, id) in slots) runCatching { designs.deleteCloudVoiceBestEffort(provider, id) }
            .onFailure { AppLog.putAnalysis("【云端清槽】待清理记录写入失败，请检查存储") }
    }

    private val app get() = audioCache.appContext()
    private data class ImportSession(val archive: File, val hash: String, val keys: List<String>, val target: String)
    private val importSessions = java.util.concurrent.ConcurrentHashMap<String, ImportSession>()
    private val recovered by lazy {
        val suffix = Regex("[0-9a-f-]{36}")
        for (file in app.cacheDir.listFiles().orEmpty()) {
            if (file.name.startsWith("ra_import_preview_") && file.extension == "zip" &&
                suffix.matches(file.nameWithoutExtension.removePrefix("ra_import_preview_"))) file.delete()
            if (file.name.startsWith("ra_import_staging_") && suffix.matches(file.name.removePrefix("ra_import_staging_")) &&
                file.canonicalFile == file.absoluteFile) file.deleteRecursively()
        }
        File(base, "data").listFiles().orEmpty().filter {
            it.name.startsWith(".ra_import_") && suffix.matches(it.name.removePrefix(".ra_import_")) &&
                !File(it,"backup").exists() && it.canonicalFile == it.absoluteFile
        }.forEach { it.deleteRecursively() }
    }
    private fun recoverImportOrphans() = recovered

    private suspend fun hash(file: File): String = file.inputStream().use {
        transferBookBytes(it, object : OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        })
    }

    private suspend fun target(books: List<ExportBookV8>, impacts: MutableList<String>? = null): String = database.withTransaction {
        validateOwners(books)
        RaPlanARepository.digest(buildString {
            for (book in books) {
                val current = snapshot(book.bookKey)
                append(RaJsonCodec.encode(current))
                val paths = bookFiles(base, book.bookKey).associateBy { it.relativeTo(base).path }
                for ((path, file) in paths) append(path).append(':').append(hash(file)).append(';')
                impacts?.add(importImpact(current, book, paths.keys))
            }
        })
    }

    suspend fun previewBooksZip(input: InputStream): BookImportPreview {
        val token = java.util.UUID.randomUUID().toString()
        val archive = File(app.cacheDir, "ra_import_preview_$token.zip")
        try {
            return withContext(Dispatchers.IO) {
                recoverImportOrphans()
                val digest = archive.outputStream().use { transferBookBytes(input, it, 16L shl 30) }
                BookZipImport(base, app.cacheDir).use { stage ->
                    val books = stage.prepare(archive)
                    val impacts = mutableListOf<String>()
                    val state = target(books, impacts)
                    importSessions[token] = ImportSession(archive, digest, books.map { it.bookKey }, state)
                    BookImportPreview(token, impacts.joinToString("\n\n"))
                }
            }
        } catch (e: Throwable) { importSessions.remove(token); archive.delete(); throw e }
    }

    fun cancelImportPreview(token: String) { importSessions.remove(token)?.archive?.delete() }

    suspend fun confirmImportBooksZip(token: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val session = importSessions.remove(token) ?: return@withContext false to "预览已失效，请重新选择文件"
        try {
            BookZipImport(base, app.cacheDir).use { stage ->
                val locked = session.keys.associateWith { buildDao.identitiesOf(it).mapTo(mutableSetOf()) { row -> row.bookUrl } }
                lateinit var prepared: List<ExportBookV8>
                generationGate.withConfirmedReplacement(locked, validate = {
                    check(session.archive.isFile && hash(session.archive) == session.hash) { "资产包已变化，请重新预览" }
                    val books = stage.prepare(session.archive)
                    check(books.map { it.bookKey } == session.keys) { "书籍不匹配，请重新预览" }
                    books.forEach { b -> locked.getValue(b.bookKey).addAll(b.identities.map { it.bookUrl }) }
                    prepared = books.map { stage.prepareForCommit(it) }
                    check(hash(session.archive) == session.hash && target(books) == session.target) { "书籍资产已变化，请重新预览" }
                    currentCoroutineContext().ensureActive()
                }) {
                    prepared.forEach { book ->
                        designs.cancelBook(book.bookKey); imageTasks.revoke(book.bookKey); coordinator.stopBook(book.bookKey)
                        soundscape.cancelBook(book.bookKey); AudioSynthRegistry.cancelBook(book.bookKey)
                    }
                    withContext(NonCancellable) {
                        val discarded = prepared.flatMap { cloudSlots(it.bookKey) }.distinct()
                        try {
                            database.withTransaction {
                                validateOwners(prepared)
                                prepared.forEach { book ->
                                    buildDao.identitiesOf(book.bookKey).forEach { audioDownloads.deleteForBook(it.bookUrl) }
                                    clearBook(book.bookKey); insertBook(book)
                                    val readBack = snapshot(book.bookKey)
                                    readBack.checkRuntime()
                                    book.ledger().requireMatches(readBack.copy(mediaBytes = book.mediaBytes,mediaSha256 = book.mediaSha256).ledger())
                                }
                                prepared.forEach { stage.swap(it.bookKey) }
                            }
                        } catch (e: Throwable) { stage.rollback(); throw e }
                        prepared.forEach { AudioPlanStore.deleteBook(it.bookKey) }
                        releaseCloud(discarded)
                    }
                }
                true to "已导入 ${prepared.size} 本书资产"
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { false to "导入失败：${e.localizedMessage ?: e.javaClass.simpleName}" }
        finally { session.archive.delete() }
    }

    internal suspend fun snapshot(bookKey: String): ExportBookV8 {
        val cards = cardDao.allCards(bookKey)
        return ExportBookV8(
            bookKey = bookKey,
            cardNumberHighWaterMark = chapterCards.nextCardNumber(bookKey) - 1,
            identities = buildDao.identitiesOf(bookKey),
            cards = cards,
            cardVersions = cardDao.versionsOfBook(bookKey),
            chapterCards = chapterCardDao.ofBook(bookKey),
            originals = chapterCardDao.originals(bookKey),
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
        val frozen = database.withTransaction { keys.distinct().map { snapshot(it) } }
        return frozen.map { data ->
            val bookKey = data.bookKey
            data.checkRuntime()
            val files = BookMedia.collect(root, data, options)
            val portable = BookMedia.portable(data, files, options).copy(mediaBytes = files.mapValues { it.value.length() },
                mediaSha256 = files.mapValues { hash(it.value) })
            portable.validateForImport()?.let { error("$bookKey：$it") }
            BookMedia.validate(portable)
            val retained = portable.cardVoices.filter { it.localRefPath.isNotBlank() }.map { it.internalCardId }.toSet()
            val omitted = data.cardVoices.filter { it.voiceMode != "pool" && it.internalCardId !in retained }
                .map { "${data.identities.firstOrNull()?.bookName.orEmpty()} · ${data.actorLabel(it.internalCardId)}" }
            BookZipSnapshot(portable, files, omitted)
        }
    }

    suspend fun estimateExportSizeBytes(bookKeys: List<String>, options: BookZipExportOptions) = withContext(Dispatchers.IO) {
        if (bookKeys.isEmpty()) ExportSizeBreakdown() else snapshots(bookKeys, options).estimate()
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
                val data = snapshots(keys, options)
                data.forEach { it.book.validateForImport()?.let { reason -> error("${it.book.bookKey}：$reason") } }
                val expected = data.map { it.book.ledger() }
                val file = File.createTempFile("ra-export-", ".zip", app.cacheDir)
                try {
                    file.outputStream().use { data.writeZip(it) }
                    require(file.length() > 0L) { "空压缩包" }
                    BookZipImport(base, app.cacheDir).use { isolated ->
                        val decoded = isolated.prepare(file)
                        require(decoded.size == expected.size) { "书籍数量不符" }
                        expected.zip(decoded).forEach { (ledger, book) -> ledger.requireMatches(book.ledger()) }
                    }
                    file.inputStream().use { transferBookBytes(it, out) }
                    out.flush()
                } finally { file.delete() }
            }
            write(0)
            keys.size
        }

    private suspend fun validateOwners(books: List<ExportBookV8>) {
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
            (book.originals.map { it.cardBuildId } + book.analyses.map { it.id }).forEach { id ->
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
        chapterCardDao.deleteOriginals(bookKey)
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

    private suspend fun insertBook(book: ExportBookV8) {
        book.identities.forEach { buildDao.upsertIdentity(it) }
        if (book.cards.isNotEmpty()) cardDao.insertCards(book.cards)
        val watermark = maxOf(book.cardNumberHighWaterMark, book.cards.maxOfOrNull { it.cardNumber } ?: 0)
        if (watermark > 0) database.raPlanADao.upsertEvent(io.legado.app.data.entities.readaloud.RaIdentityEventEntity(
            id = java.util.UUID.nameUUIDFromBytes("${book.bookKey}|card-number-watermark".toByteArray(Charsets.UTF_8)).toString(),
            bookKey = book.bookKey, op = "CARD_NUMBER", afterJson = watermark.toString(), source = "SYSTEM",
            reason = "导入已发布正式编号水位",
        ))
        if (book.cardVersions.isNotEmpty()) cardDao.upsertVersions(book.cardVersions)
        book.originals.forEach { chapterCardDao.insertOriginal(it) }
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
