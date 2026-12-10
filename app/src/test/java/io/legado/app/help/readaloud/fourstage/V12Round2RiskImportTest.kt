package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.help.readaloud.analysis.v4.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** Risk endpoints must pass the unchanged real import validator and survive real export/checkpoint restore. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12Round2RiskImportTest {
    private lateinit var db: AppDatabase
    private lateinit var maintenance: RaBookMaintenanceRepository

    @Before fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>(); app.injectAsAppCtx()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        maintenance = RaBookMaintenanceRepository(app, db, db.raBuildDao, db.raCharacterDao,
            ReadAloudAudioCacheRepository(app), ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds),
            builds, RaPlanARepository(db, db.raPlanADao), db.raDirectionDao)
    }
    @After fun close() { db.close() }

    private fun sample(targetId: String?, mention: Boolean = false): ExportBookV5 {
        val aid = "risk-analysis"
        val paragraphs = listOf(CanonicalSpeechParagraph(0, "“我是本尊。”", 0), CanonicalSpeechParagraph(1, "“我是另一个林砚。”", 10))
        val slices = ChapterSlicer.slice(paragraphs)
        val assembly = ScriptAssembly.assemble(paragraphs, slices, listOf(
            ScriptLine(1, "林砚", "愤怒", "喝道"), ScriptLine(2, if (mention) "旁白" else "林砚", "平静", "自然朗读")))
        val ev = EvidenceMap(mapOf("A" to listOf(1)))
        fun person(id: String, says: List<Int>) = PersonObsV2(id, if (says.isEmpty()) "被提及人" else "说话人",
            "核心", says, if (says.isEmpty()) listOf(2) else emptyList(),
            BaseObs(OptObs("林砚", ev), emptyList(), OptObs("男", ev), OptObs("少年", ev)))
        val result = ObservationResult(listOf(person("L1", listOf(1)).copy(other = OtherObs(
            splitRisks = listOf(SplitRiskObs("林砚", targetId, "冒名顶替", "两人不能合并", ev)))),
            person("L2", if (mention) emptyList() else listOf(2))))
        val payload = ObservationAdapter.toStage2Payload(result, assembly, slices, 0)
        val segments = ObservationAssembly.applyStage2(assembly.segments, payload.seqMap, assembly.directions).map { seg ->
            seg.copy(id = "$aid-seg-${seg.seq}", analysisId = aid, bookKey = "risk-book", chapterIndex = 0,
                localSpeakerId = payload.seqMap[seg.seq]?.takeIf { key -> payload.speakers.any { it.key == key } }?.let { "$aid#$it" })
        }
        val snapshot = ExtractionSnapshot.encode("ok", assembly.directions, payload, result.voices, slices,
            result.edges, result.risks, emptyMap(), "risk-fingerprint")
        return ExportBookV5("risk-book", identities = listOf(RaBookIdentityEntity("https://example.com/risk", "risk-book", "source", bookName = "分裂风险书")),
            builds = listOf(RaChapterBuildEntity("risk-book", "source", 0, "body", "EXTRACTED", aid)),
            analyses = listOf(RaChapterAnalysisEntity(aid, "risk-book", "source", 0, "body", "v4.6-fourstage.2", "EXTRACTED", observationJson = snapshot)),
            segments = segments.map { it.toEntity() },
            localSpeakers = ObservationAssembly.buildLocalSpeakers(aid, payload.speakers).map { it.toEntity() },
            localMentions = ObservationAssembly.buildLocalMentions(aid, payload.mentions).map { it.toEntity() },
            evidence = ObservationAssembly.buildEvidence(aid, "risk-book", payload.evidence).map { it.toEntity() })
    }
    private suspend fun importBook(book: ExportBookV5): Pair<Boolean, String> = maintenance.importBooksJson(
        ByteArrayInputStream(RaJsonCodec.encode(ExportPackageV5(books = listOf(book))).toByteArray()))

    @Test fun V15_r2_realExportImportAndCheckpointRestoreKeepValidNullAndInvalidTargets() = runBlocking {
        db.bookDao.insert(Book(bookUrl = "https://example.com/risk", name = "分裂风险书", author = "a"))
        for (targetId in listOf("L2", null, "L404")) {
            // Import is additive: isolate cases so the previous case's different proof ID cannot remain.
            db.raBuildDao.deleteEvidenceOfBook("risk-book")
            val book = sample(targetId)
            val imported = importBook(book); assertTrue(imported.second, imported.first)
            val out = ByteArrayOutputStream()
            assertEquals(1, maintenance.exportBooksJson(listOf("risk-book"), out))
            db.raBuildDao.deleteEvidenceOfBook("risk-book")
            assertTrue(db.raBuildDao.evidence("risk-analysis").isEmpty())
            val reimported = maintenance.importBooksJson(ByteArrayInputStream(out.toByteArray()))
            assertTrue(reimported.second, reimported.first)
            val evidence = db.raBuildDao.evidence("risk-analysis")
            val risk = evidence.single { it.subKind == "分裂风险" }
            assertEquals(if (targetId == "L2") "risk-analysis#L2" else "", risk.objectLocalId)
            assertEquals("林砚", org.json.JSONArray(risk.anchorsJson).getJSONObject(0).getString("target"))
            val restored = ExtractionSnapshot.decode(JSONObject(db.raBuildDao.getAnalysisById("risk-analysis")!!.observationJson),
                "risk-fingerprint", db.raBuildDao.allSegmentsOf("risk-book").map { it.toDomain() },
                db.raBuildDao.localSpeakers("risk-analysis").map { it.toDomain() }, evidence.map { it.toDomain() })
            assertNotNull(restored)
            assertEquals(2, restored!!.payload.mergeSpeakers({ _, _ -> true }).speakers.size)
        }
    }

    @Test fun V15_r2_realImportAcceptsExistingMentionEndpoint() = runBlocking {
        val result = importBook(sample("L2", mention = true)); assertTrue(result.second, result.first)
        assertEquals(1, db.raBuildDao.localSpeakers("risk-analysis").size)
        assertEquals(1, db.raBuildDao.localMentions("risk-analysis").size)
        assertEquals("risk-analysis#L2", db.raBuildDao.evidence("risk-analysis").single { it.subKind == "分裂风险" }.objectLocalId)
    }

    @Test fun V15_r2_realImportStillRejectsDanglingAndCrossAnalysisRiskEndpoints() = runBlocking {
        val book = sample("L2")
        for (target in listOf("risk-analysis#L404", "another-analysis#L2")) {
            val forged = book.copy(evidence = book.evidence.map {
                if (it.subKind == "分裂风险") it.copy(objectLocalId = target) else it
            })
            val result = importBook(forged)
            assertFalse("unchanged import validator must reject $target: $result", result.first)
            assertNull(db.raBuildDao.getAnalysisById("risk-analysis"))
            assertTrue(db.raBuildDao.evidence("risk-analysis").isEmpty())
        }
    }
}
