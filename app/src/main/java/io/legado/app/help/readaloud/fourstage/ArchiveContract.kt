package io.legado.app.help.readaloud.fourstage

import kotlinx.serialization.Serializable
import org.json.JSONObject

@Serializable
data class ArchiveSentence(
    val text: String,
    val proofKeys: List<String>,
    val evidenceIds: List<String> = emptyList(),
)

@Serializable
data class ArchivePeriod(val fromProof: String?, val toProof: String?, val value: String)

data class ArchiveUpdate(
    val taskKey: String,
    val group: ObsGroup,
    val title: String,
    val operation: String,
    val summary: String,
    val sentences: List<ArchiveSentence>,
    val periods: List<ArchivePeriod>,
)

data class ArchiveTask(
    val taskKey: String,
    val allowedGroups: Set<ObsGroup>,
    val proofKeys: Set<String>,
)

object ArchiveContract {

    private val OPERATIONS = setOf("summarize", "evolve", "flagConflict", "user")

    /** S4 硬护栏：group 在 targetGroups 内；每句 proofKeys 非空且全在本题白名单；periods 端点合法。 */
    fun decode(raw: String, slot: String, tasks: Map<String, ArchiveTask>): List<ArchiveUpdate> {
        val (json, duplicates) = FourStageJson.decodeObject(raw)
        if (duplicates.isNotEmpty()) throw ObservationRejected("ARCHIVE_DUPLICATE_KEY:${duplicates.first()}")
        val root = try { JSONObject(json) } catch (e: Exception) {
            throw ObservationRejected("ARCHIVE_JSON_PARSE:${e.localizedMessage}")
        }
        val chapters = root.optJSONObject("chapters") ?: throw ObservationRejected("ARCHIVE_NO_CHAPTERS")
        val body = chapters.optJSONObject(slot) ?: throw ObservationRejected("ARCHIVE_WRONG_SLOT")
        val arr = body.optJSONArray("updates") ?: throw ObservationRejected("ARCHIVE_NO_UPDATES")
        val out = ArrayList<ArchiveUpdate>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val taskKey = o.optString("taskKey").trim()
            val task = tasks[taskKey] ?: continue
            val group = ObsGroup.of(o.optString("group")) ?: continue
            if (group !in task.allowedGroups) continue
            val sentences = ArrayList<ArchiveSentence>()
            val sArr = o.optJSONArray("sentences") ?: continue
            for (j in 0 until sArr.length()) {
                val s = sArr.optJSONObject(j) ?: continue
                val text = s.optString("text").trim()
                if (text.isEmpty()) continue
                val keys = buildList {
                    val p = s.optJSONArray("proofKeys") ?: return@buildList
                    for (k in 0 until p.length()) add(p.optString(k).trim())
                }
                // 每句 proofKeys 非空且全在本题白名单；否则该句丢弃，整组保留其余合法句。
                if (keys.isEmpty() || keys.any { it !in task.proofKeys }) continue
                sentences.add(ArchiveSentence(text, keys.distinct()))
            }
            if (sentences.isEmpty()) continue
            val periods = ArrayList<ArchivePeriod>()
            val pArr = o.optJSONArray("periods") ?: org.json.JSONArray()
            for (j in 0 until pArr.length()) {
                val p = pArr.optJSONObject(j) ?: continue
                val from = p.optString("fromProof").trim().takeIf { it.isNotEmpty() && it != "null" }
                val to = p.optString("toProof").trim().takeIf { it.isNotEmpty() && it != "null" }
                if ((from != null && from !in task.proofKeys) || (to != null && to !in task.proofKeys)) continue
                periods.add(ArchivePeriod(from, to, p.optString("value").trim()))
            }
            out.add(
                ArchiveUpdate(
                    taskKey, group, o.optString("title").ifBlank { group.storage },
                    o.optString("operation").takeIf { it in OPERATIONS } ?: "summarize",
                    o.optString("summary"), sentences, periods,
                ),
            )
        }
        return out
    }
}
