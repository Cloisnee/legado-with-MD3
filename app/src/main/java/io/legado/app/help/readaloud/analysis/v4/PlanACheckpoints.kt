package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaSegment
import io.legado.app.data.repository.RaPlanARepository.Companion.digest
import io.legado.app.help.readaloud.fourstage.FourStagePrompts
import org.json.JSONArray
import org.json.JSONObject

/** 四阶段断点的最小 JSON 编解码；正文仍以 contentHash 校验，不另存整章副本。 */
internal object PlanACheckpoints {

    fun stage1Fingerprint(resolverVersion: String, contentHash: String, prompt: String): String {
        val effective = prompt.ifBlank { FourStagePrompts.DEFAULT_S1 }
        return digest(
            listOf(resolverVersion, "stage1", contentHash, effective)
                .joinToString("") { "${it.length}:$it" },
        )
    }

    fun digestOfSegments(segments: List<RaSegment>): String = digest(encodeSegments(segments))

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
                val paragraph = byIndex.getValue(row.getInt("p"))
                val start = row.getInt("s")
                val end = row.getInt("e")
                val text = paragraph.text.substring(start, end)
                require(text.isNotBlank())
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
                        roleType = SpeechRoleType.valueOf(row.getString("r")),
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
                    put("narratorUnconfirmed", line.narratorUnconfirmed)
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
                            narratorUnconfirmed = row.optBoolean("narratorUnconfirmed"),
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
