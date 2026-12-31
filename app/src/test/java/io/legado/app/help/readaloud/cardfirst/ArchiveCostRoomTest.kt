package io.legado.app.help.readaloud.cardfirst

import io.legado.app.feature.audiovisual.gallery.AssetsIntent
import io.legado.app.feature.audiovisual.gallery.BookVisualAssetsViewModel
import io.legado.app.feature.audiovisual.gallery.EstimateRow
import io.legado.app.help.readaloud.analysis.AiPriority
import android.app.Application
import androidx.lifecycle.ViewModelStore
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.archive.*
import io.legado.app.feature.audiovisual.*
import io.legado.app.help.readaloud.visual.ImageTaskEvent
import io.legado.app.support.CardFirstIntegrationFixture
import io.legado.app.ui.ttssrv.CharacterManageViewModel
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ArchiveCostRoomTest {
    private val sql = CopyOnWriteArrayList<String>()
    private fun record(query: String) {
        val statement = query.trim().lowercase()
        if (statement.startsWith("select") && "ra_" in statement) sql.add(statement)
    }
    private val data = requireNotNull(javaClass.getResourceAsStream("/task25/roster.tsv"))
        .bufferedReader().use { it.readLines().map { line -> line.split('\t') } }

    private suspend fun CardFirstIntegrationFixture.seed(n: Int): List<RaCardEntity> {
        val cards = List(n) { i ->
            val item = data[i % data.size]
            // Deliberately non-decodable payload: a list path must never fetch full documents.
            RaCardEntity("p$i",bookKey,"正式编号_${i + 1}",i+1,item[1],item[2],
                cardDocumentJson="not a document",summaryText="综述$i")
        }
        db.characterCardDao.insertCards(cards)
        db.raVisualDao.saveAssets(cards.filterIndexed { i, _ -> i % 2 == 0 }.map { c ->
            RaVisualAssetEntity("a${c.internalId}",bookKey,"portrait_base",c.internalId,styleCardId="urban_modern",
                promptText="不应读回的全文",filePath="data/visual/$bookKey/${c.internalId}.webp",status="READY")
        })
        for (chapter in 0..9) {
            val ids = cards.filterIndexed { i, _ -> (chapter+1).toString() in data[i%34][3].split(',') }.map { it.internalId }
            val batch="cards_$chapter"
            db.chapterCardDao.upsert(RaChapterCardsEntity("r$chapter",bookKey,sourceKey,chapter,"hash",batch,
                cardIdsJson=RaJsonCodec.encode(ids),status="CARDS_READY"))
            db.raBuildDao.upsertBuild(RaChapterBuildEntity(bookKey,sourceKey,chapter,"hash","CARDS_READY",cardBuildId=batch))
        }
        return cards
    }

    @Test fun constantQueriesNoDocumentsAndOnlyChosenChapter() = runBlocking {
        for (count in listOf(34,100,1000)) CardFirstIntegrationFixture(queries=::record).use { f ->
            val expected = f.seed(count)
            val people = RaCharacterRepository(f.room.cards)
            val book = f.bookKey
            val times = mutableListOf<Long>()
            val heap = mutableListOf<Long>()
            val single = mutableListOf<Long>()
            val cold = System.nanoTime()
            val first = people.characters(book)
            val coldMicros = (System.nanoTime()-cold)/1000
            assertEquals(expected.map { it.internalId }, first.map { it.id })
            repeat(23) { iteration ->
                sql.clear()
                val start = System.nanoTime()
                val rows = people.characters(book)
                val list = f.room.cards.archiveRows(book)
                val roster = f.room.cards.archiveRoster(book,f.sourceKey)
                val gallery = f.visual.gallery(book, thumbnails = true)
                val us = (System.nanoTime()-start)/1000
                val used = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
                assertEquals(sql.toString(),7,sql.size)
                assertTrue(sql.none { "carddocumentjson" in it || "from ra_card " in it && "select *" in it.substringBefore("from") })
                assertEquals(expected.size,rows.size)
                assertEquals(expected.size,list.size)
                assertEquals(expected.size,gallery.portraits.size)
                assertEquals(count/2,gallery.assets.size)
                assertTrue(gallery.assets.all { it.promptText.isEmpty() })
                assertEquals(10,roster.chapters.size)
                for ((i, card) in expected.withIndex()) {
                    assertEquals(card.displayName,rows[i].name)
                    assertEquals(card.roleType,roster.typeOf.getValue(card.internalId))
                    assertEquals(card.summaryText,list[i].summary)
                    assertEquals(card.internalId,gallery.portraits[i].id)
                    assertEquals(i%2==0,gallery.portraits[i].path.isNotEmpty())
                }
                sql.clear()
                val index = iteration%10
                val change = System.nanoTime()
                val ids = f.room.builds.chapterCardIds(book,f.sourceKey,index)
                val actors = people.characterChanges(book,ids)
                val changeUs = (System.nanoTime()-change)/1000
                assertEquals(roster.idsOf(index),actors.mapTo(hashSetOf()){ it.id })
                assertEquals(sql.toString(),2 + (ids.size + 799)/800,sql.size)
                assertTrue(sql.none { "ra_chapter_slice" in it || "ra_segment" in it })
                if (iteration>=3) { times.add(us); heap.add(used); single.add(changeUs) }
            }
            println("G17 count=$count coldActorUs=$coldMicros select=7 actorRows=${count*4} rosterRows=10 images=${count/2} fullDocs=0 listUs=$times switchUs=$single usedHeapBytes=$heap")
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun imageAndVoiceBurstsUseTwoScopedReadsAndIgnoreOldBooks() = runBlocking {
        val main = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val store = ViewModelStore()
        try {
            CardFirstIntegrationFixture(queries=::record).use { f ->
                f.seed(34)
                val pool = ReadAloudVoicePoolRepository(f.app)
                val book = f.bookKey
                f.catalog.setCurrentBookKey(book)
                val voices = CharacterManageViewModel(f.room.builds,f.catalog,RaCharacterRepository(f.room.cards),pool,
                    f.designs,RaVoiceAuditionRepository(f.app,pool,f.room.cards,f.aiVoice),f.maintenance)
                val vm = AudioVisualPlanViewModel(f.visual,f.styles,f.soundscape,f.models,f.imageScheduler,
                    f.portraitVisual,f.storyboardVisual,f.room.cards,ArchiveFilterStore())
                store.put("actors",voices); store.put("gallery",vm)
                withContext(main) {
                    voices.load()
                    vm.onIntent(PlanIntent.Album("missing",null,false))
                    vm.onIntent(PlanIntent.Album(book,null,false))
                }
                withTimeout(15000) {
                    voices.uiState.first { it.records.size == 34 }
                    vm.uiState.first { it.roster?.people?.size == 34 && it.key?.book == book }
                }
                f.db.characterCardDao.upsertVoice(RaCardVoiceEntity("p0",book,voiceTag="男青年05"))
                val before=requireNotNull(f.visual.asset("ap0"))
                f.db.raVisualDao.saveAssets(listOf(before.copy(filePath="data/visual/$book/updated.webp")))
                sql.clear()
                withContext(main) {
                    repeat(100) {
                        vm.imageChanged(ImageTaskEvent("$book|0|portrait|ap0",book,0,"READY"))
                        vm.imageChanged(ImageTaskEvent("other|0|portrait|ap1","other",0,"READY"))
                        voices.changedVoice(book,"p0")
                        voices.changedVoice("other","p1")
                    }
                }
                withTimeout(10000) {
                    voices.uiState.first { it.records.firstOrNull()?.voice == "男青年05" }
                    vm.uiState.first { it.portraits.firstOrNull()?.path?.endsWith("updated.webp")==true }
                }
                assertEquals(sql.toString(),2,sql.size)
                assertTrue(sql.all { " in (" in it })
                assertEquals(34,vm.uiState.value.portraits.size)
                assertEquals(34,voices.uiState.value.records.size)
                println("G49 voice=100 portrait=100 ignoredForeign=200 selects=${sql.size} fullReload=0")
                store.clear()
            }
        } finally { store.clear(); Dispatchers.resetMain(); main.close() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun oneDamagedBookCannotTurnIntoAZeroEstimateOrOfferAPartialFolderExport() = runBlocking {
        val main = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        val store = ViewModelStore()
        try {
            CardFirstIntegrationFixture().use { f ->
                val url = "https://example.test/other"
                val book = requireNotNull(f.identities.keyOf(url, f.sourceKey, f.room.gate.generation()))
                val key = f.bookKey
                val other = f.input().copy(bookUrl = url, bookKey = book)
                for (input in listOf(f.input(), other)) {
                    assertTrue(f.pipeline.ensureScript(input, AiPriority.P0_CURRENT) is ScriptOutcome.Ready)
                }
                val good = f.maintenance.snapshot(key)
                val bad = f.maintenance.snapshot(book)
                f.db.chapterCardDao.deleteSlicesOfAnalysis(book, bad.analyses.single().id)
                val options = BookZipExportOptions()
                val keys = listOf(book, key)
                val vm = withContext(main) {
                    BookVisualAssetsViewModel(f.app, f.catalog, f.visual, f.imageScheduler, f.maintenance).also {
                        store.put("assets", it)
                        it.onIntent(AssetsIntent.Estimate(keys, options))
                    }
                }
                val rows = withTimeout(15_000) { vm.uiState.first { s ->
                    s.estimates.size == 2 && s.estimates.values.none { it is EstimateRow.Loading }
                } }.estimates
                assertTrue((rows.getValue(key) as EstimateRow.Known).bytes.core > 0)
                assertTrue((rows.getValue(book) as EstimateRow.Failed).reason.contains("原片"))
                withContext(main) { vm.onIntent(AssetsIntent.Pack(keys, options)) }
                val failed = withTimeout(10_000) { vm.uiState.first { it.transferError != null && !it.transferring } }
                assertNull(failed.selectFolder)
                assertEquals("预检资产包失败" to "计算未完成或有失败书籍，请检查后重试", failed.transferError)
                assertNull(failed.completed)
                good.ledger().requireMatches(f.maintenance.snapshot(key).ledger())
                assertEquals(bad.segments, f.maintenance.snapshot(book).segments)
                withContext(main) { store.clear() }
            }
        } finally { store.clear(); Dispatchers.resetMain(); main.close() }
    }
}
