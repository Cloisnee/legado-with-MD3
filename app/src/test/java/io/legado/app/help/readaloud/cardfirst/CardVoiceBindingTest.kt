package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.model.readaloud.*
import io.legado.app.help.readaloud.playback.ReadAloudAudioCacheKeys

import android.app.Application
import com.github.jing332.tts.store.TtsConfigStore
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.repository.RaCharacterRepository
import io.legado.app.domain.model.readaloud.cards.*
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35])
class CardVoiceBindingTest {
    private fun pools(f:CardFirstIntegrationFixture) {
        val definitions=listOf("核心" to listOf(
            "男童01", "女童01", "少年01", "少女01", "男青年01", "男青年02", "女青年01",
            "男中年01", "女中年01", "男老年01", "女老年01",
        ), "路人" to listOf("路人男童01","路人女童01"))
        File(f.base,"_store").mkdirs()
        File(f.base,"_store/readaloud_ext.json").writeText(JSONObject().put("activeVoiceBanks",JSONArray(definitions.map { it.first })).toString())
        TtsConfigStore.voicesFile(f.app).writeText(JSONArray(definitions.map { (role,tags) ->
            JSONObject().put("group",JSONObject().put("id",role).put("name",role).put("roleType",role))
                .put("list",JSONArray(tags.map { tag -> JSONObject().put("id",tag).put("isEnabled",true)
                    .put("config",JSONObject().put("speechRule",JSONObject().put("tag",tag))) }))
        }).toString())
    }
    private suspend fun ensure(f:CardFirstIntegrationFixture,id:String):RaCardVoiceEntity {
        val card=requireNotNull(f.room.cards.card(id));val doc=requireNotNull(f.room.cards.document(card))
        return requireNotNull(f.casting.ensureBindings(f.bookKey,listOf(CardVoiceCasting.UsedCard(id,doc)),"第1章",f.room.gate.generation())).getValue(id)
    }
    private suspend fun updateAge(f:CardFirstIntegrationFixture,id:String,age:String) {
        val card=requireNotNull(f.room.cards.card(id)); val doc=requireNotNull(f.room.cards.document(card))
        val updated=doc.copy(base=doc.base.copy(age=doc.base.age.copy(value=age,reason="年龄更正")))
        val aliases=org.json.JSONArray(updated.base.aliases.map { it.value })
        f.db.characterCardDao.updateHead(id,updated.base.name.value,updated.base.roleType.value,updated.base.gender.value,
            age,aliases.toString(),updated.doubts.isNotEmpty(),f.room.cards.encode(updated),card.lastChapter,card.currentChapter,
            card.appearanceCount,System.currentTimeMillis())
    }
    @Test fun fourChildRoutesUseExactChildPoolAndNeverAllocateMentionOnlyCards() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            pools(f)
            for(role in listOf("核心","路人")) for(gender in listOf("男","女")) {
                val c=f.room.cards.createCard(f.bookKey,"人物$role$gender",role,gender,"幼年",0,emptyList())
                val voice=ensure(f,c.internalId)
                assertEquals((if(role=="路人") "路人" else "")+(if(gender=="男") "男童01" else "女童01"),voice.voiceTag)
            }
            f.room.cards.createCard(f.bookKey,"仅提及","核心","女","青年",0,emptyList())
            assertEquals(5,f.room.cards.cards(f.bookKey).size);assertEquals(4,f.room.cards.voicesOfBook(f.bookKey).size)
        }
    }
    @Test fun promotionAndRenameKeepVoiceButGenderCorrectionChangesOnceAndLockWins() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            pools(f)
            val c=f.room.cards.createCard(f.bookKey,"路人甲","路人","男","幼年",0,emptyList())
            val original=ensure(f,c.internalId)
            f.room.cards.updateDisplayName(f.bookKey,c.internalId,"正式名")
            f.room.cards.updateBase(f.bookKey,c.internalId,roleType="核心")
            assertEquals(original.voiceTag,ensure(f,c.internalId).voiceTag)
            assertEquals(original.voiceRevision,ensure(f,c.internalId).voiceRevision)
            f.room.cards.updateBase(f.bookKey,c.internalId,gender="女")
            val female=ensure(f,c.internalId)
            assertEquals("女童01",female.voiceTag);assertEquals(original.voiceRevision+1,female.voiceRevision)
            assertEquals(female.voiceRevision,ensure(f,c.internalId).voiceRevision)
            f.room.cards.setVoiceLock(c.internalId,true)
            f.room.cards.updateBase(f.bookKey,c.internalId,gender="男")
            assertEquals(female.voiceTag,ensure(f,c.internalId).voiceTag)
            assertEquals(1,f.room.cards.voicesOfBook(f.bookKey).size)
        }
    }
    @Test fun significantAgeCorrectionsRefreshVoiceButAdjacentAdultBandsDoNot() = runBlocking {
        for ((from,to,changesVoice) in listOf(Triple("少年","中年",true),Triple("幼年","少年",true),Triple("青年","中年",false))) {
            CardFirstIntegrationFixture().use { f ->
                pools(f)
                val card=f.room.cards.createCard(f.bookKey,"年龄更正测试","核心","男",from,0,emptyList())
                val original=ensure(f,card.internalId)
                updateAge(f,card.internalId,to)
                val corrected=ensure(f,card.internalId)
                if (changesVoice) {
                    assertNotEquals("$from->$to must select target age pool",original.voiceTag,corrected.voiceTag)
                    assertEquals(original.voiceRevision+1,corrected.voiceRevision)
                    assertEquals("auto-age-fix",corrected.source)
                    assertEquals(to,corrected.castingAge)
                } else {
                    assertEquals(original.voiceTag,corrected.voiceTag)
                    assertEquals(original.voiceRevision,corrected.voiceRevision)
                }
            }
        }
    }

    @Test fun lockedAgeVoiceDoesNotRefreshWhenAgeChangesAcrossBands() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            pools(f)
            val card=f.room.cards.createCard(f.bookKey,"锁定声线测试","核心","男","少年",0,emptyList())
            val original=ensure(f,card.internalId)
            f.room.cards.setVoiceLock(card.internalId,true)
            updateAge(f,card.internalId,"中年")
            val locked=ensure(f,card.internalId)
            assertEquals(original.voiceTag,locked.voiceTag)
            assertEquals(original.voiceRevision+1,locked.voiceRevision)
            assertTrue(locked.locked)
        }
    }

    @Test fun voiceFromCardKeepsBorrowedVoiceAcrossLargeAgeChange() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            pools(f)
            val source=f.room.cards.createCard(f.bookKey,"张三","核心","男","青年",0,emptyList())
            val sourceVoice=ensure(f,source.internalId)
            val borrowed=f.room.cards.createCard(f.bookKey,"张三(魔化)","核心","男","少年",0,emptyList())
            val document=requireNotNull(f.room.cards.document(borrowed)).copy(voiceFrom=source.internalId)
            f.db.characterCardDao.upsertCard(borrowed.copy(cardDocumentJson=f.room.cards.encode(document)))
            val original=ensure(f,borrowed.internalId)
            assertEquals(sourceVoice.voiceTag,original.voiceTag)
            updateAge(f,borrowed.internalId,"中年")
            val after=ensure(f,borrowed.internalId)
            assertEquals(sourceVoice.voiceTag,after.voiceTag)
            assertEquals(original.voiceRevision,after.voiceRevision)
            assertEquals(source.internalId,after.voiceFromCardId)
        }
    }

    @Test fun borrowingAssignsSourceFirstThenCopiesWithoutFollowingLaterSourceChanges() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            pools(f)
            val source=f.room.cards.createCard(f.bookKey,"李四","核心","男","青年",0,emptyList())
            val copy=f.room.cards.createCard(f.bookKey,"李四(张三伪装)","核心","男","青年",0,emptyList())
            val doc=requireNotNull(f.room.cards.document(copy)).copy(voiceFrom=source.internalId)
            f.db.characterCardDao.upsertCard(copy.copy(cardDocumentJson=f.room.cards.encode(doc)))
            val borrowed=ensure(f,copy.internalId)
            assertEquals(ensure(f,source.internalId).voiceTag,borrowed.voiceTag)
            val updated=if(borrowed.voiceTag=="男青年01") "男青年02" else "男青年01"
            RaCharacterRepository(f.room.cards).setDefaultVoice(source.internalId,updated,updated)
            assertEquals(borrowed.voiceTag,ensure(f,copy.internalId).voiceTag)
            assertEquals(source.internalId,ensure(f,copy.internalId).voiceFromCardId)
        }
    }
    @Test fun staleGenerationReturnsNullAndCannotCreateVoiceAfterDeletion() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            pools(f)
            val card=f.room.cards.createCard(f.bookKey,"林砚","核心","男","青年",0,emptyList())
            val used=CardVoiceCasting.UsedCard(card.internalId,requireNotNull(f.room.cards.document(card)))
            val stale=f.room.gate.generation()
            f.room.gate.withDeletion(f.bookKey) { f.room.chapters.deleteBook(f.bookKey) }
            assertNull(f.casting.ensureBindings(f.bookKey,listOf(used),"第1章",stale))
            assertTrue(f.room.cards.voicesOfBook(f.bookKey).isEmpty())
        }
    }
    @Test fun disguiseGoldenCasesKeepRealLiSiIndependentAndUseBidirectionalLink() = runBlocking {
        for(case in listOf("old","new")) CardFirstIntegrationFixture().use { f ->
            pools(f)
            val zhang=if(case=="old") f.room.cards.createCard(f.bookKey,"张三","核心","男","青年",0,emptyList()) else null
            val li=f.room.cards.createCard(f.bookKey,"李四","核心","男","青年",0,emptyList())
            // The public gold sample intentionally calls LiSi official_2 in both variants.
            val realLi=li.copy(cardId="正式编号_2",cardNumber=2)
            f.db.characterCardDao.upsertCard(realLi)
            val history=listOfNotNull(zhang,realLi).map { c ->
                val d=requireNotNull(f.room.cards.document(c))
                CardHistoryView(c.internalId,c.cardId,c.displayName,c.roleType,c.gender,c.ageBand,emptyList(),d)
            }
            val raw=File("src/test/resources/cardfirst/fixtures/03_disguise_${case}_real_output.json").readText()
            val extraction=CardExtractionContract.decode(raw,5,history.map { it.cardId }.toSet()).extraction
            val decisions=extraction.newCards.associate { it.tempId to MatchDecision(it.tempId,"A",reason="独立面貌") }
            val plan=CardPublicationPlanner(f.bookKey,f.sourceKey,1,"hash","第2章").plan(extraction,decisions,
                history.associateBy { it.cardId },history.associateBy { it.internalId },3,"disguise-$case",emptyList())
            assertTrue(f.room.chapters.publishCards(plan,f.bookKey,f.sourceKey,1,"hash","disguise-$case","s1","s2",null,generation=f.room.gate.generation()))
            val disguise=f.room.cards.cards(f.bookKey).single { it.displayName.contains("伪装") }
            val real=f.room.cards.cards(f.bookKey).single { it.displayName=="张三" }
            assertNotEquals(real.internalId,disguise.internalId);assertNotEquals(realLi.internalId,disguise.internalId)
            assertEquals(1,f.room.cards.linksOfCard(f.bookKey,real.internalId).size)
            assertEquals(1,f.room.cards.linksOfCard(f.bookKey,disguise.internalId).size)
            assertEquals(ensure(f,realLi.internalId).voiceTag,ensure(f,disguise.internalId).voiceTag)
            assertTrue(f.db.characterCardDao.redirectsOfBook(f.bookKey).isEmpty())
        }
    }

    @Test fun aiCacheIdentityAndTitleRouting() {
        val v = ReadAloudVoice("ai_voice:actor", ReadAloudVoice.ENGINE_AI_VOICE, "design_local", "actor", "专属声线", "model1", revision = 2)
        fun key(voice: ReadAloudVoice = v, emotion: String = "温柔", direction: String = "低声") =
            ReadAloudAudioCacheKeys.voiceKey(voice, emotion, direction, SpeechRoleType.Character)
        assertTrue(key().startsWith("ai_voice:ai_voice:actor:2:design_local:"))
        assertTrue(":温柔:" in key())
        assertEquals(5, setOf(key(), key(v.copy(revision = 3)), key(v.copy(traitsJson = "model2")),
            key(emotion = "开心"), key(direction = "高声")).size)
        val narrator = v.copy(id = "n", engineType = ReadAloudVoice.ENGINE_TTS_SERVER)
        val cue = ReadAloudPlaybackCue("标题", 0, 0, -1, v, listOf(narrator), SpeechRoleType.Narrator, null, isChapterTitle = true)
        assertEquals(narrator, SpeechVoiceRouter.route(cue, setOf(v.engineType, narrator.engineType),
            SpeechEngineRoute(narrator.engineType, "default")).voice)
    }
    @Test fun dedicatedProfileRoundTripPreservesBorrowedVoiceAndArchiveLabel() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val repo = RaCharacterRepository(f.room.cards)
            val owner = f.room.cards.createCard(f.bookKey, "张三", "核心", "男", "青年", 0, emptyList())
            val id = f.room.cards.createCard(f.bookKey, "张三(分身)", "核心", "男", "青年", 0, emptyList()).internalId
            val row = RaCardVoiceEntity(id, f.bookKey, voiceMode = "design_local", voiceFromCardId = owner.internalId,
                designProviderId = "vd", designModelId = "mimo-test", designPromptSnapshot = "温柔明亮",
                localRefPath = "data/audio/${f.bookKey}/voices/${owner.internalId}.mp3", refTranscript = "山雨欲来。",
                cloudVoiceId = "fixture-id", castingGender = "男", castingAge = "青年", castingRoleType = "核心")
            f.room.cards.bindVoice(row)
            repo.saveVoiceProfile(repo.voiceProfilesOf(id).single())
            val saved = requireNotNull(f.room.cards.voice(id))
            assertEquals(row, saved.copy(createdAt = row.createdAt, updatedAt = row.updatedAt))
            assertEquals("专属声线", f.room.cards.archiveRows(f.bookKey).single { it.internalId == id }.voiceLabel)
        }
    }
}
