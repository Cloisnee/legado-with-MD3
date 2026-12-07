package io.legado.app.domain.usecase

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaDirectionGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.v4.RaAnalysis
import io.legado.app.domain.model.readaloud.v4.RaAnalysisStatus
import io.legado.app.domain.model.readaloud.v4.isTerminalFailure
import io.legado.app.domain.model.readaloud.v4.RaChapterState
import io.legado.app.domain.gateway.RaDirectionLine
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.SpeechAnalysisPipelineV4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/**
 * 开播计划结果：
 *  - [Ready] 本章身份分析就绪；
 *  - [QuickFallback] 允许的本地快速链（开着「先用默认声线出声」）；
 *  - [Blocked] 多角色必须等分析就绪但当前不可恢复：暂停并保留胶囊，绝不回退单声线。
 */
sealed interface PlanOutcome {
    data class Ready(val items: List<SpeechPlanItem>) : PlanOutcome
    data class QuickFallback(val items: List<SpeechPlanItem>, val notice: String? = null) : PlanOutcome
    data class Blocked(val reason: BlockReason, val message: String) : PlanOutcome
}

enum class BlockReason { NO_VERIFIED_MODEL, ANALYSIS_FAILED, TIMEOUT }

/**
 * 构建朗读会话的播放计划：
 *  1) 本章已有 V4 分析（RESOLVED）→ 读台词 + 导演行 → 按 characterId/发声方案出声；
 *  2) 未就绪 → 开着「先用默认声线出声」时走本地快速链；关闭时等待，不可恢复则阻断暂停。
 *
 * 文件真源已拔除：不再读取剧本文件、不再回填、不再按名字覆盖声线。
 */
class PrepareChapterSpeechPlanUseCase(
    private val buildSpeechPlan: BuildSpeechPlanUseCase,
    private val raBuild: RaBuildGateway,
    private val raDirection: RaDirectionGateway,
    private val catalog: ReadAloudCatalogRepository,
    private val pipeline: SpeechAnalysisPipelineV4,
    private val analysisConfig: AnalysisConfigStore,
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
        analysisContext: io.legado.app.help.readaloud.analysis.AiSchedulerContext? = null,
        prevChapterText: String = "",
        nextChapterText: String = "",
        blockedMessage: () -> String? = { null },
    ): PlanOutcome {
        fun blocked(reason: BlockReason, message: String): PlanOutcome.Blocked {
            onBlocked(message)
            return PlanOutcome.Blocked(reason, message)
        }
        if (paragraphs.isEmpty()) return PlanOutcome.Ready(emptyList())
        val chLabel = runCatching { catalog.chapterShortLabel(bookUrl, chapterIndex) }
            .getOrDefault("第${chapterIndex + 1}章")
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val cfg = runCatching { analysisConfig.load() }.getOrElse {
            if (it is CancellationException) throw it
            AnalysisConfigStore.Config()
        }
        // 没有书籍分析键就永远等不到分析结果：多角色模式直接阻断，不白等满超时。
        if (bookKey.isEmpty() && !cfg.fallbackDefaultVoice) {
            return blocked(
                BlockReason.ANALYSIS_FAILED,
                analysisFailedMessage(chLabel, "缺少书籍分析记录（bookKey 为空）"),
            )
        }
        suspend fun missingModel() = pipeline.missingCardModelReason(bookKey, sourceKey, chapterIndex, contentHash,
            paragraphs, prevChapterText, nextChapterText)
        val build = raBuild.getBuild(bookKey, sourceKey, chapterIndex)
        // 本次开播开始前的同正文快照：之后出现更新的 FAILED 即说明前台重试已失败落库。
        val waitingBuild = build?.takeIf { it.contentHash == contentHash }
        val terminalBuild = waitingBuild?.takeIf { it.isTerminalFailure }
        val initialAttempts = waitingBuild?.attempts ?: 0
        val initialUpdatedAt = waitingBuild?.updatedAt ?: 0L

        var analysis = runCatching {
            raBuild.getAnalysis(
                bookKey = bookKey,
                sourceKey = sourceKey,
                chapterIndex = chapterIndex,
                contentHash = contentHash,
                resolverVersion = SpeechAnalysisPipelineV4.RESOLVER_VERSION,
            )
        }.onFailure {
            if (it is CancellationException) throw it
            AppLog.put("读取 V4 分析失败: ${it.localizedMessage}", it)
        }.getOrNull()

        if (analysis != null && analysis.status == RaAnalysisStatus.RESOLVED) {
            readyItems(bookUrl, bookName, analysis, paragraphs, useMultiSpeaker, analysisContext)?.let { return it }
        }

        if (!cfg.fallbackDefaultVoice) {
            // 多角色必须等分析就绪：无模型 / 终局失败都在这里直接阻断，不白等 600s。
            val missing = missingModel()
            if (build?.state != RaChapterState.EXTRACTED && missing != null) {
                return blocked(BlockReason.NO_VERIFIED_MODEL, "$missing，已暂停朗读")
            }
            if (terminalBuild != null) {
                return blocked(
                    BlockReason.ANALYSIS_FAILED,
                    analysisFailedMessage(chLabel, terminalBuild.failReason),
                )
            }
            // 前台本次尝试在 prepare 前已失败落库：立即阻断，不等满超时（轮询内的同条件仍保留）。
            val failedThisAttempt = waitingBuild?.takeIf {
                attemptStartedAt > 0L && it.state == RaChapterState.FAILED && it.updatedAt >= attemptStartedAt
            }
            if (failedThisAttempt != null) {
                return blocked(
                    BlockReason.ANALYSIS_FAILED,
                    analysisFailedMessage(chLabel, failedThisAttempt.failReason),
                )
            }
        }

        if (analysis?.status == RaAnalysisStatus.FAILED) {
            AppLog.putAudio("【V4·$chLabel·开播】本章分析失败${if (cfg.fallbackDefaultVoice) " → 本地快速链" else ""}")
        }
        if (!cfg.fallbackDefaultVoice) {
            AppLog.putAudio("【V4·$chLabel·开播】等待身份分析（最长 ${cfg.waitAnalysisSec}s）")
            when (val waited = awaitAnalysisReady(bookKey, sourceKey, chapterIndex, contentHash,
                cfg.waitAnalysisSec * 1000L, initialAttempts, initialUpdatedAt, ::missingModel, blockedMessage)) {
                is WaitResult.Resolved -> {
                    analysis = waited.analysis
                    readyItems(bookUrl, bookName, waited.analysis, paragraphs, useMultiSpeaker, analysisContext)?.let { return it }
                }
                is WaitResult.Failed -> return blocked(
                    BlockReason.ANALYSIS_FAILED,
                    analysisFailedMessage(chLabel, waited.reason),
                )
                is WaitResult.MissingModel -> return blocked(
                    BlockReason.NO_VERIFIED_MODEL,
                    "${waited.reason}，已暂停朗读",
                )
                WaitResult.TimedOut -> return blocked(
                    BlockReason.TIMEOUT,
                    "$chLabel 等待分析超时（${cfg.waitAnalysisSec}s），已暂停朗读",
                )
            }
        }

        if (!cfg.fallbackDefaultVoice) {
            return blocked(BlockReason.ANALYSIS_FAILED, "$chLabel 分析结果为空，已暂停朗读")
        }
        AppLog.putAudio(
            "【V4·$chLabel·开播】分析未就绪 → 本地快速链（引号规则 + 默认对话声线；分析完成后重进本章切换）",
        )
        val local = pipeline.quickLocalSegments(paragraphs)
        return PlanOutcome.QuickFallback(
            buildSpeechPlan(bookKey, local, useMultiSpeaker),
            missingModel() ?: "本章分析尚未就绪，先用默认声线出声；分析完成后重进本章自动切换",
        )
    }

    private suspend fun readyItems(
        bookUrl: String,
        bookName: String,
        analysis: RaAnalysis,
        paragraphs: List<CanonicalSpeechParagraph>,
        useMultiSpeaker: Boolean,
        analysisContext: io.legado.app.help.readaloud.analysis.AiSchedulerContext?,
    ): PlanOutcome.Ready? {
        val chLabel = runCatching { catalog.chapterShortLabel(bookUrl, analysis.chapterIndex) }
            .getOrDefault("第${analysis.chapterIndex + 1}章")
        runCatching { pipeline.ensureLegacyForReady(bookUrl, bookName, analysis, paragraphs, analysisContext) }
            .onFailure { error ->
                if (error is CancellationException) throw error
                AppLog.putAnalysis("【V4·$chLabel·前台补做】${error.localizedMessage}", error)
            }
        val segments = runCatching { raBuild.segments(analysis.id) }.getOrDefault(emptyList())
        if (segments.isEmpty()) return null
        val plan = runCatching { raDirection.plan(analysis.id, LINE_MODULE) }.getOrNull()
        val lines = if (plan != null) {
            runCatching { raDirection.lines(plan.id) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        AppLog.putAnalysis("【V4·$chLabel·开播】身份就绪：消费 ${segments.size} 段")
        return PlanOutcome.Ready(buildSpeechPlan(bookKey = analysis.bookKey, segments = segments,
            useMultiSpeaker = useMultiSpeaker, emotionBySegment = lines.emotionMap(),
            instructionBySegment = lines.instructionMap()))
    }

    private sealed interface WaitResult {
        data class Resolved(val analysis: RaAnalysis) : WaitResult
        data class Failed(val reason: String) : WaitResult
        data class MissingModel(val reason: String) : WaitResult
        data object TimedOut : WaitResult
    }

    private suspend fun awaitAnalysisReady(
        bookKey: String,
        sourceKey: String,
        chapterIndex: Int,
        contentHash: String,
        timeoutMs: Long,
        initialAttempts: Int,
        initialUpdatedAt: Long,
        missingModel: suspend () -> String?,
        blockedMessage: () -> String?,
    ): WaitResult {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val analysis = runCatching {
                raBuild.getAnalysis(
                    bookKey = bookKey,
                    sourceKey = sourceKey,
                    chapterIndex = chapterIndex,
                    contentHash = contentHash,
                    resolverVersion = SpeechAnalysisPipelineV4.RESOLVER_VERSION,
                )
            }.getOrNull()
            if (analysis != null && analysis.status == RaAnalysisStatus.RESOLVED) return WaitResult.Resolved(analysis)
            val build = raBuild.getBuild(bookKey, sourceKey, chapterIndex)
            if (build?.contentHash == contentHash) {
                // 终局失败，或本次开播期间前台尝试已失败落库：立即阻断，不傻等满超时。
                if (build.isTerminalFailure) return WaitResult.Failed(build.failReason)
                if (build.state == RaChapterState.FAILED &&
                    (build.attempts > initialAttempts || build.updatedAt > initialUpdatedAt)
                ) return WaitResult.Failed(build.failReason)
            }
            if (build?.state != RaChapterState.EXTRACTED) {
                missingModel()?.let { return WaitResult.MissingModel(it) }
            }
            blockedMessage()?.let { return WaitResult.Failed(it) }
            if (System.currentTimeMillis() >= deadline) return WaitResult.TimedOut
            currentCoroutineContext().ensureActive()
            delay(1_000)
        }
    }

    private fun analysisFailedMessage(chLabel: String, reason: String): String =
        "$chLabel 分析失败" + reason.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty() +
            "，已暂停朗读（可在书籍管理重试，或开启「先用默认声线出声」）"

    private fun List<RaDirectionLine>.emotionMap(): Map<String, String> =
        mapNotNull { line -> line.emotionTag.takeIf { it.isNotBlank() }?.let { line.segmentId to it } }
            .toMap()

    private fun List<RaDirectionLine>.instructionMap(): Map<String, String> =
        mapNotNull { line -> line.instruction.takeIf { it.isNotBlank() }?.let { line.segmentId to it } }
            .toMap()

    companion object {
        const val LINE_MODULE = "LINE_PERFORMANCE"
    }
}
