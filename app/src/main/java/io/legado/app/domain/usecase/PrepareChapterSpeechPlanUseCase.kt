package io.legado.app.domain.usecase

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.repository.ChapterCardRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.audio.SoundscapeDirectorService
import io.legado.app.help.readaloud.cardfirst.CardFirstPipeline
import io.legado.app.help.readaloud.cardfirst.ChapterCardInput
import io.legado.app.help.readaloud.cardfirst.ScriptOutcome
import kotlinx.coroutines.CancellationException

sealed interface PlanOutcome {
    data class Ready(val items: List<SpeechPlanItem>) : PlanOutcome
    data class QuickFallback(val items: List<SpeechPlanItem>, val notice: String? = null) : PlanOutcome
    data class Blocked(val reason: BlockReason, val message: String) : PlanOutcome
}

enum class BlockReason { NO_VERIFIED_MODEL, ANALYSIS_FAILED, TIMEOUT }

/**
 * 开播计划：
 *  1) `SCRIPT_READY`（cards_v1.0）→ 读最终段 + 演绎行 → 一卡一行声线；
 *  2) 未就绪 → ensureScript（同章 owner 串行）并返回结果；
 *  3) 开「先用默认声线出声」时未就绪走本地快速链。
 *
 * `CARDS_READY` 永远不放行播放。
 */
class PrepareChapterSpeechPlanUseCase(
    private val buildSpeechPlan: BuildSpeechPlanUseCase,
    private val chapterCards: ChapterCardRepository,
    private val pipeline: CardFirstPipeline,
    private val analysisConfig: AnalysisConfigStore,
    private val catalog: ReadAloudCatalogRepository,
    private val soundscape: SoundscapeDirectorService,
    private val raBuild: RaBuildGateway,
) {

    suspend operator fun invoke(
        bookUrl: String,
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        paragraphs: List<CanonicalSpeechParagraph>,
        useMultiSpeaker: Boolean = true,
        bookName: String = "",
        attemptStartedAt: Long = 0L,
        onBlocked: (String) -> Unit = {},
        analysisContext: AiSchedulerContext? = null,
        prevChapterText: String = "",
        nextChapterText: String = "",
        blockedMessage: () -> String? = { null },
    ): PlanOutcome {
        fun blocked(reason: BlockReason, message: String): PlanOutcome.Blocked {
            onBlocked(message)
            return PlanOutcome.Blocked(reason, message)
        }
        if (paragraphs.isEmpty()) return PlanOutcome.Ready(emptyList())
        val label = runCatching { catalog.chapterShortLabel(bookUrl, chapterIndex) }
            .getOrDefault("第${chapterIndex + 1}章")
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val cfg = runCatching { analysisConfig.load() }.getOrElse {
            if (it is CancellationException) throw it
            AnalysisConfigStore.Config()
        }
        if (bookKey.isEmpty() && !cfg.fallbackDefaultVoice) {
            return blocked(
                BlockReason.ANALYSIS_FAILED,
                "【朗读准备·$label】缺少书籍分析记录（bookKey 为空），已暂停朗读",
            )
        }
        val input = ChapterCardInput(
            bookUrl = bookUrl,
            bookName = bookName,
            bookKey = bookKey,
            sourceKey = sourceKey,
            chapterIndex = chapterIndex,
            chapterLabel = label,
            contentHash = contentHash,
            paragraphs = paragraphs,
            prevText = prevChapterText,
            nextText = nextChapterText,
            generation = raBuild.generation(),
            fence = analysisContext?.fence,
            canDispatch = analysisContext?.canDispatch ?: { true },
        )
        chapterCards.reusePublishedSource(bookKey, sourceKey, chapterIndex, contentHash, input.generation) {
            SpeechIdentity.chapterContentHash(paragraphs) == contentHash
        }
        val build = chapterCards.build(bookKey, sourceKey, chapterIndex)
        val ready = build?.takeIf { it.state == "SCRIPT_READY" && it.contentHash == contentHash }
        if (ready != null) {
            readyItems(bookUrl, bookName, bookKey, sourceKey, chapterIndex, contentHash, ready.analysisId.orEmpty(), paragraphs, useMultiSpeaker, analysisContext)
                ?.let { return it }
        }
        if (!useMultiSpeaker) {
            val local = pipeline.quickLocalSegments(input).map { it.toDomain() }
            return PlanOutcome.Ready(buildSpeechPlan(bookKey, local, useMultiSpeaker = false))
        }

        if (!cfg.fallbackDefaultVoice) {
            val missing = pipeline.missingCardModelReason(bookKey, sourceKey, chapterIndex, contentHash)
            if (missing != null && build?.state != "SCRIPT_READY") {
                return blocked(BlockReason.NO_VERIFIED_MODEL, "【朗读准备·$label】$missing，已暂停朗读")
            }
            if (build?.state == "FAILED" && build.contentHash == contentHash) {
                return blocked(
                    BlockReason.ANALYSIS_FAILED,
                    "【朗读准备·$label】分析失败（${build.failReason}），已暂停朗读",
                )
            }
            blockedMessage()?.let { return blocked(BlockReason.ANALYSIS_FAILED, it) }
            when (val outcome = pipeline.ensureScript(input, AiPriority.P0_CURRENT)) {
                is ScriptOutcome.Ready -> {
                    val current = chapterCards.build(bookKey, sourceKey, chapterIndex)
                    if (current?.state == "SCRIPT_READY") {
                        readyItems(
                            bookUrl, bookName, bookKey, sourceKey, chapterIndex, contentHash,
                            current.analysisId.orEmpty(), paragraphs, useMultiSpeaker, analysisContext,
                        )?.let { return it }
                    }
                    return blocked(BlockReason.ANALYSIS_FAILED, "【朗读准备·$label】剧本结果为空，已暂停朗读")
                }
                is ScriptOutcome.WaitingForModel -> {
                    val missingNow = pipeline.missingCardModelReason(bookKey, sourceKey, chapterIndex, contentHash)
                    return blocked(
                        if (missingNow != null) BlockReason.NO_VERIFIED_MODEL else BlockReason.ANALYSIS_FAILED,
                        "【朗读准备·$label】${outcome.reason}，已暂停朗读",
                    )
                }
                is ScriptOutcome.Failed -> return blocked(
                    BlockReason.ANALYSIS_FAILED,
                    "【朗读准备·$label】${outcome.reason}，已暂停朗读",
                )
                ScriptOutcome.Cancelled -> throw CancellationException("prepare cancelled")
                ScriptOutcome.Stale -> return blocked(
                    BlockReason.TIMEOUT,
                    "【朗读准备·$label】正文已变化，请重试",
                )
            }
        }

        AppLog.putAudio("【朗读准备·$label】剧本未就绪 → 本地快速链（默认对话声线）")
        val local = pipeline.quickLocalSegments(input).map { it.toDomain() }
        return PlanOutcome.QuickFallback(
            buildSpeechPlan(bookKey, local, useMultiSpeaker),
            pipeline.missingCardModelReason(bookKey, sourceKey, chapterIndex, contentHash)
                ?: "本章剧本尚未就绪，先用默认声线出声",
        )
    }

    private suspend fun readyItems(
        bookUrl: String,
        bookName: String,
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        analysisId: String,
        paragraphs: List<CanonicalSpeechParagraph>,
        useMultiSpeaker: Boolean,
        analysisContext: AiSchedulerContext?,
    ): PlanOutcome.Ready? {
        if (analysisId.isBlank()) return null
        val entities = chapterCards.scripts(analysisId)
        if (entities.isEmpty()) return null
        val lines: List<RaDirectionLineEntity> = chapterCards.lines(analysisId)
        val emotion = lines.mapNotNull { line ->
            line.emotionTag.takeIf { it.isNotBlank() }?.let { line.segmentId to it }
        }.toMap()
        val instruction = lines.mapNotNull { line ->
            line.instruction.takeIf { it.isNotBlank() }?.let { line.segmentId to it }
        }.toMap()
        val segments = entities.map { it.toDomain() }
        val label = runCatching { catalog.chapterShortLabel(bookUrl, chapterIndex) }
            .getOrDefault("第${chapterIndex + 1}章")
        runCatching {
            soundscape.ensureLegacyForReady(
                bookUrl = bookUrl,
                bookName = bookName,
                bookKey = bookKey,
                sourceKey = sourceKey,
                chapterIndex = chapterIndex,
                contentHash = contentHash,
                analysisId = analysisId,
                paragraphs = paragraphs,
                segments = entities,
                generation = raBuild.generation(),
                aiContext = analysisContext,
            )
        }.onFailure {
            if (it is CancellationException) throw it
            AppLog.putAnalysis("【音效与背景音·$label】准备失败：${it.localizedMessage}")
        }
        return PlanOutcome.Ready(
            buildSpeechPlan(
                bookKey = bookKey,
                segments = segments,
                useMultiSpeaker = useMultiSpeaker,
                emotionBySegment = emotion,
                instructionBySegment = instruction,
            ),
        )
    }

    companion object {
        const val LINE_MODULE = "LINE_PERFORMANCE"
    }
}

internal fun RaSegmentEntity.toDomain(): RaSegment = RaSegment(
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
