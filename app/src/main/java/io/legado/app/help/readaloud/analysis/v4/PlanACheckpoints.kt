package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import org.json.JSONArray
import org.json.JSONObject

/** 1A/1B 断点的最小 JSON 编解码；正文仍以 contentHash 校验，不另存整章副本。 */
internal object PlanACheckpoints {

    fun stage1Fingerprint(resolverVersion: String, contentHash: String, prompt: String): String =
        io.legado.app.data.repository.RaPlanARepository.digest(
            listOf(resolverVersion, "stage1", contentHash, prompt).joinToString("\u0000"),
        )

    fun stage1bFingerprint(
        resolverVersion: String,
        stage1Digest: String,
        prompt: String,
        prevLimit: Int,
        nextLimit: Int,
        names: List<String>,
    ): String = io.legado.app.data.repository.RaPlanARepository.digest(
        // 纯名册是版本内冻结的只读参考；书里后加人物不应让已完成的 1B 断点失效。
        listOf(
            resolverVersion, "stage1b", stage1Digest, prompt, prevLimit.toString(), nextLimit.toString(),
        ).joinToString("\u0000"),
    )

    fun digestOfSegments(segments: List<RaSegment>): String =
        io.legado.app.data.repository.RaPlanARepository.digest(encodeSegments(segments))

    fun encodeSegments(segments: List<RaSegment>): String = JSONArray().apply {
        segments.forEach { segment ->
            put(JSONObject().apply {
                put("p", segment.paragraphIndex)
                put("s", segment.start)
                put("e", segment.end)
                put("r", segment.roleType.name)
            })
        }
    }.toString()

    fun decodeSegments(paragraphs: List<CanonicalSpeechParagraph>, payload: String): List<RaSegment> {
        val byIndex = paragraphs.associateBy { it.index }
        val array = JSONArray(payload)
        return buildList {
            for (i in 0 until array.length()) {
                val row = array.getJSONObject(i)
                val paragraph = byIndex[row.getInt("p")] ?: continue
                val start = row.getInt("s").coerceIn(0, paragraph.text.length)
                val end = row.getInt("e").coerceIn(start, paragraph.text.length)
                val text = paragraph.text.substring(start, end)
                if (text.isBlank()) continue
                add(
                    RaSegment(
                        id = "",
                        analysisId = "",
                        bookKey = "",
                        chapterIndex = 0,
                        paragraphIndex = paragraph.index,
                        start = start,
                        end = end,
                        chapterPosition = paragraph.chapterPosition + start,
                        text = text,
                        roleType = runCatching { SpeechRoleType.valueOf(row.getString("r")) }
                            .getOrDefault(SpeechRoleType.Narrator),
                    ),
                )
            }
        }
    }

    fun encodeDirections(payload: LineDirectionPayload): String = JSONObject().apply {
        put("lines", JSONArray().apply {
            payload.lines.forEach { line ->
                put(JSONObject().apply {
                    put("seq", line.seq)
                    put("ref", line.ref)
                    put("localKey", line.localKey)
                    put("name", line.name)
                    put("emotion", line.emotion)
                    put("instruction", line.instruction)
                    put("at", line.at)
                    put("narrator", line.narratorCorrection)
                })
            }
        })
        put("speakers", JSONArray().apply {
            payload.speakers.forEach { speaker ->
                put(JSONObject().apply {
                    put("localKey", speaker.localKey)
                    put("name", speaker.name)
                    put("surfaces", JSONArray(speaker.surfaces))
                    put("firstSeq", speaker.firstSeq)
                })
            }
        })
        put("narratorCorrections", payload.narratorCorrections)
    }.toString()

    fun decodeDirections(payload: String): LineDirectionPayload {
        val root = JSONObject(payload)
        val lines = root.getJSONArray("lines")
        val speakers = root.optJSONArray("speakers") ?: JSONArray()
        return LineDirectionPayload(
            lines = buildList {
                for (i in 0 until lines.length()) {
                    val row = lines.getJSONObject(i)
                    add(
                        LineDirection(
                            seq = row.getInt("seq"),
                            ref = row.getString("ref"),
                            localKey = row.getString("localKey"),
                            name = row.getString("name"),
                            emotion = row.getString("emotion"),
                            instruction = row.getString("instruction"),
                            at = row.getString("at"),
                            narratorCorrection = row.optBoolean("narrator"),
                        ),
                    )
                }
            },
            speakers = buildList {
                for (i in 0 until speakers.length()) {
                    val row = speakers.getJSONObject(i)
                    val surfaces = row.optJSONArray("surfaces") ?: JSONArray()
                    add(
                        LineSpeaker(
                            localKey = row.getString("localKey"),
                            name = row.getString("name"),
                            surfaces = buildList { for (j in 0 until surfaces.length()) add(surfaces.getString(j)) },
                            firstSeq = row.getInt("firstSeq"),
                        ),
                    )
                }
            },
            narratorCorrections = root.optInt("narratorCorrections", 0),
        )
    }
}
