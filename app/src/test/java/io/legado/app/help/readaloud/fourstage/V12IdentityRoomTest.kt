package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.repository.RaCharacterRepository
import io.legado.app.data.repository.WordLibraryRepository
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.help.readaloud.analysis.v4.*
import kotlinx.coroutines.runBlocking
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
class V12IdentityRoomTest {
    private lateinit var db: AppDatabase
    private lateinit var chars: RaCharacterRepository
    private lateinit var resolver: IdentityResolver
    private val seen = ArrayList<IdentityQuestion>()
    @Before fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>(); app.injectAsAppCtx()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        val words = WordLibraryRepository(app)
        chars = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        resolver = IdentityResolver(chars, words, CharacterCardProjector(), object : IdentityArbiter {
            override suspend fun decide(bookKey: String, questions: List<IdentityQuestion>): List<IdentityAnswer> {
                seen.addAll(questions)
                return questions.map { IdentityAnswer(it.key, RaVerdict.UNKNOWN, null, 0f, "保守未定", emptyList()) }
            }
        })
    }
    @After fun close() { db.close() }
    private fun sp(key: String, name: String) = RaLocalSpeaker("a4#$key", "a4", key, listOf(name), name,
        roleType = "核心", gender = "男", ageBand = "中年")
    private suspend fun actor(name: String) = chars.ensureCharacter("b", name, "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit")

    @Test fun V19_zhaoBeforeLinCannotRecallLin() = runBlocking {
        val lin = actor("林砚"); actor("周同")
        val zhao = sp("L1", "赵奎"); val known = sp("L2", "林砚")
        val result = resolver.resolveChapter("b", 3, "第4章", listOf(zhao, known), emptyList(), emptyList())
        assertEquals(lin.id, result.resolutions.getValue("L2").characterId)
        assertNotEquals(lin.id, result.resolutions.getValue("L1").characterId)
        assertTrue(seen.filter { it.speaker.primaryName == "赵奎" }.all { q -> q.candidates.none { it.characterId == lin.id } })
        assertTrue(result.resolutions.getValue("L1").candidateIds.none { it == lin.id })
    }
    @Test fun V19_batchReverseOrderHasSameExclusion() = runBlocking {
        val lin = actor("林砚"); actor("周同")
        val speakers = listOf(sp("L1", "赵奎"), sp("L2", "林砚"))
        val result = resolver.resolveBatch("b", listOf(IdentityResolver.BatchChapterInput(3, "第4章", speakers, emptyList())))
        assertEquals(lin.id, result.getValue("a4#L2").characterId)
        assertNotEquals(lin.id, result.getValue("a4#L1").characterId)
        assertTrue(seen.filter { it.speaker.primaryName == "赵奎" }.all { it.candidates.none { c -> c.characterId == lin.id } })
    }
    @Test fun V20_mentionCannotTakeIndependentSpeakerOccupiedIdentity() = runBlocking {
        val lin = actor("林砚")
        val mention = RaLocalMention("a4#M1", "a4", "M1", listOf("林砚"), "林砚", "核心", "男", "青年")
        val result = resolver.resolveChapter("b", 3, "第4章", listOf(sp("L1", "林砚")), listOf(mention), emptyList())
        val mentionId = result.mentionResolutions[mention.id]?.characterId
        assertNotEquals(lin.id, mentionId)
    }
    @Test fun V16_invalidFreeTextCannotWriteBasicEnums() = runBlocking {
        val actor = chars.ensureCharacter("b", "宫理", "核心", "未知", "当前身体极度虚弱", 0, emptyList(), "ACTIVE", "ai", "default")
        assertEquals("男", actor.gender); assertEquals("青年", actor.ageBand)
        chars.updateAttributes(actor.id, "", "没有明确性别", "沉寂三年后异变打破生活")
        assertEquals("男", chars.character(actor.id)!!.gender); assertEquals("青年", chars.character(actor.id)!!.ageBand)
    }
    @Test fun V25_disguiseBorrowsExactPeerDefaultWithoutConsumingPool() = runBlocking {
        val self = actor("张三"); val peer = actor("李四")
        chars.setDefaultVoice(peer.id, "男中年-对方默认音色", "entry-peer")
        val original = chars.voiceProfilesOf(peer.id).single()
        chars.saveVoiceProfile(original.copy(voiceRevision = 7))
        val prior = chars.voiceProfilesOf(peer.id).single()
        val service = VoiceCastingService(io.legado.app.data.repository.ReadAloudVoicePoolRepository(
            ApplicationProvider.getApplicationContext()), chars)
        val spec = VoiceCastingService.VoiceStateSpec(self.id, "DISGUISE", "李四", "男", "中年", "核心", 0, 0,
            applySlices = listOf(1..1), targetCharacterId = peer.id, targetName = "李四")
        val id = service.ensureStateProfiles("b", 0, "第1章", listOf(spec), "h").values.single()
        val borrowed = chars.voiceProfilesOf(self.id).single { it.id == id }
        assertEquals(prior.voiceTag, borrowed.voiceTag)
        assertEquals(prior.voiceEntryId, borrowed.voiceEntryId)
        assertEquals(prior.voiceRevision, borrowed.voiceRevision)
        assertEquals(prior, chars.voiceProfilesOf(peer.id).single())
    }
    @Test fun V22_mentionBuildsArchiveWithoutDefaultVoice() = runBlocking {
        val mention = RaLocalMention("a4#M1", "a4", "M1", listOf("张五"), "张五", "核心", "男", "中年")
        val result = resolver.resolveChapter("b", 3, "第4章", emptyList(), listOf(mention), emptyList())
        val id = result.mentionResolutions.getValue(mention.id).characterId
        assertTrue(chars.voiceProfilesOf(id).isEmpty())
        val later = resolver.resolveChapter("b", 4, "第5章", listOf(sp("L1", "张五")), emptyList(), emptyList())
        assertEquals(id, later.resolutions.getValue("L1").characterId)
    }
}
