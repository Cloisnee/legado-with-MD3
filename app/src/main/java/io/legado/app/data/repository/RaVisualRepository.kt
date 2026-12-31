package io.legado.app.data.repository

import android.app.Application
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.room.withTransaction
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaBookVisualStyleEntity
import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardFact
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import io.legado.app.help.readaloud.audio.AudioPlanItem
import io.legado.app.help.readaloud.audio.AudioTagCodec
import io.legado.app.help.readaloud.audio.SoundscapeDirectorService
import io.legado.app.help.readaloud.visual.VisualStyleCard
import io.legado.app.help.readaloud.visual.VisualStyleConfig
import io.legado.app.help.readaloud.visual.VisualStyleStore
import io.legado.app.help.readaloud.audio.AudioBgmPicker
import io.legado.app.help.readaloud.audio.AudioLibrary
import io.legado.app.help.readaloud.audio.AudioNetStore
import io.legado.app.help.readaloud.audio.SynthLane
import io.legado.app.help.readaloud.audio.AudioPlanStore
import java.io.File

class RaVisualRepository(
    private val database: AppDatabase,
    private val styles: VisualStyleStore,
    private val app: Application,
    private val catalog: ReadAloudCatalogRepository,
) {
    private val dao get() = database.raVisualDao
    private val direction get() = database.raDirectionDao

    internal suspend fun chapterLabels(book: String) = catalog.chapterShortLabelsByBookKey(book)
    suspend fun chapterLabel(book: String, chapter: Int) = catalog.visualChapterLabel(book, chapter)

    /** 历史版本一旦存在，连空字段也以当时为准，不能用最新头表补值。 */
    suspend fun cardVersion(book: String, owner: String, chapter: Int) =
        database.characterCardDao.versionAt(book, owner, chapter)?.takeIf { it.isCurrent }
            ?: database.characterCardDao.latestVersionBefore(book, owner, chapter)

    /** 只叠加用户对形态、画像设计的显式纠错，不从最新头表借用未来章节的外观。 */
    suspend fun atChapter(card: RaCardEntity, chapter: Int): RaCardEntity {
        val version = cardVersion(card.bookKey, card.internalId, chapter) ?: return card
        val frozen = card.copy(displayName = version.displayName, gender = version.gender, ageBand = version.ageBand,
            roleType = version.roleType, cardDocumentJson = version.cardDocumentJson)
        if (!card.userEdited) return frozen
        val edits = database.raPlanADao.overrides(card.bookKey, card.internalId)
            .filter { !it.deleted && (it.locked || it.updatedAt > version.createdAt) }.associateBy { it.fieldKey }
        val doc = runCatching { RaJsonCodec.decode<CardDocument>(version.cardDocumentJson) }.getOrNull() ?: return frozen
        val form = edits["bodyForm"]?.value?.takeIf { it.isNotBlank() }?.let {
            doc.base.bodyForm.copy(value = it.trim(), reason = "用户手动修改")
        } ?: doc.base.bodyForm
        fun edited(field: String, old: CardFact) = edits[field]?.value?.takeIf(String::isNotBlank)
            ?.let { old.copy(value = it.trim(), reason = "用户手动修改", refs = emptyList()) } ?: old
        val portraitOverride = edits["portraitDesign"]
        return frozen.copy(cardDocumentJson = RaJsonCodec.encode(doc.copy(base = doc.base.copy(
            bodyForm = form, gender = edited("gender", doc.base.gender), age = edited("age", doc.base.age)),
            portraitDesign = portraitOverride?.value ?: doc.portraitDesign,
            portraitSource = if (portraitOverride != null) "手动" else doc.portraitSource)))
    }

    data class EffectiveStyle(
        val card: VisualStyleCard,
        val row: RaBookVisualStyleEntity?,
        val bookAspect: String,
        val preferredAspect: String,
        val dialogSkinId: String,
    ) {
        val locked get() = row?.locked == true
    }

    suspend fun effectiveStyleForChapter(
        bookKey: String, chapterIndex: Int, snapshot: VisualStyleConfig? = null,
    ): EffectiveStyle {
        val catalog = snapshot ?: styles.load()
        val user = dao.userLockedStyle(bookKey)
        val row = user?.takeIf { it.locked } ?: dao.latestAiStyleAtOrBefore(bookKey, chapterIndex)
        val card = catalog.cards.find { it.id == row?.styleCardId }
            ?: catalog.cards.first { it.id == VisualStyleStore.DEFAULT }
        val aspect = user?.aspectMode.orEmpty()
        return EffectiveStyle(card, row, aspect, aspect.ifEmpty { catalog.defaultAspectMode },
            row?.dialogSkinOverride.orEmpty().ifBlank { card.dialogSkinId })
    }

    suspend fun saveAiStyleUpdate(bookKey: String, chapterIndex: Int, styleCardId: String,
        eraNote: String = "", reason: String = "") = database.withTransaction {
        require(chapterIndex >= 0)
        if (dao.userLockedStyle(bookKey)?.locked != true) {
            dao.saveStyle(RaBookVisualStyleEntity("vs_${bookKey}_ai_$chapterIndex", bookKey, chapterIndex,
                styleCardId, eraNote, reason = reason))
        }
    }

    private suspend fun changeUser(book: String, change: (RaBookVisualStyleEntity) -> RaBookVisualStyleEntity) =
        database.withTransaction {
            val row = dao.userLockedStyle(book) ?: RaBookVisualStyleEntity(
                "vs_${book}_user_-1", book, -1, VisualStyleStore.DEFAULT, source = "user")
            dao.saveStyle(change(row).copy(updatedAt = System.currentTimeMillis()))
        }

    suspend fun setUserBookStyleLock(bookKey: String, styleCardId: String) = changeUser(bookKey) {
        it.copy(styleCardId = styleCardId, locked = true)
    }

    suspend fun clearUserBookStyleLock(bookKey: String) = changeUser(bookKey) { it.copy(locked = false) }

    suspend fun setBookAspect(bookKey: String, aspect: String) = changeUser(bookKey) {
        require(aspect.isEmpty() || aspect in VisualStyleStore.aspects)
        it.copy(aspectMode = aspect)
    }

    suspend fun saveStoryboard(planId: String, shots: List<RaStoryboardShotEntity>) = database.withTransaction {
        require(shots.all { it.planId == planId })
        dao.deleteShots(planId)
        dao.saveShots(shots)
    }

    suspend fun assetsOfBook(bookKey: String) = dao.assetsOfBook(bookKey)
    fun displayImagePath(path:String):String = if(path.isBlank()) "" else {
        val file=File(path)
        if(file.isAbsolute) file.absolutePath else File(TtsDirProvider.baseDir(app),path).absolutePath
    }
    suspend fun asset(id:String)=dao.asset(id)
    suspend fun shot(id:String)=dao.shot(id)
    suspend fun insertAsset(row:RaVisualAssetEntity)=dao.insertAssetIfMissing(row)!=-1L
    suspend fun updateAsset(id:String,status:String,path:String,width:Int,height:Int,modelId:String,reason:String)=
        dao.updateGeneratedAsset(id,status,path,width,height,modelId,reason,System.currentTimeMillis())
    suspend fun failAsset(id:String,reason:String)=dao.failGeneratedAsset(id,reason,System.currentTimeMillis())
    suspend fun resetGeneratedAsset(id:String,prompt:String)=dao.resetGeneratedAsset(id,"PENDING",prompt,System.currentTimeMillis())
    suspend fun markAssetUser(id:String,path:String,width:Int,height:Int)=dao.updateUserAsset(id,path,width,height,System.currentTimeMillis())
    suspend fun setPortraitPathIfEmpty(id:String,path:String):Boolean = database.withTransaction {
        val card=database.characterCardDao.cardByInternalId(id)?:return@withTransaction false
        if(card.portraitPath.isNotBlank()) return@withTransaction false
        database.characterCardDao.replacePortraitIfSame(id,"",path,System.currentTimeMillis())==1
    }
    suspend fun setPortraitPathIfSame(id:String,oldPath:String,newPath:String):Boolean=
        database.characterCardDao.replacePortraitIfSame(id,oldPath,newPath,System.currentTimeMillis())==1
    suspend fun clearPortraitPathIfSame(id:String,path:String)=database.characterCardDao.replacePortraitIfSame(id,displayImagePath(path),"",System.currentTimeMillis())
    suspend fun updateShot(id:String,status:String,path:String,modelId:String,reason:String)=
        dao.updateShotGenerated(id,status,path,modelId,reason,System.currentTimeMillis())
    suspend fun failShot(id:String,reason:String)=dao.failShotGenerated(id,reason,System.currentTimeMillis())
    suspend fun updateShotPrompt(id:String,prompt:String)=dao.updateShotPrompt(id,prompt,System.currentTimeMillis())
    suspend fun claimShot(id:String, style:String)=dao.claimShot(id,style,System.currentTimeMillis())==1
    suspend fun markShotUser(id:String,path:String)=dao.updateShotUser(id,path,System.currentTimeMillis())
    suspend fun clearShotImage(id:String)=dao.clearShotImage(id,System.currentTimeMillis())

    fun observeShots(book: String, source: String, chapter: Int) =
        dao.observeShots(book, source, chapter, SoundscapeDirectorService.MODULE)

    fun userPortrait(book: String, owner: String): String =
        RaPortraitRepository(app).fileOf(book, owner).takeIf { it.isFile }?.absolutePath.orEmpty()

    data class ScriptCues(val audio: List<AudioPlanItem>, val shots: List<RaStoryboardShotEntity>) {
        private val byLine = audio.groupBy { it.para }
        fun tags(line: Int): String {
            val items = byLine[line] ?: return ""
            return AudioTagCodec.renderLine(
                items.firstOrNull { it.type == AudioTagCodec.TYPE_AMB }?.tag,
                items.filter { it.type == AudioTagCodec.TYPE_SFX }.map { AudioTagCodec.sfxValue(it.tag, it.delayMs) },
                items.firstOrNull { it.type == AudioTagCodec.TYPE_BGM }?.displayName,
            )
        }
        fun badge(line: Int) = shots.firstOrNull { it.startLine == line }?.let {
            "🎬 镜${it.shotNo} · ${it.cameraLabel} · ${it.typeLabel}"
        }.orEmpty()
    }

    suspend fun cues(analysisId: String?): ScriptCues = database.withTransaction {
        val plan = analysisId?.let { direction.plan(it, SoundscapeDirectorService.MODULE) }
        if (plan?.status != "READY") return@withTransaction ScriptCues(emptyList(), emptyList())
        val items = direction.audio(plan.id).map {
            AudioPlanItem(it.para, it.type, it.tag, it.desc, it.delayMs.toLong(), it.posRatio,
                it.hold, it.theme, it.scene, it.mood, it.speed, it.anchor)
        }
        ScriptCues(items, dao.shots(plan.id))
    }

    suspend fun chapterCues(book: String, source: String, chapter: Int) =
        cues(database.raBuildDao.getBuild(book, source, chapter)?.analysisId)

    internal data class PortraitSnapshot(
        val source: String, val analysis: String, val hash: String, val chapter: Int, val revision: Long,
        val style: EffectiveStyle, val card: RaCardEntity, val emotions: List<String>, val script: List<String>,
    )

    internal suspend fun sourceFor(book: String, chapter: Int): String = database.raBuildDao.allBuildsOf(book)
        .filter { it.chapterIndex == chapter && it.state == "SCRIPT_READY" }.map { it.sourceKey }.distinct()
        .singleOrNull() ?: error("请选择本书的目标章节和来源")

    /** Only the current published plan, style and active chapter roster qualify. Read published JSON outside Room locks. */
    internal suspend fun portraitSnapshot(book: String, source: String, chapter: Int, actor: String): PortraitSnapshot {
        require(chapter >= 0 && source.isNotBlank()) { "请先选择目标章节" }
        val missing = "请先完成本章视听规划"
        val cfg = styles.load()
        val builds = database.raBuildDao
        val row = database.withTransaction {
            val build = builds.getBuild(book, source, chapter)?.takeIf { it.state == "SCRIPT_READY" } ?: error(missing)
            val id = build.analysisId ?: error(missing)
            val analysis = builds.getAnalysisById(id) ?: error(missing)
            check(analysis.bookKey == book && analysis.chapterIndex == chapter && analysis.status == "RESOLVED" &&
                analysis.contentHash == build.contentHash && (analysis.sourceKey == source ||
                database.chapterCardDao.get(book, analysis.sourceKey, chapter, build.contentHash)?.cardBuildId?.let {
                    it == database.chapterCardDao.get(book, source, chapter, build.contentHash)?.cardBuildId
                } == true)) { missing }
            val plan = direction.plan(id, SoundscapeDirectorService.MODULE) ?: error(missing)
            check(plan.status == "READY" && plan.bookKey == book && plan.chapterIndex == chapter && plan.directorRevision > 0) { missing }
            val shots = dao.shots(plan.id)
            val segments = builds.segments(id)
            var start = 1
            shots.forEachIndexed { index, shot ->
                check(shot.bookKey == book && shot.analysisId == id && shot.chapterIndex == chapter && shot.shotNo == index + 1 &&
                    shot.startLine == start && shot.endLine in start..segments.size && shot.imagePrompt.isNotBlank()) { missing }
                start = shot.endLine + 1
            }
            check(shots.isNotEmpty() && start == segments.size + 1) { missing }
            val style = effectiveStyleForChapter(book, chapter, cfg)
            check(style.row != null && style.row.styleCardId == style.card.id && style.card.artPrompt.isNotBlank() &&
                cfg.cards.any { it.id == style.row.styleCardId }) { "本章没有可用画风" }
            val context = chapterVisualContext(book, source, chapter)
            check(actor in context.characters) { "该角色不在本章名册或分镜中" }
            val head = database.characterCardDao.cardByInternalId(actor)?.takeIf { it.bookKey == book && it.status == "ACTIVE" }
                ?: error("人物不存在")
            val version = cardVersion(book, actor, chapter)
            check(version != null || head.userEdited && head.currentChapter <= chapter) { "本章没有可用人物快照" }
            val frozen = atChapter(head, chapter)
            PortraitSnapshot(source, id, build.contentHash, chapter, plan.directorRevision, style, frozen,
                context.emotions[actor].orEmpty(), segments.map { "${it.id}:${it.characterId}:${it.roleType}:${it.updatedAt}" })
        }
        val published = builds.identitiesOf(book).filter { it.sourceKey == source }.any {
            val audio = AudioPlanStore.load(book, it.bookUrl, chapter)
            audio?.analysisId == row.analysis && audio.scriptHash == row.hash && audio.directorRevision == row.revision
        }
        check(published) { missing }
        return row
    }

    data class ChapterVisualContext(
        val characters: List<String>,
        val emotions: Map<String, List<String>>,
        val speaking: Set<String> = emotions.keys,
        internal val redirects: Map<String, String> = emptyMap(),
    )
    suspend fun chapterVisualContext(book: String, source: String, chapter: Int): ChapterVisualContext {
        val empty = ChapterVisualContext(emptyList(), emptyMap())
        val build = database.raBuildDao.getBuild(book, source, chapter)?.takeIf { it.state == "SCRIPT_READY" } ?: return empty
        val id = build.analysisId ?: return empty
        val links = database.characterCardDao.redirectsOfBook(book).filter { it.createdChapter <= chapter }
            .associate { it.fromCardId to it.toCardId }
        val active = database.characterCardDao.activeCards(book).mapTo(hashSetOf()) { it.internalId }
        val redirects = mutableMapOf<String, String>()
        fun resolve(raw: String): String? {
            var actor = raw
            val visited = mutableSetOf<String>()
            while (actor in links) {
                if (!visited.add(actor)) return null
                actor = links.getValue(actor)
            }
            if (actor !in active) return null
            if (raw != actor) redirects[raw] = actor
            return actor
        }
        val linePlan = direction.plan(id, "LINE_PERFORMANCE")
        val bySegment = linePlan?.let { direction.lines(it.id) }.orEmpty().associateBy { it.segmentId }
        val actors = linkedMapOf<String, MutableList<String>>()
        for (segment in database.raBuildDao.segments(id)) {
            if (segment.bookKey != book || segment.chapterIndex != chapter || segment.roleType != "character" ||
                segment.text.isBlank() || segment.surfaceName == "未指定角色") continue
            val actor = segment.characterId?.let(::resolve) ?: continue
            actors.getOrPut(actor) { mutableListOf() }.add(bySegment[segment.id]?.emotionTag.orEmpty())
        }
        val roster = LinkedHashSet(actors.keys)
        fun include(json: String) {
            runCatching { RaJsonCodec.decode<List<String>>(json) }.getOrNull()?.mapNotNullTo(roster, ::resolve)
        }
        database.chapterCardDao.get(book, source, chapter, build.contentHash)?.let { include(it.cardIdsJson) }
        direction.plan(id, SoundscapeDirectorService.MODULE)?.takeIf {
            it.status == "READY" && it.bookKey == book && it.chapterIndex == chapter
        }?.let { plan ->
            dao.shots(plan.id).filter { it.analysisId == id && it.bookKey == book && it.chapterIndex == chapter }
                .forEach { include(it.presentCardIdsJson) }
        }
        return ChapterVisualContext(roster.toList(), actors, actors.keys.toSet(), redirects)
    }

    data class Portrait(val id: String, val name: String, val path: String)

    data class Gallery(val portraits: List<Portrait>, val assets: List<RaVisualAssetEntity>)

    internal suspend fun archiveLabels(url: String) = catalog.sourceLabels(url).mapValues { (_,value) ->
        if (value.shortLabel in value.fullTitle) value.fullTitle else "${value.shortLabel} · ${value.fullTitle}"
    }

    suspend fun archiveCovers(book: String) = dao.covers(book).groupBy { it.internalCardId }.mapValues { (_, bases) ->
        displayImagePath((bases.firstOrNull { it.source == "user" } ?: bases.maxBy { it.appearanceVersion }).filePath)
    }

    internal suspend fun changedImages(book: String, ids: Set<String>) = ids.chunked(800)
        .flatMap { dao.changedImages(book, it) }.map { it.copy(filePath = displayImagePath(it.filePath)) }

    internal suspend fun personPages(book: String, id: String) = database.withTransaction {
        buildList {
            do {
                val page = dao.page(book, id, size)
                addAll(page.map { it.copy(filePath = displayImagePath(it.filePath)) })
            } while (page.size == 64)
        }
    }

    suspend fun gallery(book: String, thumbnails: Boolean = false): Gallery {
        // 同一帧的头像、图集和演进信号共用一次快照，避免生图完成时混入两次查询的结果。
        val (rows, cards) = database.withTransaction {
            (if (thumbnails) dao.thumbnails(book) else assetsOfBook(book)) to database.characterCardDao.actorIndex(book)
        }
        val assets = rows.map { it.copy(filePath = displayImagePath(it.filePath)) }
        val byPerson = assets.filter { it.kind == "portrait_base" && it.status == "READY" && it.filePath.isNotBlank() }
            .groupBy { it.internalCardId }
        val portraits = cards.map { card ->
            val bases = byPerson[card.internalId].orEmpty()
            val base = bases.firstOrNull { it.source == "user" } ?: bases.maxByOrNull { it.appearanceVersion }
            val hasAiBase = bases.any { it.source != "user" }
            val path = base?.filePath
                ?: card.portraitPath.takeIf { card.userEdited && !hasAiBase }
                    ?.let(::displayImagePath)?.takeIf { it.isNotBlank() && File(it).isFile }
                ?: userPortrait(book, card.internalId)
            Portrait(card.internalId, card.displayName, path)
        }
        return Gallery(portraits, assets)
    }

    suspend fun availability(item: AudioPlanItem): String {
        AudioLibrary.ensureLoaded(app)
        if (item.type == AudioTagCodec.TYPE_BGM) {
            return when (AudioBgmPicker.preview(app, AudioBgmPicker.queryOf(item))) {
                is AudioBgmPicker.BestPick.Local -> "本地库"
                is AudioBgmPicker.BestPick.Remote -> "云端词网"
                null -> "待合成"
            }
        }
        val lane = if (item.type == AudioTagCodec.TYPE_AMB) SynthLane.AMB else SynthLane.SFX
        val remote = AudioNetStore.lookupForLane(item.tag, lane)
        val names = listOfNotNull(item.tag, AudioNetStore.localAssetName(item.tag), remote?.name)
        return when {
            names.any { AudioLibrary.resolveForLane(app, it, lane) != null } -> "本地库"
            remote != null -> "云端词网"
            else -> "待合成"
        }
    }

    internal suspend fun clear(book: String, chapters: List<Int> = emptyList(), start: Int? = -1) {
        dao.deleteStyles(book, chapters, start)
        dao.deleteShots(book, chapters, start)
        dao.deleteAssets(book, chapters, start)
    }

    private fun directory(book: String): File {
        require(Regex("[A-Za-z0-9_-]+").matches(book))
        return File(TtsDirProvider.baseDir(app), "data/visual/$book")
    }

    suspend fun deleteChapters(bookKey: String, chapterIndexes: List<Int>, rollbackFrom: Int?): List<File> {
        val selected = if (rollbackFrom == null) chapterIndexes.filter { it >= 0 } else emptyList()
        fun removed(ch: Int) = ch in selected || (rollbackFrom != null && ch >= rollbackFrom)
        val shots=dao.shotsOfBook(bookKey)
        val assets=dao.assetsOfBook(bookKey)
        val rows=assets.associateBy { it.id }
        val remaining = database.raBuildDao.allSegmentsOf(bookKey).filterNot { removed(it.chapterIndex) }
        val lastSpeech = remaining.groupBy { it.characterId }.mapValues { (_,lines) -> lines.maxOf { it.chapterIndex } }
        val keep=mutableSetOf<String>()
        fun retain(row:RaVisualAssetEntity) {
            var cursor:RaVisualAssetEntity?=row
            while(cursor!=null && keep.add(cursor.id)) cursor=rows[cursor.referenceAssetId]
        }
        assets.filter { !removed(it.effectiveChapter) || it.source=="user" || rollbackFrom==null &&
            it.kind!="portrait_emotion" && (lastSpeech[it.internalCardId] ?: -1)>it.effectiveChapter }.forEach(::retain)
        val dropped=assets.filterNot { it.id in keep }
        val alive=(assets.filter { it.id in keep }.map { it.filePath } + shots.filterNot { removed(it.chapterIndex) }.map { it.imagePath }).toSet()
        val paths = shots.filter { removed(it.chapterIndex) }.map { it.imagePath } + dropped.map { it.filePath }
        for (row in dropped.sortedByDescending { it.appearanceVersion*2 + if(it.kind=="portrait_emotion") 1 else 0 }) {
            if (row.filePath.isNotBlank()) {
                clearPortraitPathIfSame(row.internalCardId,row.filePath)
                setPortraitPathIfSame(row.internalCardId,row.filePath,"")
            }
            dao.deleteAsset(row.id)
        }
        val styles=dao.stylesOfBook(bookKey).filter { it.source=="ai" }
        val visible=(remaining.map { it.chapterIndex } + shots.filterNot { removed(it.chapterIndex) }.map { it.chapterIndex } +
            assets.filter { it.id in keep }.map { it.effectiveChapter }).distinct()
        val required=visible.mapNotNull { ch -> styles.filter { it.effectiveChapter<=ch }.maxByOrNull { it.effectiveChapter }?.effectiveChapter }.toSet()
        dao.deleteStyles(bookKey,selected.filterNot { it in required },rollbackFrom)
        dao.deleteShots(bookKey,selected,rollbackFrom)
        val dir = directory(bookKey).canonicalFile
        return paths.filter { it.isNotBlank() && it !in alive }.map { File(TtsDirProvider.baseDir(app), it).canonicalFile }
            .filter { it.path.startsWith(dir.path + File.separator) }
    }

    suspend fun deleteBook(bookKey: String): Boolean {
        database.withTransaction { clear(bookKey) }
        val dir = directory(bookKey)
        return !dir.exists() || dir.deleteRecursively()
    }

    suspend fun imagesOfBook(bookKey:String):List<RaStoryboardShotEntity> = dao.shotsOfBook(bookKey)
    suspend fun visualChaptersOfBook(bookKey:String):List<Int> =
        (dao.shotsOfBook(bookKey).map{it.chapterIndex}+dao.assetsOfBook(bookKey).map{it.effectiveChapter}).distinct()
    data class Album(val portraits: List<String>, val shots: List<String>, val chapters: List<Int>)

    suspend fun album(book: String): Album? {
        val gallery = gallery(book)
        val frames = dao.shotsOfBook(book)
        val faces = (gallery.assets.map { it.filePath } + gallery.portraits.map { it.path }).filter(String::isNotBlank).distinct()
        if (gallery.assets.isEmpty() && frames.isEmpty() && faces.isEmpty()) return null
        return Album(faces, frames.mapNotNull { displayImagePath(it.imagePath).takeIf(String::isNotBlank) },
            frames.map { it.chapterIndex }.distinct())
    }

    suspend fun albumKey(book: String) = catalog.selectedCinemaBook(catalog.cinemaSources(), book)

    /** 这是选章范围而非发图许可。真正提交仍由 portraitSnapshot 重验人物、计划、画风和版本。 */
    internal suspend fun portraitChapters(book: String, source: String): List<Int> {
        val plans = dao.plannedChapters(book, source).associateBy { it.chapterIndex }
        if (plans.isEmpty()) return emptyList()
        val urls = database.raBuildDao.identitiesOf(book).filter { it.sourceKey == source }.mapTo(hashSetOf()) { it.bookUrl }
        return AudioPlanStore.publishedChapters(book, urls) { index, analysis, hash, revision ->
            val row = plans[index]
            row != null && row.analysisId == analysis && row.contentHash == hash && row.directorRevision == revision
        }
    }

    suspend fun albumChapters(book: String, source: String): Map<Int, String> {
        val url = database.raBuildDao.identitiesOf(book).firstOrNull { it.sourceKey == source }?.bookUrl
        val labels = url?.let { catalog.sourceLabels(it) }.orEmpty()
        return dao.publishedShots(book, source).associateWith {
            labels[it]?.shortLabel ?: io.legado.app.utils.ChapterLabels.of(null, it)
        }
    }

    @androidx.annotation.VisibleForTesting
    internal suspend fun clearAiImageFiles(bookKey:String):List<String> = database.withTransaction {
        val paths=dao.assetsOfBook(bookKey).filter{it.source!="user"&&it.filePath.isNotBlank()}.map{it.filePath}+
            dao.shotsOfBook(bookKey).filter{it.modelId!="user"&&it.imagePath.isNotBlank()}.map{it.imagePath}
        val now=System.currentTimeMillis()
        dao.assetsOfBook(bookKey).filter{it.source!="user"}.forEach{row->
            if(row.kind=="portrait_base"&&row.filePath.isNotBlank())
                database.characterCardDao.replacePortraitIfSame(row.internalCardId,displayImagePath(row.filePath),"",now)
            dao.updateGeneratedAsset(row.id,"PENDING","",0,0,"","",now)
        }
        dao.shotsOfBook(bookKey).filter{it.modelId!="user"}.forEach{dao.updateShotGenerated(it.id,"PLANNED","","","",System.currentTimeMillis())}
        paths.distinct()
    }
}

val RaStoryboardShotEntity.typeLabel get() = if (shotType == "cg") "CG" else "空镜"
val RaStoryboardShotEntity.cameraLabel get() = when (camera) {
    "push_in" -> "缓推"
    "pull_out" -> "缓拉"
    "pan_left" -> "左摇"
    "pan_right" -> "右摇"
    "shake_light" -> "轻震"
    "shake_heavy" -> "强震"
    "flash" -> "闪白定格"
    else -> "静止"
}
