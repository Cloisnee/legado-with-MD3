package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.domain.model.readaloud.v4.observationKind
import io.legado.app.help.readaloud.fourstage.ChapterSlice
import io.legado.app.help.readaloud.fourstage.EdgeObs
import io.legado.app.help.readaloud.fourstage.RiskObs
import io.legado.app.help.readaloud.fourstage.VoiceObs
import org.json.JSONArray
import org.json.JSONObject

/**
 * EXTRACTED 观察包的统一编解码与恢复器（前台/后台共用）。
 *
 * 03 §3：EXTRACTED 断点保存 S2 归一局部人/提及/事实/边/风险/声线提案；恢复时必须整体可用，
 * 任一块缺失都视为不可恢复（由调用方重跑 S2），绝不以“无变声/无关系”的空结果继续发布。
 * 快照内的 [KEY_FINGERPRINT] 是 S2 分层语义指纹；只有与本次输入重算结果一致才复用。
 */
internal object ExtractionSnapshot {

    const val KEY_FINGERPRINT = "s2Fingerprint"

    data class Restored(
        val payload: Stage2Payload,
        val contexts: Map<String, String>,
        val directions: LineDirectionPayload,
        val voices: List<VoiceObs>,
        val slices: List<ChapterSlice>,
        val edges: List<EdgeObs>,
        val risks: List<RiskObs>,
        val quality: String,
    )

    fun encode(
        quality: String,
        directions: LineDirectionPayload,
        payload: Stage2Payload,
        voices: List<VoiceObs>,
        slices: List<ChapterSlice>,
        edges: List<EdgeObs>,
        risks: List<RiskObs>,
        contexts: Map<String, String>,
        s2Fingerprint: String,
        bodyUrl: String? = null,
        bodyHash: String? = null,
    ): String = JSONObject().apply {
        put("quality", quality)
        put("directions", JSONObject(PlanACheckpoints.encodeDirections(directions)))
        put("speakers", packEntries(payload.speakers))
        put("mentions", packEntries(payload.mentions))
        put("voices", packVoices(voices))
        put("slices", packSlices(slices))
        put("edges", packEdges(edges))
        put("risks", packRisks(risks))
        put("contexts", JSONObject(contexts))
        put(KEY_FINGERPRINT, s2Fingerprint)
        if (bodyUrl != null && bodyHash != null) {
            put("bodyUrl", bodyUrl)
            put("bodyHash", bodyHash)
        }
    }.toString()

    fun fingerprintOf(snapshot: JSONObject): String = snapshot.optString(KEY_FINGERPRINT)

    /**
     * 从已提交的分析快照恢复；指纹不符或任一观察块缺失时返回 null。
     * 段与本地人来自本次已落库的 EXTRACTED 分析，保证 seqMap 与已发布切片一致。
     */
    fun decode(
        snapshot: JSONObject,
        expectedFingerprint: String,
        segments: List<RaSegment>,
        localSpeakers: List<RaLocalSpeaker>,
        evidence: List<RaEvidence>,
    ): Restored? {
        if (expectedFingerprint.isNotBlank() && fingerprintOf(snapshot) != expectedFingerprint) return null
        val byId = localSpeakers.associateBy { it.id }
        val seqMap = segments.mapNotNull { segment ->
            if (segment.seq <= 0) return@mapNotNull null
            val localKey = segment.localSpeakerId?.let { byId[it]?.localKey } ?: return@mapNotNull null
            segment.seq to localKey
        }.toMap()
        val directions = snapshot.optJSONObject("directions")?.let {
            runCatching { PlanACheckpoints.decodeDirections(it.toString()) }.getOrNull()
        } ?: return null
        val voices = snapshot.optJSONArray("voices")?.let(::restoredVoices) ?: return null
        val slices = snapshot.optJSONArray("slices")?.let(::restoredSlices) ?: return null
        val edges = snapshot.optJSONArray("edges")?.let(::restoredEdges) ?: return null
        val risks = snapshot.optJSONArray("risks")?.let(::restoredRisks) ?: return null
        val contexts = snapshot.optJSONObject("contexts")?.let { obj ->
            obj.keys().asSequence().associateWith(obj::getString)
        } ?: return null
        return Restored(
            payload = Stage2Payload(
                seqMap = seqMap,
                speakers = restoredEntries(snapshot.optJSONArray("speakers") ?: return null),
                mentions = restoredEntries(snapshot.optJSONArray("mentions") ?: return null),
                evidence = restoredEvidence(evidence),
            ),
            contexts = contexts,
            directions = directions,
            voices = voices,
            slices = slices,
            edges = edges,
            risks = risks,
            quality = snapshot.optString("quality"),
        )
    }

    private fun packEntries(entries: List<Stage2Speaker>) = JSONArray().apply {
        entries.forEach { speaker ->
            put(JSONObject().apply {
                put("key", speaker.key)
                put("name", speaker.name)
                put("aliases", JSONArray(speaker.aliases))
                put("roletype", speaker.roleType)
                put("gender", speaker.gender)
                put("age", speaker.ageBand)
                put("genderSource", speaker.genderSource)
                put("ageSource", speaker.ageSource)
            })
        }
    }

    private fun restoredEntries(entries: JSONArray): List<Stage2Speaker> =
        (0 until entries.length()).map { index ->
            val entry = entries.getJSONObject(index)
            val aliases = entry.getJSONArray("aliases")
            Stage2Speaker(
                key = entry.getString("key"), name = entry.getString("name"),
                aliases = (0 until aliases.length()).map(aliases::getString),
                roleType = entry.getString("roletype"), gender = entry.getString("gender"),
                ageBand = entry.getString("age"), genderSource = entry.getString("genderSource"),
                ageSource = entry.getString("ageSource"),
            )
        }

    private fun restoredEvidence(evidence: List<RaEvidence>): List<Stage2Evidence> =
        evidence.map { row ->
            val parts = when (row.type) {
                RaEvidenceType.RELATION -> row.objectText.split('|', limit = 3)
                RaEvidenceType.VOICE_STATE ->
                    listOf(row.objectText.substringBeforeLast('|'), row.objectText.substringAfterLast('|'))
                else -> emptyList()
            }
            Stage2Evidence(
                type = row.type,
                subjectKey = row.subjectLocalId.removePrefix("${row.analysisId}#"),
                objectKey = row.objectLocalId.substringAfterLast('#').takeIf { it.isNotEmpty() },
                objectText = parts.firstOrNull() ?: row.objectText,
                chapter = row.sourceChapter,
                paragraphIndex = row.paragraphIndex,
                start = row.start,
                end = row.end,
                quote = row.excerpt,
                detail = parts.getOrNull(1).orEmpty(),
                scope = row.scope,
                verified = row.verified,
                kind = row.observationKind,
                locator = row.locator,
                support = row.support,
                assertion = row.assertion,
                anchorsJson = row.anchorsJson,
                mode = row.mode,
                polarity = row.polarity,
                storyScope = row.storyScope,
                grade = row.grade,
                state = row.state,
                direction = row.direction,
                strength = row.strength,
                refsJson = row.refsJson,
            )
        }

    private fun packVoices(entries: List<VoiceObs>) = JSONArray().apply {
        entries.forEach { voice ->
            put(JSONObject().apply {
                put("sub", voice.sub); put("kind", voice.kind); put("label", voice.label)
                put("targetGender", voice.targetGender); put("targetAgeBand", voice.targetAgeBand)
                put("targetRoleType", voice.targetRoleType); put("targetDesc", voice.targetDesc)
                put("apply", packRanges(voice.apply)); put("refs", packRanges(voice.refs))
                put("continuity", voice.continuity); put("grade", voice.grade)
                put("mode", voice.mode); put("polarity", voice.polarity); put("scope", voice.scope)
                put("eligibleForCasting", voice.eligibleForCasting)
            })
        }
    }

    private fun restoredVoices(arr: JSONArray): List<VoiceObs> =
        (0 until arr.length()).mapNotNull { index ->
            val o = arr.optJSONObject(index) ?: return@mapNotNull null
            VoiceObs(
                sub = o.optString("sub"), kind = o.optString("kind"), label = o.optString("label"),
                targetGender = o.optString("targetGender"), targetAgeBand = o.optString("targetAgeBand"),
                targetRoleType = o.optString("targetRoleType"), targetDesc = o.optString("targetDesc"),
                apply = parseRanges(o.optJSONArray("apply")), refs = parseRanges(o.optJSONArray("refs")),
                continuity = o.optString("continuity", "scene"), grade = o.optString("grade", "C"),
                mode = o.optString("mode", "叙述"), polarity = o.optString("polarity", "肯定"),
                scope = o.optString("scope", "现场"), eligibleForCasting = o.optBoolean("eligibleForCasting"),
            )
        }

    private fun packSlices(entries: List<ChapterSlice>) = JSONArray().apply {
        entries.forEach { slice ->
            put(JSONObject().apply {
                put("sliceNo", slice.sliceNo); put("paragraphIndex", slice.paragraphIndex)
                put("fragIndex", slice.fragIndex); put("start", slice.start); put("end", slice.end)
                put("text", slice.text)
            })
        }
    }

    private fun restoredSlices(arr: JSONArray): List<ChapterSlice> =
        (0 until arr.length()).mapNotNull { index ->
            val o = arr.optJSONObject(index) ?: return@mapNotNull null
            ChapterSlice(
                sliceNo = o.optInt("sliceNo"), paragraphIndex = o.optInt("paragraphIndex"),
                fragIndex = o.optInt("fragIndex"), start = o.optInt("start"), end = o.optInt("end"),
                text = o.optString("text"),
            )
        }

    private fun packEdges(entries: List<EdgeObs>) = JSONArray().apply {
        entries.forEach { edge ->
            put(JSONObject().apply {
                put("left", edge.left); put("right", edge.right); put("kind", edge.kind)
                put("mode", edge.mode); put("polarity", edge.polarity); put("grade", edge.grade)
                put("scope", edge.scope); put("refs", packRanges(edge.refs))
                edge.external?.let { put("external", it) }
            })
        }
    }

    private fun restoredEdges(arr: JSONArray): List<EdgeObs> =
        (0 until arr.length()).mapNotNull { index ->
            val o = arr.optJSONObject(index) ?: return@mapNotNull null
            EdgeObs(
                left = o.optString("left"), right = o.optString("right"), kind = o.optString("kind"),
                mode = o.optString("mode", "叙述"), polarity = o.optString("polarity", "肯定"),
                grade = o.optString("grade", "C"), refs = parseRanges(o.optJSONArray("refs")),
                external = o.optString("external").takeIf { it.isNotBlank() && !o.isNull("external") },
                scope = o.optString("scope", "现场"),
            )
        }

    private fun packRisks(entries: List<RiskObs>) = JSONArray().apply {
        entries.forEach { risk ->
            put(JSONObject().apply {
                put("left", risk.left); put("right", risk.right ?: JSONObject.NULL)
                put("surface", risk.surface); put("reason", risk.reason); put("refs", packRanges(risk.refs))
            })
        }
    }

    private fun restoredRisks(arr: JSONArray): List<RiskObs> =
        (0 until arr.length()).mapNotNull { index ->
            val o = arr.optJSONObject(index) ?: return@mapNotNull null
            RiskObs(
                left = o.optString("left"),
                right = o.optString("right").takeIf { it.isNotBlank() && !o.isNull("right") },
                surface = o.optString("surface"), reason = o.optString("reason"),
                refs = parseRanges(o.optJSONArray("refs")),
            )
        }

    private fun packRanges(ranges: List<IntRange>) = JSONArray().apply {
        ranges.forEach { range -> put(JSONArray().put(range.first).put(range.last)) }
    }

    private fun parseRanges(arr: JSONArray?): List<IntRange> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { index ->
            val pair = arr.optJSONArray(index) ?: return@mapNotNull null
            val start = pair.optInt(0, -1)
            val end = pair.optInt(1, -1)
            if (start < 1 || end < start) null else start..end
        }
    }
}
