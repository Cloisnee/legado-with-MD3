package io.legado.app.data.repository

import android.app.Application
import androidx.room.withTransaction
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaBookVisualStyleEntity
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
import java.io.File

class RaVisualRepository(
    private val database: AppDatabase,
    private val styles: VisualStyleStore,
    private val app: Application,
) {
    private val dao get() = database.raVisualDao
    private val direction get() = database.raDirectionDao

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
        eraNote: String = "", customArtSuffix: String = "", reason: String = "") = database.withTransaction {
        require(chapterIndex >= 0)
        if (dao.userLockedStyle(bookKey)?.locked != true) {
            dao.saveStyle(RaBookVisualStyleEntity("vs_${bookKey}_ai_$chapterIndex", bookKey, chapterIndex,
                styleCardId, eraNote, customArtSuffix, reason = reason))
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

    suspend fun replaceAppearanceSignals(book: String, chapter: Int, style: String, changes: Map<String, String>) {
        dao.clearPending(book, chapter)
        if (changes.isEmpty()) return
        val assets = assetsOfBook(book).groupBy { it.internalCardId }
        dao.saveAssets(changes.map { (id, summary) ->
            val prior = assets[id].orEmpty()
            val version = (prior.maxOfOrNull { it.appearanceVersion } ?: 0) + 1
            RaVisualAssetEntity("va_${book}_${id}_v${version}_平静", book, "portrait_appearance", id,
                version, chapter, styleCardId = style, changeSummary = summary, promptText = summary,
                referenceAssetId = prior.find { it.kind == "portrait_base" }?.id)
        })
    }

    suspend fun assetsOfBook(bookKey: String) = dao.assetsOfBook(bookKey)

    suspend fun shotsOfChapter(bookKey: String, chapterIndex: Int) =
        direction.latestPlan(bookKey, chapterIndex, SoundscapeDirectorService.MODULE)
            ?.takeIf { it.status == "READY" }?.let { dao.shots(it.id) }.orEmpty()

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

    data class Portrait(val id: String, val name: String, val path: String)

    suspend fun portraits(book: String): List<Portrait> {
        val photos = RaPortraitRepository(app)
        return dbCards(book).map { card ->
            Portrait(card.internalId, card.displayName,
                photos.fileOf(book, card.internalId).takeIf { it.isFile }?.absolutePath.orEmpty())
        }
    }

    private suspend fun dbCards(book: String) = database.characterCardDao.activeCards(book)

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
        val paths = dao.shotsOfBook(bookKey).filter { removed(it.chapterIndex) }.map { it.imagePath } +
            dao.assetsOfBook(bookKey).filter { removed(it.effectiveChapter) }.map { it.filePath }
        clear(bookKey, selected, rollbackFrom)
        val dir = directory(bookKey).canonicalFile
        return paths.filter { it.isNotBlank() }.map { File(TtsDirProvider.baseDir(app), it).canonicalFile }
            .filter { it.path.startsWith(dir.path + File.separator) }
    }

    suspend fun deleteBook(bookKey: String): Boolean {
        database.withTransaction { clear(bookKey) }
        val dir = directory(bookKey)
        return !dir.exists() || dir.deleteRecursively()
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
