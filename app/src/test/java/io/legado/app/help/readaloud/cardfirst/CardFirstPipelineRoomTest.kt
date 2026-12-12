package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35])
class CardFirstPipelineRoomTest {
    @Test fun actualS1AndS3RequestsShareOrderedTextAndClosedIdsBeforePublishing() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val input=f.input()
            assertTrue(f.pipeline.ensureCards(input,AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            assertEquals("CARDS_READY",f.room.chapters.build(f.bookKey,f.sourceKey,0)?.state)
            assertTrue(f.room.builds.segmentsOfChapter(f.bookKey,f.sourceKey,0).isEmpty())
            assertTrue(f.room.cards.voicesOfBook(f.bookKey).isEmpty())
            assertTrue(f.pipeline.ensureScript(input,AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val s1=f.user(f.requests.first { it.getString("model")=="stage1" })
            val s3=f.user(f.requests.first { it.getString("model")=="stage3" })
            assertEquals(s1.getJSONArray("text").toString(),s3.getJSONArray("text").toString())
            assertEquals(listOf("前情","本章","后续"),(0..2).map { s1.getJSONArray("text").getJSONObject(it).getString("section") })
            assertEquals("SCRIPT_READY",f.room.chapters.build(f.bookKey,f.sourceKey,0)?.state)
            assertTrue(f.room.builds.segmentsOfChapter(f.bookKey,f.sourceKey,0).isNotEmpty())
            assertEquals(1,f.room.cards.voicesOfBook(f.bookKey).size)
            assertFalse(f.requests.any { it.getString("model")=="stage2" })
            assertTrue(f.room.chapters.lines(requireNotNull(f.room.chapters.build(f.bookKey,f.sourceKey,0)?.analysisId)).all { it.emotionTag=="温柔" && it.instruction=="放轻声音" })
        }
    }
    @Test fun threeChaptersUseOneCardAndAgeIsNotIdentityKey() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            for(chapter in 0..2) assertTrue(f.pipeline.ensureCards(f.input(chapter),AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            assertEquals(1,f.room.cards.cards(f.bookKey).size)
            val card=f.room.cards.cards(f.bookKey).single()
            assertEquals("正式编号_1",card.cardId)
            assertEquals(listOf(0,1,2),f.db.characterCardDao.versionsOfCard(f.bookKey,card.internalId).map { it.chapterIndex })
            assertEquals(3,f.requests.size)
            assertTrue(f.room.cards.voicesOfBook(f.bookKey).isEmpty())
        }
    }
    @Test fun successfulS1CheckpointSurvivesS2FailureAndRestartWithoutReextracting() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureCards(f.input(0),AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            // Keep the historical card available to S2 but outside the S1 history window.
            f.config.save(f.config.load().copy(coreHistoryChapters=0))
            val old=f.response
            f.response={ request -> if(request.getString("model")=="stage1") f.newCardResponse("另一称呼",true) else old(request) }
            f.status={ if(it.getString("model")=="stage2") 401 else 200 }
            assertTrue(f.pipeline.ensureCards(f.input(1),AiPriority.P3_BACKGROUND) is CardsOutcome.WaitingForModel)
            val count=f.requests.count { it.getString("model")=="stage1" }
            assertNotNull(f.room.chapters.checkpoint(f.bookKey,f.sourceKey,1,f.input(1).contentHash,CardFirstPipeline.STAGE_CARDS_DRAFT,f.room.gate.generation()))
            f.status={200}
            assertTrue(f.newPipeline().ensureCards(f.input(1),AiPriority.P0_CURRENT) is CardsOutcome.Ready)
            assertEquals(count,f.requests.count { it.getString("model")=="stage1" })
            assertEquals(1,f.room.cards.cards(f.bookKey).size)
            val s2=f.user(f.requests.last { it.getString("model")=="stage2" }).toString()
            assertFalse(s2.contains("\"ev\""));assertFalse(s2.contains("\"reason\""));assertFalse(s2.contains("sliceCount"))
            assertTrue(s2.contains("可能改名（原文明确）"))
        }
    }
    @Test fun lateS1AfterBookDeletionCannotRecreateCardsOrCheckpoints() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val arrived=CountDownLatch(1);val release=CountDownLatch(1)
            f.response={ request -> arrived.countDown();check(release.await(10,TimeUnit.SECONDS));f.defaultResponse(request) }
            val input=f.input()
            val owner=async(Dispatchers.IO) { f.pipeline.ensureCards(input,AiPriority.P3_BACKGROUND) }
            assertTrue(withContext(Dispatchers.IO) { arrived.await(8,TimeUnit.SECONDS) })
            assertTrue(f.maintenance.deleteBook(f.bookKey,f.book.name))
            release.countDown()
            assertEquals(CardsOutcome.Stale,withTimeout(10_000) { owner.await() })
            assertTrue(f.room.cards.allCards(f.bookKey).isEmpty());assertTrue(f.room.chapters.chapterCardsOfBook(f.bookKey).isEmpty())
            assertNull(f.room.chapters.checkpoint(f.bookKey,f.sourceKey,0,input.contentHash,CardFirstPipeline.STAGE_CARDS_DRAFT,input.generation))
        }
    }
    @Test fun futureCardSnapshotsNeverLeakIntoEarlierS3AndOnlyUsedCardsGetVoices() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureCards(f.input(0),AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            f.response={ request -> if(request.getString("model")=="stage1") f.newCardResponse("未来新人",true) else f.defaultResponse(request) }
            // No matching model is needed when no previous cards are in the configured history window.
            f.config.save(f.config.load().copy(coreHistoryChapters=0,compareCandidateCount=1))
            assertTrue(f.pipeline.ensureCards(f.input(12),AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            assertEquals(2,f.room.cards.cards(f.bookKey).size)
            assertTrue(f.pipeline.ensureScript(f.input(0),AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val payload=f.user(f.requests.last { it.getString("model")=="stage3" })
            assertEquals(1,payload.getJSONArray("cards").length())
            assertEquals("林砚",payload.getJSONArray("cards").getJSONObject(0).getString("name"))
            assertEquals(1,f.room.cards.voicesOfBook(f.bookKey).size)
        }
    }
    @Test fun userEditedPromptPersistsAndActualRequestUsesExactBytes() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val file=java.io.File(f.base,"_store/analysis_config.json")
            file.writeText(JSONObject().put("promptSchemaVersion",12).put("stage1Prompt","旧剧本")
                .put("stage2Prompt","旧观察").put("stage3Prompt","旧裁决").put("timeoutSec",90).put("prevLimit",2)
                .put("nextLimit",0).put("audioDirectorPrompt","声景保留").toString())
            val reset=AnalysisConfigStore(f.app).load()
            assertEquals("",reset.stage1Prompt);assertEquals("",reset.stage2Prompt);assertEquals("",reset.stage3Prompt)
            assertEquals(13,reset.promptSchemaVersion);assertEquals(90,reset.timeoutSec);assertEquals("声景保留",reset.audioDirectorPrompt)
            val custom="自定义提示词\n请完整返回人物卡🙂"
            f.config.save(reset.copy(stage1Prompt=custom))
            assertTrue(f.newPipeline().ensureCards(f.input(),AiPriority.P0_CURRENT) is CardsOutcome.Ready)
            assertEquals(custom,f.system(f.requests.single()))
            val text=f.user(f.requests.single()).getJSONArray("text")
            assertEquals("甲乙",text.getJSONObject(0).getString("content"));assertEquals("",text.getJSONObject(2).getString("content"))
        }
    }
}
