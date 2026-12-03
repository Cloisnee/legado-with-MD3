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
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 方案 A 三阶段答题卡执行器。
 *
 * 1A（话语选择）只判 T/F；1B（台词导演）逐句归属/情绪/演绎；2（人物观察）只收证物。
 * 三队列独立，同一模型也发独立请求。响应失败与业务校验失败按各模型 R/V 独立计账，
 * 失败只影响当前章/阶段，已提交断点保留。
 */
internal class AnswerCardAnalysis(private val ai: AiSpeechClient, private val models: AiModelRepository) {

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
        val settings = AnalysisConfigStore.changes.value
        return Queues(
            select = ai.cardModels(models.queueRefs("stage1")),
            directions = ai.cardModels(models.queueRefs("stage1b")),
            observations = ai.cardModels(models.queueRefs("stage2")),
        ) { configuration == AiModelRepository.cardRevision.value && settings == AnalysisConfigStore.changes.value }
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
            context = context.copy(kind = io.legado.app.help.readaloud.analysis.AiTaskKind.STAGE1),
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
            context = context.copy(kind = io.legado.app.help.readaloud.analysis.AiTaskKind.STAGE1B),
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
            context = context.copy(kind = io.legado.app.help.readaloud.analysis.AiTaskKind.STAGE2),
            stageLabel = "人物观察",
            onChapter = onChapter,
        )
    }

    // ---------------- 共用执行器 ----------------

    private class Cursor {
        var respFails = 0
        var validFails = 0
        var rateCount = 0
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
    }

    private data class Request<T>(
        val sheets: List<Sheet<T>>,
        val system: String,
        val prompt: String,
        val schema: JSONObject,
    )

    private data class StageAttempt<T>(
        val call: AiSpeechClient.CardCall,
        val rejected: Map<Sheet<T>, CardRejected>,
    )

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
        val waiting = sheets.toMutableList()
        val batchLimit = HashMap<String, Int>()
        val authSkipped = HashSet<String>()
        var lastReason = ""

        fun settle(sheet: Sheet<T>, reason: CardFailure?) {
            if (sheet.settled) return
            sheet.settled = true
            sheet.failure = reason
            waiting.remove(sheet)
            if (reason != null) {
                failures[sheet.index] = reason
                sheet.lastFailure = reason
            }
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            val first = waiting.firstOrNull() ?: break
            if (!valid() || first.text.input?.matchesContent() == false) {
                settle(first, CardFailure.STALE)
                continue
            }
            val eligible = refs.filter(ai::accepts).filterNot { it.route.key in authSkipped }
            if (eligible.isEmpty()) {
                // 从未有合格模型 → NO_MODEL；全部耗尽 → 保留最后一次真实失败。
                val reason = first.lastFailure ?: CardFailure.NO_MODEL
                waiting.toList().forEach { settle(it, it.lastFailure ?: reason) }
                break
            }
            val model = eligible.firstOrNull { it.route.key !in first.tried }
            if (model == null) {
                settle(first, first.lastFailure ?: CardFailure.NO_MODEL)
                continue
            }
            val limit = batchLimit[model.route.key] ?: 0
            val active = ArrayList<Sheet<T>>()
            active.add(first)
            for (next in waiting.drop(1)) {
                if (next.index != active.last().index + 1) break
                if (next.text.input?.matchesContent() == false) break
                if (model.route.key in next.tried) break
                val cursor = next.cursors.getOrPut(model.route.key) { Cursor() }
                if (cursor.respFails > 0 || cursor.validFails > 0 || cursor.rateCount > 0) break
                if (limit > 0 && active.size >= limit) break
                active.add(next)
            }
            val request = plan(active, systemProvider(active.first().lastFailure?.name.orEmpty()))
            val scope = UUID.randomUUID().toString()
            val receipt = Receipt(scope, model.ref.model.id)
            val byKey = active.associateBy { it.key }
            val attempt = coroutineScope {
                val completed = Channel<Pair<Sheet<T>, T>>(active.size)
                val rejected = linkedMapOf<Sheet<T>, CardRejected>()
                val consumer = launch {
                    for ((sheet, value) in completed) {
                        val result = if (valid() && sheet.text.input?.matchesContent() != false) {
                            try {
                                onChapter(sheet.text, value, receipt)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                AppLog.putAnalysis("【答题卡·$stageLabel】提交异常：${e.localizedMessage}")
                                Publication.FAILED
                            }
                        } else Publication.SUPERSEDED
                        settle(
                            sheet,
                            when (result) {
                                Publication.ACCEPTED -> null
                                Publication.SUPERSEDED -> CardFailure.STALE
                                Publication.FAILED -> CardFailure.PUBLICATION
                            },
                        )
                    }
                }
                var httpCount = 0
                var rateLimits = 0
                val started = System.nanoTime()
                val result = try {
                    var call: AiSpeechClient.CardCall
                    do {
                        val cursor = active.first().cursors.getOrPut(model.route.key) { Cursor() }
                        call = ai.sendCard(
                            model, request.system, request.prompt, request.schema,
                            request.sheets.associate { it.key to it.shape() },
                            context.copy(chapters = active.map { it.index }),
                            rateLimitAttempt = cursor.rateCount + 1,
                            validConfig = { valid() && active.any { !it.settled } },
                        ) { key, row ->
                            val sheet = byKey[key] ?: return@sendCard
                            try {
                                completed.trySend(sheet to sheet.decode(row))
                            } catch (rejectedRow: CardRejected) {
                                rejected[sheet] = rejectedRow
                            }
                        }
                        if (call.sent) httpCount++
                        if (call.failure == CardFailure.RATE_LIMIT) {
                            rateLimits++
                            active.filterNot { it.settled }.forEach { sheet ->
                                sheet.cursors.getOrPut(model.route.key) { Cursor() }.rateCount++
                            }
                        }
                    } while (call.failure == CardFailure.RATE_LIMIT && call.chapters == 0 &&
                        rateLimits < 3 && valid())
                    call
                } finally {
                    completed.close()
                }
                consumer.join()
                val remaining = active.filterNot { it.settled }
                val issue = (listOf(result.issue).filter(String::isNotBlank) + rejected.map { (sheet, row) ->
                    "${sheet.key}:${row.issue.ifBlank { row.reason.name }}"
                }).joinToString(",")
                ai.recordCardProtocol(model, result.failure ?: rejected.values.firstOrNull()?.reason)
                val source = if (context.priority.foreground) "前台" else "后台"
                AppLog.putAnalysis(
                    "【答题卡·$source·$stageLabel】${model.ref.provider.name}/${model.ref.model.name} " +
                        "章=${active.joinToString(",") { it.text.chapterLabel }} " +
                        "请求=${request.sheets.sumOf { it.fields }}格 HTTP=$httpCount 限流=$rateLimits " +
                        "完成=${result.finish.ifBlank { "—" }} 通过=${active.count { it.settled && it.failure == null }} " +
                        "原因=${(result.failure ?: rejected.values.firstOrNull()?.reason)?.name ?: "OK"}" +
                        (if (issue.isBlank()) "" else "[$issue]") +
                        " 耗时=${(System.nanoTime() - started) / 1_000_000}ms",
                )
                StageAttempt(result, rejected)
            }

            val call = attempt.call
            val remaining = active.filterNot { it.settled }
            if (remaining.isEmpty()) continue
            when {
                call.failure == CardFailure.RATE_LIMIT -> {
                    remaining.forEach { sheet ->
                        val cursor = sheet.cursors.getOrPut(model.route.key) { Cursor() }
                        if (cursor.rateCount >= 3) {
                            sheet.tried.add(model.route.key)
                            sheet.lastFailure = CardFailure.RATE_LIMIT
                        }
                    }
                    if (remaining.all { model.route.key in it.tried }) lastReason = "429"
                }
                call.failure == CardFailure.AUTH -> {
                    authSkipped.add(model.route.key)
                    remaining.forEach { sheet ->
                        sheet.tried.add(model.route.key)
                        sheet.lastFailure = CardFailure.AUTH
                    }
                    lastReason = "AUTH"
                }
                remaining.size > 1 && isBatchSizeFailure(call) -> {
                    // 只缩未完成集合；拆批不消耗 R/V。上限保持到本批剩余处理完。
                    val size = remaining.size
                    val next = (size + 1) / 2
                    batchLimit[model.route.key] = maxOf(1, next)
                    // 拆批后重新从第一张未完成章开始，已提交前缀不在 waiting 中。
                    continue
                }
                else -> {
                    // 单条坏记录：只惩罚该条；同响应里尚未读到的章不连坐，留待下批重发。
                    val penalized = if (call.failure == null && attempt.rejected.isNotEmpty()) {
                        remaining.filter { it in attempt.rejected }
                    } else remaining
                    penalized.forEach { sheet ->
                        val reason = attempt.rejected[sheet]?.reason ?: call.failure ?: CardFailure.INCOMPLETE
                        sheet.lastFailure = reason
                        val cursor = sheet.cursors.getOrPut(model.route.key) { Cursor() }
                        val respMax = model.ref.model.requestAttempts.coerceIn(1, 5)
                        val validMax = model.ref.model.validateRetries.coerceIn(0, 5)
                        val contentFailure = reason in setOf(CardFailure.SHAPE, CardFailure.EVIDENCE)
                        if (contentFailure) cursor.validFails++ else cursor.respFails++
                        val exhausted = if (contentFailure) cursor.validFails > validMax else cursor.respFails >= respMax
                        if (exhausted) {
                            sheet.tried.add(model.route.key)
                        } else if (!contentFailure) {
                            delay(2_000L * cursor.respFails)
                        }
                    }
                    // 协议失格在该响应后立即生效。
                    if (!ai.accepts(model)) {
                        remaining.forEach { it.tried.add(model.route.key) }
                    }
                    lastReason = penalized.firstOrNull()?.lastFailure?.name ?: lastReason
                }
            }
        }
        if (failures.isEmpty() && waiting.isNotEmpty()) {
            waiting.forEach { failures[it.index] = it.lastFailure ?: CardFailure.NO_MODEL }
        }
        return failures
    }

    private fun retryPrompt(base: String, hint: String): String =
        if (hint.isBlank()) base else base + "\n上一次本章本阶段失败：$hint。请重新独立填写完整本章卡，不补号、不引用上一版答卷。\n"

    private fun <T> plan(sheets: List<Sheet<T>>, system: String): Request<T> = Request(
        sheets = sheets,
        system = system,
        prompt = sheets.joinToString("\n") { it.prompt },
        schema = CardShape.schema(sheets.associate { it.key to it.shape() }),
    )

    /** 只把网关/服务端的容量类失败视为拆批信号；鉴权、限流、结构错误不拆批。 */
    private fun isBatchSizeFailure(call: AiSpeechClient.CardCall): Boolean = when (call.failure) {
        CardFailure.LENGTH, CardFailure.INCOMPLETE, CardFailure.TIMEOUT -> true
        CardFailure.HTTP -> call.httpCode in setOf(400, 413, 414, 422)
        else -> false
    }
}
