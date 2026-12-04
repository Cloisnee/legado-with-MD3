package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.domain.gateway.RaBuildInput
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.domain.model.readaloud.v4.RaSegmentOverride
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiTaskKind
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.CardFailure
import io.legado.app.help.readaloud.analysis.CardRejected
import io.legado.app.help.readaloud.analysis.CardShape
import io.legado.app.help.readaloud.analysis.SpeechSelectionAssembly
import io.legado.app.help.readaloud.analysis.queueRefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/**
 * 方案 A 三阶段答题卡执行器。
 *
 * 1A（话语选择）只判 T/F；1B（台词导演）逐句归属/情绪/演绎；2（人物观察）只收证物。
 * 三队列独立，同一模型也发独立请求。响应失败与业务校验失败按各模型 R/V 独立计账，
 * 失败只影响当前章/阶段，已提交断点保留。
 */
internal class AnswerCardAnalysis(
    private val ai: AiSpeechClient,
    private val models: AiModelRepository,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {

    data class Queues(
        val select: List<AiSpeechClient.CardModel>,
        val directions: List<AiSpeechClient.CardModel>,
        val observations: List<AiSpeechClient.CardModel>,
        val current: () -> Boolean,
    ) {
        fun bind(input: RaBuildInput): RaBuildInput =
            input.copy(matchesContent = { current() && input.matchesContent() })

        fun missingReason(): String? = when {
            select.isEmpty() && directions.isEmpty() && observations.isEmpty() ->
                "阶段 1A、1B、2 均无已验证的严格答题卡模型"
            select.isEmpty() -> "阶段 1A·话语选择 无已验证的严格答题卡模型"
            directions.isEmpty() -> "阶段 1B·台词导演 无已验证的严格答题卡模型"
            observations.isEmpty() -> "阶段 2·人物观察 无已验证的严格答题卡模型"
            else -> null
        }
    }

    suspend fun queues(): Queues {
        val configuration = AiModelRepository.cardRevision.value
        return Queues(
            select = ai.cardModels(models.queueRefs("stage1")),
            directions = ai.cardModels(models.queueRefs("stage1b")),
            observations = ai.cardModels(models.queueRefs("stage2")),
        ) {
            // 声景/音频导演设置变化不得让 1A/1B/2 在途失效；只跟随卡队列能力修订。
            configuration == AiModelRepository.cardRevision.value
        }
    }

    data class Selection(
        val segments: Map<Int, List<RaSegment>>,
        val failures: Map<Int, CardFailure>,
    )

    data class Receipt(val scope: String, val modelId: String)

    enum class Publication { ACCEPTED, SUPERSEDED, FAILED }

    // ---------------- 1A 话语选择 ----------------

    suspend fun select(
        chapters: List<BatchAnalysisRunner.ChapterText>,
        queues: Queues,
        cfg: AnalysisConfigStore.Config,
        context: AiSchedulerContext,
        onChapter: suspend (BatchAnalysisRunner.ChapterText, List<RaSegment>, Receipt) -> Publication =
            { _, _, _ -> Publication.ACCEPTED },
    ): Selection {
        val system = V4Prompts.stage1(cfg.stage1Prompt)
        val byChapter = chapters.associateWith { ObservationAssembly.buildParaUnits(it.paragraphs) }
        val sheets = ArrayList<Sheet<Map<Int, BooleanArray>>>()
        val failures = linkedMapOf<Int, CardFailure>()
        for ((chapter, units) in byChapter) {
            if (chapter.paragraphs.isEmpty()) {
                failures[chapter.chapterIndex] = CardFailure.STALE
                continue
            }
            if (queues.select.isEmpty()) {
                failures[chapter.chapterIndex] = CardFailure.NO_MODEL
                continue
            }
            if (units.isNotEmpty()) sheets.add(selectionSheet(chapter, units))
        }
        val results = HashMap<Int, MutableMap<Int, BooleanArray>>()
        val stageFailures = runStage(
            sheets = sheets,
            refs = queues.select,
            valid = queues.current,
            systemProvider = { hint -> retryPrompt(system, hint) },
            context = context.copy(kind = AiTaskKind.STAGE1),
            stageLabel = "话语选择",
            onChapter = { chapter, flags, receipt ->
                results.getOrPut(chapter.chapterIndex) { HashMap() }.putAll(flags)
                val assembled = assembleSelection(chapter.paragraphs, byChapter.getValue(chapter), flags)
                onChapter(chapter, assembled, receipt)
            },
        )
        failures.putAll(stageFailures)
        val segments = byChapter.mapNotNull { (chapter, units) ->
            val index = chapter.chapterIndex
            if (index in failures) return@mapNotNull null
            val flags = results[index] ?: emptyMap<Int, BooleanArray>()
            index to if (units.isEmpty()) emptyList() else assembleSelection(chapter.paragraphs, units, flags)
        }.toMap()
        return Selection(segments, failures)
    }

    private fun assembleSelection(
        paragraphs: List<io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph>,
        units: List<ObservationAssembly.ParaUnits>,
        flags: Map<Int, BooleanArray>,
    ): List<RaSegment> {
        if (units.isEmpty()) return emptyList()
        val spans = SpeechSelectionAssembly.assemble(
            units.map { para ->
                SpeechSelectionAssembly.ParaUnits(
                    para.paraIndex,
                    para.units.map { SpeechSelectionAssembly.Unit(it.start, it.end, it.text) },
                )
            },
            flags,
        ).spans.map { ObservationAssembly.SpRange(it.para, it.start, it.end) }
        return ObservationAssembly.assemble(paragraphs, spans)
    }

    private fun selectionSheet(
        chapter: BatchAnalysisRunner.ChapterText,
        units: List<ObservationAssembly.ParaUnits>,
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
        return Sheet(chapter, prompt, fields.size, 0, { shape }) { row ->
            units.associate { para ->
                para.paraIndex to BooleanArray(para.units.size) {
                    row.getString(unitKey(para.paraIndex, it)) == "T"
                }
            }
        }
    }

    // ---------------- 1B 台词导演 ----------------

    suspend fun direct(
        chapters: List<BatchAnalysisRunner.ChapterText>,
        segments: Map<Int, List<RaSegment>>,
        queues: Queues,
        cfg: AnalysisConfigStore.Config,
        context: AiSchedulerContext,
        knownCharacters: Map<Int, List<String>>,
        overrides: Map<Int, List<RaSegmentOverride>> = emptyMap(),
        onChapter: suspend (BatchAnalysisRunner.ChapterText, LineDirectionPayload, Receipt) -> Publication,
    ): Map<Int, CardFailure> {
        val sheets = chapters.mapNotNull { chapter ->
            val dialogue = segments[chapter.chapterIndex].orEmpty().filter {
                it.roleType != io.legado.app.domain.model.readaloud.SpeechRoleType.Narrator
            }
            if (dialogue.isEmpty()) return@mapNotNull null
            val card = LineDirectorCard(
                chapter = chapter,
                segments = segments.getValue(chapter.chapterIndex),
                prevLimit = cfg.prevLimit,
                nextLimit = cfg.nextLimit,
                knownNames = knownCharacters[chapter.chapterIndex].orEmpty(),
                overrides = overrides[chapter.chapterIndex].orEmpty(),
            )
            Sheet(
                text = chapter,
                prompt = card.prompt,
                fields = card.count,
                dialogueCount = card.count,
                shape = { card.shape() },
                decode = { row -> card.decode(row) },
            )
        }
        return runStage(
            sheets = sheets,
            refs = queues.directions,
            valid = queues.current,
            systemProvider = { hint -> retryPrompt(V4Prompts.stage1b(cfg.stage1bPrompt), hint) },
            context = context.copy(kind = AiTaskKind.STAGE1B),
            stageLabel = "台词导演",
            onChapter = onChapter,
        )
    }

    // ---------------- 2 人物观察 ----------------

    suspend fun observe(
        chapters: List<BatchAnalysisRunner.ChapterText>,
        segments: Map<Int, List<RaSegment>>,
        directions: Map<Int, LineDirectionPayload>,
        queues: Queues,
        cfg: AnalysisConfigStore.Config,
        context: AiSchedulerContext,
        knownCharacters: Map<Int, List<String>>,
        onChapter: suspend (BatchAnalysisRunner.ChapterText, ObservationPayload, Receipt) -> Publication,
    ): Map<Int, CardFailure> {
        val sheets = chapters.mapNotNull { chapter ->
            val direction = directions[chapter.chapterIndex] ?: return@mapNotNull null
            val card = ObservationCard(
                chapter = chapter,
                directions = direction,
                segments = segments[chapter.chapterIndex].orEmpty(),
                knownNames = knownCharacters[chapter.chapterIndex].orEmpty(),
            )
            Sheet(
                text = chapter,
                prompt = card.prompt,
                fields = 0,
                dialogueCount = 0,
                shape = { card.shape() },
                decode = { row -> card.decode(row) },
            )
        }
        return runStage(
            sheets = sheets,
            refs = queues.observations,
            valid = queues.current,
            systemProvider = { hint -> retryPrompt(V4Prompts.stage2(cfg.stage2Prompt), hint) },
            context = context.copy(kind = AiTaskKind.STAGE2),
            stageLabel = "人物观察",
            onChapter = onChapter,
        )
    }

    // ---------------- 共用执行器 ----------------

    private data class Cursor(
        var respFails: Int = 0,
        var validFails: Int = 0,
        var rateCount: Int = 0,
        var retake: CardFailure? = null,
        var batchEnd: Int = Int.MAX_VALUE,
        var attempts: Int = 0,
    ) {
        fun canGroupWith(other: Cursor): Boolean = respFails == other.respFails &&
            validFails == other.validFails && rateCount == other.rateCount && retake == other.retake &&
            attempts == other.attempts && batchEnd == other.batchEnd
    }

    private class Sheet<T>(
        val text: BatchAnalysisRunner.ChapterText,
        val prompt: String,
        val fields: Int,
        val dialogueCount: Int,
        val shape: () -> CardShape.Fields,
        val decode: (JSONObject) -> T,
    ) {
        val index get() = text.chapterIndex
        val key get() = "c${index + 1}"
        val cursors = HashMap<String, Cursor>()
        val tried = HashSet<String>()
        var settled = false
        var failure: CardFailure? = null
        var lastFailure: CardFailure? = null

        fun cursor(route: String) = cursors.getOrPut(route) { Cursor() }
    }

    private suspend fun <T> runStage(
        sheets: List<Sheet<T>>,
        refs: List<AiSpeechClient.CardModel>,
        valid: () -> Boolean,
        systemProvider: (String) -> String,
        context: AiSchedulerContext,
        stageLabel: String,
        onChapter: suspend (BatchAnalysisRunner.ChapterText, T, Receipt) -> Publication,
    ): Map<Int, CardFailure> {
        val failures = linkedMapOf<Int, CardFailure>()
        val waiting = sheets.sortedBy { it.index }.toMutableList()
        val unavailable = HashSet<String>()
        var http = 0

        fun settle(sheet: Sheet<T>, reason: CardFailure?) {
            sheet.settled = true
            sheet.failure = reason
            waiting.remove(sheet)
            if (reason != null) failures[sheet.index] = reason
        }

        while (waiting.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            fun isCurrent(sheet: Sheet<T>) = valid() && sheet.text.input?.matchesContent() != false
            for (sheet in waiting.toList()) if (!isCurrent(sheet)) settle(sheet, CardFailure.STALE)
            val first = waiting.firstOrNull() ?: break
            val eligible = refs.filter { it.route.key !in unavailable && ai.accepts(it) }
            fun next(sheet: Sheet<T>) = eligible.firstOrNull { it.route.key !in sheet.tried }
            val model = next(first)
            if (model == null) {
                settle(first, first.lastFailure ?: CardFailure.NO_MODEL)
                continue
            }
            val route = model.route.key
            val cursor = first.cursor(route)
            val active = arrayListOf(first)
            for (sheet in waiting.drop(1)) {
                if (sheet.index != active.last().index + 1 || sheet.index > cursor.batchEnd ||
                    next(sheet) != model || !cursor.canGroupWith(sheet.cursor(route))) break
                active.add(sheet)
            }
            val shapes = active.associate { it.key to it.shape() }
            val byKey = active.associateBy { it.key }
            val scope = UUID.randomUUID().toString()
            val receipt = Receipt(scope, model.ref.model.id)
            val source = if (context.effectivePriority.foreground) "前台" else "后台"
            val tag = "【答题卡·$source·$stageLabel】批=${context.batchId ?: scope} " +
                "模型=${model.ref.model.name} 章=${active.joinToString(",") { it.text.chapterLabel }}"
            val counts = "尝试=${cursor.attempts + 1} R=${cursor.respFails}/${model.ref.model.requestAttempts.coerceIn(1, 5)} " +
                "V=${cursor.validFails}/${model.ref.model.validateRetries.coerceIn(0, 5)} 限流=${cursor.rateCount}"
            val rejected = linkedMapOf<Sheet<T>, CardRejected>()
            val attempt = coroutineScope {
                val completed = Channel<Pair<Sheet<T>, T>>(active.size)
                var accepted = 0
                var degraded = 0
                var discarded = 0
                var unusable = 0
                val consumer = launch {
                    for ((sheet, value) in completed) {
                        val result = if (isCurrent(sheet)) onChapter(sheet.text, value, receipt)
                        else Publication.SUPERSEDED
                        if (result == Publication.ACCEPTED && value is ObservationPayload) {
                            accepted += value.accepted
                            degraded += value.degraded
                            discarded += value.discarded
                            if (value.quality == "NO_USABLE_FACTS") unusable++
                        }
                        settle(sheet, when (result) {
                            Publication.ACCEPTED -> null
                            Publication.SUPERSEDED -> CardFailure.STALE
                            Publication.FAILED -> CardFailure.PUBLICATION
                        })
                    }
                }
                val queuedAt = System.nanoTime()
                var startedAt = 0L
                var requestNumber = 0
                var call: AiSpeechClient.CardCall? = null
                var reason = "CANCELLED"
                var networkMs = 0L
                try {
                    try {
                        call = ai.sendCard(
                            model, systemProvider(cursor.retake?.name.orEmpty()), active.joinToString("\n") { it.prompt },
                            CardShape.schema(shapes), shapes,
                            context.copy(chapters = active.map { it.index }), rateLimitAttempt = cursor.rateCount + 1,
                            validConfig = { active.all(::isCurrent) },
                            onStart = { timeout, total ->
                                active.forEach { it.cursor(route).attempts++ }
                                requestNumber = ++http
                                startedAt = System.nanoTime()
                                AppLog.putAnalysis("$tag 发起 HTTP#$requestNumber $counts t=${timeout}ms 总=${total}ms")
                            },
                        ) { key, row ->
                            val sheet = byKey.getValue(key)
                            try {
                                completed.trySend(sheet to sheet.decode(row))
                            } catch (error: CardRejected) {
                                rejected[sheet] = error
                            }
                        }
                    } finally {
                        if (startedAt != 0L) networkMs = (System.nanoTime() - startedAt) / 1_000_000
                        completed.close()
                    }
                    consumer.join()
                    val result = checkNotNull(call)
                    val actual = result.failure ?: rejected.values.firstOrNull()?.reason
                    ai.recordCardProtocol(model, actual)
                    reason = (actual ?: active.firstNotNullOfOrNull { it.failure })?.name ?: "OK"
                    result
                } catch (e: CancellationException) {
                    reason = context.fence?.reason ?: "取消或抢占"
                    throw e
                } catch (e: Exception) {
                    reason = "PUBLICATION"
                    throw e
                } finally {
                    if (requestNumber != 0) {
                        val observation = if (context.kind == AiTaskKind.STAGE2) {
                            " accepted=$accepted degraded=$degraded discarded=$discarded NO_USABLE_FACTS=$unusable"
                        } else ""
                        AppLog.putAnalysis(
                            "$tag 结果 HTTP#$requestNumber $counts 原因=$reason " +
                                "排队=${(startedAt - queuedAt) / 1_000_000}ms 网络=${networkMs}ms " +
                                "状态码=${call?.httpCode ?: call?.streamErrorCode ?: "—"} " +
                                "格=${call?.fields ?: 0}/${active.sumOf { it.fields }} " +
                                "已提交=${active.count { it.settled && it.failure == null }}$observation",
                        )
                    }
                }
            }
            val remaining = active.filterNot { it.settled || !isCurrent(it).also { current ->
                if (!current) settle(it, CardFailure.STALE)
            } }
            if (remaining.isEmpty()) continue
            val failure = attempt.failure
            if (failure == CardFailure.STALE) {
                for (sheet in remaining.filterNot(::isCurrent)) settle(sheet, CardFailure.STALE)
                continue
            }
            if (failure in setOf(CardFailure.AUTH, CardFailure.UNSUPPORTED_SCHEMA) || !ai.accepts(model)) {
                unavailable.add(route)
                remaining.forEach { it.lastFailure = failure.takeIf { it == CardFailure.AUTH } ?: CardFailure.NO_MODEL }
                continue
            }
            if (failure == CardFailure.RATE_LIMIT) {
                remaining.forEach { sheet ->
                    sheet.lastFailure = failure
                    if (++sheet.cursor(route).rateCount >= 3) sheet.tried.add(route)
                }
                continue
            }
            // 容量分支只处理未提交章；即使只剩 1 章，也有一次独立单章请求，不扣 R/V。
            if (active.size > 1 && isBatchSizeFailure(attempt)) {
                remaining.chunked((remaining.size + 1) / 2).forEach { half ->
                    half.forEach { it.cursor(route).batchEnd = half.last().index }
                }
                continue
            }
            var backoff = 0L
            for (sheet in remaining) {
                val row = rejected[sheet]
                if (failure == null && rejected.isNotEmpty() && row == null) continue
                if (failure == CardFailure.SHAPE && row == null && attempt.rejectedChapter != null &&
                    attempt.rejectedChapter != sheet.key) continue
                val reason = row?.reason ?: failure ?: CardFailure.INCOMPLETE
                val state = sheet.cursor(route)
                sheet.lastFailure = reason
                when (reason) {
                    CardFailure.SHAPE, CardFailure.EVIDENCE -> {
                        state.retake = reason
                        if (++state.validFails > model.ref.model.validateRetries.coerceIn(0, 5)) sheet.tried.add(route)
                    }
                    else -> {
                        if (++state.respFails >= model.ref.model.requestAttempts.coerceIn(1, 5)) sheet.tried.add(route)
                        else backoff = maxOf(backoff, 2_000L * state.respFails)
                    }
                }
            }
            if (backoff > 0) pause(backoff)
        }
        return failures
    }

    private fun retryPrompt(base: String, hint: String): String =
        if (hint.isBlank()) base else base + "\n上一次本章本阶段失败：$hint。请重新独立填写完整本章卡，不补号、不引用上一版答卷。\n"

    /** 只把网关/服务端的容量类失败视为拆批信号；鉴权、限流、结构错误不拆批。 */
    private fun isBatchSizeFailure(call: AiSpeechClient.CardCall): Boolean = when (call.failure) {
        CardFailure.LENGTH, CardFailure.INCOMPLETE, CardFailure.TIMEOUT -> true
        CardFailure.HTTP -> call.httpCode in setOf(400, 413, 414, 422)
        else -> false
    }
}
