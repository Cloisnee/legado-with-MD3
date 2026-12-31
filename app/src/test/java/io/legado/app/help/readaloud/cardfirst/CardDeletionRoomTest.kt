package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import androidx.room.withTransaction
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.*
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.domain.usecase.toDomain
import io.legado.app.help.readaloud.playback.SpeechVoiceSource
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35])
class CardDeletionRoomTest {
    private val books get()=AnonymousBook.fixtures()
    private suspend fun fails(block: suspend () -> Unit): Throwable = runCatching { block() }.exceptionOrNull() ?: error("缺少预期拒绝")

    @Test fun parentImageFortyIndependentClosures() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val images=f.maintenance.images
            for (user in listOf(false,true)) {
                var descendants=0
                var count=0
                for (fixture in books) {
                    val b=fixture.model(user)
                    val key=b.bookKey
                    for (base in b.visualAssets.filter { it.kind=="portrait_base" }) {
                        AnonymousBook.seed(f,b)
                        val original=f.maintenance.snapshot(key)
                        val cascade=original.visualAssets.filter { it.internalCardId==base.internalCardId }
                        if (cascade.size>1) descendants++
                        val p = images.preview(key,asset=base.id)
                        assertEquals(1,p.base);assertEquals(cascade.size,p.total);assertEquals(cascade.size,p.files)
                        assertEquals(cascade.count { it.kind=="portrait_appearance" },p.appearances)
                        assertEquals(cascade.count { it.kind=="portrait_emotion" },p.emotions)
                        assertEquals(if (user) 1 else 0,p.users)
                        assertEquals(original,f.maintenance.snapshot(key));assertEquals(p,images.preview(key,asset=base.id))
                        val generation=f.room.gate.generation()
                        assertTrue(images.confirm(p).contains("已删除"));assertFalse(f.room.gate.isCurrent(key,generation))
                        fails { images.confirm(p) }
                        val now=f.maintenance.snapshot(key)
                        now.checkRuntime();assertEquals(original.visualAssets-cascade.toSet(),now.visualAssets)
                        cascade.forEach { assertFalse(File(f.base,it.filePath).exists()) }
                        assertEquals("",now.cards.single { it.internalId==base.internalCardId }.portraitPath)
                        assertEquals(original.cardVoices,now.cardVoices);assertEquals(original.segments,now.segments)
                        assertTrue(now.visualAssets.all { File(f.base,it.filePath).isFile })
                        println("PARENT ${base.source} ${base.id} PASS cascade=${p.total}")
                        count++
                    }
                }
                assertEquals(20,count);assertEquals(5,descendants)
            }
        }
    }

    @Test fun grandchildrenPendingSiblingsAndLegacyPhotoAreNotConfused() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val b=books.first().model(true)
            val p=b.visualAssets.single { it.kind=="portrait_appearance" }
            val child=p.copy(id="child",kind="portrait_emotion",emotionBucket="惊讶",status="GENERATING",referenceAssetId=p.id,filePath="")
            val other=child.copy(id="sibling",emotionBucket="悲伤",status="FAILED")
            AnonymousBook.seed(f,b.copy(visualAssets=b.visualAssets+child+other))
            val images=f.maintenance.images
            val owner=p.internalCardId
            val k=b.bookKey
            val root=images.preview(k,actor=owner)
            assertEquals(4,root.total);assertEquals(2,root.pending);assertEquals(2,root.files)
            images.confirm(images.preview(k,asset=child.id))
            assertNotNull(f.db.raVisualDao.asset(other.id));assertNotNull(f.db.raVisualDao.asset(p.id))
            fails { images.confirm(root) }
            val subtree=images.preview(k,asset=p.id)
            assertEquals(2,subtree.total);assertEquals(0,subtree.base)
            images.confirm(subtree)
            assertNotNull(f.db.raVisualDao.asset(requireNotNull(p.referenceAssetId)))
            assertNull(f.db.raVisualDao.asset(other.id))
            val legacy=File(f.base,"data/portraits/$k/$owner.webp").apply { parentFile!!.mkdirs(); writeText("user") }
            f.room.cards.updatePortrait(owner,legacy.absolutePath)
            val final=images.preview(k,actor=owner)
            assertEquals(2,final.users);images.confirm(final)
            assertFalse(legacy.exists());assertEquals("",f.room.cards.card(owner)?.portraitPath)
            f.maintenance.snapshot(k).checkRuntime()
        }
    }

    @Test fun allMediaSelectionsAndUnrelatedBookSurvivePhysicalMultiDelete() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val models=books.map { it.model() }
            val keys=models.map { it.bookKey }
            val k=keys.first();val m=f.maintenance
            AnonymousBook.seed(f,*models.toTypedArray())
            val saved=keys.associateWith { m.snapshot(it) }
            val initial=saved.getValue(k)
            val selected=initial.cards.take(2).map { it.internalId }
            fails { m.previewDelete(k,selected+models[1].cards.first().internalId) }
            fails { m.previewDelete(k,selected+selected) }
            for (mask in 0..15) {
                val opts=BookZipExportOptions(mask and 1!=0,mask and 2!=0,mask and 4!=0,mask and 8!=0)
                val zip=AnonymousBook.export(f,keys,opts)
                val all=zip.manifest().books.flatMap { it.mediaSha256.keys }
                val totals=m.estimateExportSizeBytes(keys,opts)
                for ((i,category) in listOf("voices/","portraits/","shots/","audio_cache/").withIndex()) {
                    val enabled=mask and (1 shl i)!=0
                    assertEquals(enabled,all.any { it.startsWith(category) })
                    assertEquals(enabled,listOf(totals.voices,totals.portraits,totals.shots,totals.chapterAudio)[i]>0)
                }
                zip.manifest().books.forEach { data -> assertTrue(data.cardVoices.all { (it.localRefPath.isEmpty())==it.refTranscript.isEmpty() }) }
                assertEquals(initial,m.snapshot(k));println("OPTIONS mask=$mask PASS files=${all.size}")
            }
            val preview=m.previewDelete(k,selected)
            assertEquals(2,preview.chapters.size);assertEquals(2,preview.voices);assertEquals(2,preview.audio)
            val first=initial.cards.first()
            f.db.characterCardDao.upsertCard(first.copy(cardRevision=first.cardRevision+1))
            val changed=m.snapshot(k);val generation=f.room.gate.generation()
            assertTrue(fails { m.confirmDelete(preview) }.message.orEmpty().contains("重新确认"))
            assertEquals(changed,m.snapshot(k));assertEquals(generation,f.room.gate.generation())
            val next=m.previewDelete(k,selected)
            val results=List(2) { async(Dispatchers.IO) { runCatching { m.confirmDelete(next) } } }.awaitAll()
            assertEquals(1,results.count { it.isSuccess })
            assertTrue(m.snapshot(k).cards.none { it.internalId in selected })
            keys.drop(1).forEach { assertEquals(saved[it],m.snapshot(it)) }
            AnonymousBook.export(f,keys,AnonymousBook.all)
            val zero=f.room.cards.createCard(k,"手动", "核心","女","青年",0,emptyList())
            val one=m.previewDelete(k,listOf(zero.internalId))
            assertEquals(0,one.lines);assertEquals(0,one.voices);m.confirmDelete(one)
            assertTrue(f.room.cards.nextCardNumber(k)>zero.cardNumber)
        }
    }

    @Test fun transferredReferenceKeepsTheAudioAndLocksUntilItsLastUser() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val b=books.first().model();val m=f.maintenance;val key=b.bookKey
            val root=b.cardVoices.first()
            val id=root.internalCardId
            val users=b.cardVoices.drop(2).map { it.internalCardId }
            val bindings=b.cardVoices.take(2)+users.map { root.copy(internalCardId=it,voiceFromCardId=id,locked=it==users.last()) }
            val cards=b.cards.map { if(it.internalId !in users) it else it.copy(cardDocumentJson=RaJsonCodec.encode(it.cardDocumentJson.cardDoc().copy(voiceFrom=id))) }
            AnonymousBook.seed(f,b.copy(cards=cards,cardVoices=bindings))
            val old=File(f.base,root.localRefPath);val bytes=old.readBytes()
            m.confirmDelete(m.previewDelete(key,listOf(users.first())))
            assertArrayEquals(bytes,old.readBytes());assertEquals(root,f.room.cards.voice(id))
            val transfer=m.previewDelete(key,listOf(id));assertEquals(2,transfer.shared)
            m.confirmDelete(transfer)
            val remaining=users.drop(1).map { requireNotNull(f.room.cards.voice(it)) }
            assertEquals(1,remaining.count { it.voiceFromCardId==null });assertTrue(remaining.last().locked)
            val file=File(f.base,remaining.first().localRefPath)
            assertFalse(old.exists());assertArrayEquals(bytes,file.readBytes())
            assertTrue(remaining.all { it.refTranscript==root.refTranscript && it.localRefPath==remaining.first().localRefPath })
            m.confirmDelete(m.previewDelete(key,users.drop(1)))
            assertFalse(file.exists());m.snapshot(key).checkRuntime()
        }
    }

    @Test fun cloudSlotWithAnotherBookIsOnlyReleasedAfterFinalCommit() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            CardFirstIntegrationFixture().use { f ->
                f.enableDesign(server.url("/v1").toString(),true)
                val owner="vd@"+f.models.load().providers.single { it.id=="vd" }.voiceEpoch
                val rows=listOf("one","two").map { book ->
                    val c=f.room.cards.createCard(book,"同名","核心","男","青年",0,emptyList())
                    f.room.cards.bindVoice(RaCardVoiceEntity(c.internalId,book,voiceMode="design_cloud",cloudVoiceId="slot",designProviderId=owner))
                    c
                }
                server.enqueue(MockResponse.Builder().body("""{"success":true}""").build())
                rows.forEachIndexed { i,c ->
                    val p=f.maintenance.previewDelete(c.bookKey,listOf(c.internalId))
                    assertEquals(i,p.cloud);f.maintenance.confirmDelete(p)
                    if(i==0) assertNull(server.takeRequest(300,TimeUnit.MILLISECONDS))
                }
                val request=requireNotNull(server.takeRequest(5,TimeUnit.SECONDS))
                assertEquals("slot",JSONObject(request.body!!.utf8()).getJSONObject("input").getString("voice_id"))
                assertEquals(1,server.requestCount)
            }
        }
    }

    @Test fun mergedIdentityRemovesOnlyReverseRedirectsAndStructuredHistory() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val b=books.first().model();val k=b.bookKey;val m=f.maintenance
            AnonymousBook.seed(f,b)
            val (a,source,other)=b.cards.map { it.internalId }
            f.room.cards.mergeCards(k,source,a,"相同身份")
            f.room.cards.addLink(k,a,other,"同体副卡")
            f.db.raPlanADao.upsertEvent(RaIdentityEventEntity("gone",k,"FIELD",targetId=other,afterJson="""{"voiceFrom":"$source"}"""))
            f.db.raPlanADao.upsertEvent(RaIdentityEventEntity("keep",k,"FIELD",targetId=other,afterJson="""{"text":"$source"}"""))
            val p=m.previewDelete(k,listOf(a))
            assertEquals(setOf(a,source),p.affected.toSet());assertEquals(1,p.merged.size)
            m.confirmDelete(p)
            assertNull(f.db.raPlanADao.event(k,"gone"));assertNotNull(f.db.raPlanADao.event(k,"keep"))
            val result=m.snapshot(k);assertTrue(result.cardRedirects.isEmpty() && result.cardLinks.isEmpty())
            assertNotNull(f.room.cards.card(other));assertEquals(b.cards.size-2,result.cards.size)
            result.checkRuntime()
        }
    }

    @Test fun mergedRepeatedFragmentsRemainUnassignedWithoutOverridingNarration() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val b=books.first().model();val k=b.bookKey;val m=f.maintenance
            val old=b.segments.first { it.characterId!=null };val start=old.sliceNoStart
            val actor=requireNotNull(old.characterId)
            val cuts=List(3) { i -> old.copy(id="part-$i",start=i,end=i+1,text="走",sliceNoStart=start+i,sliceNoEnd=start+i,sliceNosJson="[${start+i}]",voiceEffect="old") }
            val slices=cuts.map { cut -> RaChapterSliceEntity(old.analysisId,k,0,cut.sliceNoStart,old.paragraphIndex,cut.start,cut.start,cut.end,cut.text,contentHash=b.analyses.first().contentHash) }
            val merged=CardSegmentMerger.merge(cuts.take(2),emptyMap(),emptyMap(),emptyList()).single()
            val prior=RaSegmentOverrideEntity(k,0,old.paragraphIndex,spanOverrideKey("走",2,3),narrator=true)
            val script = b.analyses.single { it.id == old.analysisId }
            val extra = 2
            fun shifted(n: Int) = if (n > start) n+extra else n
            val retained = b.segments.filter { it.id != old.id }.map { row ->
                if (row.analysisId != script.id || row.sliceNoStart < start) row else row.copy(
                    sliceNoStart=shifted(row.sliceNoStart),sliceNoEnd=shifted(row.sliceNoEnd),sliceNosJson="[${shifted(row.sliceNoStart)}]")
            }
            val owners = setOf(script.id,script.cardBuildId)
            val raw = b.slices.filterNot { it.analysisId in owners && it.sliceNo == start }.map { row ->
                if (row.analysisId !in owners) row else row.copy(sliceNo=shifted(row.sliceNo))
            } + owners.flatMap { owner -> slices.map { it.copy(analysisId=owner,splitterVersion=ChapterSlicer.VERSION,publishGen=owner.substringAfter('_')) } }
            val edited = listOf(merged,cuts.last())
            val perf = b.directionLines.filterNot { it.segmentId==old.id } + edited.map { RaDirectionLineEntity("line_${script.id}",it.id,"平静") }
            AnonymousBook.seed(f,b.copy(segments=retained+edited,slices=raw,segmentOverrides=listOf(prior.copy(
                sourceKey=script.sourceKey,contentHash=script.contentHash,analysisId=script.id,start=2,end=3)),directionLines=perf).fixtureEvidence())
            m.confirmDelete(m.previewDelete(k,listOf(actor)))
            val after=m.snapshot(k)
            val rows=CardSegmentMerger.merge(cuts,emptyMap(),emptyMap(),after.segmentOverrides.filter { it.chapterIndex==0 })
            assertEquals(listOf("character","character","narrator"),rows.map { it.roleType })
            assertTrue(rows.all { it.characterId==null });assertTrue(rows.take(2).all { it.surfaceName=="未指定角色" && it.voiceEffect.isEmpty() })
            val other=cuts.first().copy(text="改")
            assertEquals(actor,CardSegmentMerger.merge(listOf(other),emptyMap(),emptyMap(),after.segmentOverrides).single().characterId)
            val missing=object: SpeechVoiceSource {
                override suspend fun narrator()=ReadAloudVoice("n","fixture","n","n","旁白")
                override suspend fun byTag(tag:String):ReadAloudVoice?=error("不应查池")
                override suspend fun defaultDialog(gender:String,seed:Int):ReadAloudVoice?=null
            }
            assertTrue(fails { BuildSpeechPlanUseCase(f.room.cards,missing)(k,listOf(rows.first().toDomain())) }.message.orEmpty().contains("默认对白"))
        }
    }

    @Test fun batchFaultsAbortSqlAndFilesThenRestartResolvesBothWindows() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val b=books.first().model();val k=b.bookKey;val m=f.maintenance
            AnonymousBook.seed(f,b)
            val original=m.snapshot(k)
            val target=b.cards.take(2).map { it.internalId }
            val sql=f.db.openHelper.writableDatabase
            val photo=File(f.base,b.visualAssets.first().filePath)
            val backup=photo.readBytes()
            for ((tag,trigger) in listOf("second" to "BEFORE DELETE ON ra_card WHEN OLD.internalId='${target[1]}' BEGIN SELECT RAISE(ABORT,'second'); END",
                "closure" to "AFTER DELETE ON ra_card BEGIN UPDATE ra_segment SET characterId='dangling' WHERE bookKey='$k'; END",
                "after_marker" to "AFTER INSERT ON ra_identity_event WHEN NEW.op='ASSET_COMMIT' BEGIN SELECT RAISE(ABORT,'after_marker'); END",
                "marker" to "BEFORE INSERT ON ra_identity_event WHEN NEW.op='ASSET_COMMIT' BEGIN SELECT RAISE(ABORT,'marker'); END")) {
                sql.execSQL("CREATE TRIGGER interrupt_$tag $trigger")
                val p=m.previewDelete(k,target)
                try { fails { m.confirmDelete(p) } } finally { sql.execSQL("DROP TRIGGER interrupt_$tag") }
                assertEquals(original,m.snapshot(k));assertArrayEquals(backup,photo.readBytes())
                assertEquals(p.lines,m.previewDelete(k,target).lines)
                println("FAULT $tag rollback PASS")
            }
            val root=f.base.canonicalFile
            fun journal()=RemovalJournal(root,k,f.db)
            val missing=File(photo.parentFile,"miss.png")
            val staged=journal()
            fails { staged.stage(listOf(photo,missing),emptyMap()) };staged.rollback()
            assertArrayEquals(backup,photo.readBytes())
            val aborted=journal()
            try {
                f.db.withTransaction {
                    aborted.stage(listOf(photo),emptyMap());aborted.mark()
                    throw CancellationException("before commit")
                }
            } catch (_:CancellationException) { /* process exits without ordinary cleanup */ }
            assertFalse(photo.exists());assertEquals(0,m.recoverRemovals());assertArrayEquals(backup,photo.readBytes())
            val occupied=journal()
            occupied.stage(listOf(photo),emptyMap())
            val records=File(root,"data/.asset-removal/$k")
            val log=records.walkTopDown().single { it.name=="moves.json" }
            val other="此处另有一张新图".encodeToByteArray()
            photo.writeBytes(other)
            assertEquals("暂存还原未完成",fails { occupied.rollback() }.message)
            repeat(2) {
                assertEquals(1,m.recoverRemovals())
                assertTrue(log.isFile)
                assertArrayEquals(other,photo.readBytes())
                assertArrayEquals(backup,File(log.parentFile,"trash-0").readBytes())
            }
            assertTrue(photo.delete())
            assertEquals(0,m.recoverRemovals())
            assertFalse(log.exists());assertArrayEquals(backup,photo.readBytes())
            val clash=journal()
            val sibling=File(photo.parentFile,"occupied.png").apply { writeBytes(other) }
            val transfer=mapOf(photo.relativeTo(root).path to sibling.relativeTo(root).path)
            assertEquals("暂存路径冲突",fails { clash.stage(listOf(photo), transfer) }.message)
            clash.rollback()
            assertArrayEquals(backup,photo.readBytes());assertArrayEquals(other,sibling.readBytes())
            assertTrue(sibling.delete())
            val successful=journal()
            f.db.withTransaction {
                successful.stage(listOf(photo),emptyMap());f.db.raVisualDao.deleteAsset(b.visualAssets.first().id);successful.mark()
            }
            assertFalse(photo.exists());assertEquals(0,m.recoverRemovals());assertFalse(photo.exists());assertEquals(0,m.recoverRemovals())
        }
    }

    @Test fun exportIoFailureMissingMediaAndCancellationDoNotChangeSource() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val b=books.last().model();AnonymousBook.seed(f,b)
            val m=f.maintenance;val k=b.bookKey;val original=m.snapshot(k)
            for (error in listOf(IOException("disk full"),CancellationException("stop"))) {
                val out=object:OutputStream() { override fun write(b:Int) { if (error is IOException) throw IOException("full") else throw CancellationException("stop") } }
                assertTrue(fails { m.exportBooksZip(listOf(k),out,AnonymousBook.all) }.let { it is IOException || it is CancellationException })
                assertEquals(original,m.snapshot(k))
            }
            val file=File(f.base,b.visualAssets.last().filePath);assertTrue(file.delete())
            assertTrue(fails { AnonymousBook.export(f,listOf(k),AnonymousBook.all) }.message.orEmpty().contains("媒体"))
            assertEquals(original,m.snapshot(k))
        }
    }
}
