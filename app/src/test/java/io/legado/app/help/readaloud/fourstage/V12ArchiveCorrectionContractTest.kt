package io.legado.app.help.readaloud.fourstage

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class V12ArchiveCorrectionContractTest {
    private fun sample() = JSONObject(File("src/test/resources/fourstage-v12/s4b_disguise_migrate_sample.json").readText()).getJSONObject("expectedResponse")
    private val task = CorrectionTask("t_chr_zs", "book", "zs", mapOf("p1" to CorrectionProof("e1", "A"),
        "p2" to CorrectionProof("e2", "B")), mapOf("k1" to CorrectionPeer("ls", setOf(0, 1, 2, 3, 9, 11))), 11)
    private fun row(o: JSONObject) = o.getJSONObject("chapters").getJSONObject("c1").getJSONArray("proposals").getJSONObject(0)
    private fun decode(o: JSONObject = sample(), t: CorrectionTask = task, statuses: Map<String, String> = emptyMap()) =
        ArchiveCorrectionContract.decode(o.toString(), "c1", mapOf(task.taskKey to t), statuses)
    @Test fun V30_canonicalConvertsOneBasedRangeAndKeepsVoiceStrategy() {
        val p = decode().single()
        assertEquals(2, p.fromChapter); assertEquals(9, p.toChapter)
        assertEquals("ls", p.peerCharacterId); assertEquals("REUSE_PEER_VOICE", p.voiceStrategy)
        assertEquals("[\"e1\",\"e2\"]", p.evidenceIdsJson)
    }
    @Test fun V30_cdOnlyAndRevokedNeverProduceProposal() {
        assertTrue(decode(t = task.copy(proofs = task.proofs.mapValues { it.value.copy(grade = "D") })).isEmpty())
        assertTrue(decode(t = task.copy(proofs = task.proofs.mapValues { it.value.copy(valid = false) })).isEmpty())
    }
    @Test fun V30_foreignTaskPeerAndProofAreIsolated() {
        for ((key, value) in listOf("taskKey" to "t_unknown", "peerKey" to "k9")) {
            val o = sample(); row(o).put(key, value); assertTrue(decode(o).isEmpty())
        }
        val o = sample(); row(o).put("proofKeys", org.json.JSONArray().put("p9")); assertTrue(decode(o).isEmpty())
        assertTrue(decode(t = task.copy(peers = mapOf("k1" to CorrectionPeer("zs", setOf(2))))).isEmpty())
    }
    @Test fun V30_badAndEmptyIntervalsAreRejected() {
        for ((from, to) in listOf(0 to 10, 10 to 3, 3 to 99)) {
            val o = sample(); row(o).put("fromChapter", from).put("toChapter", to); assertTrue(decode(o).isEmpty())
        }
        assertTrue(decode(t = task.copy(peers = mapOf("k1" to CorrectionPeer("ls", setOf(0, 1, 11))))).isEmpty())
    }
    @Test fun V30_appliedOrDismissedNeverResurrects() {
        val id = decode().single().id
        for (status in listOf("APPLIED", "DISMISSED")) assertTrue(decode(statuses = mapOf(id to status)).isEmpty())
        assertEquals(id, decode(statuses = mapOf(id to "REVERTED")).single().id)
    }
    @Test fun V30_openRangeUsesWatermarkButNeverFutureChapter() {
        val o = sample(); row(o).put("toChapter", JSONObject.NULL)
        assertEquals(-1, decode(o).single().toChapter)
        row(o).put("fromChapter", 99); assertTrue(decode(o).isEmpty())
    }
}
