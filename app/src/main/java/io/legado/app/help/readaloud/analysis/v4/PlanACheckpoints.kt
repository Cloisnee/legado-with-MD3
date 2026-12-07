package io.legado.app.help.readaloud.analysis.v4

import io.legado.app.data.repository.RaPlanARepository.Companion.digest
import io.legado.app.help.readaloud.fourstage.FourStagePrompts
import org.json.JSONArray
import org.json.JSONObject

/** 四阶段断点的最小 JSON 编解码；正文仍以 contentHash 校验，不另存整章副本。 */
internal object PlanACheckpoints {

    /** 03 §3：S1 指纹显式包含切片器与协议版本；改 S2 词不会洗掉已交 S1。 */
    const val S1_PROTOCOL_VERSION = "s1.v1"

    /** 03 §3：S2 指纹挂在 S1 有效摘要之后，改 S1 结果才连带 S2 失效。 */
    const val S2_PROTOCOL_VERSION = "s2.v1"

    fun stage1Fingerprint(contentHash: String, prompt: String): String {
        val effective = prompt.ifBlank { FourStagePrompts.DEFAULT_S1 }
        return digest(
            listOf(
                contentHash,
                io.legado.app.help.readaloud.fourstage.ChapterSlicer.VERSION,
                S1_PROTOCOL_VERSION,
                digest(effective),
            ).joinToString("|"),
        )
    }

    /**
     * S2 指纹：s1Digest + 前后文/名册摘要 + S2 协议与有效提示词。
     * [s1Digest] 承载完整 S1 剧本（切片、逐句说话人/情绪/指导），不是只记位置角色。
     */
    fun stage2Fingerprint(
        s1Digest: String,
        contextBeforeHash: String,
        contextAfterHash: String,
        rosterSnapshotHash: String,
        prompt: String,
    ): String = digest(
        listOf(
            s1Digest,
            contextBeforeHash,
            contextAfterHash,
            rosterSnapshotHash,
            S2_PROTOCOL_VERSION,
            digest(prompt.ifBlank { FourStagePrompts.DEFAULT_S2 }),
        ).joinToString("|"),
    )

    fun stage1Digest(scriptPayload: String): String = digest(scriptPayload)

    fun textHash(text: String): String = digest(text)

    fun rosterHash(names: List<String>): String = digest(names.joinToString("\u0000"))

    /**
     * 按配置上限冻结前后文，只取完整段落；单段就超限时退化为字符截断。
     * limit=0 表示关闭。返回的实际内容同时用于 S2 请求与指纹，保证二者一致。
     */
    fun freezeContext(text: String, limit: Int, fromEnd: Boolean): String {
        if (limit <= 0) return ""
        val body = text.trim()
        if (body.isEmpty()) return ""
        if (body.length <= limit) return body
        val paragraphs = body.split(Regex("\\r?\\n+")).filter { it.isNotBlank() }
        if (paragraphs.isEmpty()) return ""
        val ordered = if (fromEnd) paragraphs.asReversed() else paragraphs
        val picked = ArrayDeque<String>()
        var used = 0
        for (paragraph in ordered) {
            val cost = paragraph.length + if (used == 0) 0 else 1
            if (used + cost > limit) break
            if (fromEnd) picked.addFirst(paragraph) else picked.addLast(paragraph)
            used += cost
        }
        val joined = picked.joinToString("\n")
        return when {
            joined.isNotBlank() -> joined
            fromEnd -> body.takeLast(limit)
            else -> body.take(limit)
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
