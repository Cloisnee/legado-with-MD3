package io.legado.app.help.readaloud.visual

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaDirectionPlanEntity
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiModelsConfig
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.AiStageAssignments
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardFact
import io.legado.app.help.readaloud.audio.SoundscapeDirectorService
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35])
class VisualGenerationPipelineRoomTest {
    private class ImageFixtureClient : ImageSynthClient {
        val requests=CopyOnWriteArrayList<ImageGenRequest>()
        @Volatile var hold:((ImageGenRequest)->Boolean)?=null
        @Volatile var entered:(kotlinx.coroutines.CompletableDeferred<Unit>)?=null
        @Volatile var release:(kotlinx.coroutines.CompletableDeferred<Unit>)?=null
        val png:ByteArray=Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888).let { bitmap ->
            Canvas(bitmap).drawColor(Color.CYAN)
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG,100,out)
                bitmap.recycle()
                out.toByteArray()
            }
        }
        override suspend fun synthesize(provider:AiProvider,model:AiModelEntry,input:ImageGenRequest):ImageGenResult {
            requests+=input
            if(hold?.invoke(input)==true) { entered?.complete(Unit);release?.await() }
            return ImageGenResult(png,"image/png",1,"room-fixture")
        }
    }

    private suspend fun configure(f:CardFirstIntegrationFixture) {
        val provider=AiProvider("image","Room 图像厂商","http://127.0.0.1:${f.server.address.port}/v1","fixture-key",
            kind="image",maxConcurrency=3,supportsImg2Img=true)
        val model=AiModelEntry("img","image","Room 图像模型","fixture-image",enabled=true,testOk=true,modality="image")
        assertTrue(f.models.save(AiModelsConfig(listOf(provider),listOf(model),
            AiStageAssignments(synthPortrait=listOf("img"),synthStoryboard=listOf("img")))))
    }

    private suspend fun awaitAssets(f:CardFirstIntegrationFixture,predicate:(List<RaVisualAssetEntity>)->Boolean) {
        try { withTimeout(8_000) { while(!predicate(f.visual.assetsOfBook(f.bookKey))) delay(20) } }
        catch (e:kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("visual assets timed out: ${f.visual.assetsOfBook(f.bookKey).map { listOf(it.kind,it.emotionBucket,it.status,it.failReason) }}; requests=${(f.imageClients as? ImageFixtureClient)?.requests?.map { it.prompt }}",e)
        }
    }

    private suspend fun awaitShots(f:CardFirstIntegrationFixture,predicate:(List<RaStoryboardShotEntity>)->Boolean) {
        withTimeout(8_000) { while(!predicate(f.visual.imagesOfBook(f.bookKey))) delay(20) }
    }

    private suspend fun insertShotPlan(f:CardFirstIntegrationFixture,shots:List<RaStoryboardShotEntity>) {
        val planId=shots.first().planId
        val analysisId="analysis-${f.bookKey}"
        f.db.raBuildDao.upsertBuild(RaChapterBuildEntity(f.bookKey,f.sourceKey,0,"hash","SCRIPT_READY",analysisId))
        f.db.raDirectionDao.upsertPlan(RaDirectionPlanEntity(planId,analysisId,f.bookKey,0,
            SoundscapeDirectorService.MODULE,"READY"))
        f.visual.saveStoryboard(planId,shots)
    }

    @Test fun basePortraitPopulatesEmptyPathAndLazilyReusesEmotionAndAppearanceReferences()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val release=kotlinx.coroutines.CompletableDeferred<Unit>()
            client.entered=kotlinx.coroutines.CompletableDeferred()
            client.release=release
            client.hold={it.referenceImages.isEmpty()&&it.prompt.contains("星露谷人物框") }
            val card=f.room.cards.createCard(f.bookKey,"基准角色","核心","女","青年",0,emptyList())
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId),
                mapOf(card.internalId to listOf("平静","开心","愤怒","开心")))
            withTimeout(3_000) { client.entered!!.await() }
            assertTrue(f.visual.assetsOfBook(f.bookKey).any{it.kind=="portrait_base"&&it.status=="GENERATING"})
            release.complete(Unit)
            awaitAssets(f) { rows -> rows.count{it.internalCardId==card.internalId&&it.status=="READY"}>=3 }

            val rows=f.visual.assetsOfBook(f.bookKey).filter{it.internalCardId==card.internalId}
            val base=rows.single{it.kind=="portrait_base"}
            assertEquals("READY",base.status)
            assertTrue(base.filePath.endsWith(".webp"))
            assertTrue(File(f.visual.displayImagePath(base.filePath)).isFile)
            assertEquals(f.visual.displayImagePath(base.filePath),f.room.cards.card(card.internalId)?.portraitPath)
            assertEquals(setOf("开心","愤怒"),rows.filter{it.kind=="portrait_emotion"}.map{it.emotionBucket}.toSet())
            assertTrue(client.requests.filter{it.referenceImages.isNotEmpty()}.any{it.prompt.contains("开心")})
            assertTrue(client.requests.filter{it.referenceImages.isNotEmpty()}.any{it.prompt.contains("愤怒")})
            assertTrue("calm must reuse base without another emotion request",rows.none{it.kind=="portrait_emotion"&&it.emotionBucket=="平静"})

            val appearanceId=f.portraitVisual.evolveAppearance(f.bookKey,card.internalId,"换成银色外套",0)
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId))
            awaitAssets(f) { it.any{row->row.id==appearanceId&&row.status=="READY"} }
            val appearance=f.visual.asset(appearanceId)!!
            assertEquals(1,appearance.appearanceVersion)
            assertEquals(base.id,appearance.referenceAssetId)
            assertEquals("READY",f.visual.asset(base.id)?.status)
            assertTrue(client.requests.last().referenceImages.isNotEmpty())
        }
    }

    @Test fun uploadedPortraitIsAnImmutableOwnerAnchorAndKeepsCardPath()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val card=f.room.cards.createCard(f.bookKey,"用户角色","核心","男","青年",0,emptyList())
            val saved=f.visualStorage.saveImage(f.bookKey,"portraits","manual_anchor",client.png,768)
            val user=RaVisualAssetEntity("manual-${card.internalId}",f.bookKey,"portrait_base",card.internalId,
                styleCardId=VisualStyleStore.DEFAULT,status="READY",filePath=saved.relativePath,width=saved.width,height=saved.height,
                modelId="user",source="user")
            assertTrue(f.visual.insertAsset(user))
            f.room.cards.updatePortrait(card.internalId,f.visual.displayImagePath(saved.relativePath))

            assertEquals(card.internalId,f.portraitVisual.resolvePortraitOwnerCardId(f.bookKey,card.internalId))
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId),mapOf(card.internalId to listOf("开心")))
            awaitAssets(f) { rows -> rows.any{it.internalCardId==card.internalId&&it.kind=="portrait_emotion"&&it.status=="READY"} }
            assertTrue(client.requests.isNotEmpty())
            assertTrue(client.requests.all { it.referenceImages.isNotEmpty() })
            assertEquals(user,f.visual.asset(user.id))
            assertEquals(f.visual.displayImagePath(saved.relativePath),f.room.cards.card(card.internalId)?.portraitPath)
            val requestCount=client.requests.size
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId),mapOf(card.internalId to listOf("开心")))
            withTimeout(1_000) { while(f.visual.assetsOfBook(f.bookKey).any{it.internalCardId==card.internalId&&it.kind=="portrait_emotion"&&it.status!="READY"}) delay(20) }
            delay(150)
            assertEquals("existing emotion variants must be reused",requestCount,client.requests.size)
            val portrait=f.visual.portraits(f.bookKey).single()
            assertEquals(f.visual.displayImagePath(user.filePath),File(portrait.path).absolutePath)
        }
    }

    @Test fun passerbyModesGenerateOneDialogueImageSingleBaseOrNothing()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val dialogue=f.room.cards.createCard(f.bookKey,"路人甲","路人","女","青年",0,emptyList())
            f.styles.update{it.copy(passerbyPortraitMode="dialogue")}
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(dialogue.internalId),mapOf(dialogue.internalId to listOf("开心")))
            awaitAssets(f){rows->rows.any{it.internalCardId==dialogue.internalId&&it.status=="READY"}}
            assertEquals(1,f.visual.assetsOfBook(f.bookKey).count{it.internalCardId==dialogue.internalId})
            assertTrue(client.requests.last().prompt.contains("开心"))
            assertTrue(client.requests.last().referenceImages.isEmpty())

            val single=f.room.cards.createCard(f.bookKey,"路人乙","路人","男","青年",0,emptyList())
            f.styles.update{it.copy(passerbyPortraitMode="single")}
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(single.internalId),mapOf(single.internalId to listOf("开心","愤怒")))
            awaitAssets(f){rows->rows.any{it.internalCardId==single.internalId&&it.kind=="portrait_base"&&it.status=="READY"}}
            assertEquals(1,f.visual.assetsOfBook(f.bookKey).count{it.internalCardId==single.internalId})

            val off=f.room.cards.createCard(f.bookKey,"路人丙","路人","女","青年",0,emptyList())
            f.styles.update{it.copy(passerbyPortraitMode="off")}
            val count=client.requests.size
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(off.internalId),mapOf(off.internalId to listOf("开心")))
            assertFalse(f.visual.assetsOfBook(f.bookKey).any{it.internalCardId==off.internalId})
            assertEquals(count,client.requests.size)
        }
    }

    @Test fun voiceFromAndParenthesizedLinkedCardsShareTheEarlierPortraitOwner()=runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val master=f.room.cards.createCard(f.bookKey,"叶濯","核心","男","青年",0,emptyList())
            val borrowed=f.room.cards.createCard(f.bookKey,"三号男嘉宾(叶濯)","核心","男","青年",0,emptyList())
            val doc=requireNotNull(f.room.cards.document(borrowed)).copy(voiceFrom=master.internalId)
            val row=requireNotNull(f.room.cards.card(borrowed.internalId))
            f.db.characterCardDao.updateHead(row.internalId,row.displayName,row.roleType,row.gender,row.ageBand,row.aliasesJson,
                row.hasOpenDoubts,f.room.cards.encode(doc),row.lastChapter,row.currentChapter,row.appearanceCount,System.currentTimeMillis())
            f.room.cards.addLink(f.bookKey,master.internalId,borrowed.internalId,"同体")
            assertEquals(master.internalId,f.portraitVisual.resolvePortraitOwnerCardId(f.bookKey,borrowed.internalId))
        }
    }

    @Test fun cgWaitsForEveryPortraitAnchorWhileSceneShotsNeverReceiveReferences()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val release=kotlinx.coroutines.CompletableDeferred<Unit>()
            client.entered=kotlinx.coroutines.CompletableDeferred()
            client.release=release
            client.hold={it.referenceImages.isEmpty()&&it.prompt.contains("星露谷人物框") }
            val card=f.room.cards.createCard(f.bookKey,"CG角色","核心","女","青年",0,emptyList())
            val planId="visual-plan-${f.bookKey}"
            insertShotPlan(f,listOf(
                RaStoryboardShotEntity("cg-${f.bookKey}",planId,"analysis-${f.bookKey}",f.bookKey,0,1,1,1,1,1,
                    shotType="cg",aspect="16:9",sceneName="相遇",presentCardIdsJson=RaJsonCodec.encode(listOf(card.internalId)),imagePrompt="CG相遇",styleCardId=VisualStyleStore.DEFAULT),
                RaStoryboardShotEntity("scene-${f.bookKey}",planId,"analysis-${f.bookKey}",f.bookKey,0,2,2,2,2,2,
                    shotType="scene",aspect="16:9",sceneName="空房间",imagePrompt="空房间",styleCardId=VisualStyleStore.DEFAULT),
            ))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,listOf(card.internalId))
            awaitShots(f){rows->rows.single{it.id=="scene-${f.bookKey}"}.status=="READY"}
            assertEquals("PLANNED",f.visual.shot("cg-${f.bookKey}")?.status)
            withTimeout(3_000) { client.entered!!.await() }
            release.complete(Unit)
            awaitShots(f){rows->rows.all{it.status=="READY"}}

            val cg=f.visual.shot("cg-${f.bookKey}")!!
            val scene=f.visual.shot("scene-${f.bookKey}")!!
            assertEquals("READY",cg.status)
            val cgRequest=client.requests.first{it.prompt.contains("CG相遇")}
            val sceneRequest=client.requests.first{it.prompt.contains("空房间")}
            assertEquals(1,cgRequest.referenceImages.size)
            assertTrue(cgRequest.prompt.contains("CG角色"))
            assertTrue(sceneRequest.referenceImages.isEmpty())
            assertTrue(File(f.visual.displayImagePath(cg.imagePath)).isFile)
            assertTrue(File(f.visual.displayImagePath(scene.imagePath)).isFile)
        }
    }

    @Test fun clearingAndDeletingImagesPreservesRowsAndAllowsGenerationAgain()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val card=f.room.cards.createCard(f.bookKey,"缓存角色","核心","女","青年",0,emptyList())
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId),mapOf(card.internalId to listOf("开心")))
            awaitAssets(f){rows->rows.count{it.status=="READY"}==2}
            f.imageScheduler.cancelBook(f.bookKey)
            val original=f.visual.assetsOfBook(f.bookKey).single{it.kind=="portrait_base"}
            f.storyboardVisual.clearBookImages(f.bookKey)
            assertTrue(f.visual.assetsOfBook(f.bookKey).all{it.status=="PENDING"&&it.filePath.isBlank()})
            assertEquals("",f.room.cards.card(card.internalId)?.portraitPath)
            assertFalse(File(f.visual.displayImagePath(original.filePath)).exists())
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId),mapOf(card.internalId to listOf("开心")))
            awaitAssets(f){rows->rows.count{it.status=="READY"}==2}
            assertEquals(4,client.requests.size)
            val base=f.visual.assetsOfBook(f.bookKey).single{it.kind=="portrait_base"}
            f.portraitVisual.deleteAssetFile(base.id)
            assertEquals("PENDING",f.visual.asset(base.id)?.status)
            assertEquals("",f.visual.asset(base.id)?.filePath)

            val plan="cache-plan-${f.bookKey}"
            val shot=RaStoryboardShotEntity("cache-shot-${f.bookKey}",plan,"analysis-${f.bookKey}",f.bookKey,0,1,1,1,1,1,
                sceneName="缓存场景",imagePrompt="空房间",styleCardId=VisualStyleStore.DEFAULT)
            insertShotPlan(f,listOf(shot))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,emptyList())
            awaitShots(f){it.single().status=="READY"}
            f.imageScheduler.cancelBook(f.bookKey)
            val first=f.visual.shot(shot.id)!!
            f.storyboardVisual.regenerateShot(shot.id,"空房间新画面")
            awaitShots(f){it.single().status=="READY"&&it.single().imagePath!=first.imagePath}
            assertTrue(client.requests.any{it.prompt.contains("空房间新画面")})
            val regenerated=f.visual.shot(shot.id)!!
            f.storyboardVisual.deleteShotFile(shot.id)
            assertEquals("PLANNED",f.visual.shot(shot.id)?.status)
            assertEquals("",f.visual.shot(shot.id)?.imagePath)
            assertEquals(regenerated.imagePrompt,f.visual.shot(shot.id)?.imagePrompt)
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,emptyList())
            awaitShots(f){it.single().status=="READY"}
        }
    }

    @Test fun manualPortraitUploadWorksWithoutModelsAndCacheClearKeepsIt()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            val card=f.room.cards.createCard(f.bookKey,"手动角色","核心","男","青年",0,emptyList())
            val file=File(f.base,"manual-input-${f.bookKey}.png").apply{writeBytes(client.png)}
            try {
                f.portraitVisual.replacePortraitFromUri(f.bookKey,0,card.internalId,android.net.Uri.fromFile(file))
                val row=f.visual.assetsOfBook(f.bookKey).single()
                assertEquals("user",row.source)
                assertEquals("READY",row.status)
                assertTrue(File(f.visual.displayImagePath(row.filePath)).isFile)
                assertEquals(f.visual.displayImagePath(row.filePath),f.room.cards.card(card.internalId)?.portraitPath)
                f.storyboardVisual.clearBookImages(f.bookKey)
                assertEquals(row,f.visual.asset(row.id))
                assertTrue(File(f.visual.displayImagePath(row.filePath)).isFile)
                assertTrue(client.requests.isEmpty())
            } finally { file.delete() }
        }
    }

    @Test fun deletingChapterCancelsAnInFlightShotAndKeepsOtherChapterAssets()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val plan="delete-plan-${f.bookKey}"
            val shot=RaStoryboardShotEntity("delete-shot-${f.bookKey}",plan,"analysis-${f.bookKey}",f.bookKey,0,1,1,1,1,1,
                sceneName="待删除场景",imagePrompt="删除中空房间",styleCardId=VisualStyleStore.DEFAULT)
            insertShotPlan(f,listOf(shot))
            client.entered=kotlinx.coroutines.CompletableDeferred();client.release=kotlinx.coroutines.CompletableDeferred()
            client.hold={it.prompt.contains("删除中空房间")}
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,emptyList())
            withTimeout(3_000){client.entered!!.await()}
            val retained=f.visualStorage.saveImage(f.bookKey,"shots","retained_chapter",client.png,1600)
            f.visual.saveStoryboard("other-plan",listOf(shot.copy(id="other-shot",planId="other-plan",chapterIndex=1,status="READY",imagePath=retained.relativePath)))
            f.maintenance.deleteChapters(f.bookKey,f.sourceKey,listOf(0))
            client.release!!.complete(Unit)
            assertNull(f.visual.shot(shot.id))
            assertEquals(0,f.imageScheduler.taskCount(f.bookKey))
            assertEquals("READY",f.visual.shot("other-shot")?.status)
            assertTrue(File(f.visual.displayImagePath(retained.relativePath)).isFile)
            assertEquals(listOf("other-shot"),f.visual.imagesOfBook(f.bookKey).map{it.id})
        }
    }

    @Test fun deletingBookCancelsVisualTasksAndRemovesItsWholeImageDirectory()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val card=f.room.cards.createCard(f.bookKey,"删除角色","核心","女","青年",0,emptyList())
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId))
            awaitAssets(f){rows->rows.any{it.status=="READY"&&it.filePath.isNotBlank()}}
            val dir=File(f.base,"data/visual/${f.bookKey}")
            assertTrue(dir.isDirectory)
            assertTrue(dir.walkTopDown().any{it.isFile})
            assertTrue(f.maintenance.deleteBook(f.bookKey,"视觉测试"))
            assertFalse(dir.exists())
            assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
        }
    }
}
