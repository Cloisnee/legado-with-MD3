package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.domain.model.readaloud.v4.RaSegmentOverride
import io.legado.app.domain.model.readaloud.spanOverrideKey
import io.legado.app.help.readaloud.analysis.CardFailure
import io.legado.app.help.readaloud.analysis.CardShape
import io.legado.app.help.readaloud.analysis.requireCard
import org.json.JSONObject

/** 1B 单句导演结果：`ref` 是本章首发句号，不是跨章身份。 */
internal data class LineDirection(
    val seq: Int,
    val ref: String,
    val localKey: String,
    val name: String,
    val emotion: String,
    val instruction: String,
    val at: String,
    val narratorCorrection: Boolean = false,
    val narratorUnconfirmed: Boolean = false,
)

internal data class LineSpeaker(
    val localKey: String,
    val name: String,
    val surfaces: List<String>,
    val firstSeq: Int,
)

internal data class LineDirectionPayload(
    val lines: List<LineDirection>,
    val speakers: List<LineSpeaker>,
    val narratorCorrections: Int,
) {
    val seqMap: Map<Int, String>
        get() = lines.associate { it.seq to it.localKey }

    fun bySeq(seq: Int): LineDirection? = lines.firstOrNull { it.seq == seq }
}

/**
 * 阶段 1B：带 sN 单份正文 + 纯名花名册 → 逐句归属、现场称呼、二字情绪、1..40 字演绎词。
 * 键集合必须与 1A 冻结的谈话行完全一致；任一固定格非法整章重答，不补号、不默认填充。
 */
internal class LineDirectorCard(
    private val chapter: BatchAnalysisRunner.ChapterText,
    segments: List<RaSegment>,
    private val prevLimit: Int,
    private val nextLimit: Int,
    private val knownNames: List<String>,
    overrides: List<RaSegmentOverride> = emptyList(),
) {
    private val paragraphs = chapter.paragraphs
    private val dialogue = segments
        .filter { it.roleType != SpeechRoleType.Narrator }
        .sortedWith(compareBy({ it.paragraphIndex }, { it.start }))
    private val overridesBySpan = overrides.associateBy { it.paragraphIndex to it.textHash }
    val count: Int get() = dialogue.size
    private val anchors = paragraphs.associate { paraKey(it.index) to it.index }

    val prompt: String = buildString {
        val prev = ObservationAssembly.takeContextByParagraphs(chapter.prevText, prevLimit, fromTail = true)
        if (prev.isNotBlank()) {
            appendLine("【前情·只读，不属于本章 pN】")
            appendLine(prev)
        }
        appendLine("=== 待分析文本 ===")
        appendLine("[${chapterKey()}]")
        val byParagraph = dialogue.withIndex().groupBy { it.value.paragraphIndex }
            .mapValues { (_, rows) -> rows.sortedBy { it.value.start } }
        for (para in paragraphs) {
            val text = para.text
            val rows = byParagraph[para.index].orEmpty()
            append("[${paraKey(para.index)}] ")
            var cursor = 0
            for ((index, segment) in rows) {
                val start = segment.start.coerceIn(cursor, text.length)
                append(text.substring(cursor, start).replace('\n', ' '))
                append("[s${index + 1} □]")
                cursor = start
            }
            appendLine(text.substring(cursor).replace('\n', ' '))
        }
        val next = ObservationAssembly.takeContextByParagraphs(chapter.nextText, nextLimit, fromTail = false)
        if (next.isNotBlank()) {
            appendLine("【后续·只读，不属于本章 pN】")
            appendLine(next)
        }
        if (knownNames.isNotEmpty()) {
            appendLine("【已知人物参考·只读】[${chapterKey()}] [${knownNames.joinToString(",") { JSONObject.quote(it) }}]")
        }
    }

    fun shape(cardKey: String = chapterKey()): CardShape.Fields {
        val keys = (1..count).map { "s$it" }
        val ref = CardShape.Text(keys + listOf("N", "U"))
        val name = CardShape.Text(maxLength = 64)
        val emotion = CardShape.Text(maxLength = 16)
        val instruction = CardShape.Text(maxLength = 160)
        val at = CardShape.Text(anchors.keys + "none")
        val line = CardShape.Shared("line_$cardKey", CardShape.Fields(linkedMapOf(
            "ref" to ref,
            "name" to name,
            "emotion" to emotion,
            "instruction" to instruction,
            "at" to at,
        )))
        return CardShape.Fields(linkedMapOf(
            "lines" to CardShape.Fields((1..count).associate { "s$it" to line }, countAnswers = true),
        ))
    }

    fun decode(card: JSONObject): LineDirectionPayload {
        val lines = card.getJSONObject("lines")
        requireCard(lines.length() == count, CardFailure.EVIDENCE, "lines-keys")
        val roots = LinkedHashMap<Int, LinkedHashSet<String>>()
        val out = ArrayList<LineDirection>(count)
        var narratorCorrections = 0
        for (seq in 1..count) {
            val row = lines.getJSONObject("s$seq")
            val ref = row.getString("ref").trim()
            val name = row.getString("name").trim()
            val rawEmotion = row.getString("emotion").trim()
            val rawInstruction = row.getString("instruction").trim()
            val at = row.getString("at").trim()
            // v1.1：单句演绎格式异常按行软修，绝不因一句坏格连坐拒收整章（真机 ⑨）。
            val emotion = softEmotion(rawEmotion)
            val instruction = softInstruction(rawInstruction)
            requireCard(at == "none" || at in anchors, CardFailure.EVIDENCE, "s$seq:at")
            val segment = dialogue[seq - 1]
            when {
                ref == "N" -> {
                    // N 即旁白声明。模型常把旁白引导语误标 N 并附任意情绪/演绎词；硬校验 name 与
                    // 固定「平静/自然朗读」会让单格不符连坐整章（T51 明令禁止）。旁白行固定口径输出，
                    // 证据不支持时按既有规则降级 U，保留台词与模型词，不拒整卡。
                    val override = overridesBySpan[segment.paragraphIndex to segment.spanOverrideKey()]
                    val paragraph = paragraphs.firstOrNull { it.index == segment.paragraphIndex }?.text.orEmpty()
                    val lead = paragraph.take(segment.start).trimEnd(' ', '：', ':').takeLast(120)
                    val adjacent = lead.substringAfterLast('”').substringAfterLast('」').substringAfterLast('。').trimEnd()
                    val supported = override?.narrator == true || (override?.characterId == null && at != "none" &&
                        (anchors[at] == segment.paragraphIndex && STATIC_PREDICATE.containsMatchIn(adjacent) ||
                            anchors[at] == segment.paragraphIndex - 1 && adjacent.isBlank() &&
                            paragraphs.firstOrNull { it.index == segment.paragraphIndex - 1 }?.text
                                ?.trimEnd(' ', '：', ':')?.let(STATIC_PREDICATE::containsMatchIn) == true))
                    if (supported) {
                        out.add(LineDirection(seq, "N", "N", "旁白", "平静", "自然朗读", at, true))
                        narratorCorrections++
                    } else {
                        // N 被误当逃生选项时只降为 U，不删台词、不连坐整章。
                        out.add(LineDirection(seq, "U", "U$seq", "待辨", emotion, instruction, at,
                            narratorUnconfirmed = true))
                    }
                }
                ref == "U" -> {
                    // 模型自报待辨：name 不参与强校验，统一落「待辨」，保留其情绪/演绎词供播放回退。
                    out.add(LineDirection(seq, "U", "U$seq", "待辨", emotion, instruction, at))
                }
                else -> {
                    val first = Regex("s([1-9][0-9]*)").matchEntire(ref)?.groupValues?.get(1)?.toIntOrNull()
                        ?: throw io.legado.app.help.readaloud.analysis.CardRejected(
                            CardFailure.EVIDENCE, "s$seq:ref",
                        )
                    requireCard(first <= seq, CardFailure.EVIDENCE, "s$seq:forward-ref")
                    requireCard(name.isNotBlank() && name != "旁白" && name != "待辨",
                        CardFailure.EVIDENCE, "s$seq:person-name")
                    if (first == seq) {
                        roots.getOrPut(first) { LinkedHashSet() }.add(name)
                    } else {
                        requireCard(first in roots, CardFailure.EVIDENCE, "s$seq:dangling-ref")
                        roots.getValue(first).add(name)
                    }
                    out.add(LineDirection(seq, "s$first", "s$first", name, emotion, instruction, at))
                }
            }
        }
        val speakers = roots.map { (first, surfaces) ->
            val ordered = surfaces.toList()
            LineSpeaker("s$first", ordered.first(), ordered, first)
        }
        return LineDirectionPayload(out, speakers, narratorCorrections)
    }

    private fun softEmotion(value: String): String {
        val points = value.codePoints().toArray()
        return if (points.size == 2 &&
            points.all { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN } &&
            !value.any(Char::isISOControl)
        ) value else "平静"
    }

    private fun softInstruction(value: String): String {
        val cleaned = value.filter { !it.isISOControl() || it == '\n' || it == '\t' }
            .replace('\n', ' ').replace('\t', ' ').trim()
        if (cleaned.isEmpty()) return "自然朗读"
        val points = cleaned.codePoints().toArray()
        return if (points.size <= 40) cleaned else String(points, 0, 40)
    }

    private fun chapterKey() = "c${chapter.chapterIndex + 1}"
    private companion object {
        val STATIC_PREDICATE = Regex("(?:刻着|刻有|镌刻|写着|写有|写道|印着|印有|记载|题着|题有|标着|标明|显示|载明)\\s*$")
    }
}
