package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardExtraction
import io.legado.app.domain.model.readaloud.cards.ClosedScriptLine
import io.legado.app.domain.model.readaloud.cards.NewCard

/**
 * 历史窗/召回使用的卡视图：document 已按 asOf(N-1) 取本章以前有效快照；
 * lastAppearanceChapter 只统计窗口内实际出现/被提及的章。
 */
data class CardHistoryView(
    val internalId: String,
    val cardId: String,
    val displayName: String,
    val roleType: String,
    val gender: String,
    val ageBand: String,
    val aliases: List<String>,
    val document: CardDocument,
    val linkedCards: List<PromptLinkedCard> = emptyList(),
    val firstChapter: Int = 0,
    val lastAppearanceChapter: Int = 0,
    val appearanceCount: Int = 1,
    val hasOpenDoubts: Boolean = false,
    val detailCount: Int = 0,
    // 预计算召回通道
    val detailsByField: Map<String, Set<String>> = emptyMap(),
    val relationIdKeys: Set<String> = emptySet(),
    val relationNameKeys: Set<String> = emptySet(),
    val factions: Set<String> = emptySet(),
    val profileText: String = "",
    val cardRevision: Long = 0L,
) {
    fun promptCard(): PromptCard = PromptCard(cardId, document, linkedCards)
}

@kotlinx.serialization.Serializable
data class HistoryWindowSettings(
    @kotlinx.serialization.SerialName("coreChapters") val coreChapters: Int = 3,
    @kotlinx.serialization.SerialName("coreMaxCards") val coreMaxCards: Int = 15,
    @kotlinx.serialization.SerialName("passerbyChapters") val passerbyChapters: Int = 1,
    @kotlinx.serialization.SerialName("passerbyMaxCards") val passerbyMaxCards: Int = 5,
)

data class SelectedHistory(
    val core: List<CardHistoryView>,
    val passerby: List<CardHistoryView>,
) {
    val all: List<CardHistoryView> get() = core + passerby
}

/** S2 一组：临时卡 + 本组候选代表（家族已折叠）。 */
data class CandidateGroup(
    val tempId: String,
    val candidates: List<CardHistoryView>,
    val candidateIds: Set<String>,
    val meaningfulMax: Int,
)

/** 一次 S1 的完整草稿（checkpoint 可直接持久化 raw + modelId）。 */
data class S1Draft(
    val extraction: CardExtraction,
    val raw: String,
    val modelId: String = "",
    val fingerprint: String = "",
    val aliasDropped: Int = 0,
    val blankFactsDropped: Int = 0,
    val submitted: Int = extraction.newCards.size + extraction.revisions.size,
    val structurallyValid: Int = extraction.newCards.size + extraction.revisions.size,
    val retries: Int = 0,
)

/** S2 断点结果（按临时号）。 */
data class S2Draft(
    val decisions: Map<String, io.legado.app.domain.model.readaloud.cards.MatchDecision>,
    val fingerprint: String = "",
    val modelId: String = "",
    val skippedLocalA: Set<String> = emptySet(),
)

/** S3 断点结果。 */
data class S3Draft(
    val lines: List<ClosedScriptLine>,
    val fingerprint: String = "",
    val modelId: String = "",
    val softEmotion: Int = 0,
    val softInstruction: Int = 0,
    val droppedExtras: Int = 0,
)

/** 新卡最终映射：临时编号 → 内部UUID/正式编号。 */
data class TempMapping(
    val tempId: String,
    val internalId: String,
    val cardId: String,
    val decision: String,
    val targetInternalId: String? = null,
)

/** 一阶段请求前冻结的输入（不跨网络持有 Room 事务）。 */
data class ChapterCardInput(
    val bookUrl: String,
    val bookName: String,
    val bookKey: String,
    val sourceKey: String,
    val chapterIndex: Int,
    val chapterLabel: String,
    val contentHash: String,
    val paragraphs: List<io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph>,
    val prevText: String,
    val nextText: String,
    val generation: Long,
    val rebuildCards: Boolean = false,
    val rebuildScript: Boolean = false,
    val expectedParent: String? = null,
    val publicationTicket: String? = null,
    val control: io.legado.app.help.readaloud.analysis.AiRequestControl? = null,
    val fence: io.legado.app.help.readaloud.analysis.AnalysisDispatchFence? = null,
    val canDispatch: () -> Boolean = { true },
    val matchesContent: () -> Boolean = { true },
)

sealed interface CardsOutcome {
    data class Ready(
        val chapterCards: io.legado.app.data.entities.readaloud.RaChapterCardsEntity,
        val fromCache: Boolean = false,
    ) : CardsOutcome

    data class WaitingForModel(val reason: String) : CardsOutcome
    data class Failed(val reason: String) : CardsOutcome
    data object Cancelled : CardsOutcome
    data object Stale : CardsOutcome
}

sealed interface ScriptOutcome {
    data class Ready(val segments: Int, val fromCache: Boolean = false) : ScriptOutcome
    data class WaitingForModel(val reason: String) : ScriptOutcome
    data class Failed(val reason: String) : ScriptOutcome
    data object Cancelled : ScriptOutcome
    data object Stale : ScriptOutcome
}

internal fun S1Draft.counts(): String = with(extraction) {
    val evidence = revisions.flatMap { it.appearanceEv } + newCards.flatMap { it.appearanceEv }
    val located = evidence.count { it.slices.isNotEmpty() }
    "模型条目 $submitted，结构通过 $structurallyValid，保留新卡 ${newCards.size}、修订 ${revisions.size}，" +
        "丢卡 ${structurallyValid - revisions.size - newCards.size}，定位 $located，仅理由 ${evidence.size-located}，" +
        "坏项 $blankFactsDropped，别名软修 $aliasDropped，校验重试 $retries"
}
