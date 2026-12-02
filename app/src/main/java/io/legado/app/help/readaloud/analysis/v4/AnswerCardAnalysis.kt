package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.domain.gateway.RaBuildInput
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.CardFailure
import io.legado.app.help.readaloud.analysis.CardRejected
import io.legado.app.help.readaloud.analysis.CardShape
import io.legado.app.help.readaloud.analysis.SpeechSelectionAssembly
import io.legado.app.help.readaloud.analysis.queueRefs
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Shared foreground and background extraction. A ChapterText owns the frozen body and publication check. */
internal class AnswerCardAnalysis(private val ai: AiSpeechClient, private val models: AiModelRepository) {
    data class Queues(
        val select: List<AiSpeechClient.CardModel>, val speakers: List<AiSpeechClient.CardModel>,
        val current: () -> Boolean,
    ) {
        val available: Boolean get() = select.isNotEmpty() && speakers.isNotEmpty() && current()
        fun bind(input: RaBuildInput): RaBuildInput = input.copy(matchesContent = { current() && input.matchesContent() })
    }

    suspend fun queues(): Queues {
        val configuration = AiModelRepository.cardRevision.value
        val analysisSettings = AnalysisConfigStore.changes.value
        return Queues(ai.cardModels(models.queueRefs("stage1")), ai.cardModels(models.queueRefs("stage2"))) {
            configuration == AiModelRepository.cardRevision.value && analysisSettings == AnalysisConfigStore.changes.value
        }
    }

    data class Selection(val segments: Map<Int, List<RaSegment>>, val failures: Map<Int, CardFailure>)
    data class Receipt(val scope: String, val modelId: String)
    enum class Publication { ACCEPTED, SUPERSEDED, FAILED }

    suspend fun select(
        chapters: List<BatchAnalysisRunner.ChapterText>, queues: Queues, cfg: AnalysisConfigStore.Config,
        context: AiSchedulerContext,
    ): Selection {
        val system = V4Prompts.stage1(cfg.stage1Prompt)
        val byChapter = chapters.associateWith { ObservationAssembly.buildParaUnits(it.paragraphs) }
        val sheets = ArrayList<Sheet<Map<Int, BooleanArray>>>()
        val failures = linkedMapOf<Int, CardFailure>()
        val results = HashMap<Int, MutableMap<Int, BooleanArray>>()
        for ((chapter, units) in byChapter) {
            if (units.isEmpty()) continue
            if (queues.select.none(ai::accepts)) {
                failures[chapter.chapterIndex] = CardFailure.NO_MODEL
                continue
            }
            // 每章阶段 1 完整进入单张章卡，不再按格数预分块。
            sheets.add(selectionSheet(chapter, units))
        }
        failures.putAll(send(sheets, queues.select, queues.current, cfg, system, context,
            skip = { it.chapterIndex in failures }, onFailure = { chapter, reason ->
                failures[chapter.chapterIndex] = reason
            }) { chapter, flags, _ ->
            results.getOrPut(chapter.chapterIndex) { HashMap() }.putAll(flags)
            Publication.ACCEPTED
        })
        val segments = byChapter.mapNotNull { (chapter, units) ->
            val index = chapter.chapterIndex
            if (index in failures) return@mapNotNull null
            val assembled = if (units.isEmpty()) emptyList() else SpeechSelectionAssembly.assemble(
                units.map { para -> SpeechSelectionAssembly.ParaUnits(para.paraIndex,
                    para.units.map { SpeechSelectionAssembly.Unit(it.start, it.end, it.text) }) },
                results.getValue(index),
            ).spans.map { ObservationAssembly.SpRange(it.para, it.start, it.end) }
            index to ObservationAssembly.assemble(chapter.paragraphs, assembled)
        }.toMap()
        return Selection(segments, failures)
    }

    private fun selectionSheet(
        chapter: BatchAnalysisRunner.ChapterText, units: List<ObservationAssembly.ParaUnits>,
    ): Sheet<Map<Int, BooleanArray>> {
        val fields = units.flatMap { para -> para.units.indices.map { unitKey(para.paraIndex, it) } }
        val flag = CardShape.Shared("flag", CardShape.Text(listOf("T", "F")))
        val shape = CardShape.Fields(fields.associateWith { flag }, countAnswers = true)
        val prompt = buildString {
            appendLine("=== ch=${chapter.chapterIndex + 1} === [c${chapter.chapterIndex + 1}]")
            for (para in units) {
                append("[${paraKey(para.paraIndex)}] ")
                para.units.forEachIndexed { i, unit ->
                    append("[${unitKey(para.paraIndex, i)} □]")
                    append(unit.text.replace('\n', ' '))
                }
                appendLine()
            }
        }
        // 一段一行、行内嵌入片号：与阶段 2 视觉一致，正文只出现一遍。
        return Sheet(chapter, prompt, fields.size, 0, { _, _ -> shape }) { row, _ ->
            units.associate { para ->
                para.paraIndex to BooleanArray(para.units.size) { row.getString(unitKey(para.paraIndex, it)) == "T" }
            }
        }
    }

    suspend fun attribute(
        chapters: List<BatchAnalysisRunner.ChapterText>, segments: Map<Int, List<RaSegment>>, queues: Queues,
        cfg: AnalysisConfigStore.Config, context: AiSchedulerContext, bareWords: Set<String>, specialWords: Set<String>,
        knownCharacters: Map<Int, List<String>> = emptyMap(),
        onChapter: suspend (BatchAnalysisRunner.ChapterText, Stage2Payload, Receipt) -> Publication,
    ): Map<Int, CardFailure> {
        val sheets = chapters.map { chapter ->
            val card = SpeakerAnswerCard(chapter, segments.getValue(chapter.chapterIndex), bareWords, specialWords)
            // Size the fixed answers and reserve room for the variable cast and evidence arrays.
            Sheet(chapter, card.prompt, card.count, card.count, card::shape, card::decode)
        }
        return send(sheets, queues.speakers, queues.current, cfg, V4Prompts.stage2(cfg.stage2Prompt), context,
            knownCharacters = knownCharacters, onChapter = onChapter)
    }

    private data class Retake(val modelKey: String, val instruction: String, val split: Boolean)

    private class Sheet<T>(
        val text: BatchAnalysisRunner.ChapterText, val prompt: String, val fields: Int,
        val dialogueCount: Int, val shape: (Int, Set<String>) -> CardShape.Fields,
        val decode: (JSONObject, Map<String, CardAnchor>) -> T,
    ) {
        val index get() = text.chapterIndex
        val key get() = "c${index + 1}"
        val tried = HashSet<String>()
        var attempts = 0
        var retake: Retake? = null
        var failure: CardFailure? = null
        var settled = false
    }

    private class Request<T>(
        val sheets: List<Sheet<T>>, system: String, val user: String, val anchors: Map<String, CardAnchor>,
        val shapes: Map<String, CardShape.Fields>, val schema: JSONObject,
    )

    private fun <T> plan(
        sheets: List<Sheet<T>>, system: String, cfg: AnalysisConfigStore.Config? = null,
        knownCharacters: Map<Int, List<String>> = emptyMap(),
    ): Request<T> {
        val first = sheets.first().text
        val last = sheets.last().text
        val isStage2 = sheets.first().dialogueCount > 0
        val anchors = linkedMapOf<String, CardAnchor>()
        fun context(text: String, limit: Int, chapter: Int, before: Boolean): String {
            val side = if (before) "prev" else "next"
            val available = ObservationAssembly.takeContextByParagraphs(text, limit, fromTail = before)
            if (available.isBlank()) return ""
            val lines = text.lines().filter(String::isNotBlank)
            val selected = available.lines()
            val from = if (before) lines.size - selected.size else 0
            return buildString {
                appendLine(if (before) "【前情·只读】" else "【后续·只读】")
                selected.forEachIndexed { i, line ->
                    val p = i + from
                    val anchor = "${side}p${p + 1}"
                    anchors[anchor] = CardAnchor(chapter, p, 0, line)
                    appendLine("[$anchor 来源章=$chapter 段=${p + 1}] $line")
                }
            }
        }
        val prompt = buildString {
            appendLine("=== 待分析文本 ===")
            if (isStage2) append(context(first.prevText, cfg?.prevLimit ?: 0, first.chapterIndex, before = true))
            sheets.forEach { append(it.prompt) }
            if (isStage2) {
                append(context(last.nextText, cfg?.nextLimit ?: 0, last.chapterIndex + 2, before = false))
                val hints = sheets.mapNotNull { sheet ->
                    knownCharacters[sheet.index]?.takeIf { it.isNotEmpty() }?.let { names ->
                        "[${sheet.key}] ${JSONArray(names)}"
                    }
                }
                if (hints.isNotEmpty()) {
                    appendLine("【已知人物参考·只读】")
                    hints.forEach { appendLine(it) }
                }
            }
        }
        val count = sheets.sumOf { it.dialogueCount }
        val shapes = sheets.associate { it.key to it.shape(count, anchors.keys) }
        return Request(sheets, system, prompt, anchors, shapes, CardShape.schema(shapes))
    }

    private suspend fun <T> send(
        sheets: List<Sheet<T>>, refs: List<AiSpeechClient.CardModel>, valid: () -> Boolean,
        cfg: AnalysisConfigStore.Config, system: String, context: AiSchedulerContext,
        knownCharacters: Map<Int, List<String>> = emptyMap(),
        skip: (BatchAnalysisRunner.ChapterText) -> Boolean = { false },
        onFailure: (BatchAnalysisRunner.ChapterText, CardFailure) -> Unit = { _, _ -> },
        onChapter: suspend (BatchAnalysisRunner.ChapterText, T, Receipt) -> Publication,
    ): Map<Int, CardFailure> {
        // 服务端超限只拆批、不设本地静态门槛：0=不限制，>0=本次请求最多合并的章数。
        var batchLimit = 0
        var sizeRetryModel: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val pending = sheets.filterNot { it.settled || skip(it.text) }
            val first = pending.firstOrNull() ?: break
            fun eligible(sheet: Sheet<T>) = valid() && sheet.text.input?.matchesContent() != false
            if (!eligible(first)) {
                first.failure = CardFailure.STALE
                first.settled = true
                onFailure(first.text, CardFailure.STALE)
                continue
            }
            var request = plan(listOf(first), system, cfg, knownCharacters)
            val eligibleModels = refs.filter { first.attempts < MAX_CONTENT_ATTEMPTS && ai.accepts(it) }
            val forced = sizeRetryModel
            val forcedModel = forced?.let { key -> eligibleModels.firstOrNull { it.route.key == key } }
            if (forced != null && forcedModel == null) {
                // 指定重试模型已失格/不可用：清掉只属于它的拆批上限，正常回退队列后续合格模型。
                sizeRetryModel = null
                batchLimit = 0
            }
            val nextModel = forcedModel ?: eligibleModels.firstOrNull { it.route.key !in first.tried }
            // retake 只属于“同一模型重答”：换到新模型时不得携带上一模型的指令或 split 状态。
            val retake = first.retake.takeIf { nextModel == null }
            val model = nextModel ?: retake?.let { hint ->
                eligibleModels.firstOrNull { it.route.key == hint.modelKey }
            }
            if (model == null) {
                val failure = first.failure ?: CardFailure.NO_MODEL
                first.failure = failure
                first.settled = true
                onFailure(first.text, failure)
                continue
            }
            val requestSystem = retake?.let {
                "$system\n重新独立填写本章整张卡。${it.instruction}"
            } ?: system
            if (requestSystem != system) request = plan(listOf(first), requestSystem, cfg, knownCharacters)
            if (retake == null) {
                var count = 1
                for (next in pending.drop(1)) {
                    if (next.index != request.sheets.last().index + 1 ||
                        !eligible(next) || model.route.key in next.tried || next.attempts >= MAX_CONTENT_ATTEMPTS
                    ) break
                    if (batchLimit > 0 && count >= batchLimit) break
                    request = plan(request.sheets + next, system, cfg, knownCharacters)
                    count++
                }
            }
            val byKey = request.sheets.associateBy { it.key }
            val active = request.sheets
            val scope = UUID.randomUUID().toString()
            val receipt = Receipt(scope, model.ref.model.id)
            val callContext = context.copy(chapters = active.map { it.index })
            val attempt = coroutineScope {
                val completed = Channel<Pair<Sheet<T>, T>>(active.size)
                val rejectedChapters = linkedMapOf<Sheet<T>, CardRejected>() // Read only after the HTTP reader exits.
                val consumer = launch {
                    for ((sheet, value) in completed) {
                        val result = if (eligible(sheet)) onChapter(sheet.text, value, receipt) else Publication.SUPERSEDED
                        sheet.settled = true
                        sheet.failure = when (result) {
                            Publication.ACCEPTED -> null
                            Publication.SUPERSEDED -> CardFailure.STALE
                            Publication.FAILED -> CardFailure.PUBLICATION
                        }
                        sheet.failure?.let { onFailure(sheet.text, it) }
                    }
                }
                var httpCount = 0
                var rateLimits = 0
                val started = System.nanoTime()
                val result = try {
                    var response: AiSpeechClient.CardCall
                    do {
                        response = ai.sendCard(model, requestSystem, request.user, request.schema, request.shapes,
                            callContext, rateLimits + 1, { valid() && active.any(::eligible) }) { key, row ->
                            val sheet = byKey.getValue(key)
                            try {
                                val value = sheet.decode(row, request.anchors)
                                completed.trySend(sheet to value)
                            } catch (rejected: CardRejected) {
                                rejectedChapters[sheet] = rejected
                            }
                        }
                        if (response.sent) httpCount++
                        if (response.failure == CardFailure.RATE_LIMIT) rateLimits++
                    } while (response.failure == CardFailure.RATE_LIMIT && response.chapters == 0 && rateLimits < 3 && valid())
                    response
                } finally {
                    completed.close()
                }
                consumer.join()
                val failure = result.failure ?: rejectedChapters.values.firstOrNull()?.reason
                val issues = (listOf(result.issue).filter(String::isNotBlank) + rejectedChapters.map { (sheet, rejected) ->
                    "${sheet.key}:${rejected.issue.ifBlank { rejected.reason.name }}"
                }).joinToString(",")
                ai.recordCardProtocol(model, failure)
                val source = if (context.priority.foreground) "前台" else "后台"
                AppLog.putAnalysis("【答题卡·$source·${context.kind}】${model.ref.provider.name}/${model.ref.model.name} " +
                    "章=${active.joinToString(",") { it.text.chapterLabel }} 格=${result.fields}/${active.sumOf { it.fields }} " +
                    "完成=${result.finish.ifBlank { "—" }} 通过=${active.count { it.settled && it.failure == null }} " +
                    "HTTP=$httpCount 限流=$rateLimits token=${result.inputTokens ?: "—"}/${result.outputTokens ?: "—"} " +
                    "原因=${failure?.name ?: "OK"}${if (issues.isBlank()) "" else "[$issues]"} 耗时=${(System.nanoTime() - started) / 1_000_000}ms")
                result to rejectedChapters
            }
            val remaining = active.filter { !it.settled }
            if (remaining.size > 1 && isBatchSizeFailure(attempt.first)) {
                // 已提交章节保留；剩余章对半拆批重试同一模型，不消耗每章内容重试次数。
                batchLimit = (remaining.size + 1) / 2
                sizeRetryModel = model.route.key
            } else {
                // 拆批上限在本轮剩余章节处理完之前保持生效，避免成功一批后又弹回大请求。
                sizeRetryModel = null
                remaining.forEach { sheet ->
                    sheet.attempts++
                    sheet.tried.add(model.route.key)
                    val issue = attempt.second[sheet]
                    val failure = issue?.reason ?: attempt.first.failure ?: CardFailure.INCOMPLETE
                    sheet.failure = failure
                    val split = active.size > 1
                    val hint = when {
                        retake?.split == true -> null
                        failure == CardFailure.EVIDENCE -> evidenceReviews[(issue?.issue ?: attempt.first.issue).substringAfter(':')]
                        failure == CardFailure.SHAPE -> "只返回本章的 JSON；检查所有必填字段、值域和对象结束符。"
                        failure == CardFailure.LENGTH -> COMPACT_REVIEW
                        split && failure == CardFailure.INCOMPLETE ->
                            "只做这一章，必填的答案和必要证据全部保留。"
                        else -> null
                    }?.takeUnless { it == retake?.instruction }
                    sheet.retake = hint?.let { Retake(model.route.key, it, split) }
                }
            }
        }
        return sheets.mapNotNull { sheet -> sheet.failure?.let { sheet.index to it } }.toMap()
    }

    /** 只把网关/服务端的容量类失败视为拆批信号；鉴权、限流、结构错误不拆批。 */
    private fun isBatchSizeFailure(call: AiSpeechClient.CardCall): Boolean = when (call.failure) {
        CardFailure.LENGTH, CardFailure.INCOMPLETE, CardFailure.TIMEOUT -> true
        CardFailure.HTTP -> call.httpCode in setOf(400, 413, 414, 422)
        else -> false
    }

    private companion object {
        const val MAX_CONTENT_ATTEMPTS = 3
        private const val COMPACT_REVIEW = "用紧凑 JSON，不缩进，不加多余空白。填写所有格，短引文保留发话线索与必要证据。"
        private const val PERSON_REVIEW = "每个姓名逐字来自本章原文；同名不同人使用各自的完整称呼。核对人物卡键和每句引用，旁白和待辨不入人物表。"
        private const val QUOTE_REVIEW = "正文每段以 [pN] 开头、待判话语前有 [sK □]；at 只写该段 pN（或前后情 prevpN/nextpN），不要把 [sK □] 抄进 quote。逐字摘取含发话人和动作的连续叙述，不跨段。孤立台词确实没有发话依据才选 U。"
        val evidenceReviews = mapOf(
            "alias-proof" to "逐条核对等同证据。只保留原文明说同一人的事实；职业前缀、受话人及发话动作不是等同证据。没有明示等同就不填 ALIAS_EQUAL。有等同则 subject 填卡键，quote 从 at 逐字摘出两个不同称呼和等同词。",
            "excerpt" to QUOTE_REVIEW, "direct" to QUOTE_REVIEW, "actor-conflict" to QUOTE_REVIEW,
            "name" to PERSON_REVIEW, "person-name" to PERSON_REVIEW, "person-keys" to PERSON_REVIEW,
            "person-ref" to PERSON_REVIEW, "unused-person" to PERSON_REVIEW,
            "person-attributes" to "性别、年龄不明时分别填未知和 default，不以推测充当原文事实。",
            "unattributed" to "没有明确发话线索的独立台词应选 U，不继承上一句的发话人，也不以台词本身为证。",
            "answer-case" to "先选择实际发话者、旁白或待辨分支，再遵守该分支的每项必填规则。",
            "narration" to "旁白分支的依据须摘自本句所在段。",
        )
    }
}
