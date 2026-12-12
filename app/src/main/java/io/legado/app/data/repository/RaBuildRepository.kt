package io.legado.app.data.repository

import io.legado.app.data.dao.readaloud.ChapterCardDao
import io.legado.app.data.dao.readaloud.RaBuildDao
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaSegmentOverrideEntity
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaChapterBuild
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.domain.model.readaloud.v4.RaSegmentOverride
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 内容/删除代次保护与构建查询。人物卡与剧本发布在 ChapterCardRepository 的单一事务里完成；
 * 这里只保留“迟到任务不得复活已删除章节/书籍”的守卫。
 */
class RaBuildRepository(
    private val buildDao: RaBuildDao,
    private val chapterCardDao: ChapterCardDao,
    private val chapterCards: ChapterCardRepository,
    private val generationGate: RaBuildGenerationGate,
) : RaBuildGateway {

    override fun generation(): Long = generationGate.generation()

    override fun canUseGeneration(bookKey: String, chapterIndex: Int, generation: Long): Boolean =
        generationGate.isCurrent(bookKey, generation)

    override fun publishIfGeneration(
        bookKey: String,
        chapterIndex: Int,
        generation: Long,
        publish: () -> Boolean,
    ): Boolean = generationGate.publishFileIfCurrent(bookKey, generation, publish)

    override fun canResolveBookUrl(bookUrl: String, generation: Long): Boolean =
        generationGate.canResolve(bookUrl, generation)

    override suspend fun getBuild(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
    ): RaChapterBuild? = withContext(Dispatchers.IO) {
        buildDao.getBuild(bookKey, sourceKey, chapterIndex)?.toDomain()
    }

    override suspend fun builds(bookKey: String, sourceKey: String): List<RaChapterBuild> =
        withContext(Dispatchers.IO) {
            buildDao.builds(bookKey, sourceKey).map { it.toDomain() }
        }

    override suspend fun segments(analysisId: String): List<RaSegment> = withContext(Dispatchers.IO) {
        buildDao.segments(analysisId).map { it.toDomain() }
    }

    override suspend fun segmentsOfChapter(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
    ): List<RaSegment> = withContext(Dispatchers.IO) {
        val build = buildDao.getBuild(bookKey, sourceKey, chapterIndex)
        if (build?.state != "SCRIPT_READY") return@withContext emptyList()
        buildDao.segments(build.analysisId ?: return@withContext emptyList()).map { it.toDomain() }
    }

    override suspend fun lineCounts(bookKey: String, sourceKey: String): Map<Int, Int> =
        withContext(Dispatchers.IO) {
            buildDao.lineCounts(bookKey).associate { it.chapterIndex to it.lineCount }
        }

    override suspend fun chapterCardIds(bookKey: String, sourceKey: String, chapterIndex: Int): Set<String> =
        withContext(Dispatchers.IO) {
            val build = buildDao.getBuild(bookKey, sourceKey, chapterIndex) ?: return@withContext emptySet()
            val row = chapterCardDao.get(bookKey, sourceKey, chapterIndex, build.contentHash)
                ?: return@withContext emptySet()
            val array = org.json.JSONArray(row.cardIdsJson)
            (0 until array.length()).mapTo(LinkedHashSet()) { array.getString(it) }
        }

    override suspend fun publishedSliceTexts(bookKey: String): List<String> = withContext(Dispatchers.IO) {
        chapterCardDao.sliceTextsOfBook(bookKey)
    }

    override suspend fun overrides(bookKey: String, chapterIndex: Int): List<RaSegmentOverride> =
        withContext(Dispatchers.IO) {
            buildDao.overrides(bookKey, chapterIndex).map { it.toDomain() }
        }

    override suspend fun assignSegments(
        bookKey: String,
        chapterIndex: Int,
        segmentIds: List<String>,
        characterId: String?,
        displayName: String,
    ) = withContext(Dispatchers.IO) {
        if (segmentIds.isEmpty()) return@withContext
        buildDao.assignSegments(
            bookKey = bookKey,
            chapterIndex = chapterIndex,
            ids = segmentIds,
            characterId = characterId,
            roleType = if (characterId == null) "narrator" else "character",
            surfaceName = displayName,
            updatedAt = System.currentTimeMillis(),
        )
    }

    override suspend fun saveOverride(
        bookKey: String,
        chapterIndex: Int,
        paragraphIndex: Int,
        textHash: String,
        characterId: String?,
        narrator: Boolean,
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        buildDao.upsertOverride(
            RaSegmentOverrideEntity(
                bookKey = bookKey,
                chapterIndex = chapterIndex,
                paragraphIndex = paragraphIndex,
                textHash = textHash,
                characterId = characterId,
                narrator = narrator,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    override suspend fun deleteChapters(
        bookKey: String,
        sourceKey: String,
        chapterIndexes: List<Int>,
        rollbackFrom: Int?,
        bookName: String,
    ) = withContext(Dispatchers.IO) {
        generationGate.withDeletion(bookKey) {
            chapterCards.deleteChapters(bookKey, sourceKey, chapterIndexes, rollbackFrom)
        }
        Unit
    }

    override suspend fun deleteBook(bookKey: String, bookName: String) = withContext(Dispatchers.IO) {
        val urls = buildDao.identitiesOf(bookKey).mapTo(LinkedHashSet()) { it.bookUrl }
        generationGate.withDeletion(bookKey, urls) { chapterCards.deleteBook(bookKey) }
        Unit
    }

    // ---------------- 域模型转换 ----------------

    private fun RaChapterBuildEntity.toDomain(): RaChapterBuild = RaChapterBuild(
        bookKey = bookKey,
        sourceKey = sourceKey,
        chapterIndex = chapterIndex,
        contentHash = contentHash,
        state = RaChapterState.fromStorage(state),
        analysisId = analysisId,
        failReason = failReason,
        attempts = attempts,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun RaSegmentEntity.toDomain(): RaSegment = RaSegment(
        id = id,
        analysisId = analysisId,
        bookKey = bookKey,
        chapterIndex = chapterIndex,
        paragraphIndex = paragraphIndex,
        start = start,
        end = end,
        chapterPosition = chapterPosition,
        text = text,
        roleType = SpeechRoleType.fromStorage(roleType),
        seq = seq,
        characterId = characterId,
        surfaceName = surfaceName,
        source = SpeechResolutionSource.fromStorage(source),
        voiceEffect = voiceEffect,
        sliceNoStart = sliceNoStart,
        sliceNoEnd = sliceNoEnd,
        sliceNosJson = sliceNosJson,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun RaSegmentOverrideEntity.toDomain(): RaSegmentOverride = RaSegmentOverride(
        bookKey = bookKey,
        chapterIndex = chapterIndex,
        paragraphIndex = paragraphIndex,
        textHash = textHash,
        characterId = characterId,
        narrator = narrator,
    )
}
