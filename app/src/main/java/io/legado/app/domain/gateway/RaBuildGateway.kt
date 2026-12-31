package io.legado.app.domain.gateway

import io.legado.app.domain.model.readaloud.v4.RaChapterBuild
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.domain.model.readaloud.v4.RaSegmentOverride

/**
 * Room116 收缩后的构建网关：只保留内容/删除代次/构建查询/最终段读取。
 * 人物卡与剧本发布由 CardFirstPipeline + ChapterCardRepository 承担。
 */
interface RaBuildGateway {

    fun generation(): Long

    fun canUseGeneration(bookKey: String, chapterIndex: Int, generation: Long): Boolean

    /** 文件 rename 与删除代次递增互斥；生产仓库持同一 deletionLock。 */
    fun publishIfGeneration(
        bookKey: String,
        chapterIndex: Int,
        generation: Long,
        publish: () -> Boolean,
    ): Boolean = canUseGeneration(bookKey, chapterIndex, generation) && publish()

    fun canResolveBookUrl(bookUrl: String, generation: Long): Boolean

    suspend fun getBuild(bookKey: String, sourceKey: String, chapterIndex: Int): RaChapterBuild?

    suspend fun builds(bookKey: String, sourceKey: String): List<RaChapterBuild>

    suspend fun segments(analysisId: String): List<RaSegment>

    suspend fun segmentsOfChapter(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
    ): List<RaSegment>

    suspend fun lineCounts(bookKey: String, sourceKey: String): Map<Int, Int>

    suspend fun chapterCardIds(bookKey: String, sourceKey: String, chapterIndex: Int): Set<String>

    suspend fun publishedSliceTexts(bookKey: String): List<String>

    suspend fun overrides(bookKey: String, chapterIndex: Int): List<RaSegmentOverride>

    suspend fun assignSegments(bookKey: String, chapterIndex: Int, segmentIds: List<String>, characterId: String?, displayName: String, sourceKey: String? = null)

    suspend fun saveOverride(
        bookKey: String,
        chapterIndex: Int,
        paragraphIndex: Int,
        textHash: String,
        characterId: String?,
        narrator: Boolean,
    )

    suspend fun deleteChapters(
        bookKey: String,
        sourceKey: String,
        chapterIndexes: List<Int>,
        rollbackFrom: Int? = null,
        bookName: String = "",
    )

    suspend fun deleteBook(bookKey: String, bookName: String = "")
}
