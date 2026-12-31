package io.legado.app.help.readaloud.visual

import android.app.Application
import io.legado.app.data.entities.readaloud.*
import io.legado.app.help.readaloud.audio.AudioPlan
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.domain.model.readaloud.cards.CardRef
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import androidx.lifecycle.ViewModelStore
import io.legado.app.feature.audiovisual.AudioVisualPlanViewModel
import io.legado.app.feature.audiovisual.ChapterKey
import io.legado.app.feature.audiovisual.PlanIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import io.legado.app.data.entities.readaloud.RaCardVersionEntity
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
        @Volatile var failure:((ImageGenRequest)->Boolean)?=null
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
            if(failure?.invoke(input)==true) error("fixture image synthesis failure")
            return ImageGenResult(png,"image/png",1,"room-fixture")
        }
    }

    private suspend fun configure(f:CardFirstIntegrationFixture,portrait:Boolean=true) {
        f.styles.update { it.copy(autoPortraitGenEnabled = true, autoStoryboardGenEnabled = true) }
        val provider=AiProvider("image","Room 图像厂商","http://127.0.0.1:${f.server.address.port}/v1","fixture-key",
            kind="image",maxConcurrency=3,supportsImg2Img=true)
        val model=AiModelEntry("img","image","Room 图像模型","fixture-image",enabled=true,testOk=true,modality="image")
        assertTrue(f.models.save(AiModelsConfig(listOf(provider),listOf(model),
            AiStageAssignments(synthPortrait=if(portrait)listOf("img")else emptyList(),synthStoryboard=listOf("img")))))
    }

    private suspend fun awaitAssets(f:CardFirstIntegrationFixture,predicate:(List<RaVisualAssetEntity>)->Boolean) {
        try { withTimeout(8_000) { while(!predicate(f.visual.assetsOfBook(f.bookKey))) delay(20) } }
        catch (e:kotlinx.coroutines.TimeoutCancellationException) {
            throw AssertionError("visual assets timed out: ${f.visual.assetsOfBook(f.bookKey).map { listOf(it.kind,it.emotionBucket,it.status,it.failReason,it.changeSummary) }}; requests=${(f.imageClients as? ImageFixtureClient)?.requests?.map { it.prompt }}",e)
        }
    }

    private suspend fun awaitShots(f:CardFirstIntegrationFixture,predicate:(List<RaStoryboardShotEntity>)->Boolean) {
        withTimeout(8_000) { while(!predicate(f.visual.imagesOfBook(f.bookKey))) delay(20) }
    }

    private suspend fun ready(f: CardFirstIntegrationFixture, vararg actors: String, chapter: Int = 0,
        shots: List<RaStoryboardShotEntity> = emptyList(), style: Boolean = true, revision: Long = 1) {
        val b = f.bookKey
        val a = shots.firstOrNull()?.analysisId ?: "analysis-$b-$chapter"
        val p = shots.firstOrNull()?.planId ?: "plan-$b-$chapter"
        val size = maxOf(1, actors.size, shots.lastOrNull()?.endLine ?: 1)
        val db = f.db
        if (style && f.visual.effectiveStyleForChapter(b,chapter).row == null)
            f.visual.saveAiStyleUpdate(b,chapter,VisualStyleStore.DEFAULT)
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity(a,b,f.sourceKey,chapter,"hash","cards_v1.0","RESOLVED"))
        db.raBuildDao.upsertBuild(RaChapterBuildEntity(b,f.sourceKey,chapter,"hash","SCRIPT_READY",a))
        db.raBuildDao.deleteSegments(a)
        db.raBuildDao.upsertSegments(List(size) { i ->
            val actor = actors.getOrNull(i)
            RaSegmentEntity("$a-$i",a,b,chapter,i,0,2,i*2,"你好",if (actor == null) "narrator" else "character",i,actor)
        })
        db.raDirectionDao.upsertPlan(RaDirectionPlanEntity(p,a,b,chapter,SoundscapeDirectorService.MODULE,"READY"))
        val actual = shots.ifEmpty { listOf(cg(f,actors.toList()).copy(id="shot-$a",planId=p,analysisId=a,chapterIndex=chapter)) }
        f.visual.saveStoryboard(p,actual.dropLast(1)+actual.last().copy(endLine=size))
        assertTrue(AudioPlanStore.save(b,f.book.bookUrl,chapter,AudioPlan(scriptHash="hash",analysisId=a,directorRevision=revision)))
    }

    private suspend fun insertShotPlan(f:CardFirstIntegrationFixture,shots:List<RaStoryboardShotEntity>,
        actors:List<String> = shots.flatMap { RaJsonCodec.decode<List<String>>(it.presentCardIdsJson) }.distinct()) {
        f.db.raDirectionDao.deletePlansCompletely(f.db.raDirectionDao.plansOfChapter(f.bookKey,0).map { it.id })
        ready(f,*actors.toTypedArray(),shots=shots)
    }

    private suspend fun change(f: CardFirstIntegrationFixture, id: String, chapter: Int, text: String, doc: CardDocument? = null) {
        val card = requireNotNull(f.room.cards.card(id))
        val ref = CardRef(f.bookKey,f.sourceKey,chapter,"hash",1,"change-$chapter")
        val build = "change-$chapter"
        f.db.chapterCardDao.upsert(RaChapterCardsEntity(build,f.bookKey,f.sourceKey,chapter,"hash",build,status="CARDS_READY"))
        f.db.chapterCardDao.upsertSlices(listOf(RaChapterSliceEntity(build,f.bookKey,chapter,1,0,0,0,text.length,text,contentHash="hash")))
        val original = doc ?: requireNotNull(f.room.cards.document(card))
        val updated = original.copy(details=original.details.copy(appearance=original.details.appearance+CardFact(text,"原文",listOf(ref))))
        f.db.characterCardDao.upsertVersion(RaCardVersionEntity(build+id,f.bookKey,id,card.cardId,chapter,build,
            card.displayName,card.roleType,card.gender,card.ageBand,cardDocumentJson=f.room.cards.encode(updated)))
        ready(f,id,chapter=chapter)
    }

    @Test fun allSeventyTwoGatesReachTheRealSchedulerOrExplicitlyDeny() = runBlocking {
        val matrix = org.json.JSONObject(javaClass.getResourceAsStream("/r2/D_头像断言.json")!!.bufferedReader().use { it.readText() })
        val gates = matrix.getJSONArray("gates")
        assertEquals(72,gates.length())
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            repeat(gates.length()) { i ->
                val spec = gates.getJSONObject(i)
                val flags = spec.getJSONObject("set")
                fun flag(k:String) = flags.optBoolean(k,matrix.getJSONObject("base").getBoolean(k))
                configure(f,flag("model"))
                f.styles.update { it.copy(autoStoryboardGenEnabled=flag("storyboard"),autoPortraitGenEnabled=flag("enabled")) }
                val b=f.bookKey
                val id=characterWithAppearance(f,"演员$i")
                val actor=if(flag("speech")) listOf(id) else emptyList()
                val shot=cg(f,listOf(id)).copy(id="gate-$i",planId="gp-$i",analysisId="ga-$i",chapterIndex=i)
                f.db.raVisualDao.deleteStyles(b,emptyList(),0)
                if (flag("row")) f.visual.saveAiStyleUpdate(b,if(flag("freshStyleWrite")) i else i-1,
                    if(flag("catalogHit")) VisualStyleStore.DEFAULT else "lost")
                if (flag("locked")) f.visual.setUserBookStyleLock(b,VisualStyleStore.DEFAULT)
                ready(f,*actor.toTypedArray(),chapter=i,shots=listOf(shot),style=false,revision=if(flag("current")) 1 else 2)
                if (!flag("plan")) f.db.raDirectionDao.deletePlansCompletely(listOf(shot.planId))
                if (!flag("script")) f.db.raBuildDao.upsertBuild(RaChapterBuildEntity(b,f.sourceKey,i,"hash","CARDS_READY"))
                val entry = spec.getString("entry")
                val service = f.portraitVisual
                val allow = spec.getBoolean("allowNewPortrait")
                val label = "$entry/${spec.getString("scene")}"
                val before = client.requests.count { "单人主体，画面仅此一人" in it.prompt }
                when (entry) {
                    "auto" -> service.scheduleChapter(b,i,listOf(id),source=f.sourceKey)
                    "manual" -> assertEquals(label,allow,service.generateBasePortraitNow(b,id,i,f.sourceKey).isSuccess)
                    "retry" -> {
                        val row=RaVisualAssetEntity("retry-$i",b,"portrait_base",id,effectiveChapter=i,styleCardId=VisualStyleStore.DEFAULT,status="FAILED")
                        assertTrue(f.visual.insertAsset(row))
                        assertEquals(label,allow,runCatching { service.regenerateAsset(row.id,source=f.sourceKey) }.isSuccess)
                    }
                    "live" -> f.storyboardVisual.scheduleLive(b,f.sourceKey,i,1,id)
                    "shotAnchor" -> f.storyboardVisual.scheduleChapterVisuals(b,f.sourceKey,i)
                    "afterReady" -> {
                        val done=kotlinx.coroutines.CompletableDeferred<Unit>()
                        val key="$b|$i|gate"
                        assertTrue(f.imageScheduler.submit(key,b,i,ImageTaskPriority.P1_LIVE,"synthStoryboard",ImageGenRequest("门禁信号","","1:1"),{ _,_ -> }))
                        f.imageScheduler.afterReady(key) { service.scheduleChapter(b,i,listOf(id),source=f.sourceKey);done.complete(Unit) }
                        withTimeout(8000) { done.await() }
                    }
                    else -> error(label)
                }
                withTimeout(8000) { while(f.imageScheduler.taskCount(b)>0) delay(10) }
                val delta=client.requests.count { "单人主体，画面仅此一人" in it.prompt }-before
                assertEquals(label,if(allow) 1 else 0,delta)
                val assets=f.visual.assetsOfBook(b).filter { it.internalCardId==id }
                assertEquals(label,when { allow -> listOf("READY");entry=="retry" -> listOf("FAILED");else -> emptyList<String>() },assets.map { it.status })
                if(flag("locked")) f.visual.clearUserBookStyleLock(b)
                println("D01 $label requests=$delta")
            }
        }
    }

    @Test fun basePortraitPopulatesEmptyPathAndLazilyReusesEmotionAndAppearanceReferences()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val release=kotlinx.coroutines.CompletableDeferred<Unit>()
            client.entered=kotlinx.coroutines.CompletableDeferred()
            client.release=release
            client.hold={it.referenceImages.isEmpty()&&it.prompt.contains("单人主体，画面仅此一人") }
            val card=f.room.cards.createCard(f.bookKey,"基准角色","核心","女","青年",0,emptyList())
            ready(f, card.internalId)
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

            assertEquals("本章没有可核实的外貌变化",runCatching { f.portraitVisual.evolveAppearance(f.bookKey,card.internalId,"换成银色外套",0) }.exceptionOrNull()?.message)
            change(f,card.internalId,1,"左眉留下浅疤")
            val appearanceId=f.portraitVisual.evolveAppearance(f.bookKey,card.internalId,"左眉留下浅疤",1)
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId))
            awaitAssets(f) { it.any{row->row.id==appearanceId&&row.status=="READY"} }
            val appearance=f.visual.asset(appearanceId)!!
            assertEquals(1,appearance.appearanceVersion)
            assertEquals(base.id,appearance.referenceAssetId)
            assertEquals("READY",f.visual.asset(base.id)?.status)
            assertTrue(client.requests.last().referenceImages.isNotEmpty())
        }
    }

    @Test fun nonHumanCoreGetsNamedBaseEmotionAndStoryboardBindingsWithoutHumanFaceTerms() = runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val card=f.room.cards.createCard(f.bookKey,"小五","核心","男","幼年",0,emptyList())
            val ref=CardRef(f.bookKey,f.sourceKey,0,"hash",1)
            val initial=requireNotNull(f.room.cards.document(card)).copy(
                base=requireNotNull(f.room.cards.document(card)).base.copy(bodyForm=CardFact("非人形","原文说明",listOf(ref))),
                details=io.legado.app.domain.model.readaloud.cards.CardDetails(
                    identity=listOf(CardFact("天火狼","物种",listOf(ref))),
                    appearance=listOf(CardFact("绿眼睛","外观",listOf(ref)),CardFact("尾巴最大","外观",listOf(ref))),
                ),
            )
            val row=requireNotNull(f.room.cards.card(card.internalId))
            f.db.characterCardDao.updateHead(row.internalId,row.displayName,row.roleType,row.gender,row.ageBand,row.aliasesJson,
                row.hasOpenDoubts,f.room.cards.encode(initial),row.lastChapter,row.currentChapter,row.appearanceCount,System.currentTimeMillis())
            ready(f, card.internalId)
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId),mapOf(card.internalId to listOf("愤怒")))
            awaitAssets(f){it.any{asset->asset.internalCardId==card.internalId&&asset.kind=="portrait_base"&&asset.status=="READY"} &&
                it.any{asset->asset.internalCardId==card.internalId&&asset.kind=="portrait_emotion"&&asset.status=="READY"}}
            val base=client.requests.first{it.referenceImages.isEmpty()}
            listOf("小五","天火狼","幼年态","绿眼睛","尾巴最大").forEach{assertTrue(it,base.prompt.contains(it))}
            listOf("单人主体","年幼男孩","面部特写肖像").forEach{assertFalse(it,base.prompt.contains(it))}
            val baseAsset = f.visual.assetsOfBook(f.bookKey).single { it.kind == "portrait_base" }
            assertTrue(base.prompt.contains("绿眼睛、尾巴最大")) // 画面文本保留档案顺序，摘要按字典序归一。
            assertEquals("尾巴最大、绿眼睛", baseAsset.changeSummary)
            assertEquals(baseAsset.changeSummary, appearanceSummary(initial.copy(
                details = initial.details.copy(appearance = initial.details.appearance.reversed()),
            )))
            f.db.openHelper.writableDatabase.execSQL(
                "UPDATE ra_visual_asset SET changeSummary = '' WHERE id = ?", arrayOf(baseAsset.id),
            )
            f.portraitVisual.regenerateAsset(baseAsset.id)
            awaitAssets(f) {
                it.any { asset -> asset.id == baseAsset.id && asset.status == "READY" && asset.filePath != baseAsset.filePath &&
                    asset.changeSummary == "尾巴最大、绿眼睛" }
            }
            val regenerated = requireNotNull(f.visual.asset(baseAsset.id))
            assertEquals("READY", regenerated.status)
            assertEquals("尾巴最大、绿眼睛", regenerated.changeSummary)
            val emotion=client.requests.single{it.referenceImages.isNotEmpty()}
            assertTrue(emotion.prompt.contains("同一主体、品种形态与外观材质特征"))

            insertShotPlan(f,listOf(cg(f,listOf(card.internalId))))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,listOf(card.internalId))
            awaitShots(f){it.single().status=="READY"}
            val shot=client.requests.last()
            assertTrue(shot.referenceBindings.any { "天火狼" in it && "幼年态" in it })
            assertFalse(shot.prompt.contains("天火狼"))
            assertFalse(shot.prompt.contains("幼年态"))
            assertFalse(shot.prompt.contains("年幼男孩"))
            assertEquals(1, shot.referenceImages.size)
            assertEquals(listOf("nonhuman"), shot.referenceKinds)
            val sent = shot.renderPrompt(shot.referenceImages.size)
            assertTrue(sent.contains("主体形态与外观材质严格保持对应参考图一致"))
            assertFalse(shot.prompt.contains("人物五官"))
            assertFalse(sent.contains("人物五官"))

            change(f,card.internalId,1,"银甲外壳",initial)
            f.portraitVisual.scheduleChapter(f.bookKey, 1, listOf(card.internalId), source = f.sourceKey)
            awaitAssets(f) { rows -> rows.any { it.kind == "portrait_appearance" && it.status == "READY" } }
            withTimeout(3_000) { while (f.imageScheduler.taskCount(f.bookKey) > 0) delay(10) }
            f.portraitVisual.scheduleChapter(f.bookKey, 1, listOf(card.internalId), source = f.sourceKey)
            withTimeout(3_000) { while (f.imageScheduler.taskCount(f.bookKey) > 0) delay(10) }
            assertEquals(1, client.requests.count { "银甲外壳" in it.prompt })
            val evolution = f.visual.assetsOfBook(f.bookKey).single { it.kind == "portrait_appearance" }
            val dated = f.visual.atChapter(requireNotNull(f.room.cards.card(card.internalId)), 1)
            val datedDoc = requireNotNull(f.room.cards.decode(dated.cardDocumentJson))
            val style = f.visual.effectiveStyleForChapter(f.bookKey, 1)
            val rows = f.visual.assetsOfBook(f.bookKey)
            assertEquals(evolution.id, f.portraitVisual.compatibleAnchors(card.internalId, 1,
                dated.copy(displayName = "小六"), datedDoc, style, rows).first().id)
            assertFalse(f.portraitVisual.compatibleAnchors(card.internalId, 1, dated, initial, style, rows)
                .any { it.id == evolution.id })
            assertTrue(evolution.promptText.startsWith("保持参考图中的同一主体身份，仅调整外观变化。"))
            assertTrue(evolution.promptText,"绿眼睛，尾巴最大，银甲外壳" in evolution.promptText)
            assertTrue(evolution.changeSummary,"新增银甲外壳" in evolution.changeSummary)
            assertFalse(evolution.promptText.contains("人脸身份"))
            assertFalse(evolution.promptText.contains("人形面容"))
            assertEquals(1, Regex("银甲外壳").findAll(evolution.promptText).count())
            assertEquals(regenerated, f.visual.asset(baseAsset.id))
        }
    }

    @Test fun nonHumanSpecialGetsOnlyOneAutomaticBasePortrait() = runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val card=f.room.cards.createCard(f.bookKey,"悬浮公交智能系统","特殊","其他","青年",0,emptyList())
            val initial=requireNotNull(f.room.cards.document(card)).copy(
                base=requireNotNull(f.room.cards.document(card)).base.copy(bodyForm=CardFact("非人形","智能系统")),
                details=requireNotNull(f.room.cards.document(card)).details.copy(
                    identity=listOf(CardFact("公交智能系统","身份")),appearance=listOf(CardFact("悬浮发光屏幕","外观"))),
            )
            val row=requireNotNull(f.room.cards.card(card.internalId))
            f.db.characterCardDao.updateHead(row.internalId,row.displayName,row.roleType,row.gender,row.ageBand,row.aliasesJson,
                row.hasOpenDoubts,f.room.cards.encode(initial),row.lastChapter,row.currentChapter,row.appearanceCount,System.currentTimeMillis())
            ready(f, card.internalId)
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId),mapOf(card.internalId to listOf("愤怒","温柔")))
            awaitAssets(f){it.any{asset->asset.internalCardId==card.internalId&&asset.kind=="portrait_base"&&asset.status=="READY"}}
            withTimeout(8_000) { while (f.imageScheduler.taskCount(f.bookKey) > 0) delay(20) }
            val rows=f.visual.assetsOfBook(f.bookKey).filter{it.internalCardId==card.internalId}
            assertEquals(listOf("portrait_base"),rows.map{it.kind})
            assertTrue(client.requests.single().prompt.contains("悬浮公交智能系统"))
        }
    }

    @Test fun changedFormBorrowsVoiceButNotThePortraitAndLockedCorrectionAppliesToSnapshot() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val wolf = f.room.cards.createCard(f.bookKey, "小五", "核心", "男", "幼年", 0, emptyList())
            val human = f.room.cards.createCard(f.bookKey, "小五(人形)", "核心", "男", "青年", 0, emptyList())
            val original = requireNotNull(f.room.cards.document(wolf))
            f.db.characterCardDao.upsertVersion(RaCardVersionEntity(
                "wolf-v0", f.bookKey, wolf.internalId, wolf.cardId, 0, "wolf-build", wolf.displayName,
                wolf.roleType, wolf.gender, wolf.ageBand, cardDocumentJson = wolf.cardDocumentJson,
            ))
            f.planA.applyUserOverride(f.bookKey, wolf.internalId, "bodyForm", "非人形", false, true) {
                f.room.cards.updateBase(f.bookKey, wolf.internalId, bodyForm = "非人形")
            }
            val alternate = requireNotNull(f.room.cards.document(human)).copy(voiceFrom = wolf.internalId)
            f.db.characterCardDao.updateHead(human.internalId, human.displayName, human.roleType, human.gender,
                human.ageBand, human.aliasesJson, human.hasOpenDoubts, f.room.cards.encode(alternate),
                human.lastChapter, human.currentChapter, human.appearanceCount, System.currentTimeMillis())
            f.room.cards.addLink(f.bookKey, wolf.internalId, human.internalId, "同体")
            assertEquals(human.internalId, f.portraitVisual.resolvePortraitOwnerCardId(f.bookKey, human.internalId, 0))
            ready(f, wolf.internalId, human.internalId)
            f.portraitVisual.scheduleChapter(f.bookKey, 0, listOf(wolf.internalId, human.internalId))
            awaitAssets(f) { rows -> rows.size == 2 && rows.all { it.kind == "portrait_base" && it.status == "READY" } }
            val bases = f.visual.assetsOfBook(f.bookKey).associateBy { it.internalCardId }
            assertTrue(bases.getValue(wolf.internalId).promptText.contains("单一主体，画面仅此一个主体：小五"))
            val prompt = bases.getValue(human.internalId).promptText
            assertTrue(prompt.contains("单人主体，画面仅此一人，年轻男子"))
            assertFalse(prompt.contains("小五"))
            assertEquals(wolf.internalId, f.room.cards.decode(requireNotNull(f.room.cards.card(human.internalId)).cardDocumentJson)?.voiceFrom)
            assertEquals(original, f.room.cards.decode(requireNotNull(f.visual.cardVersion(f.bookKey, wolf.internalId, 0)).cardDocumentJson))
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
            ready(f, card.internalId)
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
            val portrait=f.visual.gallery(f.bookKey).portraits.single()
            assertEquals(f.visual.displayImagePath(user.filePath),File(portrait.path).absolutePath)
        }
    }

    @Test fun passerbyModesGenerateOneDialogueImageSingleBaseOrNothing()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val dialogue=f.room.cards.createCard(f.bookKey,"路人甲","路人","女","青年",0,emptyList())
            f.styles.update{it.copy(passerbyPortraitMode="dialogue")}
            ready(f, dialogue.internalId)
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(dialogue.internalId),mapOf(dialogue.internalId to listOf("开心")))
            awaitAssets(f){rows->rows.any{it.internalCardId==dialogue.internalId&&it.status=="READY"}}
            assertEquals(1,f.visual.assetsOfBook(f.bookKey).count{it.internalCardId==dialogue.internalId})
            assertTrue(client.requests.last().prompt.contains("开心"))
            assertTrue(client.requests.last().referenceImages.isEmpty())

            val single=f.room.cards.createCard(f.bookKey,"路人乙","路人","男","青年",0,emptyList())
            f.styles.update{it.copy(passerbyPortraitMode="single")}
            ready(f, single.internalId)
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(single.internalId),mapOf(single.internalId to listOf("开心","愤怒")))
            awaitAssets(f){rows->rows.any{it.internalCardId==single.internalId&&it.kind=="portrait_base"&&it.status=="READY"}}
            assertEquals(1,f.visual.assetsOfBook(f.bookKey).count{it.internalCardId==single.internalId})

            val off=f.room.cards.createCard(f.bookKey,"路人丙","路人","女","青年",0,emptyList())
            f.styles.update{it.copy(passerbyPortraitMode="off")}
            val count=client.requests.size
            ready(f, off.internalId)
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
            client.hold={it.referenceImages.isEmpty()&&it.prompt.contains("单人主体，画面仅此一人") }
            val card=f.room.cards.createCard(f.bookKey,"CG角色","核心","女","青年",0,emptyList())
            val planId="visual-plan-${f.bookKey}"
            val street = "雨街上行人交错，一只手从石阶捡起铜钱"
            f.visual.saveAiStyleUpdate(f.bookKey, 0, VisualStyleStore.DEFAULT, eraNote = " 北宋年间 ")
            insertShotPlan(f,listOf(
                RaStoryboardShotEntity("cg-${f.bookKey}",planId,"analysis-${f.bookKey}",f.bookKey,0,1,1,1,1,1,
                    shotType="cg",aspect="16:9",sceneName="相遇",presentCardIdsJson=RaJsonCodec.encode(listOf(card.internalId)),imagePrompt="CG相遇",styleCardId=VisualStyleStore.DEFAULT),
                RaStoryboardShotEntity("scene-${f.bookKey}",planId,"analysis-${f.bookKey}",f.bookKey,0,2,2,2,2,2,
                    shotType="scene",aspect="16:9",sceneName="雨街",presentCardIdsJson=RaJsonCodec.encode(emptyList<String>()),
                    imagePrompt=street,styleCardId=VisualStyleStore.DEFAULT),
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
            val sceneRequest = client.requests.single { street in it.prompt }
            assertEquals(1,cgRequest.referenceImages.size)
            assertTrue(cgRequest.referenceBindings.single().startsWith("CG角色（"))
            assertTrue(sceneRequest.referenceImages.isEmpty())
            assertTrue(sceneRequest.referenceLabels.isEmpty())
            val prompt = sceneRequest.prompt
            assertTrue(prompt, "时代背景：北宋年间" in prompt)
            assertTrue(prompt, prompt.endsWith("无人为文字、界面和水印"))
            listOf("纯空景", "无人物", "时代与环境材质").forEach { assertFalse(prompt, it in prompt) }
            assertTrue(File(f.visual.displayImagePath(cg.imagePath)).isFile)
            assertTrue(File(f.visual.displayImagePath(scene.imagePath)).isFile)
        }
    }

    @Test fun clearingAndDeletingImagesPreservesRowsAndAllowsGenerationAgain()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val card=f.room.cards.createCard(f.bookKey,"缓存角色","核心","女","青年",0,emptyList())
            ready(f, card.internalId)
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId),mapOf(card.internalId to listOf("开心")))
            awaitAssets(f){rows->rows.count{it.status=="READY"}==2}
            f.imageScheduler.cancelBook(f.bookKey)
            val original=f.visual.assetsOfBook(f.bookKey).single{it.kind=="portrait_base"}
            f.visual.clearAiImageFiles(f.bookKey).forEach { f.visualStorage.delete(it) }
            assertTrue(f.visual.assetsOfBook(f.bookKey).all{it.status=="PENDING"&&it.filePath.isBlank()})
            assertEquals("",f.room.cards.card(card.internalId)?.portraitPath)
            assertFalse(File(f.visual.displayImagePath(original.filePath)).exists())
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(card.internalId),mapOf(card.internalId to listOf("开心")))
            awaitAssets(f){rows->rows.count{it.status=="READY"}==2}
            assertEquals(4,client.requests.size)
            val base=f.visual.assetsOfBook(f.bookKey).single{it.kind=="portrait_base"}
            val delete=f.portraitVisual.removal.preview(f.bookKey,asset=base.id)
            assertEquals(2,delete.total); assertEquals(1,delete.emotions)
            assertEquals(2,f.visual.assetsOfBook(f.bookKey).size)
            f.portraitVisual.removal.confirm(delete)
            assertNull(f.visual.asset(base.id))
            assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
            assertFalse(File(f.visual.displayImagePath(base.filePath)).exists())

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
                val asset = RaVisualAssetEntity("manual-base", f.bookKey, "portrait_base", card.internalId,
                    styleCardId = VisualStyleStore.DEFAULT)
                assertTrue(f.visual.insertAsset(asset))
                f.portraitVisual.replaceAssetFromUri(asset.id, android.net.Uri.fromFile(file))
                val row=f.visual.assetsOfBook(f.bookKey).single()
                assertEquals("user",row.source)
                assertEquals("READY",row.status)
                assertTrue(File(f.visual.displayImagePath(row.filePath)).isFile)
                assertEquals(f.visual.displayImagePath(row.filePath),f.room.cards.card(card.internalId)?.portraitPath)
                f.visual.clearAiImageFiles(f.bookKey).forEach { f.visualStorage.delete(it) }
                assertEquals(row,f.visual.asset(row.id))
                assertTrue(File(f.visual.displayImagePath(row.filePath)).isFile)
                assertTrue(client.requests.isEmpty())
            } finally { file.delete() }
        }
    }

    @Test fun deletingChapterCancelsAnInFlightShotAndKeepsOtherChapterAssets()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            suspend fun bookShot(chapter: Int, shot: RaStoryboardShotEntity) {
                val input = f.input(chapter, "空荡荡的屋子里没有人。")
                val result = f.pipeline.ensureScript(input, io.legado.app.help.readaloud.analysis.AiPriority.P0_CURRENT)
                assertTrue(result.toString(), result is io.legado.app.help.readaloud.cardfirst.ScriptOutcome.Ready)
                val script = requireNotNull(f.room.chapters.build(f.bookKey, f.sourceKey, chapter)?.analysisId)
                f.visual.saveAiStyleUpdate(f.bookKey, chapter, VisualStyleStore.DEFAULT)
                f.db.raDirectionDao.upsertPlan(RaDirectionPlanEntity(shot.planId, script, f.bookKey, chapter,
                    SoundscapeDirectorService.MODULE, "READY"))
                f.visual.saveStoryboard(shot.planId, listOf(shot.copy(analysisId = script, chapterIndex = chapter)))
                assertTrue(AudioPlanStore.save(f.bookKey, f.book.bookUrl, chapter,
                    AudioPlan(scriptHash = input.contentHash, analysisId = script, directorRevision = 1)))
            }
            f.response = { if (it.getString("model") == "stage1") """{"revisions":[],"newCards":[]}""" else f.defaultResponse(it) }
            val plan="delete-plan-${f.bookKey}"
            val shot=RaStoryboardShotEntity("delete-shot-${f.bookKey}",plan,"analysis-${f.bookKey}",f.bookKey,0,1,1,1,1,1,
                sceneName="待删除场景",imagePrompt="删除中空房间",styleCardId=VisualStyleStore.DEFAULT)
            bookShot(0, shot)
            val retained=f.visualStorage.saveImage(f.bookKey,"shots","retained_chapter",client.png,1600)
            bookShot(1, shot.copy(id="other-shot",planId="other-plan",status="READY",imagePath=retained.relativePath))
            f.maintenance.snapshot(f.bookKey).checkRuntime()
            configure(f)
            client.entered=kotlinx.coroutines.CompletableDeferred();client.release=kotlinx.coroutines.CompletableDeferred()
            client.hold={it.prompt.contains("删除中空房间")}
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,emptyList())
            withTimeout(3_000){client.entered!!.await()}
            f.maintenance.deleteChapters(f.bookKey,f.sourceKey,listOf(0))
            client.release!!.complete(Unit)
            assertNull(f.visual.shot(shot.id))
            withTimeout(8000) { while (f.imageScheduler.taskCount(f.bookKey)!=0) delay(10) }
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
            ready(f, card.internalId)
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

    private suspend fun characterWithAppearance(f:CardFirstIntegrationFixture,name:String,role:String="核心"):String {
        val card=f.room.cards.createCard(f.bookKey,name,role,"女","青年",0,emptyList())
        val ref=CardRef(f.bookKey,f.sourceKey,0,"hash",1)
        val doc=requireNotNull(f.room.cards.document(card)).let { it.copy(details=it.details.copy(
            appearance=listOf(CardFact("银色长发与蓝色外套","本章正文",listOf(ref))))) }
        f.db.characterCardDao.updateHead(card.internalId,card.displayName,card.roleType,card.gender,card.ageBand,
            card.aliasesJson,card.hasOpenDoubts,f.room.cards.encode(doc),card.lastChapter,card.currentChapter,
            card.appearanceCount,System.currentTimeMillis())
        return card.internalId
    }

    private fun cg(f:CardFirstIntegrationFixture,ids:List<String>)=RaStoryboardShotEntity(
        "cg-closure-${f.bookKey}","closure-plan-${f.bookKey}","analysis-${f.bookKey}",f.bookKey,0,1,1,1,1,1,
        shotType="cg",aspect="16:9",sceneName="相逢",presentCardIdsJson=RaJsonCodec.encode(ids),
        imagePrompt="收口CG相逢",styleCardId=VisualStyleStore.DEFAULT)

    @Test fun cgWithoutPortraitModelsUsesAvailableReferenceAndFullDescriptions()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f,portrait=false)
            val one=characterWithAppearance(f,"有图角色")
            val two=characterWithAppearance(f,"无图角色")
            anchor(f,one,0,0,Color.BLUE)
            val shot=cg(f,listOf(one,two));insertShotPlan(f,listOf(shot))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,emptyList())
            awaitShots(f){it.single().status=="READY"}
            val request=client.requests.single()
            assertEquals(1,request.referenceImages.size)
            assertTrue(request.referenceBindings.single().startsWith("有图角色（"))
            val missing=request.unreferencedDescriptions.single()
            assertTrue(missing.startsWith("无图角色（"))
            assertTrue("银色长发与蓝色外套" in missing)
            assertEquals(1,f.visual.assetsOfBook(f.bookKey).size)
        }
    }

    @Test fun cgWithoutPortraitModelsOrReferencesStillGeneratesFromDescriptions()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f,portrait=false)
            val id=characterWithAppearance(f,"纯描述角色")
            insertShotPlan(f,listOf(cg(f,listOf(id))))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,emptyList())
            awaitShots(f){it.single().status=="READY"}
            assertTrue(client.requests.single().referenceImages.isEmpty())
            assertEquals(listOf("纯描述角色（年轻女子、银色长发与蓝色外套）"), client.requests.single().unreferencedDescriptions)
            assertFalse(client.requests.single().prompt.contains("女、青年"))
        }
    }

    // Historical test ID. R3 sends every eligible reference, not only the first two.
    @Test fun cgPresentSilentCoreCharacterIsScheduledBeforeCgAndOnlyFirstTwoAreReferenced()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val id=characterWithAppearance(f,"无台词在场角色")
            val second=characterWithAppearance(f,"第二在场角色")
            val third=characterWithAppearance(f,"第三在场角色")
            client.entered=kotlinx.coroutines.CompletableDeferred();client.release=kotlinx.coroutines.CompletableDeferred()
            client.hold={it.prompt.contains("单人主体，画面仅此一人")}
            val shot=cg(f,listOf(id,second,third));insertShotPlan(f,listOf(shot))
            // Only the published lines count, not the (deliberately empty) scheduler hint.
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,emptyList())
            withTimeout(3_000){client.entered!!.await()}
            assertEquals("PLANNED",f.visual.shot(shot.id)?.status)
            assertTrue(client.requests.none{it.prompt.contains("收口CG相逢")})
            client.release!!.complete(Unit)
            awaitShots(f){it.single().status=="READY"}
            assertEquals(setOf(id,second,third),f.visual.assetsOfBook(f.bookKey).map{it.internalCardId}.toSet())
            val request=client.requests.single{it.prompt.contains("收口CG相逢")}
            assertEquals(3,request.referenceImages.size)
            assertEquals(listOf("无台词在场角色", "第二在场角色", "第三在场角色"),
                request.referenceBindings.map { it.substringBefore('（') })
            assertEquals(listOf("参考图1（无台词在场角色）：", "参考图2（第二在场角色）：", "参考图3（第三在场角色）："),
                request.referenceLabels)
        }
    }

    @Test fun cgWithDisabledPasserbyUsesAppearanceWithoutSchedulingPortrait()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f);f.styles.update{it.copy(passerbyPortraitMode="off")}
            val id=characterWithAppearance(f,"已关闭路人","路人")
            // Even an old PENDING record is not a waitable dependency when passerby generation is disabled.
            f.visual.insertAsset(RaVisualAssetEntity("disabled-${f.bookKey}",f.bookKey,"portrait_base",id,styleCardId=VisualStyleStore.DEFAULT,status="PENDING"))
            insertShotPlan(f,listOf(cg(f,listOf(id))))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,listOf(id))
            awaitShots(f){it.single().status=="READY"}
            assertEquals(1,client.requests.size)
            assertTrue(client.requests.single().referenceImages.isEmpty())
            assertEquals(listOf("已关闭路人（年轻女子、银色长发与蓝色外套）"), client.requests.single().unreferencedDescriptions)
            assertFalse(client.requests.single().prompt.contains("女、青年"))
            assertEquals("PENDING",f.visual.assetsOfBook(f.bookKey).single().status)
        }
    }

    @Test fun cgWithAlreadyFailedPortraitDegradesWithoutAutomaticPortraitRetry()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val id=characterWithAppearance(f,"已失败角色")
            f.visual.insertAsset(RaVisualAssetEntity("failed-${f.bookKey}",f.bookKey,"portrait_base",id,styleCardId=VisualStyleStore.DEFAULT,
                status="FAILED",failReason="previous portrait failure"))
            insertShotPlan(f,listOf(cg(f,listOf(id))))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,listOf(id))
            awaitShots(f){it.single().status=="READY"}
            assertEquals(1,client.requests.size)
            assertTrue(client.requests.single().referenceImages.isEmpty())
            assertEquals(listOf("已失败角色（年轻女子、银色长发与蓝色外套）"), client.requests.single().unreferencedDescriptions)
            assertFalse(client.requests.single().prompt.contains("女、青年"))
            assertEquals("FAILED",f.visual.assetsOfBook(f.bookKey).single().status)
        }
    }

    @Test fun cgWaitingOnPortraitFailureResumesAndDegradesAfterTerminalCallback()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val id=characterWithAppearance(f,"在途失败角色")
            client.entered=kotlinx.coroutines.CompletableDeferred();client.release=kotlinx.coroutines.CompletableDeferred()
            client.hold={it.prompt.contains("单人主体，画面仅此一人")}
            client.failure={it.prompt.contains("单人主体，画面仅此一人")}
            val shot=cg(f,listOf(id));insertShotPlan(f,listOf(shot))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,emptyList())
            withTimeout(3_000){client.entered!!.await()}
            assertEquals("PLANNED",f.visual.shot(shot.id)?.status)
            client.release!!.complete(Unit)
            awaitShots(f){it.single().status=="READY"}
            assertEquals("FAILED",f.visual.assetsOfBook(f.bookKey).single().status)
            assertEquals(2,client.requests.size)
            val request=client.requests.single{it.prompt.contains("收口CG相逢")}
            assertTrue(request.referenceImages.isEmpty())
            assertEquals(listOf("在途失败角色（年轻女子、银色长发与蓝色外套）"), request.unreferencedDescriptions)
            assertFalse(request.prompt.contains("女、青年"))
        }
    }

    @Test fun failedShotRedrawKeepsOriginalDatabasePathAndExactFileBytes()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val shot=cg(f,emptyList()).copy(shotType="scene");insertShotPlan(f,listOf(shot))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,emptyList())
            awaitShots(f){it.single().status=="READY"}
            withTimeout(3_000){while(f.imageScheduler.taskCount(f.bookKey)>0)delay(10)}
            val old=requireNotNull(f.visual.shot(shot.id))
            val file=File(f.visual.displayImagePath(old.imagePath));val bytes=file.readBytes()
            client.failure={it.prompt.contains("失败重绘")}
            f.storyboardVisual.regenerateShot(shot.id,"失败重绘")
            awaitShots(f){it.single().status=="FAILED"}
            val failed=requireNotNull(f.visual.shot(shot.id))
            assertEquals(old.imagePath,failed.imagePath)
            assertEquals(old.modelId,failed.modelId)
            assertEquals("图像生成失败（IllegalStateException）", failed.failReason)
            assertFalse("fixture image synthesis failure" in failed.failReason)
            assertEquals(1, client.requests.count { "失败重绘" in it.prompt })
            assertTrue(file.isFile);assertArrayEquals(bytes,file.readBytes())
        }
    }

    @Test fun redrawingBaseIsTextOnlyWhileEmotionAndAppearanceUseTheirAnchors()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val id=characterWithAppearance(f,"重画角色")
            ready(f, id)
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(id),mapOf(id to listOf("开心")))
            awaitAssets(f){it.count{row->row.status=="READY"}==2}
            withTimeout(3_000){while(f.imageScheduler.taskCount(f.bookKey)>0)delay(10)}
            val rows=f.visual.assetsOfBook(f.bookKey);val base=rows.single{it.kind=="portrait_base"}
            assertTrue(base.promptText.contains("1K 方形纯大头照，面部特写肖像，正面微侧四分之三角度"))
            assertFalse(base.promptText.contains("$1K"))
            f.portraitVisual.regenerateAsset(base.id,"从零重画基准图")
            awaitAssets(f){it.any{row->row.id==base.id&&row.status=="READY"&&row.filePath!=base.filePath}}
            assertTrue(client.requests.single{it.prompt=="从零重画基准图"}.referenceImages.isEmpty())
            val emotion=rows.single{it.kind=="portrait_emotion"}
            f.portraitVisual.regenerateAsset(emotion.id,"重画表情差分")
            awaitAssets(f){it.any{row->row.id==emotion.id&&row.status=="READY"&&row.filePath!=emotion.filePath}}
            assertEquals(1,client.requests.single{it.prompt=="重画表情差分"}.referenceImages.size)
            change(f,id,1,"左眉留下浅疤")
            f.portraitVisual.scheduleChapter(f.bookKey, 1, listOf(id))
            awaitAssets(f) { rows -> rows.any { it.kind == "portrait_appearance" && it.effectiveChapter == 1 && it.status == "READY" } }
            val priorAppearance = f.visual.assetsOfBook(f.bookKey).single { it.kind == "portrait_appearance" && it.effectiveChapter == 1 }
            assertEquals(base.id, priorAppearance.referenceAssetId)
            val priorDoc = requireNotNull(f.room.cards.decode(requireNotNull(f.visual.cardVersion(f.bookKey, id, 1)).cardDocumentJson))
            change(f, id, 2, "右眉再添新疤", priorDoc)
            val appearance=f.portraitVisual.evolveAppearance(f.bookKey,id,"新疤",2)
            awaitAssets(f){it.any{row->row.id==appearance&&row.status=="READY"}}
            assertEquals(priorAppearance.id, f.visual.asset(appearance)?.referenceAssetId)
            val old=requireNotNull(f.visual.asset(appearance))
            f.portraitVisual.regenerateAsset(appearance,"重画外观差分")
            awaitAssets(f){it.any{row->row.id==appearance&&row.status=="READY"&&row.filePath!=old.filePath}}
            assertEquals(1,client.requests.single{it.prompt=="重画外观差分"}.referenceImages.size)
        }
    }

    @Test fun coldStartStoryboardLoadsPersistedCustomStyleBeforeFirstRequest()=runBlocking {
        val client=ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f,portrait=false)
            val custom=VisualStyleCard("closure-custom","冷启动画风","test","冷启动自定义水彩画风",negativePrompt="冷启动负面词")
            f.styles.save(custom)
            f.visual.setUserBookStyleLock(f.bookKey, custom.id)
            val cold=VisualStyleStore(f.app)
            assertFalse(cold.config.value.cards.any{it.id==custom.id})
            val service=StoryboardVisualService(f.app,f.db,f.visual,f.visualStorage,f.models,f.imageScheduler,f.portraitVisual,cold)
            try {
                val shot=cg(f,emptyList()).copy(shotType="scene",styleCardId=custom.id);insertShotPlan(f,listOf(shot))
                service.scheduleChapterVisuals(f.bookKey,f.sourceKey,0,emptyList())
                awaitShots(f){it.single().status=="READY"}
                assertTrue(client.requests.single().prompt.contains(custom.artPrompt))
                assertEquals(custom.negativePrompt,client.requests.single().negativePrompt)
                assertTrue(cold.config.value.cards.any{it.id==custom.id})
            } finally { service.close() }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun chapterThreeGalleryRefreshesWhenChapterZeroPortraitBecomesReady()=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val store=ViewModelStore()
        try {
            CardFirstIntegrationFixture(ImageFixtureClient()).use { f ->
                configure(f);f.styles.load()
                val id=characterWithAppearance(f,"跨章角色")
                val vm=AudioVisualPlanViewModel(f.visual,f.styles,f.soundscape,f.models,f.imageScheduler,f.portraitVisual,f.storyboardVisual, f.room.cards, io.legado.app.domain.model.readaloud.archive.ArchiveFilterStore())
                store.put("visual",vm)
                val key=ChapterKey(f.bookKey,f.book.bookUrl,f.sourceKey,2)
                vm.onIntent(PlanIntent.Open(key))
                val before=withTimeout(8_000){vm.uiState.first{it.key==key}}
                assertTrue(before.assets.isEmpty())
                assertEquals("",before.portraits.single().path)
                ready(f, id)
                f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(id))
                val after=withTimeout(8_000){vm.uiState.first{it.key==key&&it.assets.any{a->a.internalCardId==id&&a.status=="READY"}}}
                assertEquals(2,after.key?.index)
                assertEquals(0,after.assets.single().effectiveChapter)
                assertTrue(after.portraits.single().path.isNotBlank())
                assertEquals(after.assets.single().filePath, after.portraits.single().path)
                assertTrue(File(after.portraits.single().path).isFile)
                store.clear()
            }
        } finally {store.clear();Dispatchers.resetMain()}
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun portraitGenerationAndEvolutionWithoutSelectedChapterUseChapterZero()=runBlocking {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val store=ViewModelStore()
        try {
            CardFirstIntegrationFixture(ImageFixtureClient()).use { f ->
                configure(f);f.styles.load()
                val id=characterWithAppearance(f,"空章角色")
                val vm=AudioVisualPlanViewModel(f.visual,f.styles,f.soundscape,f.models,f.imageScheduler,f.portraitVisual,f.storyboardVisual, f.room.cards, io.legado.app.domain.model.readaloud.archive.ArchiveFilterStore())
                store.put("visual",vm)
                val key=ChapterKey(f.bookKey,f.book.bookUrl,f.sourceKey,null)
                vm.onIntent(PlanIntent.Open(key))
                withTimeout(8_000){vm.uiState.first{it.key==key}}
                for (intent in listOf(PlanIntent.GeneratePortrait(id,0),PlanIntent.Evolve(id,"空章换装",0))) {
                    val denial=async(start=CoroutineStart.UNDISPATCHED) { vm.effects.first() }
                    vm.onIntent(intent)
                    assertEquals("请先选择目标章节",withTimeout(8000){denial.await()})
                    assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
                    assertEquals(0,f.imageScheduler.taskCount(f.bookKey))
                }
                store.clear()
            }
        } finally {store.clear();Dispatchers.resetMain()}
    }

    private suspend fun anchor(f: CardFirstIntegrationFixture, owner: String, version: Int, chapter: Int, color: Int): ByteArray {
        val id = "anchor-$owner-$version"
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val bytes = ByteArrayOutputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }
        bitmap.recycle()
        val saved = f.visualStorage.saveImage(f.bookKey, "portraits", id, bytes, 768)
        val head = requireNotNull(f.room.cards.card(owner))
        val doc = requireNotNull(f.room.cards.document(head))
        val style = f.visual.effectiveStyleForChapter(f.bookKey, chapter)
        val base = f.visual.assetsOfBook(f.bookKey).firstOrNull { it.internalCardId == owner && it.kind == "portrait_base" }
        val prompt = if (version == 0) headPrompt(head, doc, style) else
            "保持参考图人脸身份，仅调整面部特征。" + headPrompt(head, doc, style,
                evolvedAppearance = doc.details.appearance.joinToString("，") { it.value })
        assertTrue(f.visual.insertAsset(RaVisualAssetEntity(id, f.bookKey,
            if (version == 0) "portrait_base" else "portrait_appearance", owner, version, chapter,
            styleCardId = style.card.id,
            changeSummary = if (version == 0) if (isNonHuman(head, doc)) appearanceSummary(doc) else faceSummary(doc) else "测试外貌变化",
            promptText = prompt, referenceAssetId = if (version == 0) null else base?.id,
            status = "READY", filePath = saved.relativePath)))
        return requireNotNull(f.visualStorage.readAsReferenceJpeg(saved.relativePath))
    }

    @Test fun lateClickAndLegacyFutureBaseAreRealFirstChapterReferences() = runBlocking {
        for (legacy in listOf(false, true)) {
            val client = ImageFixtureClient()
            CardFirstIntegrationFixture(client).use { f ->
                configure(f)
                val id = characterWithAppearance(f, "张三")
                ready(f,id,chapter=1)
                if (legacy) anchor(f, id, 0, 1, Color.RED)
                else f.portraitVisual.scheduleChapter(f.bookKey, 1, listOf(id), priority = ImageTaskPriority.P0_MANUAL)
                awaitAssets(f) { rows -> rows.any { it.status == "READY" } }
                val base = f.visual.assetsOfBook(f.bookKey).single()
                assertEquals(1, base.effectiveChapter)
                assertEquals(0, base.appearanceVersion)
                val bytes = requireNotNull(f.visualStorage.readAsReferenceJpeg(base.filePath))
                anchor(f, id, 1, 2, Color.BLUE)
                f.styles.update { it.copy(autoPortraitGenEnabled = false) }
                assertEquals("", f.portraitVisual.theaterPortrait(f.bookKey, 0, id,
                    io.legado.app.domain.model.readaloud.visual.EmotionBucket.平静))
                insertShotPlan(f, listOf(cg(f, listOf(id))))
                f.storyboardVisual.scheduleChapterVisuals(f.bookKey, f.sourceKey, 0)
                awaitShots(f) { rows -> rows.single { it.chapterIndex==0 }.status == "READY" }
                val request = client.requests.single { "收口CG" in it.prompt }
                assertEquals(0, request.referenceImages.size)
                assertArrayEquals(bytes, f.visualStorage.readAsReferenceJpeg(base.filePath))
                assertEquals(2, f.visual.assetsOfBook(f.bookKey).size)
            }
        }
    }

    @Test fun scriptPublicationAloneStartsPortraitAndExpressionWithoutPlanning() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            f.configureModels()
            val chat = f.models.load()
            configure(f)
            val images = f.models.load()
            assertTrue(f.models.save(chat.copy(configRevision = images.configRevision, providers = (chat.providers + images.providers).distinctBy { it.id },
                models = chat.models + images.models, stages = chat.stages.copy(synthPortrait = listOf("img"), synthStoryboard = listOf("img")))))
            f.styles.update { it.copy(autoStoryboardGenEnabled = false) }
            val outcome = f.pipeline.ensureScript(f.input(), io.legado.app.help.readaloud.analysis.AiPriority.P0_CURRENT)
            assertTrue(outcome.toString(), outcome is io.legado.app.help.readaloud.cardfirst.ScriptOutcome.Ready)
            assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
            assertTrue(client.requests.isEmpty())
            val active = f.db.characterCardDao.activeCards(f.bookKey).single().internalId
            insertShotPlan(f,listOf(cg(f,listOf(active))))
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(active),mapOf(active to listOf("温柔")))
            awaitAssets(f) { rows -> rows.size == 2 && rows.all { it.status == "READY" } }
            val rows = f.visual.assetsOfBook(f.bookKey)
            assertEquals(setOf("portrait_base", "portrait_emotion"), rows.map { it.kind }.toSet())
            val actor = rows.first().internalCardId
            insertShotPlan(f, listOf(cg(f, listOf(actor))))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey, f.sourceKey, 0)
            assertEquals("PLANNED", f.visual.imagesOfBook(f.bookKey).single().status)
            assertEquals(2, client.requests.size)
            assertTrue(f.requests.none { it.optString("model") == "director" })
        }
    }

    @Test fun onlyStoryboardUsesTextEvenWithPortraitModelAndManualRedrawCanFillAnchor() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            f.styles.update { it.copy(autoPortraitGenEnabled = false) }
            val id = characterWithAppearance(f, "文字角色")
            val shot = cg(f, listOf(id))
            insertShotPlan(f, listOf(shot))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey, f.sourceKey, 0, listOf(id))
            awaitShots(f) { it.single().status == "READY" }
            assertTrue(client.requests.single().referenceImages.isEmpty())
            assertEquals(listOf("文字角色（年轻女子、银色长发与蓝色外套）"), client.requests.single().unreferencedDescriptions)
            assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
            f.styles.update { it.copy(autoStoryboardGenEnabled = false) }
            f.storyboardVisual.regenerateShot(shot.id, "手动重绘")
            awaitShots(f) { it.single().status == "READY" }
            assertEquals(0, client.requests.single { "手动重绘" in it.prompt }.referenceImages.size)
            assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
            f.portraitVisual.generateBasePortraitNow(f.bookKey,id,0,f.sourceKey).getOrThrow()
            awaitAssets(f) { it.singleOrNull()?.status=="READY" }
            f.storyboardVisual.regenerateShot(shot.id,"带锚再绘")
            awaitShots(f) { it.single().status=="READY" }
            assertEquals(1,client.requests.single { "带锚再绘" in it.prompt }.referenceImages.size)
        }
    }

    @Test fun firstChapterUsesFrozenFeaturesAndNeverUsesFifthChapterCoatOrImage() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val card = f.room.cards.createCard(f.bookKey, "宫理", "核心", "女", "青年", 0, emptyList())
            val id = card.internalId
            val doc = requireNotNull(f.room.cards.document(card))
            val early = "美艳、无机质双眸"
            val late = "$early、粉色貂毛大衣、额头血洞"
            for ((index, look) in listOf(0 to early, 4 to late)) {
                val ref = CardRef(f.bookKey, f.sourceKey, index, "hash", 1)
                val json = f.room.cards.encode(doc.copy(details = doc.details.copy(appearance = listOf(CardFact(look, "正文", listOf(ref))))))
                f.db.characterCardDao.upsertVersion(io.legado.app.data.entities.readaloud.RaCardVersionEntity(
                    "v$index", f.bookKey, id, card.cardId, index, "build$index", card.displayName, card.roleType,
                    card.gender, card.ageBand, cardDocumentJson = json))
                f.db.characterCardDao.updateHead(id, card.displayName, card.roleType, card.gender, card.ageBand,
                    card.aliasesJson, false, json, index, index, 2, System.currentTimeMillis())
            }
            assertEquals(0, f.visual.cardVersion(f.bookKey, id, 3)?.chapterIndex)
            ready(f, id)
            f.portraitVisual.scheduleChapter(f.bookKey, 0, listOf(id))
            awaitAssets(f) { rows -> rows.any { it.kind == "portrait_base" && it.status == "READY" } }
            val base = requireNotNull(f.visualStorage.readAsReferenceJpeg(f.visual.assetsOfBook(f.bookKey).single().filePath))
            val future = anchor(f, id, 1, 4, Color.MAGENTA)
            assertFalse(base.contentEquals(future))
            insertShotPlan(f, listOf(cg(f, listOf(id))))
            f.portraitVisual.scheduleChapter(f.bookKey, 0, listOf(id), mapOf(id to listOf("愤怒")))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey, f.sourceKey, 0)
            awaitShots(f) { it.single().status == "READY" }
            awaitAssets(f) { rows -> rows.any { it.kind == "portrait_emotion" && it.status == "READY" } }
            val request = client.requests.single { "收口CG" in it.prompt }
            assertTrue(early in request.referenceBindings.single())
            assertTrue("无机质双眸" in client.requests.single { it.referenceImages.isEmpty() }.prompt)
            assertTrue(client.requests.none { "粉色貂毛大衣" in it.prompt || "额头血洞" in it.prompt })
            assertArrayEquals(base, request.referenceImages.single())
            assertArrayEquals(base, client.requests.single { "愤怒" in it.prompt }.referenceImages.single())
        }
    }

    @Test fun staleAiPortraitSnapshotsAreExcludedButManualAnchorsRemainAndRenameDoesNotInvalidate() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f, portrait = false)
            val id = characterWithAppearance(f, "初名")
            val original = requireNotNull(f.room.cards.card(id))
            val doc = requireNotNull(f.room.cards.document(original))
            val baseBytes = anchor(f, id, 0, 0, Color.BLUE)
            val originalBase = requireNotNull(f.visual.assetsOfBook(f.bookKey).single { it.kind == "portrait_base" })
            assertTrue(f.visual.setPortraitPathIfEmpty(id, f.visual.displayImagePath(originalBase.filePath)))
            f.visual.saveAiStyleUpdate(f.bookKey, 0, VisualStyleStore.DEFAULT, "古代背景", "时代更新")
            val style = f.visual.effectiveStyleForChapter(f.bookKey, 0)
            val renamed = original.copy(displayName = "改名后")
            val wrongEra = f.portraitVisual.compatibleAnchors(id, 0, renamed, doc, style,
                f.visual.assetsOfBook(f.bookKey))
            assertFalse("old era must not be revived", wrongEra.any { it.id == originalBase.id })
            f.db.raVisualDao.saveAssets(listOf(originalBase.copy(styleCardId = "different-style")))
            val wrongStyle = f.portraitVisual.compatibleAnchors(id, 0, renamed, doc, style.copy(row = style.row?.copy(eraNote = "")),
                f.visual.assetsOfBook(f.bookKey))
            assertFalse("old style must not be revived", wrongStyle.any { it.id == originalBase.id })
            f.db.raVisualDao.saveAssets(listOf(originalBase))

            val oldStyle = style.copy(row = style.row?.copy(eraNote = ""))
            val accepted = f.portraitVisual.compatibleAnchors(id, 0, renamed, doc, oldStyle,
                f.visual.assetsOfBook(f.bookKey))
            assertTrue("a rename alone does not invalidate the face snapshot", accepted.any { it.id == originalBase.id })
            assertEquals(baseBytes.size, f.visualStorage.readAsReferenceJpeg(accepted.single { it.id == originalBase.id }.filePath)?.size)

            val changedDoc = doc.copy(details = doc.details.copy(
                appearance = listOf(CardFact("面部新添一道疤痕", "本章正文"))))
            val changed = renamed.copy(cardDocumentJson = f.room.cards.encode(changedDoc))
            assertFalse("changed appearance summary excludes old AI base", f.portraitVisual.compatibleAnchors(id, 0, changed, changedDoc,
                oldStyle, f.visual.assetsOfBook(f.bookKey)).any { it.id == originalBase.id })
            // Playback must not revive an AI image via the legacy portraitPath fallback.
            f.db.characterCardDao.updateHead(id, changed.displayName, changed.roleType, changed.gender, changed.ageBand,
                changed.aliasesJson, changed.hasOpenDoubts, changed.cardDocumentJson, changed.lastChapter,
                changed.currentChapter, changed.appearanceCount, System.currentTimeMillis())
            assertFalse("stale AI base cannot fall back through portraitPath", f.portraitVisual.theaterPortrait(
                f.bookKey, 0, id, io.legado.app.domain.model.readaloud.visual.EmotionBucket.平静).isNotBlank())
            assertEquals(1, f.visual.markAssetUser(originalBase.id, originalBase.filePath, originalBase.width, originalBase.height))
            assertTrue("user image remains eligible even when snapshot facts changed", f.portraitVisual.compatibleAnchors(id, 0, changed,
                changedDoc, style, f.visual.assetsOfBook(f.bookKey)).any { it.id == originalBase.id })
            assertEquals(f.visual.displayImagePath(originalBase.filePath), f.portraitVisual.theaterPortrait(
                f.bookKey, 0, id, io.legado.app.domain.model.readaloud.visual.EmotionBucket.平静))
        }
    }

    @Test fun eraOnlyPortraitRefreshIsReusableAndCannotQueueAnotherPaidRefresh() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val id = characterWithAppearance(f, "跨时代角色")
            suspend fun draw(chapter: Int) {
                f.portraitVisual.scheduleChapter(f.bookKey, chapter, listOf(id), source = f.sourceKey)
                withTimeout(3_000) { while (f.imageScheduler.taskCount(f.bookKey) > 0) delay(10) }
            }
            ready(f, id)
            draw(0)
            val base = f.visual.assetsOfBook(f.bookKey).single()
            assertEquals("READY", base.status)
            ready(f, id, chapter = 1)
            f.visual.saveAiStyleUpdate(f.bookKey, 1, VisualStyleStore.DEFAULT, "北宋年间")
            draw(1)
            draw(1)
            val refreshed = f.visual.assetsOfBook(f.bookKey).single { it.kind == "portrait_appearance" }
            assertEquals("READY", refreshed.status)
            assertEquals(base.id, refreshed.referenceAssetId)
            assertTrue("时代背景：北宋年间" in refreshed.promptText)
            assertEquals(2, client.requests.size)
            assertEquals(1, client.requests.last().referenceImages.size)
            val calm = io.legado.app.domain.model.readaloud.visual.EmotionBucket.平静
            assertEquals(f.visual.displayImagePath(refreshed.filePath), f.portraitVisual.theaterPortrait(f.bookKey, 1, id, calm))
            assertEquals(f.visual.displayImagePath(base.filePath), f.portraitVisual.theaterPortrait(f.bookKey, 0, id, calm))
        }
    }

    @Test fun changedAppearanceCreatesDatedPortraitWithoutOverwritingHistoricalBase() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val id = characterWithAppearance(f, "时点角色")
            val initial = requireNotNull(f.room.cards.card(id))
            f.db.characterCardDao.upsertVersion(RaCardVersionEntity(
                "portrait-v0", f.bookKey, id, initial.cardId, 0, "portrait-build-0", initial.displayName,
                initial.roleType, initial.gender, initial.ageBand, cardDocumentJson = initial.cardDocumentJson,
            ))
            ready(f, id, chapter = 0)
            f.portraitVisual.scheduleChapter(f.bookKey, 0, listOf(id))
            awaitAssets(f) { rows -> rows.singleOrNull()?.status == "READY" }
            val base = f.visual.assetsOfBook(f.bookKey).single { it.kind == "portrait_base" }
            val oldFile = File(f.visual.displayImagePath(base.filePath))
            assertTrue(oldFile.isFile)

            change(f, id, 1, "银色短发与蓝色外套")
            val changed = requireNotNull(f.visual.atChapter(requireNotNull(f.room.cards.card(id)), 1))
            val changedDoc = requireNotNull(f.room.cards.decode(changed.cardDocumentJson))
            f.portraitVisual.scheduleChapter(f.bookKey, 1, listOf(id))
            f.portraitVisual.scheduleChapter(f.bookKey, 1, listOf(id))
            awaitAssets(f) { rows -> rows.any { it.kind == "portrait_appearance" && it.effectiveChapter == 1 && it.status == "READY" } }

            val rows = f.visual.assetsOfBook(f.bookKey)
            val evolved = rows.single { it.kind == "portrait_appearance" && it.effectiveChapter == 1 }
            assertEquals(2, client.requests.size)
            assertNotNull(evolved.referenceAssetId)
            assertEquals(base.id, evolved.referenceAssetId)
            assertEquals("READY", f.visual.asset(base.id)?.status)
            assertTrue(oldFile.isFile)
            assertTrue(client.requests.last().referenceImages.isNotEmpty())
            assertTrue("银色短发" in client.requests.last().prompt)
            val anchors = f.portraitVisual.compatibleAnchors(id, 1, changed, changedDoc,
                f.visual.effectiveStyleForChapter(f.bookKey, 1), rows)
            assertEquals(evolved.id, anchors.first { it.kind != "portrait_emotion" }.id)
            assertEquals(f.visual.displayImagePath(base.filePath), f.portraitVisual.theaterPortrait(f.bookKey, 0, id,
                io.legado.app.domain.model.readaloud.visual.EmotionBucket.平静))
        }
    }

    // Historical test ID. R3 leaves truncation to the actual route, after sorting the entire cast.
    @Test fun manualRedrawUsesLockedStyleAndCastNameOrderBeforeTruncatingToTwo() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val ids = listOf("甲方", "乙方", "丙方").map { characterWithAppearance(f, it) }
            val negative = "禁止错画手指"
            val chosen = VisualStyleCard("new-style", "替换画风", "画风切换", "海蓝水粉", negativePrompt = negative)
            f.styles.save(chosen)
            f.visual.setUserBookStyleLock(f.bookKey, chosen.id)
            ready(f, *ids.toTypedArray())
            f.portraitVisual.scheduleChapter(f.bookKey, 0, ids)
            awaitAssets(f) { it.size == 3 && it.all { row -> row.status == "READY" } }
            val primary = f.visual.assetsOfBook(f.bookKey).single { it.internalCardId == ids.first() }
            val first = anchor(f, ids[2], 1, 0, Color.BLUE)
            val second = anchor(f, ids[1], 1, 0, Color.GREEN)
            val third = anchor(f, ids[0], 1, 0, Color.CYAN)
            anchor(f, ids[2], 2, 4, Color.RED)
            f.visual.setUserBookStyleLock(f.bookKey, chosen.id)
            f.portraitVisual.regenerateAsset(primary.id, primary.promptText)
            awaitAssets(f) { it.any { row -> row.id == primary.id && row.filePath != primary.filePath && row.status == "READY" } }
            val updated = requireNotNull(f.visual.asset(primary.id))
            assertEquals(chosen.id, updated.styleCardId)
            assertTrue(chosen.artPrompt in updated.promptText && "蓝色外套" !in updated.promptText)
            assertEquals(negative, client.requests.last().negativePrompt)
            val shot = cg(f, ids).copy(imagePrompt = "丙方拔剑，乙方后退，甲方观望")
            insertShotPlan(f, listOf(shot))
            f.storyboardVisual.regenerateShot(shot.id)
            awaitShots(f) { it.single().status == "READY" }
            val request = client.requests.last()
            assertEquals(chosen.id, f.visual.shot(shot.id)?.styleCardId)
            assertEquals(negative, request.negativePrompt)
            assertTrue(chosen.artPrompt in request.prompt)
            assertEquals(listOf("参考图1（丙方）：", "参考图2（乙方）：", "参考图3（甲方）："), request.referenceLabels)
            assertEquals(listOf("丙方", "乙方", "甲方"), request.referenceBindings.map { it.substringBefore('（') })
            assertEquals(3, request.requestedReferenceCount)
            assertEquals(3, request.referenceImages.size)
            assertArrayEquals(first, request.referenceImages[0])
            assertArrayEquals(second, request.referenceImages[1])
            assertArrayEquals(third, request.referenceImages[2])
        }
    }

    @Test fun automaticGateDefaultsOffButManualGenerationAndLaterFaceEvolutionAreIndependent() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            assertFalse(f.styles.load().autoPortraitGenEnabled)
            assertFalse(f.styles.load().autoStoryboardGenEnabled)
            assertFalse(RaJsonCodec.decode<VisualStyleConfig>("{}").autoPortraitGenEnabled)
            assertFalse(RaJsonCodec.decode<VisualStyleConfig>("{}").autoStoryboardGenEnabled)
            configure(f)
            f.styles.update { it.copy(autoPortraitGenEnabled = false, autoStoryboardGenEnabled = false) }
            val id = characterWithAppearance(f, "林音")
            val shot = cg(f, emptyList()).copy(shotType = "scene")
            insertShotPlan(f, listOf(shot),listOf(id))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey, f.sourceKey, 0, listOf(id))
            f.storyboardVisual.scheduleLive(f.bookKey, f.sourceKey, 0, 1, id)
            f.portraitVisual.scheduleChapter(f.bookKey, 0, listOf(id))
            assertEquals(0, f.imageScheduler.taskCount(f.bookKey))
            assertTrue(client.requests.isEmpty())
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey, f.sourceKey, 0, listOf(id),
                mapOf(id to listOf("愤怒")), ImageTaskPriority.P0_MANUAL)
            awaitShots(f) { it.single().status == "READY" }
            assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
            f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(id),mapOf(id to listOf("愤怒")),ImageTaskPriority.P0_MANUAL)
            awaitAssets(f) { it.size == 2 && it.all { row -> row.status == "READY" } }
            val original = f.visual.assetsOfBook(f.bookKey)
            val base = original.single { it.kind == "portrait_base" }
            val card = requireNotNull(f.room.cards.card(id))
            val doc = requireNotNull(f.room.cards.decode(card.cardDocumentJson))
            val keywords = "眼目眸瞳眉额口唇嘴发毛脸鼻耳面颊颧颌疤痣纹妆胡须鬓伤血".map { it.toString() } + listOf("下巴", "刘海", "寸头", "光头", "眼镜")
            for (word in keywords) {
                val look = "新增$word"
                val frozen = doc.copy(details = doc.details.copy(appearance = listOf(CardFact("睡裙", "依据"), CardFact(look, "依据"))))
                assertEquals(look, faceSummary(frozen))
            }
            change(f,id,2,"银发，面色苍白，红色睡裙")
            repeat(2) { f.portraitVisual.scheduleChapter(f.bookKey, 2, listOf(id), source = f.sourceKey) }
            assertEquals(original,f.visual.assetsOfBook(f.bookKey))
            assertEquals(3, client.requests.size)
            f.styles.update { it.copy(autoPortraitGenEnabled = true, autoStoryboardGenEnabled = true) }
            assertTrue(VisualStyleStore(f.app).load().autoPortraitGenEnabled)
            assertTrue(VisualStyleStore(f.app).load().autoStoryboardGenEnabled)
            f.portraitVisual.scheduleChapter(f.bookKey, 2, listOf(id), mapOf(id to listOf("愤怒")))
            awaitAssets(f) { rows -> rows.size == 4 && rows.all { it.status == "READY" } }
            val rows = f.visual.assetsOfBook(f.bookKey)
            assertTrue(rows.containsAll(original))
            val emotion = rows.single { it.kind == "portrait_emotion" && it.appearanceVersion == 1 }
            val pending=rows.single { it.kind=="portrait_appearance" }
            assertEquals(1,pending.appearanceVersion)
            assertEquals(base.id,pending.referenceAssetId)
            assertEquals("READY",pending.status)
            assertEquals(pending.id, emotion.referenceAssetId)
            assertTrue(client.requests.takeLast(2).all { "纯大头照" in it.prompt && "睡裙" !in it.prompt && it.referenceImages.size == 1 })
            assertEquals(f.visual.displayImagePath(original.single { it.kind == "portrait_emotion" }.filePath),
                f.portraitVisual.theaterPortrait(f.bookKey, 0, id, io.legado.app.domain.model.readaloud.visual.EmotionBucket.愤怒))
            assertEquals(f.visual.displayImagePath(emotion.filePath),
                f.portraitVisual.theaterPortrait(f.bookKey, 2, id, io.legado.app.domain.model.readaloud.visual.EmotionBucket.愤怒))
        }
    }

    @Test fun numberedBindingsFollowActualImagesAndPreferCurrentAppearance() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f, portrait = false)
            val a = characterWithAppearance(f, "宫理")
            val b = characterWithAppearance(f, "池昕")
            anchor(f, a, 0, 0, Color.BLACK)
            val first = anchor(f, a, 1, 0, Color.BLUE)
            val second = anchor(f, b, 0, 0, Color.GREEN)
            insertShotPlan(f, listOf(cg(f, listOf(a, b))))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey, f.sourceKey, 0, emptyList())
            awaitShots(f) { it.single().status == "READY" }
            val req = client.requests.single()
            assertEquals(listOf("宫理（年轻女子，本章特征：银色长发与蓝色外套）", "池昕（年轻女子，本章特征：银色长发与蓝色外套）"), req.referenceBindings)
            assertFalse("衣着严格与参考图一致" in req.prompt)
            assertTrue("服饰、姿态、站位与伤势严格遵循下方画面描述" in req.prompt)
            assertEquals(listOf("参考图1（宫理）：", "参考图2（池昕）："), req.referenceLabels)
            assertArrayEquals(first, req.referenceImages[0])
            assertArrayEquals(second, req.referenceImages[1])
        }
    }

    @Test fun onlySecondPersonHasImageSoItIsReferenceOne() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f, portrait = false)
            val a = characterWithAppearance(f, "宫理")
            val b = characterWithAppearance(f, "池昕")
            val bytes = anchor(f, b, 0, 0, Color.YELLOW)
            insertShotPlan(f, listOf(cg(f, listOf(a, b))))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey, f.sourceKey, 0, emptyList())
            awaitShots(f) { it.single().status == "READY" }
            val req = client.requests.single()
            assertEquals(1, req.referenceBindings.size)
            assertTrue(req.referenceBindings.single().startsWith("池昕（"))
            assertEquals(1, req.unreferencedDescriptions.size)
            assertTrue(req.unreferencedDescriptions.single().startsWith("宫理（"))
            assertEquals("参考图1（池昕）：", req.referenceLabels.single())
            assertArrayEquals(bytes, req.referenceImages.single())
        }
    }

    @Test fun femaleTeenUsesSingleGirlPhraseAndNeverJoinsFemaleAndShaonian() = runBlocking {
        val ages = listOf("幼年", "少年", "青年", "中年", "老年")
        assertEquals(listOf("年幼女孩", "十几岁少女", "年轻女子", "中年女性", "年长老妇"), ages.map { singleSubjectPhrase("女", it) })
        assertEquals(listOf("年幼男孩", "十几岁少年", "年轻男子", "中年男子", "年长老者"), ages.map { singleSubjectPhrase("男", it) })
        assertEquals("女性人物", singleSubjectPhrase("女", ""))
        assertEquals("少年人物", singleSubjectPhrase("", "少年"))
        assertEquals("单人角色", singleSubjectPhrase("", ""))
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f, portrait = false)
            val card = f.room.cards.createCard(f.bookKey, "林音", "核心", "女", "少年", 0, emptyList())
            val initial = requireNotNull(f.room.cards.document(card))
            val ageRef = CardRef(f.bookKey, f.sourceKey, 0, "hash", 1)
            val evidenced = initial.copy(base = initial.base.copy(age = CardFact("少年", "本章正文", listOf(ageRef))))
            f.db.characterCardDao.updateHead(card.internalId, card.displayName, card.roleType, card.gender, card.ageBand,
                card.aliasesJson, card.hasOpenDoubts, f.room.cards.encode(evidenced), card.lastChapter,
                card.currentChapter, card.appearanceCount, System.currentTimeMillis())
            ready(f, card.internalId)
            insertShotPlan(f, listOf(cg(f, listOf(card.internalId))))
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey, f.sourceKey, 0, emptyList())
            awaitShots(f) { it.single().status == "READY" }
            val storyboard = client.requests.single()
            assertTrue(storyboard.referenceBindings.any { "十几岁少女" in it } ||
                storyboard.unreferencedDescriptions.any { "林音" in it && "十几岁少女" in it })
            assertFalse("女、少年" in storyboard.prompt)
            assertFalse(storyboard.referenceBindings.any { "女、少年" in it })
            assertFalse(storyboard.unreferencedDescriptions.any { "女、少年" in it })
            configure(f)
            f.portraitVisual.scheduleChapter(f.bookKey, 0, listOf(card.internalId))
            awaitAssets(f) { it.any { row -> row.status == "READY" } }
            assertEquals(2, client.requests.size)
            val base = client.requests.single { it !== storyboard }
            assertTrue(base.referenceImages.isEmpty())
            assertEquals(1, Regex("十几岁少女").findAll(storyboard.renderPrompt(0)).count())
            assertEquals(1, Regex("十几岁少女").findAll(base.prompt).count())
            assertFalse("女、少年" in base.prompt)
            f.portraitVisual.scheduleChapter(f.bookKey, 0, listOf(card.internalId), mapOf(card.internalId to listOf("开心")), ImageTaskPriority.P0_MANUAL)
            awaitAssets(f) { rows -> rows.any { it.kind == "portrait_emotion" && it.status == "READY" } }
            assertEquals(3, client.requests.size)
            val emotionPrompt = client.requests.single { it.referenceImages.isNotEmpty() }.prompt
            assertEquals(1, Regex("十几岁少女").findAll(emotionPrompt).count())
            assertFalse("十几岁" in emotionPrompt.replace("十几岁少女", ""))
            assertFalse("女、少年" in emotionPrompt)
            val provided = headPrompt(card, evidenced.copy(portraitDesign = "少女，黑发圆眼"),
                f.visual.effectiveStyleForChapter(f.bookKey, 0), "开心")
            assertTrue("少女" in provided)
            assertFalse("十几岁" in provided)
        }
    }

    @Test fun portraitBasePromptOrderIsSubjectEraStyleHeadOnlyFraming() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val card = characterWithAppearance(f, "叶舟")
            val style = VisualStyleStore.defaults.first()
            f.visual.saveAiStyleUpdate(f.bookKey, 0, style.id, "北宋年间", "细雨落在青石上")
            ready(f, card)
            f.portraitVisual.scheduleChapter(f.bookKey, 0, listOf(card))
            awaitAssets(f) { it.singleOrNull()?.status == "READY" }
            val request = client.requests.single()
            val prompt = request.prompt
            val offsets = listOf("单人主体，画面仅此一人", "年轻女子，银色长发", "时代背景：北宋年间",
                "画风要求：${io.legado.app.help.readaloud.cardfirst.CardDesign.cleanContext(style.artPrompt)}", "构图规范：", "纯大头照", "前侧柔和漫射光").map { prompt.indexOf(it) }
            assertEquals(0, offsets.first())
            assertTrue(prompt, offsets.zipWithNext().all { (a, b) -> a < b })
            assertFalse("半身" in prompt || "细雨落在青石上" in prompt || "外套" in prompt || "服饰" in prompt || "无肩部衣着" !in prompt)
            assertEquals(style.negativePrompt, request.negativePrompt)
            assertTrue(request.referenceImages.isEmpty())
        }
    }

    @Test @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun builtinSixStylesHaveUpgradedFourDimensionPromptsAndPreviewAssets() {
        val dimensions = mapOf(
            "guofeng_ink" to listOf("焦墨实边线稿", "青黛赭石", "墨色阴影", "纸纹肌理"),
            "urban_modern" to listOf("柔边线稿", "都市色温", "丁达尔斜射光线", "生活材质"),
            "cyber_neon" to listOf("概念厚涂", "青蓝与品红", "高反差阴影", "机械质感"),
            "fantasy_epic" to listOf("笔触肌理", "冷暖互补", "明暗交界", "甲胄织物"),
            "noir_mystery" to listOf("银盐胶片", "冷灰蓝绿", "百叶窗式长投影", "胶片颗粒"),
            "anime_light" to listOf("彩色闭合线稿", "马卡龙暖色调", "二分赛璐璐阴影", "通透画面感"),
        )
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(dimensions.keys.toList(), VisualStyleStore.defaults.map { it.id })
        for (card in VisualStyleStore.defaults) {
            assertTrue(card.builtin)
            assertTrue(dimensions.getValue(card.id).all { it in card.artPrompt })
            assertEquals("文字，水印，签名，边框，UI界面，畸形手指，肢体错位，多余人物，画面模糊", card.negativePrompt)
            val bytes = app.assets.open("style_previews/${card.id}.webp").use { it.readBytes() }
            assertEquals("RIFF", bytes.decodeToString(0, 4))
            assertEquals("WEBP", bytes.decodeToString(8, 12))
            val image = requireNotNull(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            assertEquals(640, image.width)
            assertEquals(360, image.height)
            image.recycle()
        }
    }

    @Test fun presetUpgradePreservesCustomTextAndMotionAcrossColdStarts() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val cards = VisualStyleStore.defaults.mapIndexed { index, card ->
                if (index == 0) card.copy(artPrompt = "手绘水粉", negativePrompt = "禁止过曝")
                else card.copy(artPrompt = "${card.desc}，光影统一，构图清晰", negativePrompt = "文字，水印，畸形，模糊")
            }
            f.styles.update { it.copy(cards = cards, theaterDialogAnimStyle = "slide", theaterDialogAnimMs = 360) }
            val restored = VisualStyleStore(f.app).load()
            assertEquals(cards.first(), restored.cards.first())
            assertEquals(VisualStyleStore.defaults.drop(1), restored.cards.drop(1))
            assertEquals("slide", restored.theaterDialogAnimStyle)
            assertEquals(360, restored.theaterDialogAnimMs)
        }
    }

    @Test fun s2DrawsBeforeSpeechAndBaseOnlyNeverQueuesAutomaticEmotion() = runBlocking {
        for (mode in listOf("base_only", "base_and_emotion")) {
            val client = ImageFixtureClient()
            CardFirstIntegrationFixture(client).use { f ->
                f.configureModels()
                val chat = f.models.load()
                configure(f)
                val images = f.models.load()
                assertTrue(f.models.save(chat.copy(configRevision = images.configRevision, providers = (chat.providers + images.providers).distinctBy { it.id },
                    models = chat.models + images.models, stages = chat.stages.copy(synthPortrait = listOf("img")))))
                f.styles.update { it.copy(autoPortraitMode = mode) }
                f.response = { request ->
                    val text = f.defaultResponse(request)
                    if (request.getString("model") != "stage1") text else org.json.JSONObject(text).apply {
                        getJSONArray("newCards").getJSONObject(0).put("portraitDesign", "乌发银瞳，眉间红痣")
                            .put("details", org.json.JSONObject().put("appearance", org.json.JSONArray().put(
                                org.json.JSONObject().put("value", "乌发银瞳").put("reason", "林砚乌发银瞳").put("ev", org.json.JSONArray().put(1)))))
                    }.toString()
                }
                val input = f.input(text = "林砚乌发银瞳且眉间红痣醒目地说道：“你好。”")
                val priority = io.legado.app.help.readaloud.analysis.AiPriority.P0_CURRENT
                assertTrue(f.pipeline.ensureCards(input, priority) is io.legado.app.help.readaloud.cardfirst.CardsOutcome.Ready)
                assertTrue(client.requests.isEmpty())
                assertTrue(f.visual.assetsOfBook(f.bookKey).isEmpty())
                assertTrue(f.requests.none { it.optString("model") == "stage3" })
                assertTrue(f.pipeline.ensureScript(input, priority) is io.legado.app.help.readaloud.cardfirst.ScriptOutcome.Ready)
                assertTrue(client.requests.isEmpty())
                val id=f.db.characterCardDao.activeCards(f.bookKey).single().internalId
                insertShotPlan(f,listOf(cg(f,listOf(id))))
                f.portraitVisual.scheduleChapter(f.bookKey,0,listOf(id),mapOf(id to listOf("开心")))
                awaitAssets(f) { rows -> rows.any { it.kind=="portrait_base" && it.status=="READY" } }
                assertTrue(client.requests.first().prompt.contains("乌发银瞳"))
                if (mode == "base_only") {
                    assertEquals("portrait_base", f.visual.assetsOfBook(f.bookKey).single().kind)
                    assertEquals(1, client.requests.size)
                } else {
                    awaitAssets(f) { it.size == 2 && it.all { a -> a.status == "READY" } }
                    assertEquals(1, client.requests.last().referenceImages.size)
                }
            }
        }
    }

    @Test fun manualBaseAndMissingExpressionsWorkWhenAutomaticGenerationIsOff() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            f.styles.update { it.copy(autoPortraitGenEnabled = false, autoPortraitMode = "base_only") }
            val id = f.room.cards.createCard(f.bookKey,"手动画像","核心","女","青年",0,emptyList()).internalId
            val service = f.portraitVisual
            ready(f, id)
            assertEquals("请先生成或上传基准大头照", service.generateEmotionPortraitsNow(f.bookKey, id, 0, f.sourceKey).exceptionOrNull()?.message)
            val asset = service.generateBasePortraitNow(f.bookKey, id, 0, f.sourceKey).getOrThrow()
            awaitAssets(f) { it.singleOrNull()?.status == "READY" }
            val old = requireNotNull(f.visual.asset(asset))
            assertEquals(1, f.visual.markAssetUser(asset, old.filePath, old.width, old.height))
            assertEquals(asset, service.generateBasePortraitNow(f.bookKey, id, 0, f.sourceKey).getOrThrow())
            awaitAssets(f) { it.singleOrNull()?.let { a -> a.status == "READY" && a.source == "ai" && a.filePath != old.filePath } == true }
            assertEquals(f.visual.displayImagePath(requireNotNull(f.visual.asset(asset)).filePath), f.room.cards.card(id)?.portraitPath)
            assertEquals(4, service.generateEmotionPortraitsNow(f.bookKey, id, 0, f.sourceKey).getOrThrow())
            awaitAssets(f) { it.size == 5 && it.all { a -> a.status == "READY" } }
            assertEquals(0, service.generateEmotionPortraitsNow(f.bookKey, id, 0, f.sourceKey).getOrThrow())
            assertEquals(4, client.requests.count { it.referenceImages.size == 1 })
        }
    }

    @Test fun speakingOnlyGateUsesExistingSilentFaceButNeverPaysForSilentMissingFaces() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val names = listOf("首位缺图", "无词旧图", "唯一发话", "无词缺图", "末位旧图")
            val ids = names.map { characterWithAppearance(f, it) }
            val shot = cg(f, ids).copy(imagePrompt = "五人同镜：" + names.joinToString("、"))
            insertShotPlan(f, listOf(shot), actors = listOf(ids[2]))
            val left = anchor(f, ids[1], 0, 0, Color.BLUE)
            val right = anchor(f, ids[4], 0, 0, Color.YELLOW)
            f.storyboardVisual.scheduleChapterVisuals(f.bookKey, f.sourceKey, 0, ids)
            awaitShots(f) { it.single().status == "READY" }
            val image = client.requests.single { "五人同镜" in it.prompt }
            assertEquals(4, client.requests.size)
            assertEquals(5, image.requestedReferenceCount)
            assertEquals(names, image.referenceBindings.map { it.substringBefore('（') })
            assertTrue(image.unreferencedDescriptions.isEmpty())
            assertEquals(5, image.referenceImages.size)
            assertArrayEquals(left, image.referenceImages[1]); assertArrayEquals(right, image.referenceImages.last())
            val assets = f.visual.assetsOfBook(f.bookKey)
            assertEquals(ids.toSet(), assets.map { it.internalCardId }.toSet())
            assertTrue(assets.all { it.kind == "portrait_base" && it.status == "READY" })
        }
    }

    @Test fun r4ChapterRosterIncludesSilentPublishedAndShotOnlyActorsButNeverAnOutsider() = runBlocking {
        CardFirstIntegrationFixture(ImageFixtureClient()).use { f ->
            configure(f)
            val b = f.bookKey
            val (speaker, silent, cast, other) = listOf("开口", "仅名册", "仅分镜", "别章").map { characterWithAppearance(f, it) }
            ready(f, speaker, shots = listOf(cg(f, listOf(cast))))
            f.db.chapterCardDao.upsert(RaChapterCardsEntity("cards", b, f.sourceKey, 0, "hash", "cards",
                cardIdsJson=RaJsonCodec.encode(listOf(silent, speaker, silent, "missing")), status="CARDS_READY"))
            val context = f.visual.chapterVisualContext(b, f.sourceKey, 0)
            assertEquals(listOf(speaker, silent, cast), context.characters)
            assertEquals(setOf(speaker), context.speaking)
            assertTrue(f.visual.portraitSnapshot(b, f.sourceKey, 0, silent).emotions.isEmpty())
            assertEquals("该角色不在本章名册或分镜中", f.portraitVisual.generateBasePortraitNow(b, other, 0, f.sourceKey).exceptionOrNull()?.message)
            f.styles.update { it.copy(autoPortraitMode="base_and_emotion", autoStoryboardGenEnabled=false) }
            f.storyboardVisual.onPlanPublished(b, f.sourceKey, 0, f.room.gate.generation())
            awaitAssets(f) { rows -> rows.count { it.kind == "portrait_base" && it.status == "READY" } == 3 }
            f.portraitVisual.scheduleChapter(b, 0, listOf(silent), mapOf(silent to listOf("愤怒")), source=f.sourceKey)
            withTimeout(8_000) { while (f.imageScheduler.taskCount(b) != 0) delay(20) }
            assertTrue(f.visual.assetsOfBook(b).none { it.kind == "portrait_emotion" && it.internalCardId != speaker })
            assertTrue(f.portraitVisual.generateBasePortraitNow(b, silent, 0, f.sourceKey).isSuccess)
            withTimeout(8_000) { while (f.imageScheduler.taskCount(b) != 0) delay(20) }
        }
    }

    @Test fun finishedPortraitBetweenShotSnapshotAndSubscriptionUsesCommittedBytesWithoutResubmitting() = runBlocking {
        val client = ImageFixtureClient()
        CardFirstIntegrationFixture(client).use { f ->
            configure(f)
            val id = characterWithAppearance(f, "刚完成的演员")
            ready(f, id)
            val card = requireNotNull(f.room.cards.card(id))
            val doc = requireNotNull(f.room.cards.document(card))
            val style = f.visual.effectiveStyleForChapter(f.bookKey, 0)
            val old = RaVisualAssetEntity("anchor-$id-0", f.bookKey, "portrait_base", id,
                styleCardId = style.card.id, status = "GENERATING", promptText = headPrompt(card, doc, style),
                changeSummary = faceSummary(doc))
            assertTrue(f.visual.insertAsset(old))
            val snapshot = f.visual.assetsOfBook(f.bookKey)
            assertEquals(listOf(old), snapshot)
            val stored = f.visualStorage.saveImage(f.bookKey, "portraits", old.id, client.png, 768)
            assertEquals(1, f.visual.updateAsset(old.id, "READY", stored.relativePath, stored.width, stored.height, "test", ""))
            for (wait in listOf(true, false)) {
                val rows = requireNotNull(f.storyboardVisual.shotAnchors(id, 0, card, doc, style, snapshot, wait) {
                    fail("finished portrait received a listener")
                })
                assertEquals(requireNotNull(f.visual.asset(old.id)), rows.single())
                assertArrayEquals(f.visualStorage.readAsReferenceJpeg(stored.relativePath),
                    f.visualStorage.readAsReferenceJpeg(rows.single().filePath))
            }
            val stale = requireNotNull(f.storyboardVisual.shotAnchors(id, 0, card, doc,
                style.copy(row = requireNotNull(style.row).copy(eraNote = "唐代")), snapshot, true) { fail("stale dependency") })
            assertTrue(stale.isEmpty())
            assertTrue(client.requests.isEmpty())
        }
    }

}
