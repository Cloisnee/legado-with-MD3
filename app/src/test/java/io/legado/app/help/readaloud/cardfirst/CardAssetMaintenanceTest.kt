package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.help.readaloud.audio.*
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35])
class CardAssetMaintenanceTest {
    private suspend fun seed(f:CardFirstIntegrationFixture) = f.room.cards.createCard(f.bookKey,"林砚","核心","男","青年",0,emptyList())
    private suspend fun import(f:CardFirstIntegrationFixture,pkg:ExportPackageV6) = f.maintenance.importBooksJson(RaJsonCodec.encode(pkg).byteInputStream())
    @Test fun exportByBookKeyContainsRealRoomAssetsForChineseBookName() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.book.name = "网恋对象不是人"
            f.db.bookDao.update(f.book)
            f.db.raBuildDao.upsertIdentity(RaBookIdentityEntity(
                bookUrl = f.book.bookUrl, bookKey = f.bookKey, sourceKey = f.sourceKey,
                bookName = f.book.name, author = f.book.author,
            ))
            assertTrue(f.pipeline.ensureScript(f.input(), AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val out = ByteArrayOutputStream()
            assertEquals(1, f.maintenance.exportBooksJson(listOf(f.bookKey), out))
            val exported = RaJsonCodec.decode<ExportPackageV6>(out.toString("UTF-8")).books.single()
            assertEquals(f.bookKey, exported.bookKey)
            assertEquals("网恋对象不是人", exported.identities.single().bookName)
            assertTrue(exported.cards.isNotEmpty())
            assertTrue(exported.cardVersions.isNotEmpty())
            assertTrue(exported.slices.isNotEmpty())
            assertTrue(exported.segments.isNotEmpty())
            assertTrue(exported.builds.isNotEmpty())
            assertEquals(f.room.cards.cards(f.bookKey).map { it.internalId }.toSet(), exported.cards.map { it.internalId }.toSet())
        }
    }

    @Test fun v6RoundTripKeepsUnvoicedCardsLinksRedirectsAndOneVoicePerCard() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val one=seed(f);val two=f.room.cards.createCard(f.bookKey,"伪装","核心","男","青年",0,emptyList())
            f.room.cards.addLink(f.bookKey,one.internalId,two.internalId,"稳定伪装")
            f.room.cards.bindVoice(RaCardVoiceEntity(two.internalId,f.bookKey,voiceTag="男青年01"))
            val out=ByteArrayOutputStream();assertEquals(1,f.maintenance.exportBooksJson(listOf(f.bookKey),out))
            val decoded=RaJsonCodec.decode<ExportPackageV6>(out.toString("UTF-8"))
            assertEquals(6,decoded.schemaVersion);assertEquals(2,decoded.books.single().cards.size)
            assertTrue(f.maintenance.deleteBook(f.bookKey,"测试"))
            assertTrue(f.maintenance.importBooksJson(out.toByteArray().inputStream()).first)
            assertEquals(setOf(one.internalId,two.internalId),f.room.cards.cards(f.bookKey).map { it.internalId }.toSet())
            assertEquals(1,f.room.cards.linksOfBook(f.bookKey).size);assertEquals(1,f.room.cards.voicesOfBook(f.bookKey).size)
        }
    }
    @Test fun importRejectsOldVersionCrossBookRowsDanglingKeysAndCyclesAtomically() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val card=seed(f)
            assertFalse(f.maintenance.importBooksJson("""{"schemaVersion":5,"books":[]}""".byteInputStream()).first)
            val base=ExportBookV6(f.bookKey,cards=listOf(card))
            val bad=listOf(
                base.copy(cardVoices=listOf(RaCardVoiceEntity(card.internalId,"another",voiceTag="坏声线"))),
                base.copy(cardVoices=listOf(RaCardVoiceEntity("missing",f.bookKey))),
                base.copy(cardRedirects=listOf(RaCardRedirectEntity(card.internalId,f.bookKey,card.internalId,"环",createdChapter=0))),
                base.copy(cardVoices=listOf(RaCardVoiceEntity(card.internalId,f.bookKey,voiceFromCardId=card.internalId))),
                base.copy(identities=listOf(RaBookIdentityEntity("foreign", "other", "source"))),
                base.copy(segments=listOf(RaSegmentEntity("s","a","other",0,0,0,1,0,"x","character",characterId=card.internalId)))
            )
            bad.forEachIndexed { index,b ->
                assertFalse("bad package $index must reject",import(f,ExportPackageV6(books=listOf(b))).first)
                assertEquals(card,f.room.cards.card(card.internalId))
            }
        }
    }
    @Test fun importedIdsCannotOverwriteOrRedirectAnotherBookOrMappedUrl() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val card=seed(f)
            val foreign=f.room.cards.createCard("other","其他书人物","核心","男","青年",0,emptyList())
            val foreignVoice=RaCardVoiceEntity(foreign.internalId,"other",voiceTag="其他书声线")
            f.room.cards.bindVoice(foreignVoice)
            val bad=ExportPackageV6(books=listOf(ExportBookV6(f.bookKey,cards=listOf(card),
                cardRedirects=listOf(RaCardRedirectEntity(foreign.internalId,f.bookKey,card.internalId,"跨书攻击",createdChapter=0)))))
            assertFalse(import(f,bad).first)
            val badUrl=ExportPackageV6(books=listOf(ExportBookV6("new-book",identities=listOf(RaBookIdentityEntity(f.book.bookUrl,"new-book",f.sourceKey)))))
            assertFalse(import(f,badUrl).first)
            assertEquals(foreignVoice,f.room.cards.voice(foreign.internalId))
            assertNull(f.db.characterCardDao.redirect(foreign.internalId))
            assertEquals(f.bookKey,f.identities.bookKeyOf(f.book.bookUrl))
        }
    }
    @Test fun importRejectsDuplicateBooksBadDocumentAndTamperedPortraitWithoutClearingExistingData() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val card=seed(f);val b=ExportBookV6(f.bookKey,cards=listOf(card))
            val bad=listOf(ExportPackageV6(books=listOf(b,b)),ExportPackageV6(books=listOf(b.copy(cards=listOf(card.copy(cardDocumentJson="{}"))))),
                ExportPackageV6(books=listOf(b.copy(portraits=listOf(ExportPortraitV6(card.internalId,"wrong","AQID"))))))
            bad.forEach { assertFalse(import(f,it).first);assertEquals(card,f.room.cards.card(card.internalId)) }
        }
    }
    @Test fun deletingOnePlanPreservesOtherUrlsAndLastPlanRemovesFileAndEmptyDirectory() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val plan=AudioPlan(scriptHash="h",sfx=listOf(AudioPlanItem(0,"sfx",tag="敲门")))
            assertTrue(AudioPlanStore.save(f.bookKey,"url-a",0,plan));assertTrue(AudioPlanStore.save(f.bookKey,"url-b",1,plan))
            val file=File(f.base,"data/books/${f.bookKey}/audio_plan.json")
            AudioPlanStore.delete(f.bookKey,setOf("url-a"),setOf(0))
            assertTrue(file.isFile);assertTrue(file.readText().contains("url-b"));assertFalse(file.readText().contains("url-a"))
            AudioPlanStore.delete(f.bookKey,setOf("url-b"),setOf(1))
            assertFalse(file.exists());assertFalse(file.parentFile!!.exists())
        }
    }
    @Test fun wholeBookDeletionClearsEmptyPlanDirectoryAndAllMappingsButPreservesOtherBook() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            seed(f);val other=f.room.cards.createCard("other","其他","核心","女","青年",0,emptyList())
            f.identities.onSourceChanged(f.book.bookUrl,"other-url",f.sourceKey)
            val dir=File(f.base,"data/books/${f.bookKey}").apply { mkdirs() }
            File(dir,"audio_plan.json").writeText("""{"version":1,"plans":{}}""")
            assertTrue(f.maintenance.deleteBook(f.bookKey,"测试"));assertFalse(dir.exists())
            assertTrue(f.room.cards.cards(f.bookKey).isEmpty());assertNotNull(f.room.cards.card(other.internalId))
            assertNull(f.identities.bookKeyOf(f.book.bookUrl));assertNull(f.identities.bookKeyOf("other-url"))
        }
    }
    @Test fun lightweightDeleteKeepsCardsAndTailRollbackRestoresEarlierVersion() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val first=f.input(0)
            assertTrue(f.pipeline.ensureScript(first,AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
            val identity=f.room.cards.cards(f.bookKey).single().internalId
            assertTrue(f.pipeline.ensureCards(f.input(1),AiPriority.P3_BACKGROUND) is CardsOutcome.Ready)
            f.room.builds.deleteChapters(f.bookKey,f.sourceKey,listOf(0))
            assertEquals("CARDS_READY",f.room.chapters.build(f.bookKey,f.sourceKey,0)?.state)
            assertNull(f.room.chapters.checkpoint(f.bookKey,f.sourceKey,0,first.contentHash,CardFirstPipeline.STAGE_SCRIPT_DRAFT,f.room.gate.generation()))
            assertNotNull(f.room.cards.card(identity))
            f.room.builds.deleteChapters(f.bookKey,f.sourceKey,listOf(1),rollbackFrom=1)
            assertNull(f.room.chapters.build(f.bookKey,f.sourceKey,1))
            assertEquals(0,f.room.cards.card(identity)?.currentChapter)
        }
    }
    @Test fun tailRollbackDeletesOnlyAudioPlansAtOrAfterRollbackChapter() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val plan = AudioPlan(scriptHash = "hash", sfx = listOf(AudioPlanItem(0, "sfx", tag = "门响")))
            for (chapter in 0..2) {
                assertTrue(AudioPlanStore.save(f.bookKey, f.book.bookUrl, chapter, plan.copy(scriptHash = "h$chapter")))
                f.db.raBuildDao.upsertBuild(RaChapterBuildEntity(
                    bookKey = f.bookKey, sourceKey = f.sourceKey, chapterIndex = chapter,
                    contentHash = "h$chapter", state = "CARDS_READY",
                ))
            }
            f.room.builds.deleteChapters(f.bookKey, f.sourceKey, listOf(1), rollbackFrom = 1)
            assertEquals("h0", AudioPlanStore.load(f.bookKey, f.book.bookUrl, 0)?.scriptHash)
            assertNull(AudioPlanStore.load(f.bookKey, f.book.bookUrl, 1))
            assertNull(AudioPlanStore.load(f.bookKey, f.book.bookUrl, 2))
        }
    }

}
