package io.legado.app.data.repository

import androidx.room.withTransaction
import com.google.gson.Gson
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.readaloud.RaBuildDao
import io.legado.app.data.dao.readaloud.RaCharacterDao
import io.legado.app.data.entities.readaloud.RaAttributeObsEntity
import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaCharacterAliasEntity
import io.legado.app.data.entities.readaloud.RaCharacterEntity
import io.legado.app.data.entities.readaloud.RaCharacterRedirectEntity
import io.legado.app.data.entities.readaloud.RaEvidenceEntity
import io.legado.app.data.entities.readaloud.RaIdentityDecisionEntity
import io.legado.app.data.entities.readaloud.RaIdentityLinkEntity
import io.legado.app.data.entities.readaloud.RaLocalMentionEntity
import io.legado.app.data.entities.readaloud.RaLocalSpeakerEntity
import io.legado.app.data.entities.readaloud.RaRelationObsEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity
import io.legado.app.data.entities.readaloud.RaVoiceProfileEntity
import io.legado.app.data.entities.readaloud.RaUserOverrideEntity
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.dao.readaloud.RaDirectionDao
import io.legado.app.domain.gateway.RaBuildGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream

/**
 * 书籍级维护：删除章节分析 / 删除整书数据 / 人物出场重算 / 分析数据 JSON 导入导出。
 * 音频缓存与 Room 数据同一集合删除；不触碰书架中的 Book。
 */
class RaBookMaintenanceRepository(
    private val database: AppDatabase,
    private val buildDao: RaBuildDao,
    private val characterDao: RaCharacterDao,
    private val audioCache: ReadAloudAudioCacheRepository,
    private val catalog: ReadAloudCatalogRepository,
    private val buildGateway: RaBuildGateway,
    private val planA: RaPlanARepository,
    private val directionDao: RaDirectionDao,
) {

    data class ExportPackage(
        val schemaVersion: Int = 4,
        val books: List<BookData> = emptyList(),
    )

    data class BookData(
        val bookKey: String,
        val identities: List<RaBookIdentityEntity> = emptyList(),
        val builds: List<RaChapterBuildEntity> = emptyList(),
        val analyses: List<RaChapterAnalysisEntity> = emptyList(),
        val segments: List<RaSegmentEntity> = emptyList(),
        val localSpeakers: List<RaLocalSpeakerEntity> = emptyList(),
        val localMentions: List<RaLocalMentionEntity> = emptyList(),
        val evidence: List<RaEvidenceEntity> = emptyList(),
        val characters: List<RaCharacterEntity> = emptyList(),
        val aliases: List<RaCharacterAliasEntity> = emptyList(),
        val attributes: List<RaAttributeObsEntity> = emptyList(),
        val relations: List<RaRelationObsEntity> = emptyList(),
        val links: List<RaIdentityLinkEntity> = emptyList(),
        val decisions: List<RaIdentityDecisionEntity> = emptyList(),
        val redirects: List<RaCharacterRedirectEntity> = emptyList(),
        val voiceProfiles: List<RaVoiceProfileEntity> = emptyList(),
        val overrides: List<RaSegmentOverrideEntity> = emptyList(),
        val userOverrides: List<RaUserOverrideEntity> = emptyList(),
        val identityEvents: List<RaIdentityEventEntity> = emptyList(),
        val directionPlans: List<RaDirectionPlanEntity> = emptyList(),
        val directionLines: List<RaDirectionLineEntity> = emptyList(),
    )

    suspend fun deleteChapters(
        bookKey: String,
        sourceKey: String,
        bookName: String,
        chapterIndexes: Collection<Int>,
        rollback: Boolean,
    ) = withContext(Dispatchers.IO) {
        if (chapterIndexes.isEmpty()) return@withContext
        val floor = chapterIndexes.min()
        database.withTransaction {
            chapterIndexes.forEach { chapter -> planA.clearChapterInTransaction(bookKey, chapter) }
            buildGateway.deleteChapters(bookKey, sourceKey, chapterIndexes.toList(),
                rollbackFrom = floor.takeIf { rollback }, bookName = bookName)
            refreshCharacters(bookKey)
        }
        val audioTargets = if (rollback) {
            audioCache.listChapters(bookName).filter { it >= floor }
        } else {
            chapterIndexes.toList()
        }
        audioTargets.forEach { audioCache.deleteChapter(bookName, it) }
    }

    suspend fun deleteBook(bookKey: String, bookName: String) = withContext(Dispatchers.IO) {
        buildGateway.deleteBook(bookKey, bookName)
        if (bookName.isNotBlank()) audioCache.deleteBook(bookName)
    }

    suspend fun exportBooksJson(books: List<String>, out: OutputStream): Int = withContext(Dispatchers.IO) {
        val summaries = catalog.booksWithData()
        val selected = books.mapNotNull { name ->
            summaries.firstOrNull { it.name == name || it.bookKey == name }
        }.distinctBy { it.bookKey }
        if (selected.isEmpty()) return@withContext 0
        val packages = database.withTransaction { selected.map { exportBook(it.bookKey) } }
        out.bufferedWriter().use { writer ->
            writer.write(Gson().toJson(ExportPackage(books = packages)))
        }
        packages.size
    }

    suspend fun importBooksJson(input: InputStream): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        runCatching {
            val text = input.bufferedReader().use { it.readText() }
            val packageData = Gson().fromJson(text, ExportPackage::class.java)
                ?: return@runCatching false to "JSON 为空"
            if (packageData.schemaVersion != 4) {
                return@runCatching false to "不支持的 schemaVersion=${packageData.schemaVersion}"
            }
            var imported = 0
            database.withTransaction {
                packageData.books.forEach { book ->
                    importBook(book)
                    imported++
                }
            }
            true to "已导入 $imported 本书的分析数据"
        }.getOrElse {
            if (it is CancellationException) throw it
            false to "导入失败：${it.localizedMessage ?: it.javaClass.simpleName}"
        }
    }

    private suspend fun exportBook(bookKey: String): BookData {
        val characters = characterDao.allCharacters(bookKey)
        val redirects = characterDao.redirectsOfBook(bookKey)
        val plans = directionDao.plansOfBook(bookKey).filter { it.module == "LINE_PERFORMANCE" && it.status == "READY" }
        val planIds = plans.mapTo(HashSet()) { it.id }
        return BookData(
            bookKey = bookKey,
            identities = buildDao.identitiesOf(bookKey),
            builds = buildDao.allBuildsOf(bookKey),
            analyses = buildDao.allAnalysesOf(bookKey),
            segments = buildDao.allSegmentsOf(bookKey),
            localSpeakers = buildDao.localSpeakersOfBook(bookKey),
            localMentions = buildDao.localMentionsOfBook(bookKey),
            evidence = buildDao.evidenceOfBook(bookKey),
            characters = characters,
            aliases = characterDao.aliasesOfBook(bookKey),
            attributes = characterDao.attributesOfBook(bookKey),
            relations = characterDao.relationsOfBook(bookKey),
            links = characterDao.linksOfBook(bookKey),
            decisions = characterDao.decisionsOfBook(bookKey),
            redirects = redirects,
            voiceProfiles = characterDao.voiceProfilesOfBook(bookKey),
            overrides = buildDao.overridesOfBook(bookKey),
            userOverrides = database.raPlanADao.overridesOfBook(bookKey),
            identityEvents = database.raPlanADao.events(bookKey, Int.MAX_VALUE),
            directionPlans = plans,
            directionLines = directionDao.linesOfBook(bookKey).filter { it.planId in planIds },
        )
    }

    private suspend fun importBook(book: BookData) {
        validateBook(book)
        book.identities.forEach { buildDao.upsertIdentity(it) }
        book.builds.forEach { buildDao.upsertBuild(it) }
        book.analyses.forEach { buildDao.upsertAnalysis(it) }
        if (book.segments.isNotEmpty()) buildDao.upsertSegments(book.segments)
        if (book.localSpeakers.isNotEmpty()) buildDao.upsertLocalSpeakers(book.localSpeakers)
        if (book.localMentions.isNotEmpty()) buildDao.upsertLocalMentions(book.localMentions)
        if (book.evidence.isNotEmpty()) buildDao.upsertEvidence(book.evidence)
        book.characters.forEach { characterDao.upsertCharacter(it) }
        if (book.aliases.isNotEmpty()) characterDao.upsertAliases(book.aliases)
        book.attributes.forEach { characterDao.insertAttribute(it) }
        book.relations.forEach { characterDao.insertRelation(it) }
        book.links.forEach { characterDao.upsertLink(it) }
        book.decisions.forEach { characterDao.insertDecision(it) }
        book.redirects.forEach { characterDao.upsertRedirect(it) }
        book.voiceProfiles.forEach { characterDao.upsertVoiceProfile(it) }
        book.overrides.forEach { buildDao.upsertOverride(it) }
        book.userOverrides.forEach { database.raPlanADao.upsertOverride(it) }
        book.identityEvents.forEach { database.raPlanADao.upsertEvent(it) }
        book.directionPlans.forEach { plan ->
            val lines = book.directionLines.filter { it.planId == plan.id }
            directionDao.savePlan(plan, lines, emptyList(), emptyList())
        }
    }

    /** Complete validation precedes the first write, on the same Room transaction as the import. */
    private suspend fun validateBook(data: BookData) {
        val book = data.bookKey
        require(book.isNotBlank()) { "缺书籍标识" }
        fun checkRow(valid: Boolean, table: String) = require(valid) { "书籍 $book：$table 存在跨书、重复或悬垂引用" }
        fun <T> index(rows: List<T>, table: String, key: (T) -> String): Map<String, T> =
            rows.associateBy(key).also { checkRow(it.size == rows.size && "" !in it, table) }
        val analyses = index(data.analyses, "分析", RaChapterAnalysisEntity::id)
        val characters = index(data.characters, "人物", RaCharacterEntity::id)
        val speakers = index(data.localSpeakers, "发话人", RaLocalSpeakerEntity::id)
        val mentions = index(data.localMentions, "仅提及", RaLocalMentionEntity::id)
        val segments = index(data.segments, "台词", RaSegmentEntity::id)
        val evidence = index(data.evidence, "证物", RaEvidenceEntity::id)
        val decisions = index(data.decisions, "裁决", RaIdentityDecisionEntity::id)
        val events = index(data.identityEvents, "档案事件", RaIdentityEventEntity::id)
        val plans = index(data.directionPlans, "演绎计划", RaDirectionPlanEntity::id)
        fun actor(id: String?) = id == null || id in characters
        fun local(id: String, analysis: String? = null): Boolean =
            (speakers[id]?.analysisId ?: mentions[id]?.analysisId)?.let { analysis == null || analysis == it } == true
        fun proofs(ids: String) = jsonArrayToList(ids).all { it in evidence }
        val redirects = index(data.redirects, "重定向", RaCharacterRedirectEntity::fromCharacterId)
        for (row in data.identities) checkRow(row.bookKey == book &&
            buildDao.getIdentity(row.bookUrl)?.bookKey?.let { it == book } != false, "书源")
        for (row in data.builds) checkRow(row.bookKey == book && (row.analysisId == null ||
            analyses[row.analysisId]?.let { it.chapterIndex == row.chapterIndex && it.sourceKey == row.sourceKey } == true), "发布指针")
        for (row in data.analyses) checkRow(row.bookKey == book &&
            buildDao.getAnalysisById(row.id)?.bookKey?.let { it == book } != false, "分析")
        for (row in data.characters) checkRow(row.bookKey == book &&
            characterDao.character(row.id)?.bookKey?.let { it == book } != false, "人物")
        for (row in data.localSpeakers) checkRow(actor(row.characterId) && row.analysisId in analyses, "发话人")
        for (row in data.localMentions) checkRow(actor(row.characterId) && row.analysisId in analyses, "仅提及")
        for (row in data.segments) checkRow(row.bookKey == book && actor(row.characterId) &&
            analyses[row.analysisId]?.chapterIndex == row.chapterIndex &&
            (row.localSpeakerId == null || speakers[row.localSpeakerId]?.analysisId == row.analysisId), "台词")
        for (row in data.evidence) checkRow(row.bookKey == book && row.analysisId in analyses &&
            (row.subjectLocalId.isEmpty() || local(row.subjectLocalId, row.analysisId)) &&
            (row.objectLocalId.isEmpty() || local(row.objectLocalId, row.analysisId)), "证物")
        for (row in data.aliases) checkRow(row.bookKey == book && row.characterId in characters, "别名")
        for (row in data.attributes) checkRow(row.bookKey == book && row.characterId in characters &&
            (row.evidenceId.isEmpty() || row.evidenceId in evidence), "属性")
        for (row in data.relations) checkRow(row.bookKey == book && row.characterId in characters &&
            actor(row.targetCharacterId) && (row.evidenceId.isEmpty() || row.evidenceId in evidence), "关系")
        for (row in data.links) checkRow(row.bookKey == book && row.aCharacterId in characters &&
            row.bCharacterId in characters && row.aCharacterId != row.bCharacterId && proofs(row.evidenceIds) &&
            (row.decisionId.isEmpty() || row.decisionId in decisions), "身份边")
        for (row in data.decisions) checkRow(row.bookKey == book && local(row.localSpeakerId) && actor(row.chosenCharacterId) &&
            jsonArrayToList(row.candidateIds).all { it in characters } && proofs(row.evidenceIds), "裁决")
        for (row in data.redirects) {
            checkRow(row.fromCharacterId in characters && row.toCharacterId in characters, "重定向")
            val visited = hashSetOf(row.fromCharacterId)
            var next: String? = row.toCharacterId
            while (next != null) {
                checkRow(visited.add(next), "重定向环")
                next = redirects[next]?.toCharacterId
            }
        }
        for (row in data.voiceProfiles) checkRow(row.bookKey == book && row.characterId in characters, "发声方案")
        for (row in data.overrides) checkRow(row.bookKey == book && actor(row.characterId), "逐句覆盖")
        for (row in data.userOverrides) checkRow(row.bookKey == book && row.subjectKey in characters, "用户覆盖")
        for (row in data.identityEvents) checkRow(row.bookKey == book &&
            (row.revertedBy.isEmpty() || row.revertedBy in events) && jsonArrayToList(row.dependencyIds).all { it in events }, "档案事件")
        for (row in data.directionPlans) checkRow(row.bookKey == book && row.module == "LINE_PERFORMANCE" &&
            analyses[row.analysisId]?.chapterIndex == row.chapterIndex, "演绎计划")
        for (row in data.directionLines) checkRow(plans[row.planId]?.analysisId?.let { it == segments[row.segmentId]?.analysisId } == true,
            "演绎行")
        val incoming = data.userOverrides.associateBy { it.subjectKey to it.fieldKey }
        checkRow(incoming.size == data.userOverrides.size, "用户覆盖")
        for (local in database.raPlanADao.overridesOfBook(book).filter { it.locked || it.deleted }) {
            val row = incoming[local.subjectKey to local.fieldKey]
            if (local.subjectKey !in characters && row == null) continue
            require(row != null && row.revision >= local.revision && row.value == local.value &&
                row.locked == local.locked && row.deleted == local.deleted) { "书籍 $book：本地用户锁冲突（${local.fieldKey}）" }
        }
    }

    private suspend fun refreshCharacters(bookKey: String) {
        characterDao.allCharacters(bookKey).forEach { character ->
            val aggregate = buildDao.appearanceOf(character.id)
            if (aggregate.lineCount <= 0 && character.status != "MERGED" && !character.userEdited &&
                database.raPlanADao.overrides(bookKey, character.id).isEmpty() &&
                buildDao.localMentionsOfBook(bookKey).none { it.characterId == character.id }
            ) {
                characterDao.deleteRedirectsForCharacter(character.id)
                characterDao.deleteLinksForCharacter(bookKey, character.id)
                characterDao.deleteDecisionsByChosenCharacter(character.id)
                characterDao.deleteVoiceProfilesOfCharacter(character.id)
                characterDao.deleteAliasesOfCharacter(character.id)
                characterDao.deleteAttributes(character.id)
                characterDao.deleteRelations(character.id)
                characterDao.deleteCharacter(character.id)
            } else {
                val first = aggregate.firstChapter ?: character.firstChapter
                val last = aggregate.lastChapter ?: character.lastChapter
                characterDao.refreshAppearance(
                    id = character.id,
                    firstChapter = first,
                    lastChapter = last,
                    appearanceCount = aggregate.chapterCount,
                    updatedAt = System.currentTimeMillis(),
                )
            }
        }
    }
}
