package io.legado.app.domain.gateway

import io.legado.app.domain.model.readaloud.v4.RaAnalysis
import io.legado.app.domain.model.readaloud.v4.RaAttributeObservation
import io.legado.app.domain.model.readaloud.v4.RaChapterBuild
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaLocalMention
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.domain.model.readaloud.v4.RaRelationObservation
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.domain.model.readaloud.v4.RaSegmentOverride

/** 当前版本发布、只保留历史，或同 ID 已有更新结果。 */
enum class RaBuildPublication { PUBLISHED, HISTORY_ONLY, IGNORED }

/** 任务开始时的删除代次，以及正文快照是否仍匹配当前缓存。 */
data class RaBuildInput(
    val generation: Long,
    val matchesContent: () -> Boolean = { true },
    val reanalysisBase: RaChapterBuild? = null,
)

/** S1 逐号切片落库行（域层不依赖 Room 实体）。 */
data class RaSliceRow(
    val sliceNo: Int,
    val paragraphIndex: Int,
    val fragIndex: Int,
    val start: Int,
    val end: Int,
    val text: String,
    val speaker: String,
    val emotion: String,
    val instruction: String,
    val softFixed: Int,
)

/** 与观察包同一事务提交的阶段断点写（避免 READY 却缺引用坐标）。 */
data class RaCheckpointWrite(
    val stage: String,
    val semanticVersion: String,
    val inputFingerprint: String,
    val parentDigest: String = "",
    val payloadJson: String,
    val modelId: String = "",
)

data class RaIdentityCommit(
    val analysis: RaAnalysis,
    val build: RaChapterBuild,
    val expectedExtraction: RaChapterBuild? = null,
    val input: RaBuildInput? = null,
)

interface RaBuildGateway {

    fun generation(): Long

    fun canUseGeneration(bookKey: String, chapterIndex: Int, generation: Long): Boolean

    /** 文件 rename 与删除代次递增互斥；生产仓库持同一 deletionLock。 */
    fun publishIfGeneration(bookKey: String, chapterIndex: Int, generation: Long, publish: () -> Boolean): Boolean =
        canUseGeneration(bookKey, chapterIndex, generation) && publish()

    fun canResolveBookUrl(bookUrl: String, generation: Long): Boolean

    /**
     * 在同一写事务里筛选仍可发布的目标并执行其本地身份收敛、发声方案和章节提交。
     * [write] 只能使用通过验证的目标，模型调用和完成通知在事务外执行。
     */
    suspend fun <T> commitIdentity(
        targets: List<RaIdentityCommit>,
        write: suspend (List<RaIdentityCommit>) -> T,
    ): T

    /** 校验当前分析与任务代次，串行提交 Room 导演计划与其文件副本。 */
    suspend fun commitDirection(analysis: RaAnalysis, input: RaBuildInput, write: suspend () -> Unit): Boolean

    suspend fun getBuild(bookKey: String, sourceKey: String, chapterIndex: Int): RaChapterBuild?

    suspend fun builds(bookKey: String, sourceKey: String): List<RaChapterBuild>

    /** 只替换读取时的同一条状态（expected=null 表示尚无记录）。 */
    suspend fun transitionBuild(expected: RaChapterBuild?, next: RaChapterBuild, input: RaBuildInput? = null): Boolean

    /** 同响应仍有效的观察包和身份锚点；读取本身不领取或发布章节。 */
    suspend fun currentBatchAnalyses(
        bookKey: String,
        sourceKey: String,
        batchIds: Set<String>,
        excludedChapters: Set<Int>,
        generation: Long,
    ): List<RaAnalysis>

    suspend fun getAnalysis(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        resolverVersion: String,
    ): RaAnalysis?

    suspend fun analysisById(id: String): RaAnalysis?

    /** Restore the local correction first, optionally reuse a donor, and return the selected source key. */
    suspend fun reuseAnalysis(
        build: RaChapterBuild,
        resolverVersion: String,
        input: RaBuildInput,
        allowCrossSource: Boolean = true,
    ): String?

    suspend fun latestAnalysisForSource(bookKey: String, sourceKey: String, chapterIndex: Int): RaAnalysis?

    /** 分析包、有效指针、用户覆盖和观察在同一事务中发布；切片与断点同事务落库。 */
    suspend fun saveAnalysisBundle(
        analysis: RaAnalysis,
        segments: List<RaSegment>,
        localSpeakers: List<RaLocalSpeaker>,
        localMentions: List<RaLocalMention>,
        evidence: List<RaEvidence>,
        build: RaChapterBuild,
        attributes: List<RaAttributeObservation> = emptyList(),
        relations: List<RaRelationObservation> = emptyList(),
        expectedExtraction: RaChapterBuild? = null,
        input: RaBuildInput? = null,
        slices: List<RaSliceRow> = emptyList(),
        sliceSplitterVersion: String = "",
        sliceContentHash: String = "",
        checkpoint: RaCheckpointWrite? = null,
    ): RaBuildPublication

    /** Revise published automatic bindings inside the same identity commit, without publishing the chapter again. */
    suspend fun reviseBatchIdentity(
        analysis: RaAnalysis,
        generation: Long,
        speakers: List<RaLocalSpeaker>,
        attributes: List<RaAttributeObservation>,
        relations: List<RaRelationObservation>,
    )

    suspend fun segments(analysisId: String): List<RaSegment>

    /** 永久保存 S1 逐号切片；默认空实现供测试假网关使用。 */
    suspend fun saveChapterSlices(
        analysisId: String,
        bookKey: String,
        chapterIndex: Int,
        contentHash: String,
        splitterVersion: String,
        rows: List<RaSliceRow>,
    ) = Unit

    suspend fun publishedSliceTexts(bookKey: String): List<String> = emptyList()

    suspend fun segmentsOfChapter(bookKey: String, sourceKey: String, chapterIndex: Int): List<RaSegment>

    suspend fun lineCounts(bookKey: String, sourceKey: String): Map<Int, Int>

    suspend fun localSpeakers(analysisId: String): List<RaLocalSpeaker>

    suspend fun localMentions(analysisId: String): List<RaLocalMention>

    suspend fun evidence(analysisId: String): List<RaEvidence>

    suspend fun evidenceOfCharacter(bookKey: String, characterId: String, limit: Int = 6): List<RaEvidence>

    /**
     * 与身份绑定同一事务写逐句演绎（LINE_PERFORMANCE），避免事务内切线程。
     * 默认实现供测试假网关使用；真实仓库必须覆盖。
     */
    suspend fun saveLinePerformance(
        analysis: RaAnalysis,
        planId: String,
        lines: List<io.legado.app.domain.gateway.RaDirectionLine>,
    ): Boolean = false

    suspend fun overrides(bookKey: String, chapterIndex: Int): List<RaSegmentOverride>

    suspend fun updateLocalSpeakerResolution(
        localSpeakerId: String,
        characterId: String?,
        resolution: String,
    )

    suspend fun saveOverride(
        bookKey: String,
        chapterIndex: Int,
        paragraphIndex: Int,
        textHash: String,
        characterId: String?,
        narrator: Boolean,
        voiceProfileId: String? = null,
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
