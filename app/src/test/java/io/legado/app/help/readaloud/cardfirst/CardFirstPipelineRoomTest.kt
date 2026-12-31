package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.help.readaloud.analysis.QuoteSpeechRules
import io.legado.app.help.readaloud.audio.AudioTagCodec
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
    @Test fun actualS1PayloadMasksOutOfWindowIdsInRelationsAndLinkedCardsButKeepsInWindowReferences() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val anchor = f.room.cards.createCard(f.bookKey, "林砚", "核心", "男", "青年", 0, emptyList())
            val inWindow = f.room.cards.createCard(f.bookKey, "同伴乙", "核心", "男", "青年", 0, emptyList())
            val outside = f.room.cards.createCard(f.bookKey, "同伴丙", "核心", "男", "青年", 0, emptyList())
            f.db.characterCardDao.upsertCard(outside.copy(lastChapter = -1))
            val outsideDocument = requireNotNull(f.room.cards.document(outside)).copy(
                summary = io.legado.app.domain.model.readaloud.cards.CardText("窗外摘要保留"),
            )
            val outsideHead = requireNotNull(f.room.cards.card(outside.internalId))
            f.db.characterCardDao.updateHead(outside.internalId, outsideHead.displayName, outsideHead.roleType,
                outsideHead.gender, outsideHead.ageBand, outsideHead.aliasesJson, outsideHead.hasOpenDoubts,
                f.room.cards.encode(outsideDocument), outsideHead.lastChapter, outsideHead.currentChapter,
                outsideHead.appearanceCount, System.currentTimeMillis())
            f.room.cards.updateBase(f.bookKey, inWindow.internalId, ageBand="青年")
            val updatedInWindow = requireNotNull(f.room.cards.card(inWindow.internalId)).copy(lastChapter=1,currentChapter=1)
            f.db.characterCardDao.upsertCard(updatedInWindow)
            val original = requireNotNull(f.room.cards.document(anchor))
            val linkedDocument = original.copy(relations=listOf(
                io.legado.app.domain.model.readaloud.cards.CardRelation(inWindow.internalId,"同伴乙","同伴关系","同伴同行"),
                io.legado.app.domain.model.readaloud.cards.CardRelation(outside.internalId,"同伴丙","同伴关系","同伴同行"),
            ))
            val head=requireNotNull(f.room.cards.card(anchor.internalId))
            f.db.characterCardDao.updateHead(anchor.internalId,head.displayName,head.roleType,head.gender,head.ageBand,
                head.aliasesJson,head.hasOpenDoubts,f.room.cards.encode(linkedDocument),head.lastChapter,head.currentChapter,
                head.appearanceCount,System.currentTimeMillis())
            f.room.cards.addLink(f.bookKey,anchor.internalId,inWindow.internalId,"同一存在副卡")
            f.room.cards.addLink(f.bookKey,anchor.internalId,outside.internalId,"同一存在副卡")
            f.witnessed(1, anchor, inWindow)
            f.config.save(f.config.load().copy(coreHistoryMaxCards=2))
            assertTrue(f.pipeline.ensureCards(f.input(2,"林砚推门而入。"),AiPriority.P0_CURRENT) is CardsOutcome.Ready)
            val actualRequest=f.requests.first { it.getString("model")=="stage1" }
            val history=f.user(actualRequest).getJSONArray("historyCards")
            val anchorCard=(0 until history.length()).map { history.getJSONObject(it) }
                .single { it.getString("id")==anchor.cardId }
            assertTrue((0 until history.length()).map { history.getJSONObject(it).getString("id") }.contains(inWindow.cardId))
            val relations=anchorCard.getJSONArray("relations")
            assertEquals(inWindow.cardId,relations.getJSONObject(0).getString("targetId"))
            assertEquals("同伴乙",relations.getJSONObject(0).getString("targetName"))
            assertTrue(relations.getJSONObject(1).isNull("targetId"))
            assertEquals("同伴丙",relations.getJSONObject(1).getString("targetName"))
            val links=anchorCard.getJSONArray("linkedCards")
            val byName=(0 until links.length()).map { links.getJSONObject(it) }.associateBy { it.getString("name") }
            assertEquals(inWindow.cardId,byName.getValue("同伴乙").getString("id"))
            assertTrue(byName.getValue("同伴丙").isNull("id"))
            assertEquals("同伴关系",relations.getJSONObject(1).getString("relation"))
            assertEquals("窗外摘要保留", byName.getValue("同伴丙").getString("summary"))
        }
    }

    @Test fun roomScriptReadersAndSoundscapeParaUseOriginalInterleavedNarrationDialogueOrder() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.configureModels(director=true)
            val paragraphs=listOf(
                CanonicalSpeechParagraph(0,"林砚开门。“你来了。”他抬头。“坐吧。”",0),
                CanonicalSpeechParagraph(1,"灯亮起。“小心！”风停了。“没事。”",40),
            )
            val slices=ChapterSlicer.slice(paragraphs)
            val dialogueSlices=slices.filter { it.text.trimStart().startsWith("“") }
            assertEquals("fixture must interleave narrator/dialogue twice in each paragraph",4,dialogueSlices.size)
            val request=f.input(text=paragraphs.joinToString("\n") { it.text }).copy(paragraphs=paragraphs,
                contentHash=io.legado.app.domain.model.readaloud.SpeechIdentity.chapterContentHash(paragraphs))
            f.response={ aiRequest ->
                when(aiRequest.getString("model")) {
                    "stage1" -> f.newCardResponse()
                    "stage3" -> {
                        val roster = f.user(aiRequest).getJSONArray("cards")
                        val spokenCardId = roster.getJSONObject(0).getString("id")
                        JSONObject().put("lines",JSONObject().apply {
                            slices.forEach { slice ->
                                put(slice.sliceNo.toString(), if(slice in dialogueSlices)
                                    JSONArray().put(spokenCardId).put("平静").put("自然朗读") else JSONArray().put("旁白"))
                            }
                        }).toString()
                    }
                    "director" -> f.visualResponse(aiRequest, allLines = true)
                    else -> f.defaultResponse(aiRequest)
                }
            }
            assertTrue(f.pipeline.ensureScript(request,AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val analysisId=requireNotNull(f.room.chapters.build(f.bookKey,f.sourceKey,0)?.analysisId)
            val expectedKeys=slices.map { Triple(it.paragraphIndex,it.start,it.sliceNo) }
            val daoRows=f.db.raBuildDao.segments(analysisId)
            assertEquals(expectedKeys,daoRows.map { Triple(it.paragraphIndex,it.start,it.sliceNoStart) })
            assertEquals(expectedKeys,f.room.builds.segmentsOfChapter(f.bookKey,f.sourceKey,0)
                .map { Triple(it.paragraphIndex,it.start,it.sliceNoStart) })
            assertEquals(expectedKeys,f.room.chapters.scripts(analysisId)
                .map { Triple(it.paragraphIndex,it.start,it.sliceNoStart) })

            f.soundscape.schedule(f.book.bookUrl,f.bookKey,f.sourceKey,0,request.contentHash,
                analysisId,daoRows,f.room.gate.generation())
            val planId="dp_${analysisId}_${io.legado.app.help.readaloud.audio.SoundscapeDirectorService.MODULE}"
            withTimeout(15_000) {
                while((f.db.raDirectionDao.plan(analysisId,io.legado.app.help.readaloud.audio.SoundscapeDirectorService.MODULE)?.directorRevision ?: 0L)<2L) delay(20)
            }
            val audio=f.db.raDirectionDao.audio(planId)
            val units=paragraphs.flatMap { p -> QuoteSpeechRules.splitToUnits(p.text).map { p.index to it.start } }
            val expectedOrdinals=units.map { (paragraphIndex,start) ->
                daoRows.indexOfFirst { it.paragraphIndex==paragraphIndex && it.start<=start && start<it.end }+1
            }
            assertEquals(expectedOrdinals,audio.map { it.para })
            assertEquals((1..daoRows.size).toList(),audio.map { it.para })
        }
    }

    @Test fun directorPersistsNearbyUniqueAnchorAtItsActualRoomLine() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.configureModels(director=true)
            val paragraphs=listOf("开门声响起。","目标锚点内容句就在这一行。","他走进房间。","窗外开始下雨。")
                .mapIndexed { index,text -> CanonicalSpeechParagraph(index,text,index*20) }
            val request=f.input(text=paragraphs.joinToString("\\n")).copy(paragraphs=paragraphs,
                contentHash=io.legado.app.domain.model.readaloud.SpeechIdentity.chapterContentHash(paragraphs))
            f.response={ aiRequest ->
                if(aiRequest.getString("model")!="director") f.defaultResponse(aiRequest) else {
                    val root=JSONObject(f.visualResponse(aiRequest,allLines=true))
                    val sfx=root.getJSONArray("storyboard").getJSONObject(0).getJSONObject("audio").getJSONArray("sfx")
                    sfx.getJSONObject(0).put("line",1).put("anchor","目标锚点内容句")
                    root.toString()
                }
            }
            assertTrue(f.pipeline.ensureScript(request,AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val analysisId=requireNotNull(f.room.chapters.build(f.bookKey,f.sourceKey,0)?.analysisId)
            val segments=f.room.builds.segmentsOfChapter(f.bookKey,f.sourceKey,0)
            assertTrue(segments.size>=3)
            val actualLine=segments.indexOfFirst { "目标锚点内容句" in it.text }+1
            assertTrue(actualLine>1)
            f.soundscape.schedule(f.book.bookUrl,f.bookKey,f.sourceKey,0,request.contentHash,analysisId,
                f.db.raBuildDao.segments(analysisId),f.room.gate.generation())
            val planId="dp_${analysisId}_${io.legado.app.help.readaloud.audio.SoundscapeDirectorService.MODULE}"
            withTimeout(15_000) {
                while((f.db.raDirectionDao.plan(analysisId,io.legado.app.help.readaloud.audio.SoundscapeDirectorService.MODULE)?.directorRevision ?: 0L)<2L) delay(20)
            }
            val saved=f.db.raDirectionDao.audio(planId).single { it.anchor=="目标锚点内容句" }
            assertEquals(actualLine,saved.para)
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
            fun summaries() = io.legado.app.constant.AppLog.logsFlow.value.map { it.message }
                .filter { it.startsWith("【S1·") }
            val priorSummaries = summaries().size
            assertTrue(f.pipeline.ensureCards(f.input(1,"可能改名的另一称呼从门口走来。"),AiPriority.P3_BACKGROUND) is CardsOutcome.WaitingForModel)
            val count=f.requests.count { it.getString("model")=="stage1" }
            val firstSummary = summaries().drop(priorSummaries).single()
            assertEquals("模型条目 1，结构通过 1，保留新卡 1、修订 0，丢卡 0，定位 1，仅理由 0，坏项 0，别名软修 0，校验重试 0",
                firstSummary.substringAfter("建卡完成："))
            assertFalse("另一称呼" in firstSummary)
            assertNotNull(f.room.chapters.checkpoint(f.bookKey,f.sourceKey,1,f.input(1,"可能改名的另一称呼从门口走来。").contentHash,CardFirstPipeline.STAGE_CARDS_DRAFT,f.room.gate.generation()))
            f.status={200}
            assertTrue(f.newPipeline().ensureCards(f.input(1,"可能改名的另一称呼从门口走来。"),AiPriority.P0_CURRENT) is CardsOutcome.Ready)
            assertEquals(count,f.requests.count { it.getString("model")=="stage1" })
            assertEquals(listOf(firstSummary, firstSummary), summaries().drop(priorSummaries))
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
            assertTrue(f.pipeline.ensureCards(f.input(12,"未来新人来了。"),AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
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
            assertEquals(26,reset.promptSchemaVersion);assertFalse(JSONObject(file.readText()).has("timeoutSec"));assertEquals("",reset.audioDirectorPrompt)
            val custom="自定义提示词\n请完整返回人物卡🙂"
            assertTrue(f.config.save(reset.copy(stage1Prompt=custom)))
            assertTrue(f.newPipeline().ensureCards(f.input(),AiPriority.P0_CURRENT) is CardsOutcome.Ready)
            assertEquals(custom,f.system(f.requests.single()))
            val text=f.user(f.requests.single()).getJSONArray("text")
            assertEquals("甲乙",text.getJSONObject(0).getString("content"));assertEquals("",text.getJSONObject(2).getString("content"))
        }
    }

    @Test fun promptSchemaFourteenUpgradeClearsFourPromptsAndPreservesAllOtherSettings() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val file = java.io.File(f.base, "_store/analysis_config.json")
            file.writeText(JSONObject().put("promptSchemaVersion", 14).put("stage1Prompt", "旧S1")
                .put("stage2Prompt", "旧S2").put("stage3Prompt", "旧S3")
                .put("timeoutSec", 91).put("waitAnalysisSec", 77).put("prevLimit", 321).put("nextLimit", 123)
                .put("coreHistoryChapters", 4).put("coreHistoryMaxCards", 11)
                .put("passerbyHistoryChapters", 2).put("passerbyHistoryMaxCards", 6)
                .put("backgroundAheadChapters", 3).put("audioDirectorPrompt", "声景提示词保留").toString())
            val upgraded = AnalysisConfigStore(f.app).load()
            assertEquals(26, upgraded.promptSchemaVersion)
            assertEquals("", upgraded.stage1Prompt); assertEquals("", upgraded.stage2Prompt); assertEquals("", upgraded.stage3Prompt)
            assertFalse(JSONObject(file.readText()).has("timeoutSec")); assertFalse(JSONObject(file.readText()).has("waitAnalysisSec"))
            assertEquals(321, upgraded.prevLimit); assertEquals(123, upgraded.nextLimit)
            assertEquals(4, upgraded.coreHistoryChapters); assertEquals(11, upgraded.coreHistoryMaxCards)
            assertEquals(2, upgraded.passerbyHistoryChapters); assertEquals(6, upgraded.passerbyHistoryMaxCards)
            assertEquals(3, upgraded.backgroundAheadChapters); assertEquals("", upgraded.audioDirectorPrompt)
            val persisted = JSONObject(file.readText())
            assertEquals(26, persisted.getInt("promptSchemaVersion"))
            assertEquals("", persisted.getString("stage1Prompt")); assertEquals(3, persisted.getInt("backgroundAheadChapters"))
        }
    }

    @Test fun schemaFifteenResetsS1S2AndDirectorButPreservesStageThree() = checkV21Upgrade(15)

    @Test fun schemaSixteenResetsS1S2AndDirectorButPreservesStageThreeAndOtherSettings() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val file=java.io.File(f.base,"_store/analysis_config.json")
            file.writeText(JSONObject().put("promptSchemaVersion",16).put("stage1Prompt","S1")
                .put("stage2Prompt","S2").put("stage3Prompt","S3").put("audioDirectorPrompt","old")
                .put("timeoutSec",83).put("prevLimit",321).put("unknown","kept").toString())
            val config=f.config.load()
            assertEquals(26,config.promptSchemaVersion)
            assertEquals(listOf("","","",""),listOf(config.stage1Prompt,config.stage2Prompt,config.stage3Prompt,config.audioDirectorPrompt))
            val disk=JSONObject(file.readText())
            assertFalse(disk.has("timeoutSec")); assertEquals(321,config.prevLimit)
            assertEquals("",disk.getString("audioDirectorPrompt")); assertEquals(26,disk.getInt("promptSchemaVersion"))
            assertEquals("",disk.getString("stage3Prompt")); assertEquals("kept",disk.getString("unknown"))
            assertEquals("", disk.getString("stage1Prompt")); assertEquals("", disk.getString("stage2Prompt"))
            assertEquals("", disk.getString("stage3Prompt"))
        }
    }

    @Test fun scriptReadyWithoutModelPlaysWithoutDirectorOrLocalPlan() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val input = f.input()
            assertTrue(f.pipeline.ensureScript(input, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val id = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, 0)?.analysisId)
            val rows = f.room.chapters.scripts(id)
            assertTrue(rows.isNotEmpty())
            f.soundscape.schedule(f.book.bookUrl, f.bookKey, f.sourceKey, 0, input.contentHash, id, rows, input.generation)
            delay(250)
            assertNull(f.db.raDirectionDao.plan(id, "PLAYBACK_BASE"))
            assertFalse(f.requests.any { it.getString("model") == "director" })
            assertEquals(rows, f.room.chapters.scripts(id))
        }
    }

    @Test fun schemaSeventeenResetsS1S2AndDirectorButPreservesStageThree() = checkV21Upgrade(17)

    @Test fun v21PromptSchemaUpgrade18ResetsStageOneTwoAndDirectorButPreservesStageThree() = checkV21Upgrade(18)

    @Test fun v21PromptSchemaUpgrade19ResetsStageOneTwoAndDirectorButPreservesStageThree() = checkV21Upgrade(19)

    @Test fun v21PromptSchemaUpgrade20ResetsOnlyStageOneAndTwoAndPreservesOtherSettings() = checkV21Upgrade(20)

    @Test fun schema23ResetsOnlyS1AndS3AndKeepsNewOverrides() = checkV21Upgrade(23)

    @Test fun schema23CustomFingerprintsCannotSupplyEitherPublishedStageAfterReload() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val file = java.io.File(f.base, "_store/analysis_config.json")
            val saved = JSONObject(file.readText()).put("promptSchemaVersion", 23)
                .put("stage1Prompt", "旧建卡词").put("stage3Prompt", "旧归属词").put("stage2Prompt", "保留历史比对")
                .put("audioDirectorPrompt", "保留视听").put("coreHistoryMaxCards", 7).put("prevLimit", 2).put("nextLimit", 3)
            file.writeText(saved.toString())
            val cfg = f.config.load()
            assertEquals(listOf(7, 2, 3), listOf(cfg.coreHistoryMaxCards, cfg.prevLimit, cfg.nextLimit))
            assertEquals(listOf("", "保留历史比对", "", "保留视听"),
                listOf(cfg.stage1Prompt, cfg.stage2Prompt, cfg.stage3Prompt, cfg.audioDirectorPrompt))
            val input = f.input()
            fun hash(text: String) = java.security.MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()).toHexString()
            val front = hash(CardPromptBuilder.freezeContext(input.prevText, cfg.prevLimit, true))
            val tail = hash(CardPromptBuilder.freezeContext(input.nextText, cfg.nextLimit, false))
            val model = f.models.queueRefs("stage1").single().model
            fun fingerprint(schema: Int, prompt: String, suffix: List<Any>) = hash((listOf(
                CardFirstPipeline.PROTOCOL, schema, ChapterSlicer.VERSION, input.contentHash, front, tail, prompt,
            ) + suffix).joinToString("|"))
            val first = listOf(cfg.coreHistoryChapters, cfg.coreHistoryMaxCards, cfg.passerbyHistoryChapters,
                cfg.passerbyHistoryMaxCards, hash("[]"), "", "${model.id}:${model.effectiveThinkingMode}")
            val old1 = fingerprint(23, "旧建卡词", first)
            val chapters = f.room.chapters
            val g = f.room.gate.generation()
            suspend fun old(stage: String, stale: String) = chapters.saveCheckpoint(f.bookKey, f.sourceKey, 0,
                input.contentHash, CardCheckpoint(stage, stale, "{}"), g)
            old(CardFirstPipeline.STAGE_CARDS_DRAFT, old1)
            assertTrue(f.pipeline.ensureCards(input, AiPriority.P0_CURRENT) is CardsOutcome.Ready)
            val roster = requireNotNull(chapters.chapterCards(f.bookKey, f.sourceKey, 0, input.contentHash))
            assertNotEquals(old1, roster.s1Fingerprint)
            val prefix = listOf(CardFirstPipeline.PROTOCOL,26,ChapterSlicer.VERSION,input.contentHash)
            val words = f.wordLibrary.snapshot().revision
            val bound = listOf(input.bookKey,input.sourceKey)
            assertEquals(hash((prefix + listOf(null) + bound + listOf(1,words,front,tail,CardPrompts.DEFAULT_S1) + first).joinToString("|")), roster.s1Fingerprint)
            val stamp = requireNotNull(chapters.build(f.bookKey, f.sourceKey, 0)).publicationId
            val v = f.room.cards.versionsForBuild(f.bookKey, roster.cardBuildId).single()
            val third = listOf("${v.cardId}:${v.displayName}:${hash(v.cardDocumentJson)}", "stage3")
            val old3 = fingerprint(23, "旧归属词", third)
            old(CardFirstPipeline.STAGE_SCRIPT_DRAFT, old3)
            assertTrue(f.pipeline.ensureScript(input, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val script = requireNotNull(chapters.checkpoint(f.bookKey, f.sourceKey, 0, input.contentHash,
                CardFirstPipeline.STAGE_SCRIPT_DRAFT, g))
            assertNotEquals(old3, script.inputFingerprint)
            assertEquals(hash((prefix + stamp + bound + listOf(2,front,tail,CardPrompts.DEFAULT_S3,third[0],roster.s1Fingerprint,roster.s2Fingerprint,third[1])).joinToString("|")), script.inputFingerprint)
            assertEquals(listOf(CardPrompts.DEFAULT_S1, CardPrompts.DEFAULT_S3), f.requests.map(f::system))
        }
    }


    @Test fun schema24ResetsOnlyIncompatiblePrompts() = checkV21Upgrade(24)
    @Test fun schema25KeepsAllCustomPrompts() = checkV21Upgrade(25)
    @Test fun schema26KeepsAllCustomPrompts() = checkV21Upgrade(26)

    private fun checkV21Upgrade(fromVersion: Int) = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val bytes = requireNotNull(javaClass.getResourceAsStream("/cardfirst/prompts/4_视听规划.txt")).use { it.readBytes() }
            assertEquals(14361, bytes.size)
            assertArrayEquals(bytes, io.legado.app.help.readaloud.audio.AudioDirectorPrompt.DEFAULT.encodeToByteArray())
            val file = java.io.File(f.base, "_store/analysis_config.json")
            val saved = JSONObject(file.readText()).put("promptSchemaVersion", fromVersion).put("unknown", true)
                .put("stage1Prompt", "甲").put("stage2Prompt", "乙").put("stage3Prompt", "丙")
                .put("audioDirectorPrompt", "视听自定义").apply { if (fromVersion < 25) put("timeoutSec",83) }
            file.writeText(saved.toString())
            val cfg = f.config.load()
            assertEquals(26, io.legado.app.help.readaloud.analysis.AnalysisConfigStore.PROMPT_SCHEMA_VERSION)
            assertEquals(26, cfg.promptSchemaVersion)
            val expectedPrompts = listOf(
                if (fromVersion < 25) "" else "甲",
                if (fromVersion < 21) "" else "乙",
                if (fromVersion < 25) "" else "丙",
                if (fromVersion < 20) "" else "视听自定义",
            )
            assertEquals(expectedPrompts,
                listOf(cfg.stage1Prompt, cfg.stage2Prompt, cfg.stage3Prompt, cfg.audioDirectorPrompt))
            assertFalse(JSONObject(file.readText()).has("timeoutSec"))
            val upgraded = JSONObject(file.readText())
            assertEquals(expectedPrompts[0], upgraded.getString("stage1Prompt"))
            assertEquals(expectedPrompts[1], upgraded.getString("stage2Prompt"))
            assertEquals(expectedPrompts[2], upgraded.getString("stage3Prompt"))
            assertEquals(expectedPrompts[3], upgraded.getString("audioDirectorPrompt"))
            assertEquals(26, upgraded.getInt("promptSchemaVersion"))
            saved.keys().forEach { key -> if (key !in setOf("audioDirectorPrompt", "stage1Prompt", "stage2Prompt", "stage3Prompt", "promptSchemaVersion", "timeoutSec"))
                assertEquals(key, saved.get(key), upgraded.get(key)) }
            val custom = cfg.copy(stage1Prompt = "自定甲", stage3Prompt = "自定丙", stage2Prompt = "自定乙", audioDirectorPrompt = "自定义")
            assertTrue(f.config.save(custom))
            val reloaded = f.config.load()
            assertEquals("自定义", reloaded.audioDirectorPrompt)
            assertTrue(JSONObject(file.readText()).getBoolean("unknown"))
            assertEquals(custom, reloaded)
        }
    }

    @Test fun schema21ClearsOnlyFirstPrompt() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val file = java.io.File(f.base, "_store/analysis_config.json")
            val raw = JSONObject(file.readText()).put("promptSchemaVersion", 21).put("stage1Prompt", "甲")
                .put("stage2Prompt", "乙").put("stage3Prompt", "丙").put("audioDirectorPrompt", "丁")
            file.writeText(raw.toString())
            val cfg = f.config.load()
            assertEquals(listOf("", "乙", "", "丁"), listOf(cfg.stage1Prompt, cfg.stage2Prompt,
                cfg.stage3Prompt, cfg.audioDirectorPrompt))
            assertEquals(26, JSONObject(file.readText()).getInt("promptSchemaVersion"))
            assertEquals(cfg, f.config.load())
        }
    }

    @Test fun schema22ClearsOnlyFirstPrompt() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val file = java.io.File(f.base, "_store/analysis_config.json")
            val raw = JSONObject(file.readText()).put("promptSchemaVersion", 22).put("stage1Prompt", "甲")
                .put("stage2Prompt", "乙").put("stage3Prompt", "丙").put("audioDirectorPrompt", "丁")
            file.writeText(raw.toString())
            val cfg = f.config.load()
            assertEquals(listOf("", "乙", "", "丁"), listOf(cfg.stage1Prompt, cfg.stage2Prompt,
                cfg.stage3Prompt, cfg.audioDirectorPrompt))
            assertEquals(26, JSONObject(file.readText()).getInt("promptSchemaVersion"))
            assertEquals(cfg, f.config.load())
            f.config.save(cfg.copy(stage1Prompt = "新建卡正典"))
            assertEquals("新建卡正典", f.config.load().stage1Prompt)
        }
    }

    @Test fun humanWarmupAndSpeakingOnlyNonhumanAndBorrowerUseRealDesignRequests() = runBlocking {
        mockwebserver3.MockWebServer().use { server ->
            server.start()
            CardFirstIntegrationFixture().use { f ->
                f.enableDesign(server.url("/v1").toString())
                val data = java.util.Base64.getEncoder().encodeToString(
                    requireNotNull(javaClass.getResourceAsStream("/r3/quiet.mp3")).use { it.readBytes() }
                )
                repeat(2) { server.enqueue(mockwebserver3.MockResponse.Builder()
                    .body("""{"choices":[{"message":{"audio":{"data":"$data"}}}]}""").build()) }
                val names = listOf("沈渊", "白灵", "小五", "老汉", "播报器", "沈渊(魔化)")
                val newCards = names.mapIndexed { i, name ->
                    val row = JSONObject(f.newCardResponse(name)).getJSONArray("newCards").getJSONObject(0)
                    row.put("tempId", "临时编号_${i + 1}").put("voiceDesign", "声线$name")
                    val base = row.getJSONObject("base")
                    if (i == 1 || i == 2) base.put("bodyForm", JSONObject().put("value", "非人形")
                        .put("reason", "原文明示非人形$name").put("ev", JSONArray().put(1)))
                    if (i == 3 || i == 4) base.getJSONObject("roleType").put("value", if (i == 3) "路人" else "特殊")
                    val quote = listOf("青年沈渊站在一旁", "白灵问", "小五", "老汉挥手", "播报器", "沈渊(魔化)答")[i]
                    row.put("appearanceEv", JSONArray().put(JSONObject().put("kind", "出场")
                        .put("slices", JSONArray().put(if (i == 5) 3 else 1)).put("reason", quote)))
                    if (i == 5) row.put("voiceFrom", "临时编号_1").put("linkedCards", JSONArray().put(JSONObject()
                        .put("id", "临时编号_1").put("label", "沈渊").put("reason", "沈渊魔化前后为同一人物")
                        .put("ev", JSONArray().put(3))))
                    row
                }
                f.response = { req -> when (req.getString("model")) {
                    "stage1" -> JSONObject().put("newCards", JSONArray(newCards)).toString()
                    "stage3" -> JSONObject().put("lines", JSONObject().apply {
                        for (i in 1..f.user(req).getInt("sliceCount")) put(i.toString(),
                            if (i == 2 || i == 4) JSONArray().put(if (i == 2) "正式编号_2" else "正式编号_6").put("平静").put("语调平稳")
                            else JSONArray().put("旁白"))
                    }).toString()
                    else -> f.defaultResponse(req)
                } }
                val input = f.input(text = "青年沈渊站在一旁（非人形小五看着播报器，老汉挥手）而非人形白灵问：“你好？”沈渊(魔化)答：“好。”")
                val cuts = ChapterSlicer.slice(input.paragraphs)
                for ((i, row) in newCards.withIndex()) {
                    val ev = row.getJSONArray("appearanceEv").getJSONObject(0)
                    val sliceNo = ev.getJSONArray("slices").getInt(0)
                    val cited = cuts.single { it.sliceNo == sliceNo }.text
                    val evidencePhrase = listOf("青年沈渊站在一旁", "白灵问", "小五", "老汉挥手", "播报器", "沈渊(魔化)答")[i]
                    assertTrue("${row.getJSONObject("base").getJSONObject("name").getString("value")} $evidencePhrase not in $cited", evidencePhrase in cited)
                    assertTrue("${ev.getString("reason")} must match cited text", ev.getString("reason") == evidencePhrase)
                }
                assertTrue(f.pipeline.ensureCards(input, AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
                assertEquals(6, f.room.cards.cards(f.bookKey).size)
                val people = f.room.cards.cards(f.bookKey).associateBy { it.displayName }
                for (who in listOf("白灵", "小五")) assertEquals("非人形",
                    f.room.cards.document(people.getValue(who))!!.base.bodyForm.value)
                assertEquals(people.getValue("沈渊").internalId, f.room.cards.document(people.getValue("沈渊(魔化)"))!!.voiceFrom)
                fun prompt() = JSONObject(requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)).body!!.utf8())
                    .getJSONArray("messages").getJSONObject(0).getString("content")
                assertEquals("声线沈渊", prompt())
                withTimeout(8000) { while (f.room.cards.voicesOfBook(f.bookKey).isEmpty()) delay(20) }
                assertEquals(1, server.requestCount)
                val result = f.pipeline.ensureScript(input, AiPriority.P0_CURRENT)
                assertTrue(result.toString(), result is ScriptOutcome.Ready)
                assertEquals("声线白灵", prompt())
                val rows = f.room.cards.voicesOfBook(f.bookKey).associateBy { it.internalCardId }
                assertEquals(3, rows.size)
                val ids = f.room.cards.cards(f.bookKey).associate { it.displayName to it.internalId }
                val owner = rows.getValue(ids.getValue("沈渊"))
                val copy = rows.getValue(ids.getValue("沈渊(魔化)"))
                assertEquals("design_local", owner.voiceMode)
                assertTrue(f.aiVoice.preview(owner)!!.isFile)
                assertEquals(owner.localRefPath, copy.localRefPath)
                assertEquals(owner.voiceMode, copy.voiceMode)
                assertEquals(owner.cloudVoiceId, copy.cloudVoiceId)
                assertEquals(owner.internalCardId, copy.voiceFromCardId)
                assertEquals("design_local", rows.getValue(ids.getValue("白灵")).voiceMode)
                f.designs.ensureDesigned(f.bookKey, rows.keys.toList(), input.generation)
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test fun coreHumanWithoutLocationsWarmsOnceButDoesNotRefreshHistory() = runBlocking {
        mockwebserver3.MockWebServer().use { server ->
            server.start()
            CardFirstIntegrationFixture().use { f ->
                f.enableDesign(server.url("/v1").toString())
                val data = java.util.Base64.getEncoder().encodeToString(
                    requireNotNull(javaClass.getResourceAsStream("/r3/quiet.mp3")).use { it.readBytes() }
                )
                server.enqueue(mockwebserver3.MockResponse.Builder().body("""{"choices":[{"message":{"audio":{"data":"$data"}}}]}""").build())
                val input = f.input(text = "顾言立在窗边。他向门口招了招手。")
                f.response = { request -> if (request.getString("model") == "stage1")
                    """{"newCards":[{"tempId":"临时编号_1","appearanceEv":[{"kind":"出场","slices":[99],"reason":"顾言站在窗边，朝门口来人招手"}],"base":{"name":{"value":"顾言","reason":"出现的独立姓名","ev":[]},"roleType":{"value":"核心","reason":"非泛称","ev":[]},"gender":{"value":"男","reason":"推断","ev":[]},"age":{"value":"青年","reason":"默认","ev":[]},"bodyForm":{"value":"人形","reason":"人类角色","ev":[]}},"summary":{"text":"顾言。","ev":[]},"voiceFrom":null,"voiceDesign":"音质温润，吐字清楚，语速从容，短句收得干净，气口平稳，常态语气自然。","portraitDesign":null}],"revisions":[]}"""
                    else f.defaultResponse(request) }
                assertTrue(f.pipeline.ensureCards(input, AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
                val actor = f.room.cards.cards(f.bookKey).single()
                val doc = requireNotNull(f.room.cards.document(actor))
                assertEquals("顾言", actor.displayName); assertEquals("", doc.portraitDesign)
                assertTrue(doc.chapterPresence.single().refs.isEmpty())
                assertEquals(0, f.room.cards.historyCorpus(f.bookKey, 1).single().appearanceCount)
                withTimeout(8000) { while (f.room.cards.voice(actor.internalId) == null) delay(20) }
                val voice = requireNotNull(f.room.cards.voice(actor.internalId))
                assertEquals("design_local", voice.voiceMode); assertTrue(f.aiVoice.preview(voice)!!.isFile)
                f.designs.ensureDesigned(f.bookKey, listOf(actor.internalId), input.generation)
                assertEquals(1, server.requestCount)
            }
        }
    }
    @Test fun r4CrowdAndReviewersShareACitationAndReachTheClosedScriptRoster() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val names = listOf("顾客A", "网友A", "网友B")
            val input = f.input(text = "顾客们和网友们在热评里议论：好看！")
            f.response = { request -> if (request.getString("model") != "stage1") f.defaultResponse(request) else {
                val cards = names.mapIndexed { i, name ->
                    val c = JSONObject(f.newCardResponse(name)).getJSONArray("newCards").getJSONObject(0)
                    c.getJSONObject("base").getJSONObject("roleType").put("value", "路人")
                    c.put("tempId", "临时编号_${i + 1}")
                }
                JSONObject().put("newCards", JSONArray(cards)).toString()
            } }
            assertTrue(f.pipeline.ensureCards(input, AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            val published = f.room.cards.cards(f.bookKey)
            assertEquals(3, published.size)
            assertEquals(names.toSet(), published.map { it.displayName.substringBefore('【') }.toSet())
            for (actor in published) assertEquals(1, requireNotNull(f.room.cards.document(actor)).chapterPresence.single().refs.single().sliceNo)
            assertTrue(f.pipeline.ensureScript(input,AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val cards = f.user(f.requests.first { it.getString("model") == "stage3" }).getJSONArray("cards")
            assertEquals(published.map { it.cardId }.toSet(), List(cards.length()) { cards.getJSONObject(it).getString("id") }.toSet())
        }
    }

    @Test fun schema24ResetsOnlyS1AndS3AndKeepsNewOverrides() = checkV21Upgrade(24)

    @Test fun missingS2ResumesOnlyTheUnfinishedStagesWithoutChangingTheOldPublication() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val front = AiPriority.P0_CURRENT
            for (i in 0..1) assertTrue(f.pipeline.ensureScript(f.input(i),front) is ScriptOutcome.Ready)
            val before = f.maintenance.snapshot(f.bookKey)
            f.config.save(f.config.load().copy(coreHistoryChapters = 0))
            f.response = { if (it.getString("model") == "stage1") f.newCardResponse("另一称呼",true) else f.defaultResponse(it) }
            f.configureModels(s2 = false)
            f.requests.clear()
            val rerun = f.input(1).copy(rebuildCards = true, rebuildScript = true)
            assertEquals(ScriptOutcome.WaitingForModel("阶段2·历史人物卡比对 未配置模型"),f.pipeline.ensureScript(rerun,front))
            assertEquals(listOf("stage1"),f.requests.map { it.getString("model") })
            before.ledger().requireMatches(f.maintenance.snapshot(f.bookKey).ledger())
            assertNotNull(f.room.chapters.checkpoint(f.bookKey,f.sourceKey,1,rerun.contentHash,
                CardFirstPipeline.STAGE_CARDS_DRAFT,rerun.generation))
            f.configureModels()
            val result = f.newPipeline().ensureScript(rerun,front)
            assertTrue(result.toString(),result is ScriptOutcome.Ready)
            assertEquals(listOf("stage1","stage2","stage3"),f.requests.map { it.getString("model") })
            val now = f.maintenance.snapshot(f.bookKey)
            now.checkRuntime()
            assertEquals(before.builds.single { it.chapterIndex == 0 },now.builds.single { it.chapterIndex == 0 })
            assertNotEquals(before.builds.single { it.chapterIndex == 1 }.publicationId,now.builds.single { it.chapterIndex == 1 }.publicationId)
        }
    }

    @Test fun blankUnitsRequireLoadedCanonicalInputAndMustNotReplaceNonblankText() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val front = AiPriority.P0_CURRENT
            val blank = f.input(0,"　 ")
            val bad = blank.copy(contentHash = f.input().contentHash)
            val missing = f.input(1).copy(paragraphs = emptyList(),
                contentHash = io.legado.app.domain.model.readaloud.SpeechIdentity.chapterContentHash(emptyList()))
            for ((input,why) in listOf(bad to "正文与输入指纹不符", missing to "未确认正文为空")) {
                assertEquals(CardsOutcome.Failed(why),f.pipeline.ensureCards(input,front))
                assertEquals(ScriptOutcome.Failed(why),f.pipeline.ensureScript(input,front))
                assertNull(f.room.chapters.build(f.bookKey,f.sourceKey,input.chapterIndex))
            }
            assertTrue(f.pipeline.ensureCards(blank,front) is CardsOutcome.Ready)
            assertEquals(ScriptOutcome.Ready(0),f.pipeline.ensureScript(blank,front))
            val state = f.maintenance.snapshot(f.bookKey)
            state.checkRuntime()
            assertEquals("loaded-no-readable-units",state.originals.single().emptyReason)
            assertEquals("loaded-no-readable-units",state.analyses.single().emptyReason)
            assertEquals(0,state.ledger().chapters.single().expectedN)
            assertTrue(state.slices.isEmpty() && state.segments.isEmpty() && f.requests.isEmpty())
            val swapped = f.input().copy(contentHash = blank.contentHash)
            assertEquals(ScriptOutcome.Failed("正文与输入指纹不符"),f.pipeline.ensureScript(swapped,front))
            state.ledger().requireMatches(f.maintenance.snapshot(f.bookKey).ledger())
            val out = java.io.ByteArrayOutputStream()
            assertEquals(1,f.maintenance.exportBooksZip(listOf(f.bookKey),out))
            val preview = f.maintenance.previewBooksZip(out.toByteArray().inputStream())
            val (ok,message) = f.maintenance.confirmImportBooksZip(preview.token)
            assertTrue(message,ok)
            state.ledger().requireMatches(f.maintenance.snapshot(f.bookKey).ledger())
            assertTrue(f.requests.isEmpty())
        }
    }
}
