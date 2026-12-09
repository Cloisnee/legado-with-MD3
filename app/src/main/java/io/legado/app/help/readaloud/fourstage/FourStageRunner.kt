package io.legado.app.help.readaloud.fourstage

import io.legado.app.constant.AppLog
import io.legado.app.domain.gateway.RaSliceRow
import io.legado.app.help.readaloud.analysis.AiSchedulerContext
import io.legado.app.help.readaloud.analysis.AiSpeechClient
import io.legado.app.help.readaloud.analysis.CardFailure
import io.legado.app.help.readaloud.analysis.ValidateOutcome
import io.legado.app.help.readaloud.analysis.v4.BatchAnalysisRunner
import io.legado.app.help.readaloud.analysis.v4.Stage2Payload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 四阶段 S1/S2 普通 JSON 执行器（单章与后台合批共用）。
 *
 * 每个请求以 `c1..cN` 临时槽键提交；解码失败的槽单独重答一次，
 * 成功槽立即交给调用方持久化，不因同批坏槽连坐。
 */
internal class FourStageRunner(
    private val ai: AiSpeechClient,
) {

    private val failures = java.util.concurrent.ConcurrentHashMap<Int, String>()

    fun failureOf(chapterIndex: Int): String? = failures[chapterIndex]

    data class ScriptChapter(
        val text: BatchAnalysisRunner.ChapterText,
        val slices: List<ChapterSlice>,
        val lines: List<ScriptLine>,
        val assembly: ScriptAssemblyResult,
        val softEmotion: Int,
        val softInstruction: Int,
        val extraDropped: Int,
        val modelId: String,
    )

    data class ObservedChapter(
        val text: BatchAnalysisRunner.ChapterText,
        val slices: List<ChapterSlice>,
        val assembly: ScriptAssemblyResult,
        val result: ObservationResult,
        val payload: Stage2Payload,
        val modelId: String,
    )

    private data class Slot<T>(val key: String, val value: T)

    /** 全段空白/纯标点的章节无需发 S1 请求；返回空剧本。 */
    fun emptyScript(text: BatchAnalysisRunner.ChapterText): ScriptChapter? {
        if (text.paragraphs.isEmpty()) return null
        val slices = ChapterSlicer.slice(text.paragraphs)
        if (slices.isNotEmpty()) return null
        return ScriptChapter(
            text = text,
            slices = emptyList(),
            lines = emptyList(),
            assembly = ScriptAssembly.assemble(text.paragraphs, emptyList(), emptyList()),
            softEmotion = 0,
            softInstruction = 0,
            extraDropped = 0,
            modelId = "",
        )
    }

    /** 逐号切片 → Room 行；软修位掩码按行记录。 */
    fun sliceRows(entry: ScriptChapter): List<RaSliceRow> {
        val lines = entry.lines.associateBy { it.sliceNo }
        return entry.slices.map { slice ->
            val line = lines[slice.sliceNo]
            var mask = 0
            if (line?.softEmotionFixed == true) mask = mask or 1
            if (line?.softInstructionFixed == true) mask = mask or 2
            RaSliceRow(
                sliceNo = slice.sliceNo,
                paragraphIndex = slice.paragraphIndex,
                fragIndex = slice.fragIndex,
                start = slice.start,
                end = slice.end,
                text = slice.text,
                speaker = line?.speaker ?: ScriptContract.NARRATOR,
                emotion = line?.emotion.orEmpty(),
                instruction = line?.instruction.orEmpty(),
                softFixed = mask,
            )
        }
    }

    /** S1 断点载荷：只存逐号行与软修计数；切片由同 contentHash 的正文确定性重建。 */
    object ScriptCheckpoint {
        fun encode(entry: ScriptChapter): String = JSONObject().apply {
            put("modelId", entry.modelId)
            put("softEmotion", entry.softEmotion)
            put("softInstruction", entry.softInstruction)
            put("extraDropped", entry.extraDropped)
            put("lines", JSONObject().apply {
                entry.lines.forEach { line ->
                    put(line.sliceNo.toString(), JSONArray().apply {
                        put(line.speaker)
                        if (!line.narrator) {
                            put(line.emotion)
                            put(line.instruction)
                        }
                    })
                }
            })
        }.toString()

        fun decode(payload: String, text: BatchAnalysisRunner.ChapterText): ScriptChapter? {
            val root = runCatching { JSONObject(payload) }.getOrNull() ?: return null
            val lines = root.optJSONObject("lines") ?: return null
            val slices = ChapterSlicer.slice(text.paragraphs)
            if (slices.isEmpty()) return null
            val wrapped = JSONObject().put("chapters", JSONObject().put("c1", JSONObject().put("lines", lines)))
            return try {
                val decoded = ScriptContract.decode(wrapped.toString(), "c1", slices.size)
                ScriptChapter(
                    text = text,
                    slices = slices,
                    lines = decoded.lines,
                    assembly = ScriptAssembly.assemble(text.paragraphs, slices, decoded.lines),
                    softEmotion = root.optInt("softEmotion"),
                    softInstruction = root.optInt("softInstruction"),
                    extraDropped = root.optInt("extraDropped"),
                    modelId = root.optString("modelId"),
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun scripts(
        chapters: List<BatchAnalysisRunner.ChapterText>,
        refs: List<AiSpeechClient.ModelRef>,
        system: String,
        context: AiSchedulerContext,
        logTag: String = "S1·剧本",
        onAccepted: suspend (ScriptChapter) -> Unit,
    ): Map<Int, ScriptChapter> = coroutineScope {
        failures.clear()
        if (chapters.isEmpty() || refs.isEmpty()) return@coroutineScope emptyMap()
        val slicesByChapter = chapters.associate { it.chapterIndex to ChapterSlicer.slice(it.paragraphs) }
        val live = chapters.filter { slicesByChapter.getValue(it.chapterIndex).isNotEmpty() }
        val rejected = chapters.filter { slicesByChapter.getValue(it.chapterIndex).isEmpty() }
            .associateTo(LinkedHashMap()) { it.chapterIndex to "SCRIPT_EMPTY_CHAPTER" }
        val accepted = LinkedHashMap<Int, ScriptChapter>()

        suspend fun attemptBatch(pending: List<BatchAnalysisRunner.ChapterText>, round: Int, hint: String) {
            if (pending.isEmpty()) return
            val slots = pending.mapIndexed { index, text ->
                Slot("c${index + 1}", text to slicesByChapter.getValue(text.chapterIndex))
            }
            val slotMap = slots.associate { it.key to it.value }
            val prompt = scriptPrompt(slots)
            // 流式闭合槽可能在 completeValidated 返回前提交，先按首选模型记名；成功回调会覆盖为实际模型。
            var usedModel = refs.firstOrNull()?.model?.name.orEmpty()
            var lastFailure = ""
            val progress = Channel<ScriptChapter>(Channel.UNLIMITED)
            val progressJob = launch(Dispatchers.IO) {
                for (entry in progress) {
                    runCatching { onAccepted(entry) }
                    TextLog.script(entry.text.chapterIndex, entry)
                }
            }
            val progressKeys = HashSet<String>()
            val decoded = try {
                ai.completeValidated(
                    refs = refs,
                    system = system,
                    promptFactory = { failure ->
                        if (failure.isBlank()) prompt else "$prompt\n\n上份外壳不合格：$failure。请对全部槽整份重新填写。"
                    },
                    logTag = logTag,
                    // 03 §1：拆批后按实际尚未提交的章数重算超时，不用旧批大小。
                    context = context.copy(chapters = pending.map { it.chapterIndex }),
                    onModelUsed = { usedModel = it },
                    onProgress = { partial ->
                        val scan = FourStageJson.scanClosedSlots(partial)
                        // 任何重复章槽或槽内重复键都让整份响应注定失败：不得先提交“前缀”。
                        if (scan.duplicateSlots.isNotEmpty() || scan.duplicateKeys.isNotEmpty()) return@completeValidated
                        scan.slots.forEach { (slot, closed) ->
                            // 末槽等正常终态；前缀必须已见下一个合法且不重复的槽键。
                            if (!closed.prefix || slot == slotMap.keys.last()) return@forEach
                            val pair = slotMap[slot] ?: return@forEach
                            val chapterIndex = pair.first.chapterIndex
                            if (chapterIndex in accepted || !progressKeys.add(slot)) return@forEach
                            val entry = runCatching {
                                val slotDecoded = ScriptContract.decode(
                                    "{\"chapters\":{\"$slot\":${closed.raw}}}",
                                    slot, pair.second.size,
                                )
                                ScriptChapter(
                                    text = pair.first,
                                    slices = pair.second,
                                    lines = slotDecoded.lines,
                                    assembly = ScriptAssembly.assemble(pair.first.paragraphs, pair.second, slotDecoded.lines),
                                    softEmotion = slotDecoded.softEmotionCount,
                                    softInstruction = slotDecoded.softInstructionCount,
                                    extraDropped = slotDecoded.extraDropped,
                                    modelId = usedModel,
                                )
                            }.getOrNull() ?: return@forEach
                            accepted[chapterIndex] = entry
                            progress.trySend(entry)
                        }
                    },
                    onFailure = { reason ->
                        lastFailure = reason
                        pending.size > 1 && splittable(reason)
                    },
                    validate = { raw -> decodeScripts(raw, slotMap, usedModel) },
                )
            } finally {
                progress.close()
                progressJob.join()
            }
            val remaining = pending.filter { it.chapterIndex !in accepted }
            if (decoded == null) {
                if (remaining.size > 1 && splittable(lastFailure)) {
                    split(remaining).forEach { part -> attemptBatch(part, round, hint) }
                    return
                }
                remaining.forEach {
                    rejected[it.chapterIndex] = lastFailure.ifBlank { hint.ifBlank { "SCRIPT_NO_RESPONSE" } }
                }
                return
            }
            decoded.forEach { (chapterIndex, entry) ->
                if (chapterIndex in accepted) return@forEach
                accepted[chapterIndex] = entry
                onAccepted(entry)
                TextLog.script(chapterIndex, entry)
            }
            val bad = pending.filter { it.chapterIndex !in accepted }
            if (bad.isEmpty()) return
            if (bad.size > 1 && splittable(lastFailure)) {
                split(bad).forEach { part -> attemptBatch(part, round, hint) }
                return
            }
            if (round < validateRetriesFor(refs, usedModel)) {
                AppLog.putAnalysis("【$logTag】${bad.size} 个槽不合格，重答坏槽")
                attemptBatch(bad, round + 1, bad.joinToString("、") { "第${it.chapterIndex + 1}章缺号/坏号" })
            } else {
                bad.forEach { rejected[it.chapterIndex] = hint.ifBlank { "SCRIPT_VALIDATION" } }
            }
        }

        attemptBatch(live, 0, "")
        failures.putAll(rejected)
        if (rejected.isNotEmpty()) {
            rejected.keys.forEach { index -> AppLog.putAnalysis("【$logTag】第${index + 1}章失败：${rejected[index]}") }
        }
        accepted
    }

    suspend fun observations(
        chapters: List<BatchAnalysisRunner.ChapterText>,
        scripts: Map<Int, ScriptChapter>,
        knownNames: Map<Int, List<String>>,
        refs: List<AiSpeechClient.ModelRef>,
        system: String,
        context: AiSchedulerContext,
        logTag: String = "S2·观察",
        prevLimit: Int = 600,
        nextLimit: Int = 600,
        onAccepted: suspend (ObservedChapter) -> Unit,
    ): Map<Int, ObservedChapter> = coroutineScope {
        failures.clear()
        val live = chapters.filter { scripts.containsKey(it.chapterIndex) }
        if (live.isEmpty() || refs.isEmpty()) return@coroutineScope emptyMap()
        val accepted = LinkedHashMap<Int, ObservedChapter>()

        suspend fun attemptBatch(pending: List<BatchAnalysisRunner.ChapterText>, round: Int, hint: String) {
            if (pending.isEmpty()) return
            val slots = pending.mapIndexed { index, text ->
                Slot("c${index + 1}", text to scripts.getValue(text.chapterIndex))
            }
            val slotMap = slots.associate { it.key to it.value }
            val prompt = observationPrompt(slots, knownNames, prevLimit, nextLimit)
            var usedModel = refs.firstOrNull()?.model?.name.orEmpty()
            var lastFailure = ""
            var lastInvalidBase: String? = null
            val progress = Channel<ObservedChapter>(Channel.UNLIMITED)
            val progressJob = launch(Dispatchers.IO) {
                for (entry in progress) runCatching { onAccepted(entry) }
            }
            val progressKeys = HashSet<String>()
            val decoded = try {
                ai.completeValidated(
                    refs = refs,
                    system = system,
                    promptFactory = { failure ->
                        if (failure.isBlank()) prompt else "$prompt\n\n上份外壳不合格：$failure。请对全部槽整份重新填写。"
                    },
                    logTag = logTag,
                    // 03 §1：拆批后按实际尚未提交的章数重算超时，不用旧批大小。
                    context = context.copy(chapters = pending.map { it.chapterIndex }),
                    onModelUsed = { usedModel = it },
                    onProgress = { partial ->
                        val scan = FourStageJson.scanClosedSlots(partial)
                        // 任何重复章槽或槽内重复键都让整份响应注定失败：不得先提交“前缀”。
                        if (scan.duplicateSlots.isNotEmpty() || scan.duplicateKeys.isNotEmpty()) return@completeValidated
                        scan.slots.forEach { (slot, closed) ->
                            if (!closed.prefix || slot == slotMap.keys.last()) return@forEach
                            val pair = slotMap[slot] ?: return@forEach
                            val chapterIndex = pair.first.chapterIndex
                            if (chapterIndex in accepted || !progressKeys.add(slot)) return@forEach
                            val entry = runCatching {
                                val (text, script) = pair
                                val speakers = script.lines.associate { it.sliceNo to it.speaker }
                                val result = ObservationContract.decode(
                                    "{\"chapters\":{\"$slot\":${closed.raw}}}",
                                    slot, script.slices.size, speakers,
                                )
                                ObservedChapter(
                                    text = text,
                                    slices = script.slices,
                                    assembly = script.assembly,
                                    result = result,
                                    payload = ObservationAdapter.toStage2Payload(
                                        result, script.assembly, script.slices, text.chapterIndex,
                                    ),
                                    modelId = usedModel,
                                )
                            }.getOrNull() ?: return@forEach
                            accepted[chapterIndex] = entry
                            progress.trySend(entry)
                        }
                    },
                    onFailure = { reason ->
                        lastFailure = reason
                        pending.size > 1 && splittable(reason)
                    },
                    validate = { raw ->
                        decodeObservations(raw, slotMap, usedModel).also { outcome ->
                            if (outcome.data == null && "OBS_UNKNOWN_GENDER_OR_AGE" in outcome.failReason) lastInvalidBase = raw
                        }
                    },
                )
            } finally {
                progress.close()
                progressJob.join()
            }
            val remaining = pending.filter { it.chapterIndex !in accepted }
            if (decoded == null && lastInvalidBase != null && "OBS_UNKNOWN_GENDER_OR_AGE" in lastFailure) {
                val repaired = decodeObservations(lastInvalidBase!!, slotMap, usedModel, allowBaseFallback = true).data
                repaired.orEmpty().forEach { (index, entry) ->
                    if (index !in accepted) { accepted[index] = entry; onAccepted(entry) }
                }
            }
            if (decoded == null) {
                val stillMissing = remaining.filter { it.chapterIndex !in accepted }
                if (stillMissing.isEmpty()) return
                if (remaining.size > 1 && splittable(lastFailure)) {
                    split(remaining).forEach { part -> attemptBatch(part, round, hint) }
                    return
                }
                stillMissing.forEach { failures[it.chapterIndex] = lastFailure.ifBlank { "OBS_NO_RESPONSE" } }
                return
            }
            decoded.forEach { (chapterIndex, entry) ->
                if (chapterIndex in accepted) return@forEach
                accepted[chapterIndex] = entry
                onAccepted(entry)
            }
            val bad = pending.filter { it.chapterIndex !in accepted }
            if (bad.isEmpty()) return
            if (bad.size > 1 && splittable(lastFailure)) {
                split(bad).forEach { part -> attemptBatch(part, round, hint) }
                return
            }
            if (round < validateRetriesFor(refs, usedModel)) {
                AppLog.putAnalysis("【$logTag】${bad.size} 个槽不合格，重答坏槽")
                attemptBatch(bad, round + 1, "第${bad.first().chapterIndex + 1}章观察不合格")
            } else {
                bad.forEach { failures[it.chapterIndex] = lastFailure.ifBlank { "OBS_VALIDATION" } }
            }
        }

        attemptBatch(live, 0, "")
        accepted
    }

    private fun validateRetriesFor(refs: List<AiSpeechClient.ModelRef>, usedModel: String): Int {
        val ref = refs.firstOrNull { it.model.name == usedModel } ?: refs.firstOrNull() ?: return 0
        return ref.model.validateRetries.coerceIn(0, 5)
    }

    private fun split(pending: List<BatchAnalysisRunner.ChapterText>): List<List<BatchAnalysisRunner.ChapterText>> {
        val mid = (pending.size + 1) / 2
        return listOf(pending.take(mid), pending.drop(mid))
    }

    private fun splittable(reason: String): Boolean {
        val text = reason.lowercase()
        return text.contains("超时") || text.contains("timeout") ||
            text.contains("http 400") || text.contains("http 413") ||
            text.contains("http 414") || text.contains("http 422") ||
            text.contains("截断") || text.contains("incomplete") ||
            text.contains("length") || text.contains("未正常结束") ||
            text.contains("unexpected end of stream")
    }

    private fun scriptPrompt(slots: List<Slot<Pair<BatchAnalysisRunner.ChapterText, List<ChapterSlice>>>>): String {
        val chapters = JSONObject()
        slots.forEach { slot ->
            val rows = JSONArray()
            ChapterSlicer.rows(slot.value.second).forEach { row ->
                rows.put(JSONArray().apply { row.forEach(::put) })
            }
            chapters.put(slot.key, JSONObject().put("rows", rows).put("chapter", slot.value.first.chapterIndex))
        }
        return JSONObject().put("chapters", chapters).toString()
    }

    private fun observationPrompt(
        slots: List<Slot<Pair<BatchAnalysisRunner.ChapterText, ScriptChapter>>>,
        knownNames: Map<Int, List<String>>,
        prevLimit: Int,
        nextLimit: Int,
    ): String {
        val chapters = JSONObject()
        slots.forEach { slot ->
            val (text, script) = slot.value
            val speakers = script.lines.associate { it.sliceNo to it.speaker }
            val rows = JSONArray()
            script.slices.forEach { slice ->
                rows.put(JSONArray().apply {
                    put("[${slice.sliceNo}]")
                    put(speakers[slice.sliceNo] ?: ScriptContract.NARRATOR)
                    put(slice.text)
                })
            }
            val roster = JSONArray()
            knownNames[text.chapterIndex].orEmpty().take(12).forEach { name ->
                roster.put(JSONObject().put("name", name))
            }
            chapters.put(slot.key, JSONObject().apply {
                put("rows", rows)
                put("chapter", text.chapterIndex)
                put("contextBefore", io.legado.app.help.readaloud.analysis.v4.PlanACheckpoints.freezeContext(text.prevText, prevLimit, true))
                put("contextAfter", io.legado.app.help.readaloud.analysis.v4.PlanACheckpoints.freezeContext(text.nextText, nextLimit, false))
                put("roster", roster)
            })
        }
        return JSONObject().put("chapters", chapters).toString()
    }

    private fun decodeScripts(
        raw: String,
        slotMap: Map<String, Pair<BatchAnalysisRunner.ChapterText, List<ChapterSlice>>>,
        modelId: String,
    ): ValidateOutcome<Map<Int, ScriptChapter>> {
        val out = LinkedHashMap<Int, ScriptChapter>()
        val bad = ArrayList<String>()
        slotMap.forEach { (slot, pair) ->
            val (text, slices) = pair
            try {
                val decoded = ScriptContract.decode(raw, slot, slices.size)
                out[text.chapterIndex] = ScriptChapter(
                    text = text,
                    slices = slices,
                    lines = decoded.lines,
                    assembly = ScriptAssembly.assemble(text.paragraphs, slices, decoded.lines),
                    softEmotion = decoded.softEmotionCount,
                    softInstruction = decoded.softInstructionCount,
                    extraDropped = decoded.extraDropped,
                    modelId = modelId,
                )
            } catch (e: Exception) {
                bad.add("$slot:${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }
        if (out.isEmpty()) {
            return ValidateOutcome(null, bad.joinToString("；").take(300))
        }
        if (bad.isNotEmpty()) AppLog.putAnalysis("【S1·剧本】部分槽不合格（保留好槽）：${bad.joinToString("；").take(240)}")
        return ValidateOutcome(out)
    }

    private fun decodeObservations(
        raw: String,
        slotMap: Map<String, Pair<BatchAnalysisRunner.ChapterText, ScriptChapter>>,
        modelId: String,
        allowBaseFallback: Boolean = false,
    ): ValidateOutcome<Map<Int, ObservedChapter>> {
        val out = LinkedHashMap<Int, ObservedChapter>()
        val bad = ArrayList<String>()
        slotMap.forEach { (slot, pair) ->
            val (text, script) = pair
            try {
                val speakers = script.lines.associate { it.sliceNo to it.speaker }
                val result = ObservationContract.decode(raw, slot, script.slices.size, speakers, allowBaseFallback)
                val payload = ObservationAdapter.toStage2Payload(
                    result, script.assembly, script.slices, text.chapterIndex,
                )
                out[text.chapterIndex] = ObservedChapter(
                    text = text,
                    slices = script.slices,
                    assembly = script.assembly,
                    result = result,
                    payload = payload,
                    modelId = modelId,
                )
            } catch (e: Exception) {
                bad.add("$slot:${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }
        if (out.isEmpty()) {
            return ValidateOutcome(null, bad.joinToString("；").take(300))
        }
        if (bad.isNotEmpty()) AppLog.putAnalysis("【S2·观察】部分槽不合格（保留好槽）：${bad.joinToString("；").take(240)}")
        return ValidateOutcome(out)
    }

    /** 每次成功解码只打一条；软修计数单列，不刷屏。 */
    private object TextLog {
        fun script(chapterIndex: Int, entry: ScriptChapter) {
            AppLog.putAnalysis(
                "【S1·第${chapterIndex + 1}章】行 ${entry.lines.size}，软修情绪 ${entry.softEmotion}、" +
                    "指导 ${entry.softInstruction}，多余元素 ${entry.extraDropped}",
            )
        }
    }
}

/** 把四阶段失败原因映射到既有 CardFailure，保证阻断文案保留 HTTP/超时等原因。 */
internal fun cardFailureOf(reason: String?): CardFailure {
    val text = reason.orEmpty().lowercase()
    return when {
        text.contains("429") -> CardFailure.RATE_LIMIT
        text.contains("鉴权") || text.contains("401") || text.contains("403") -> CardFailure.AUTH
        text.contains("超时") || text.contains("timeout") -> CardFailure.TIMEOUT
        text.contains("http") -> CardFailure.HTTP
        else -> CardFailure.SHAPE
    }
}
