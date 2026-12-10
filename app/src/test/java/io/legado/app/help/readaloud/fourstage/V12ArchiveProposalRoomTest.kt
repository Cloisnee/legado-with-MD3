package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfileKind
import io.legado.app.help.readaloud.analysis.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12ArchiveProposalRoomTest {
    private lateinit var db: AppDatabase
    private lateinit var chars: RaCharacterRepository
    private lateinit var executor: RaArchiveProposalExecutor
    private lateinit var archives: RaArchiveService
    private lateinit var models: AiModelRepository
    private lateinit var app: Application
    private lateinit var zs: String
    private lateinit var ls: String
    @Before fun setup() = runBlocking {
        app = ApplicationProvider.getApplicationContext()
        app.injectAsAppCtx()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        chars = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, WordLibraryRepository(app))
        val builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        models = AiModelRepository(app)
        val config = AnalysisConfigStore(app)
        archives = RaArchiveService(db, builds, chars, AiSpeechClient(models, config, AiRequestScheduler()), models, config)
        executor = RaArchiveProposalExecutor(db, chars, ReadAloudVoicePoolRepository(app), archives)
        zs = chars.ensureCharacter("b", "张三", "核心", "男", "青年", 10, emptyList(), "ACTIVE", "ai", "explicit").id
        ls = chars.ensureCharacter("b", "李四", "核心", "男", "中年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        chars.setDefaultVoice(zs, "男青年01", "entry-zs")
        chars.setDefaultVoice(ls, "男中年01", "entry-ls")
        for (chapter in listOf(0, 1, 2, 3, 9, 10, 11)) {
            val aid = "a$chapter"
            db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity(aid, "b", "src", chapter, "h$chapter", "v", "RESOLVED"))
            db.raBuildDao.upsertBuild(RaChapterBuildEntity("b", "src", chapter, "h$chapter", "IDENTITY_READY", aid))
            val cid = if (chapter == 10) zs else ls
            val local = "$aid#L1"
            db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity(local, aid, "L1", "[\"角色\"]", "角色",
                roleType = "核心", gender = "男", ageBand = "中年", characterId = cid, resolution = "RESOLVED")))
            db.raBuildDao.upsertSegments(listOf(RaSegmentEntity("s$chapter", aid, "b", chapter, 0, 0, 5, 0, "台词$chapter", "Character",
                seq = 1, localSpeakerId = local, characterId = cid, sliceNoStart = 1, sliceNoEnd = 1, sliceNosJson = "[1]")))
            db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("e$chapter", "b", aid, chapter + 1, 0, 0, 5, "原文$chapter", "ATTRIBUTE",
                subjectLocalId = local, objectText = "第${chapter + 1}章经历", grade = "A", subKind = "本章动线", groupKey = "TIMELINE", refsJson = "[1]")))
            db.raCharacterDao.insertAttribute(RaAttributeObsEntity("att$chapter", "b", cid, "本章动线", "第${chapter + 1}章经历", chapter, "e$chapter", "explicit"))
            db.raCharacterDao.insertRelation(RaRelationObsEntity("rel$chapter", "b", cid, "同门", targetCharacterId = if (cid == ls) zs else ls,
                targetText = "对方", fromChapter = chapter, evidenceId = "e$chapter"))
        }
    }
    @After fun close() { db.close() }
    private suspend fun proposal(kind: String = "DISGUISE_MIGRATE", from: Int = 2, to: Int = 9): RaArchiveProposalEntity {
        val p = RaArchiveProposalEntity(ArchiveCorrectionContract.proposalId("b", zs, kind, ls, from, to), "b", zs,
            if (kind == "DISGUISE_MIGRATE") ls else null, kind, from, to,
            if (kind == "DISGUISE_MIGRATE") "REUSE_PEER_VOICE" else "CAST_NEW", "伪装：李四", "男", "中年", "核心", "[\"e10\"]", "揭面后区间订正")
        db.raArchiveDao.upsertProposal(p)
        return p
    }
    @Test fun V31_disguiseMovesOnlyThreeToTenAndReusesExactVoice() = runBlocking {
        val p = proposal()
        val oldSegments = db.raBuildDao.allSegmentsOf("b").associateBy { it.id }
        val oldAttrs = db.raCharacterDao.attributesOfBook("b").associateBy { it.id }
        val oldProfiles = db.raCharacterDao.voiceProfilesOfBook("b")
        executor.applyProposal("b", p.id).getOrThrow()
        val disguise = db.raCharacterDao.voiceProfilesOf(zs).single { it.kind == "DISGUISE" }
        val peerDefault = oldProfiles.single { it.characterId == ls && it.kind == "DEFAULT" }
        assertEquals(peerDefault.voiceTag, disguise.voiceTag)
        assertEquals(peerDefault.voiceEntryId, disguise.voiceEntryId)
        assertEquals(peerDefault.voiceRevision, disguise.voiceRevision)
        for (chapter in listOf(0, 1, 11)) {
            assertEquals(oldSegments["s$chapter"], db.raBuildDao.segment("s$chapter"))
            assertEquals(oldAttrs["att$chapter"], db.raCharacterDao.attribute("att$chapter"))
        }
        for (chapter in listOf(2, 3, 9)) {
            assertEquals(zs, db.raBuildDao.segment("s$chapter")!!.characterId)
            assertEquals(disguise.id, db.raBuildDao.segment("s$chapter")!!.voiceProfileId)
            assertEquals(zs, db.raCharacterDao.attribute("att$chapter")!!.characterId)
        }
        assertEquals(oldProfiles.single { it.characterId == ls }, db.raCharacterDao.voiceProfilesOf(ls).single())
        assertTrue(db.raCharacterDao.relationsOfBook("b").none { it.characterId == it.targetCharacterId })
        assertEquals("APPLIED", db.raArchiveDao.proposal(p.id)!!.status)
        assertTrue(executor.applyProposal("b", p.id).isFailure)
    }
    @Test fun V32_revertRestoresExactSegmentsObservationsRelationsVoicesAndOwners() = runBlocking {
        val p = proposal()
        val segments = db.raBuildDao.allSegmentsOf("b").sortedBy { it.id }
        val attrs = db.raCharacterDao.attributesOfBook("b").sortedBy { it.id }
        val rels = db.raCharacterDao.relationsOfBook("b").sortedBy { it.id }
        val voices = db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id }
        val locals = db.raBuildDao.localSpeakersOfBook("b").sortedBy { it.id }
        val actors = db.raCharacterDao.allCharacters("b").sortedBy { it.id }
        val event = executor.applyProposal("b", p.id).getOrThrow()
        assertTrue(executor.revertProposalEvent("b", event))
        assertEquals(segments, db.raBuildDao.allSegmentsOf("b").sortedBy { it.id })
        assertEquals(attrs, db.raCharacterDao.attributesOfBook("b").sortedBy { it.id })
        assertEquals(rels, db.raCharacterDao.relationsOfBook("b").sortedBy { it.id })
        assertEquals(voices, db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id })
        assertEquals(locals, db.raBuildDao.localSpeakersOfBook("b").sortedBy { it.id })
        assertEquals(actors, db.raCharacterDao.allCharacters("b").sortedBy { it.id })
        assertEquals("PENDING", db.raArchiveDao.proposal(p.id)!!.status)
        assertFalse(executor.revertProposalEvent("b", event))
    }
    @Test fun V31_userOwnedSegmentNeverMigrates() = runBlocking {
        val user = db.raBuildDao.segment("s3")!!.copy(source = "user")
        db.raBuildDao.upsertSegments(listOf(user))
        val p = proposal(); executor.applyProposal("b", p.id).getOrThrow()
        assertEquals(user, db.raBuildDao.segment("s3"))
        assertEquals(ls, db.raBuildDao.localSpeaker("a3#L1")!!.characterId)
    }
    @Test fun V33_longVoiceShiftApplyRevertDoesNotTouchExistingSegments() = runBlocking {
        val p = proposal("LONG_VOICE_SHIFT")
        val before = db.raBuildDao.allSegmentsOf("b").sortedBy { it.id }
        val event = executor.applyProposal("b", p.id).getOrThrow()
        assertTrue(db.raCharacterDao.voiceProfilesOf(zs).any { it.kind == "AGE_PERIOD" })
        assertEquals(before, db.raBuildDao.allSegmentsOf("b").sortedBy { it.id })
        assertTrue(executor.revertProposalEvent("b", event))
        assertTrue(db.raCharacterDao.voiceProfilesOf(zs).none { it.kind == "AGE_PERIOD" })
    }
    @Test fun V33_splitWithoutHistoryOnlyMovesSpecifiedIntervalAndReverts() = runBlocking {
        val p = proposal("SPLIT_WRONG_MERGE", 10, 10)
        val before = db.raBuildDao.allSegmentsOf("b").sortedBy { it.id }
        val beforeAttrs = db.raCharacterDao.attributesOfBook("b").sortedBy { it.id }
        val event = executor.applyProposal("b", p.id).getOrThrow()
        val destination = db.raBuildDao.segment("s10")!!.characterId!!
        assertNotEquals(zs, destination)
        assertTrue(db.raCharacterDao.voiceProfilesOf(destination).any { it.kind == "DEFAULT" })
        assertTrue(executor.revertProposalEvent("b", event))
        assertEquals(before, db.raBuildDao.allSegmentsOf("b").sortedBy { it.id })
        assertEquals(beforeAttrs, db.raCharacterDao.attributesOfBook("b").sortedBy { it.id })
    }
    @Test fun V33_splitUsingMergeLedgerRestoresExactPreApplyStateOnUndo() = runBlocking {
        chars.mergeCharacters(ls, zs, "旧误合并")
        val beforeSegments = db.raBuildDao.allSegmentsOf("b").sortedBy { it.id }
        val beforeAttrs = db.raCharacterDao.attributesOfBook("b").sortedBy { it.id }
        val beforeVoices = db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id }
        val beforeAliases = db.raCharacterDao.aliasesOfBook("b").sortedBy { it.characterId + it.normalized }
        val beforePeople = db.raCharacterDao.allCharacters("b").sortedBy { it.id }
        val beforeLinks = db.raCharacterDao.linksOfBook("b").sortedBy { it.id }
        val beforeRedirects = db.raCharacterDao.redirectsOfBook("b").sortedBy { it.fromCharacterId }
        val p = proposal("SPLIT_WRONG_MERGE", 2, 9)
        val event = executor.applyProposal("b", p.id).getOrThrow()
        assertEquals("ACTIVE", db.raCharacterDao.character(ls)!!.status)
        assertTrue(executor.revertProposalEvent("b", event))
        assertEquals(beforeSegments, db.raBuildDao.allSegmentsOf("b").sortedBy { it.id })
        assertEquals(beforeAttrs, db.raCharacterDao.attributesOfBook("b").sortedBy { it.id })
        assertEquals(beforeVoices, db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id })
        assertEquals(beforeAliases, db.raCharacterDao.aliasesOfBook("b").sortedBy { it.characterId + it.normalized })
        assertEquals(beforePeople, db.raCharacterDao.allCharacters("b").sortedBy { it.id })
        assertEquals(beforeLinks, db.raCharacterDao.linksOfBook("b").sortedBy { it.id })
        assertEquals(beforeRedirects, db.raCharacterDao.redirectsOfBook("b").sortedBy { it.fromCharacterId })
    }
    @Test fun V27_noSignalChapterCreatesZeroCorrectionTasks() = runBlocking {
        archives.enqueueChapter("b", 0)
        assertTrue(db.raArchiveDao.correctionTasksOfBook("b").isEmpty())
    }
    @Test fun V34_deleteBookRemovesBothNewTables() = runBlocking {
        proposal()
        archives.enqueueManualCorrection("b", zs)
        RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao).deleteBook("b", "书名")
        assertTrue(db.raArchiveDao.proposalsOfBook("b").isEmpty())
        assertTrue(db.raArchiveDao.correctionTasksOfBook("b").isEmpty())
    }
    @Test fun V30_applyRechecksCrossBookAndRevokedEvidenceBeforeAnyWrite() = runBlocking {
        val p = proposal()
        val before = db.raBuildDao.allSegmentsOf("b")
        assertTrue(executor.applyProposal("foreign", p.id).isFailure)
        db.raArchiveDao.upsertProposal(p.copy(evidenceIdsJson = "[\"missing\"]"))
        assertTrue(executor.applyProposal("b", p.id).isFailure)
        assertEquals(before, db.raBuildDao.allSegmentsOf("b"))
        assertEquals("PENDING", db.raArchiveDao.proposal(p.id)!!.status)
    }
    @Test fun V33_splitWithoutMergeLedgerMovesOnlyRangeAndRevertsExactly() = runBlocking {
        val source = ls
        val p = proposal("SPLIT_WRONG_MERGE").copy(characterId = source, voiceLabel = "独立的赵奎")
        db.raArchiveDao.upsertProposal(p)
        val segments = db.raBuildDao.allSegmentsOf("b").sortedBy { it.id }
        val attrs = db.raCharacterDao.attributesOfBook("b").sortedBy { it.id }
        val rels = db.raCharacterDao.relationsOfBook("b").sortedBy { it.id }
        val voices = db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id }
        val event = executor.applyProposal("b", p.id).getOrThrow()
        val newId = db.raBuildDao.segment("s2")!!.characterId!!
        assertNotEquals(source, newId)
        assertEquals("ACTIVE", db.raCharacterDao.character(newId)!!.status)
        assertEquals(1, db.raCharacterDao.voiceProfilesOf(newId).count { it.kind == "DEFAULT" })
        for (chapter in listOf(0, 1, 11)) assertEquals(source, db.raBuildDao.segment("s$chapter")!!.characterId)
        for (chapter in listOf(2, 3, 9)) assertEquals(newId, db.raCharacterDao.attribute("att$chapter")!!.characterId)
        assertTrue(executor.revertProposalEvent("b", event))
        assertEquals(segments, db.raBuildDao.allSegmentsOf("b").sortedBy { it.id })
        assertEquals(attrs, db.raCharacterDao.attributesOfBook("b").sortedBy { it.id })
        assertEquals(rels, db.raCharacterDao.relationsOfBook("b").sortedBy { it.id })
        assertEquals(voices, db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id })
        assertEquals("MERGED", db.raCharacterDao.character(newId)!!.status)
        assertEquals("PENDING", db.raArchiveDao.proposal(p.id)!!.status)
    }
    @Test fun V33_splitFromRealMergeLedgerAndRevertRestoresMergedSnapshotExactly() = runBlocking {
        chars.mergeCharacters(ls, zs, "误合并复现")
        val merged = db.raCharacterDao.character(ls)!!
        assertEquals("MERGED", merged.status)
        val p = proposal("SPLIT_WRONG_MERGE").copy(peerCharacterId = ls)
        db.raArchiveDao.upsertProposal(p)
        val segments = db.raBuildDao.allSegmentsOf("b").sortedBy { it.id }
        val attrs = db.raCharacterDao.attributesOfBook("b").sortedBy { it.id }
        val rels = db.raCharacterDao.relationsOfBook("b").sortedBy { it.id }
        val voices = db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id }
        val aliases = db.raCharacterDao.aliasesOfBook("b").sortedBy { it.normalized + it.characterId }
        val links = db.raCharacterDao.linksOfBook("b").sortedBy { it.id }
        val redirects = db.raCharacterDao.redirectsOfBook("b").sortedBy { it.fromCharacterId }
        val beforeActors = db.raCharacterDao.allCharacters("b").sortedBy { it.id }
        val event = executor.applyProposal("b", p.id).getOrThrow()
        assertEquals("ACTIVE", db.raCharacterDao.character(ls)!!.status)
        assertEquals(ls, db.raBuildDao.segment("s2")!!.characterId)
        assertTrue(db.raCharacterDao.voiceProfilesOf(ls).any { it.kind == "DEFAULT" })
        assertTrue(executor.revertProposalEvent("b", event))
        assertEquals(segments, db.raBuildDao.allSegmentsOf("b").sortedBy { it.id })
        assertEquals(attrs, db.raCharacterDao.attributesOfBook("b").sortedBy { it.id })
        assertEquals(rels, db.raCharacterDao.relationsOfBook("b").sortedBy { it.id })
        assertEquals(voices, db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id })
        assertEquals(aliases, db.raCharacterDao.aliasesOfBook("b").sortedBy { it.normalized + it.characterId })
        assertEquals(links, db.raCharacterDao.linksOfBook("b").sortedBy { it.id })
        assertEquals(redirects, db.raCharacterDao.redirectsOfBook("b").sortedBy { it.fromCharacterId })
        assertEquals(beforeActors, db.raCharacterDao.allCharacters("b").sortedBy { it.id })
    }
    @Test fun V34_exportColdImportPreservesCorrectionTablesAndCrossBookIdRejectsZeroWrites() = runBlocking {
        db.raBuildDao.upsertIdentity(RaBookIdentityEntity("https://v12.invalid/book", "b", "src",
            bookName = "订正往返验收", author = "测试"))
        val proposal = proposal()
        val task = RaArchiveCorrectionTaskEntity("b", zs, "[\"MANUAL_CHECK\"]", "[\"$ls\"]", "digest", 10)
        db.raArchiveDao.upsertCorrectionTask(task)
        fun maintenance(database: AppDatabase): RaBookMaintenanceRepository {
            val builds = RaBuildRepository(database, database.raBuildDao, database.raCharacterDao, database.raDirectionDao)
            return RaBookMaintenanceRepository(app, database, database.raBuildDao, database.raCharacterDao,
                ReadAloudAudioCacheRepository(app), ReadAloudCatalogRepository(database.bookDao, database.bookChapterDao,
                    database.raBuildDao, builds), builds, RaPlanARepository(database, database.raPlanADao), database.raDirectionDao)
        }
        val out = java.io.ByteArrayOutputStream()
        assertEquals(1, maintenance(db).exportBooksJson(listOf("b"), out))
        val cold = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val imported = maintenance(cold).importBooksJson(java.io.ByteArrayInputStream(out.toByteArray()))
            assertTrue(imported.second, imported.first)
            assertEquals(proposal, cold.raArchiveDao.proposal(proposal.id))
            assertEquals(task, cold.raArchiveDao.correctionTask("b", zs))
            val bActor = chars.ensureCharacter("foreign", "他书人物", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit")
            db.raArchiveDao.upsertProposal(proposal.copy(bookKey = "foreign", characterId = bActor.id, peerCharacterId = null,
                evidenceIdsJson = "[]"))
            val foreignBefore = db.raArchiveDao.proposalsOfBook("foreign")
            val bad = maintenance(db).importBooksJson(java.io.ByteArrayInputStream(out.toByteArray()))
            assertFalse(bad.first)
            assertEquals(foreignBefore, db.raArchiveDao.proposalsOfBook("foreign"))
            assertEquals(task, db.raArchiveDao.correctionTask("b", zs))
        } finally { cold.close() }
    }

    @Test fun V33_mergedPeerRequiresMatchingUnrevertedLedgerAndDisguiseStillRejects() = runBlocking {
        val peer = db.raCharacterDao.character(ls)!!
        db.raCharacterDao.upsertCharacter(peer.copy(status = "MERGED"))
        val split = proposal("SPLIT_WRONG_MERGE").copy(peerCharacterId = ls)
        db.raArchiveDao.upsertProposal(split)
        val before = db.raBuildDao.allSegmentsOf("b")
        assertTrue(executor.applyProposal("b", split.id).isFailure)
        assertEquals(before, db.raBuildDao.allSegmentsOf("b"))
        val disguise = proposal()
        assertTrue(executor.applyProposal("b", disguise.id).isFailure)
        assertEquals("PENDING", db.raArchiveDao.proposal(disguise.id)!!.status)
        assertEquals(before, db.raBuildDao.allSegmentsOf("b"))
    }

    @Test fun V31_noneMigratesToDefaultAndRevertRestoresOriginalVoices() = runBlocking {
        val p = proposal().copy(voiceStrategy = "NONE")
        db.raArchiveDao.upsertProposal(p)
        val before = db.raBuildDao.allSegmentsOf("b").sortedBy { it.id }
        val profiles = db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id }
        val event = executor.applyProposal("b", p.id).getOrThrow()
        for (chapter in listOf(2, 3, 9)) {
            val segment = db.raBuildDao.segment("s$chapter")!!
            assertEquals(zs, segment.characterId); assertNull(segment.voiceProfileId)
        }
        assertEquals(profiles, db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id })
        assertTrue(executor.revertProposalEvent("b", event))
        assertEquals(before, db.raBuildDao.allSegmentsOf("b").sortedBy { it.id })
        assertEquals(profiles, db.raCharacterDao.voiceProfilesOfBook("b").sortedBy { it.id })
    }

}
