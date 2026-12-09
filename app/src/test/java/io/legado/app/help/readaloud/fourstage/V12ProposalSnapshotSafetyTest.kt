package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.analysis.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.io.ByteArrayInputStream

/** Forged imported proposal snapshots may never mutate a different book on revert. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class V12ProposalSnapshotSafetyTest {
    private lateinit var db: AppDatabase
    private lateinit var chars: RaCharacterRepository
    private lateinit var maintenance: RaBookMaintenanceRepository
    private lateinit var executor: RaArchiveProposalExecutor
    private lateinit var actor: RaCharacterEntity
    private lateinit var foreign: RaCharacterEntity
    private lateinit var foreignVoice: RaVoiceProfileEntity
    private val proposal = RaArchiveProposalEntity("prop-snapshot", "b", "c-b", kind = "SPLIT_WRONG_MERGE",
        fromChapter = 0, toChapter = 0, status = "APPLIED", appliedEventId = "apply-snapshot")

    @Before fun setup() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>(); app.injectAsAppCtx()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val words = WordLibraryRepository(app)
        chars = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        val builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        val config = AnalysisConfigStore(app); val models = AiModelRepository(app)
        val archives = RaArchiveService(db, builds, chars, AiSpeechClient(models, config, AiRequestScheduler()), models, config)
        executor = RaArchiveProposalExecutor(db, chars, ReadAloudVoicePoolRepository(app), archives)
        maintenance = RaBookMaintenanceRepository(app, db, db.raBuildDao, db.raCharacterDao,
            ReadAloudAudioCacheRepository(app), ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds),
            builds, RaPlanARepository(db, db.raPlanADao), db.raDirectionDao)
        actor = RaCharacterEntity("c-b", "b", "张三", gender = "男", ageBand = "青年", status = "ACTIVE")
        foreign = RaCharacterEntity("c-foreign", "foreign", "其他书角色", gender = "女", ageBand = "青年", status = "ACTIVE")
        db.raCharacterDao.upsertCharacter(actor); db.raCharacterDao.upsertCharacter(foreign)
        chars.attachAliasesIfAbsent("foreign", foreign.id, listOf("她的别名"), 0, "user")
        chars.setDefaultVoice(foreign.id, "女青年_原声", "foreign-entry")
        foreignVoice = db.raCharacterDao.voiceProfilesOf(foreign.id).single()
    }
    @After fun close() { db.close() }

    private fun snapshot() = ProposalApplySnapshot(proposalId = proposal.id, kind = proposal.kind,
        targetCharacterId = actor.id, characters = listOf(actor))
    private fun event(snapshot: ProposalApplySnapshot) = RaIdentityEventEntity("apply-snapshot", "b", "PROPOSAL_APPLY",
        sourceId = actor.id, targetId = actor.id, beforeJson = RaJsonCodec.encode(snapshot))
    private suspend fun put(snapshot: ProposalApplySnapshot) {
        db.raArchiveDao.upsertProposal(proposal)
        db.raPlanADao.upsertEvent(event(snapshot))
    }
    private suspend fun importSnapshot(snapshot: ProposalApplySnapshot): Pair<Boolean, String> {
        val data = ExportPackageV5(books = listOf(ExportBookV5("b", characters = listOf(actor),
            archiveProposals = listOf(proposal), identityEvents = listOf(event(snapshot)))))
        return maintenance.importBooksJson(ByteArrayInputStream(RaJsonCodec.encode(data).toByteArray()))
    }
    private suspend fun assertForeignIntact() {
        assertEquals(foreign, db.raCharacterDao.character(foreign.id))
        assertEquals(foreignVoice, db.raCharacterDao.voiceProfile(foreignVoice.id))
        assertEquals(listOf("她的别名"), chars.aliasesOf(foreign.id).map { it.surface })
    }
    @Test fun V34_importRejectsCreatedCharacterFromDifferentBook() = runBlocking {
        val result = importSnapshot(snapshot().copy(createdCharacterId = foreign.id))
        assertFalse("forged createdCharacterId must be rejected before import writes: $result", result.first)
        assertNull(db.raArchiveDao.proposal(proposal.id)); assertForeignIntact()
    }
    @Test fun V34_revertRejectsCreatedCharacterFromDifferentBookWithoutAnyWrite() = runBlocking {
        put(snapshot().copy(createdCharacterId = foreign.id))
        assertFalse(executor.revertProposalEvent("b", "apply-snapshot"))
        assertEquals("APPLIED", db.raArchiveDao.proposal(proposal.id)!!.status); assertForeignIntact()
    }
    @Test fun V34_importRejectsDelegatedProfileWithSpoofedBookAndExistingForeignId() = runBlocking {
        val forged = foreignVoice.copy(bookKey = "b", characterId = actor.id, voiceTag = "攻击替换")
        val result = importSnapshot(snapshot().copy(delegatedMergeSource = actor.id, delegatedProfiles = listOf(forged)))
        assertFalse("delegate profile global key belongs to another book: $result", result.first)
        assertNull(db.raArchiveDao.proposal(proposal.id)); assertForeignIntact()
    }
    @Test fun V34_revertRejectsDelegatedProfileWithSpoofedBookAndExistingForeignId() = runBlocking {
        val forged = foreignVoice.copy(bookKey = "b", characterId = actor.id, voiceTag = "攻击替换")
        put(snapshot().copy(delegatedMergeSource = actor.id, delegatedProfiles = listOf(forged)))
        assertFalse(executor.revertProposalEvent("b", "apply-snapshot")); assertForeignIntact()
    }
    @Test fun V34_validSameBookSnapshotStillImportsAndReverts() = runBlocking {
        val result = importSnapshot(snapshot())
        assertTrue(result.second, result.first)
        assertTrue(executor.revertProposalEvent("b", "apply-snapshot"))
        assertEquals("PENDING", db.raArchiveDao.proposal(proposal.id)!!.status); assertForeignIntact()
    }
}
