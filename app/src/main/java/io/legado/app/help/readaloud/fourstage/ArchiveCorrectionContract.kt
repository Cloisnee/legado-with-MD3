package io.legado.app.help.readaloud.fourstage

import io.legado.app.data.entities.readaloud.RaArchiveProposalEntity
import io.legado.app.domain.model.readaloud.SpeechIdentity
import org.json.JSONArray
import org.json.JSONObject

/** 本题匿名句柄只在当次请求有效；所有跨书/撤证/空区间检查先于落提案。 */
data class CorrectionProof(val evidenceId: String, val grade: String, val valid: Boolean = true)
data class CorrectionPeer(val characterId: String, val occupiedChapters: Set<Int>)
data class CorrectionTask(
    val taskKey: String,
    val bookKey: String,
    val characterId: String,
    val proofs: Map<String, CorrectionProof>,
    val peers: Map<String, CorrectionPeer>,
    val watermarkChapter: Int,
)

object ArchiveCorrectionContract {
    val KINDS = setOf("DISGUISE_MIGRATE", "SPLIT_WRONG_MERGE", "LONG_VOICE_SHIFT")

    fun proposalId(book: String, actor: String, kind: String, peer: String?, from: Int, to: Int) =
        "prop_" + SpeechIdentity.cachedBodyHash("$book|$actor|$kind|${peer.orEmpty()}|$from|$to").take(32)

    fun decode(raw: String, slot: String, tasks: Map<String, CorrectionTask>,
        existingStatuses: Map<String, String> = emptyMap()): List<RaArchiveProposalEntity> {
        val (json, duplicates) = FourStageJson.decodeObject(raw)
        if (duplicates.isNotEmpty()) throw ObservationRejected("CORRECTION_DUPLICATE_KEY")
        val body = JSONObject(json).optJSONObject("chapters")?.optJSONObject(slot)
            ?: throw ObservationRejected("CORRECTION_WRONG_SLOT")
        val rows = body.optJSONArray("proposals") ?: throw ObservationRejected("CORRECTION_NO_PROPOSALS")
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            fun text(key: String) = (row.opt(key) as? String)?.trim().orEmpty()
            fun number(key: String): Int? = (row.opt(key) as? Number)?.let {
                it.toInt().takeIf { value -> value.toDouble() == it.toDouble() }
            }
            val task = tasks[text("taskKey")] ?: return@mapNotNull null
            val kind = text("kind").takeIf { it in KINDS } ?: return@mapNotNull null
            val peerKey = text("peerKey")
            val peer = if (peerKey.isBlank()) null else task.peers[peerKey] ?: return@mapNotNull null
            if (peer?.characterId == task.characterId || kind == "DISGUISE_MIGRATE" && peer == null) return@mapNotNull null
            val proofKeys = row.optJSONArray("proofKeys")?.let { array ->
                (0 until array.length()).map { array.opt(it) as? String ?: "" }
            }.orEmpty()
            if (proofKeys.isEmpty() || proofKeys.any { it !in task.proofs || task.proofs[it]?.valid != true } ||
                proofKeys.none { isStrongGrade(task.proofs[it]?.grade.orEmpty()) }) return@mapNotNull null
            val from = number("fromChapter")?.takeIf { it >= 1 }?.minus(1) ?: return@mapNotNull null
            val to = if (!row.has("toChapter") || row.isNull("toChapter")) -1
                else number("toChapter")?.takeIf { it >= from + 1 }?.minus(1) ?: return@mapNotNull null
            if (from > task.watermarkChapter || to > task.watermarkChapter) return@mapNotNull null
            val effectiveEnd = if (to == -1) task.watermarkChapter else to
            if (kind == "DISGUISE_MIGRATE" && peer!!.occupiedChapters.none { it in from..effectiveEnd }) return@mapNotNull null
            val strategy = text("voiceStrategy").takeIf { it in setOf("REUSE_PEER_VOICE", "CAST_NEW", "NONE") }
                ?: return@mapNotNull null
            if (strategy == "REUSE_PEER_VOICE" && peer == null) return@mapNotNull null
            if (kind == "LONG_VOICE_SHIFT" && strategy == "NONE") return@mapNotNull null
            val gender = text("targetGender")
            val age = text("targetAgeBand")
            val role = text("targetRoleType")
            if (strategy == "CAST_NEW" && (gender !in setOf("男", "女") || age !in setOf("幼年", "少年", "青年", "中年", "老年") ||
                role !in setOf("核心", "路人", "特殊"))) return@mapNotNull null
            val id = proposalId(task.bookKey, task.characterId, kind, peer?.characterId, from, to)
            if (existingStatuses[id] in setOf("APPLIED", "DISMISSED")) return@mapNotNull null
            RaArchiveProposalEntity(id, task.bookKey, task.characterId, peer?.characterId, kind, from, to,
                strategy, text("voiceLabel"), gender, age, role.ifBlank { "核心" },
                JSONArray(proofKeys.map { task.proofs.getValue(it).evidenceId }.distinct()).toString(), text("reason"))
        }.distinctBy { it.id }
    }
}
