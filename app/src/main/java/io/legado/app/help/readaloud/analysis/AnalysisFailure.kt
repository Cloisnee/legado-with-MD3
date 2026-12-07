package io.legado.app.help.readaloud.analysis

import io.legado.app.data.repository.AiModelRepository
import io.legado.app.domain.gateway.RaBuildInput

/** 四阶段分析的章节级/队列级失败归因，用于统一阻断文案与后台额度判定。 */
internal enum class CardFailure(val label: String) {
    NO_MODEL("未配置分析模型"),
    STALE("输入或配置已变更"),
    SHAPE("JSON 结构不符"),
    EVIDENCE("归属或证据不符"),
    INCOMPLETE("流未正常结束"),
    LENGTH("输出达到上限"),
    REFUSAL("模型拒答"),
    STREAM_ERROR("流内错误"),
    HTTP("HTTP 请求失败"),
    AUTH("鉴权失败"),
    RATE_LIMIT("429 限流"),
    NETWORK("网络中断"),
    TIMEOUT("请求超时"),
    PUBLICATION("章节提交失败"),
}

internal val nonChapterFailures = setOf(
    CardFailure.NO_MODEL,
    CardFailure.STALE,
    CardFailure.AUTH,
    CardFailure.RATE_LIMIT,
    CardFailure.PUBLICATION,
)

/** 四阶段主链（S1 剧本 + S2 观察）的模型队列快照与版本守卫。 */
internal class FourStageQueues(
    private val models: AiModelRepository,
) {
    data class Snapshot(
        val select: List<AiSpeechClient.ModelRef>,
        val observations: List<AiSpeechClient.ModelRef>,
        val current: () -> Boolean,
    ) {
        fun bind(input: RaBuildInput): RaBuildInput =
            input.copy(matchesContent = { current() && input.matchesContent() })

        fun missingReason(): String? = when {
            select.isEmpty() && observations.isEmpty() ->
                "阶段 1·剧本与阶段 2·人物观察 均未配置模型"
            select.isEmpty() -> "阶段 1·剧本 未配置模型"
            observations.isEmpty() -> "阶段 2·人物观察 未配置模型"
            else -> null
        }
    }

    suspend fun snapshot(): Snapshot {
        val revision = AiModelRepository.cardRevision.value
        return Snapshot(
            select = models.queueRefs("stage1"),
            observations = models.queueRefs("stage2"),
        ) {
            revision == AiModelRepository.cardRevision.value
        }
    }
}
