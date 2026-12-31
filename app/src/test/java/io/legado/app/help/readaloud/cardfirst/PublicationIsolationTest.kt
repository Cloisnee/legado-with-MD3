package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.data.repository.BookZipExportOptions
import io.legado.app.data.repository.RaJsonCodec
import org.json.JSONObject
import org.json.JSONArray
import io.legado.app.data.repository.ledger
import io.legado.app.data.repository.requireMatches
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PublicationIsolationTest {
    private val front = AiPriority.P0_CURRENT
    private val back = AiPriority.P3_BACKGROUND

    private suspend fun CardFirstIntegrationFixture.tenChapters() {
        for (i in 0..9) {
            if (i < 5) assertTrue(pipeline.ensureScript(input(i), front) is ScriptOutcome.Ready)
            else assertTrue(pipeline.ensureCards(input(i), back) is CardsOutcome.Ready)
        }
        val state = maintenance.snapshot(bookKey)
        assertEquals(10, state.chapterCards.size)
        assertEquals(5, state.builds.count { it.state == "SCRIPT_READY" })
        assertTrue(state.segments.isNotEmpty())
        state.checkRuntime()
    }

    private suspend fun CardFirstIntegrationFixture.share(i: Int): ChapterCardInput {
        val b = input(i).copy(sourceKey = "https://b.test/src", bookUrl = "https://b.test/url")
        identities.onSourceChanged(book.bookUrl, b.bookUrl, b.sourceKey)
        val n = requests.size
        assertTrue(pipeline.ensureScript(b, front) is ScriptOutcome.Ready)
        assertEquals(n, requests.size)
        val a = requireNotNull(room.chapters.build(bookKey, sourceKey, i)?.analysisId)
        assertEquals(a, room.chapters.build(bookKey, b.sourceKey, i)?.analysisId)
        return b
    }

    private fun CardFirstIntegrationFixture.many(n: Int): ChapterCardInput {
        val paragraphs = List(n) { CanonicalSpeechParagraph(it,"林砚第${it}句话。",it * 20) }
        assertEquals(n, ChapterSlicer.slice(paragraphs).size)
        return input().copy(paragraphs = paragraphs, contentHash = SpeechIdentity.chapterContentHash(paragraphs))
    }

    @Test fun cardsAloneNeverDemoteAPlayableChapterAndScriptAloneNeverBuildsCards() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(), front) is ScriptOutcome.Ready)
            assertTrue(f.pipeline.ensureCards(f.input(1), back) is CardsOutcome.Ready)
            val old = f.maintenance.snapshot(f.bookKey)
            val count = f.requests.size
            assertEquals(CardsOutcome.Failed("已有剧本，须完整重析"),
                f.pipeline.ensureCards(f.input().copy(rebuildCards = true), back))
            for (i in 1..2) assertEquals(ScriptOutcome.Failed("仅剧本模式要求本源同正文的剧本与名册"),
                f.pipeline.ensureScript(f.input(i).copy(rebuildScript = true), front))
            assertEquals(count, f.requests.size)
            old.ledger().requireMatches(f.maintenance.snapshot(f.bookKey).ledger())
        }
    }

    @Test fun failedRebuildIsInvisibleBeforeAndAfterS3() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.tenChapters()
            val enter = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val generation = f.room.chapters.invalidateInFlight(f.bookKey)
            val before = f.maintenance.snapshot(f.bookKey)
            f.status = { if (it.getString("model") == "stage3") {
                enter.countDown(); resume.await(20, TimeUnit.SECONDS); 401
            } else 200 }
            val task = async(Dispatchers.IO) {
                f.pipeline.ensureScript(f.input(2).copy(rebuildScript = true, rebuildCards = true, generation = generation),front)
            }
            val during = try {
                assertTrue(enter.await(20,TimeUnit.SECONDS))
                withTimeout(5000) { f.maintenance.snapshot(f.bookKey) }
            } finally { resume.countDown() }
            val result = task.await()
            assertTrue(result.toString(),result is ScriptOutcome.WaitingForModel)
            val after = f.maintenance.snapshot(f.bookKey)
            for (x in listOf(during,after)) {
                assertEquals(before.builds.sortedBy { it.chapterIndex },x.builds.sortedBy { it.chapterIndex })
                assertEquals(before.cards,x.cards)
                assertEquals(before.cardVersions.toSet(),x.cardVersions.toSet())
                assertEquals(before.cardChanges.toSet(),x.cardChanges.toSet())
                assertEquals(before.cardVoices,x.cardVoices)
                assertEquals(before.segments.toSet(),x.segments.toSet())
                assertEquals(before.directionPlans.toSet(),x.directionPlans.toSet())
                assertEquals(before.directionLines.toSet(),x.directionLines.toSet())
                assertEquals(before.slices.toSet(),x.slices.toSet())
                x.checkRuntime()
            }
        }
    }

    @Test fun twoBooksCannotReplaceEachOthers201Slices() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val a = f.many(201)
            val url = "https://second.test/b"
            val key = requireNotNull(f.identities.keyOf(url,a.sourceKey,a.generation))
            assertNotEquals(key,a.bookKey)
            val b = a.copy(bookUrl=url, bookKey=key)
            assertTrue(f.pipeline.ensureCards(a,back) is CardsOutcome.Ready)
            val dao = f.db.chapterCardDao
            val original = dao.slicesOfBook(a.bookKey)
            assertEquals(201,original.size)
            assertTrue(f.pipeline.ensureCards(b,back) is CardsOutcome.Ready)
            assertEquals(original.toSet(),dao.slicesOfBook(a.bookKey).toSet())
            val other = dao.slicesOfBook(key).sortedBy { it.sliceNo }
            assertEquals((1..201).toList(),other.map { it.sliceNo })
            assertEquals(a.paragraphs.map { it.text },other.map { it.text })
            assertTrue(other.none { it.analysisId == original.first().analysisId })
        }
    }

    @Test fun sharedPublicationSurvivesSourceScopedLightDelete() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(),front) is ScriptOutcome.Ready)
            val b = f.share(0)
            val original = f.maintenance.snapshot(f.bookKey)
            f.maintenance.deleteChapters(f.bookKey,b.sourceKey,listOf(0))
            val now = f.maintenance.snapshot(f.bookKey)
            assertEquals(original.builds.single { it.sourceKey == f.sourceKey }, now.builds.single { it.sourceKey == f.sourceKey })
            assertEquals("CARDS_READY",now.builds.single { it.sourceKey == b.sourceKey }.state)
            assertEquals(original.segments,now.segments)
            assertEquals(original.directionLines,now.directionLines)
            assertEquals(original.slices.toSet(),now.slices.toSet())
            now.checkRuntime()
        }
    }

    @Test fun aliasSnapshotsRoundTripAtEveryStep() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(),front) is ScriptOutcome.Ready)
            val id=f.room.cards.cards(f.bookKey).single().internalId
            for ((old,new) in listOf(null to "阿砚","阿砚" to "小砚","小砚" to null)) {
                f.room.cards.editAlias(f.bookKey,id,old,new)
                val snapshot = f.maintenance.snapshot(f.bookKey)
                snapshot.checkRuntime()
                val bytes = ByteArrayOutputStream()
                f.maintenance.exportBooksZip(listOf(f.bookKey),bytes)
                val preview = f.maintenance.previewBooksZip(bytes.toByteArray().inputStream())
                f.maintenance.cancelImportPreview(preview.token)
                assertEquals(snapshot,f.maintenance.snapshot(f.bookKey))
            }
        }
    }

    @Test fun missing91SegmentsAndTheirPlansAreNotAnEmptyScript() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.many(509),front) is ScriptOutcome.Ready)
            val good=f.maintenance.snapshot(f.bookKey)
            good.checkRuntime()
            assertEquals(509,good.segments.size)
            val kept=good.segments.take(418)
            val ids=kept.map { it.id }.toSet()
            val damaged=good.copy(segments=kept,directionLines=good.directionLines.filter { it.segmentId in ids })
            assertEquals(509,damaged.slices.count { it.analysisId == good.analyses.single().id })
            assertNotNull("509 → 418 passed preflight",damaged.validateForImport())
            assertEquals(good,f.maintenance.snapshot(f.bookKey))
            val sql = f.db.openHelper.writableDatabase
            sql.execSQL("DELETE FROM ra_direction_line WHERE segmentId IN (SELECT id FROM ra_segment WHERE sliceNoStart > 418)")
            sql.execSQL("DELETE FROM ra_segment WHERE sliceNoStart > 418")
            val partial = f.maintenance.snapshot(f.bookKey)
            assertEquals(418,partial.segments.size)
            val output = ByteArrayOutputStream()
            val failure = runCatching { f.maintenance.exportBooksZip(listOf(f.bookKey),output) }.exceptionOrNull()
            assertTrue(failure.toString(),failure?.message.orEmpty().contains("418/509"))
            assertEquals(0,output.size())
            assertEquals(partial,f.maintenance.snapshot(f.bookKey))
        }
    }

    @Test fun equalCountsDoNotProveSpeechCoverageOrPermitWrongAliasShapes() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.many(3),front) is ScriptOutcome.Ready)
            val book = f.bookKey
            val actor = f.room.cards.cards(book).single().internalId
            val extra = f.room.cards.createCard(book,"陈初","核心","男","青年",0,emptyList())
            f.room.cards.editAlias(book,actor,null,"小砚")
            val good = f.maintenance.snapshot(book)
            good.checkRuntime()
            val aliased = good.cardChanges.single { it.op=="ALIAS_ADD" }
            val array = JSONObject(aliased.afterJson).getJSONArray("aliases")
            assertEquals(listOf("小砚"),RaJsonCodec.decode<List<String>>(array.toString()))
            assertEquals(array.toString(),JSONObject().put("aliases",JSONArray(array.toString())).getJSONArray("aliases").toString())
            for (bad in listOf(array.toString(),"null","3","true","{\"aliases\":[false]}")) {
                val change = aliased.copy(afterJson=bad)
                val error = good.copy(cardChanges=good.cardChanges.map { if (it.id == change.id) change else it }).validateForImport()
                assertTrue(error,error?.let { "快照" in it || "格式非法" in it } == true)
            }
            val row = good.segments.first()
            val edits = listOf(row.copy(text="替换原文"),row.copy(characterId=extra.internalId),row.copy(sliceNosJson="[2]"),row.copy(sliceNoStart=2))
            for (edit in edits) {
                val bad = good.copy(segments=listOf(edit)+good.segments.drop(1))
                assertEquals(good.segments.size,bad.segments.size)
                val why = bad.validateForImport()
                assertTrue(why,why != null && listOf("正文","归属","片号").any { it in why })
            }
            val line = good.directionLines.first().copy(instruction="被修改的台词指导")
            assertTrue(good.copy(directionLines=listOf(line)+good.directionLines.drop(1)).validateForImport().orEmpty().contains("演绎"))
            assertTrue(good.copy(analyses=listOf(good.analyses.single().copy(emptyReason="empty"))).validateForImport().orEmpty().contains("空因"))
            assertTrue(good.copy(builds=emptyList()).validateForImport().orEmpty().contains("名册"))
            good.ledger().requireMatches(f.maintenance.snapshot(book).ledger())
        }
    }

    @Test fun explicitSharedEditDoesNotRewriteTheOriginalCardSnapshot() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(),front) is ScriptOutcome.Ready)
            val b = f.share(0)
            val book = f.bookKey
            val before = f.maintenance.snapshot(book)
            val old = before.segments.first()
            f.room.builds.assignSegments(book,0,listOf(old.id),old.characterId,old.surfaceName,b.sourceKey)
            val changed = f.maintenance.snapshot(book)
            assertEquals(before.cardVersions,changed.cardVersions)
            assertEquals(before.chapterCards,changed.chapterCards)
            val home = before.builds.single { it.sourceKey == f.sourceKey }
            assertEquals(home,changed.builds.single { it.sourceKey == f.sourceKey })
            assertNotEquals(home.analysisId,changed.builds.single { it.sourceKey == b.sourceKey }.analysisId)
            assertEquals(before.segments,changed.segments.filter { it.analysisId==home.analysisId })
            assertTrue(changed.segmentOverrides.isNotEmpty() && changed.segmentOverrides.all { it.sourceKey==b.sourceKey })
            changed.checkRuntime()
        }
    }

    @Test fun sharedSourceMustEstimateAndWriteWithoutMutation() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            f.tenChapters()
            f.share(2)
            val state=f.maintenance.snapshot(f.bookKey)
            val keys=listOf(f.bookKey)
            f.maintenance.estimateExportSizeBytes(keys,BookZipExportOptions())
            val out=ByteArrayOutputStream()
            f.maintenance.exportBooksZip(keys,out)
            assertTrue(out.size()>0)
            assertEquals(state,f.maintenance.snapshot(f.bookKey))
        }
    }

    @Test fun concurrentBooksKeepSeparateOriginalsScriptsAndIndependentArchives() = runBlocking {
        val saved = linkedMapOf<String,Pair<io.legado.app.data.repository.BookLedger,ByteArray>>()
        CardFirstIntegrationFixture().use { f ->
            val a = f.many(201)
            val url = "https://parallel.test/another"
            val key = requireNotNull(f.identities.keyOf(url,a.sourceKey,a.generation))
            val b = a.copy(bookUrl=url,bookKey=key)
            assertNotEquals(a.bookKey,b.bookKey)
            val start = CompletableDeferred<Unit>()
            val tasks = listOf(a,b).map { input -> async(Dispatchers.IO) {
                start.await()
                f.pipeline.ensureCards(input,back)
            } }
            start.complete(Unit)
            tasks.awaitAll().forEach { assertTrue(it.toString(),it is CardsOutcome.Ready) }
            val groups = listOf(a,b).map { input ->
                val cuts = f.db.chapterCardDao.slicesOfBook(input.bookKey).sortedBy { it.sliceNo }
                assertEquals((1..201).toList(),cuts.map { it.sliceNo })
                assertTrue(cuts.all { it.bookKey == input.bookKey && it.contentHash == input.contentHash })
                assertEquals(input.paragraphs.map { it.text },cuts.map { it.text })
                cuts.map { it.analysisId }.distinct().single()
            }
            assertNotEquals(groups.first(),groups.last())
            for (input in listOf(a,b)) {
                assertTrue(f.pipeline.ensureScript(input,front) is ScriptOutcome.Ready)
                val before = f.maintenance.snapshot(input.bookKey)
                before.checkRuntime()
                val ledger = before.ledger()
                assertEquals(201,ledger.chapters.single().expectedN)
                assertEquals(201,ledger.chapters.single().segments)
                val out = ByteArrayOutputStream()
                assertEquals(1,f.maintenance.exportBooksZip(listOf(input.bookKey),out))
                saved[input.bookKey] = ledger to out.toByteArray()
            }
            assertEquals(4,f.requests.size)
            assertTrue(f.maintenance.deleteBook(b.bookKey,"另一书"))
            assertTrue(f.db.chapterCardDao.slicesOfBook(b.bookKey).isEmpty())
            saved.getValue(a.bookKey).first.requireMatches(f.maintenance.snapshot(a.bookKey).ledger())
            assertEquals(1,f.maintenance.exportBooksZip(listOf(a.bookKey),ByteArrayOutputStream()))
        }
        for ((key,pair) in saved) CardFirstIntegrationFixture().use { fresh ->
            // The integration harness seeds one empty shell book; remove its URL binding before importing.
            assertTrue(fresh.maintenance.deleteBook(fresh.bookKey,"夹具"))
            val preview = fresh.maintenance.previewBooksZip(pair.second.inputStream())
            val (ok,reason) = fresh.maintenance.confirmImportBooksZip(preview.token)
            assertTrue(reason,ok)
            val copy = fresh.maintenance.snapshot(key)
            copy.checkRuntime()
            pair.first.requireMatches(copy.ledger())
            assertEquals(201,copy.segments.size)
            assertEquals(402,copy.slices.size)
            assertTrue(copy.slices.all { it.bookKey == key })
            assertTrue(fresh.requests.isEmpty())
        }
    }

    @Test fun failedForkAndRemovalOfOriginLeaveTheOtherSourcePlayableAndPortable() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(),front) is ScriptOutcome.Ready)
            val branch = f.share(0)
            val before = f.maintenance.snapshot(f.bookKey)
            f.status = { if (it.getString("model") == "stage3") 401 else 200 }
            val failure = f.pipeline.ensureScript(branch.copy(rebuildScript=true),front)
            assertTrue(failure.toString(),failure is ScriptOutcome.WaitingForModel)
            before.ledger().requireMatches(f.maintenance.snapshot(f.bookKey).ledger())
            f.maintenance.deleteChapters(f.bookKey,f.sourceKey,listOf(0))
            val after = f.maintenance.snapshot(f.bookKey)
            assertEquals("CARDS_READY",after.builds.single { it.sourceKey==f.sourceKey }.state)
            assertEquals(before.builds.single { it.sourceKey==branch.sourceKey },after.builds.single { it.sourceKey==branch.sourceKey })
            assertEquals(before.analyses,after.analyses)
            assertEquals(before.originals,after.originals)
            assertEquals(before.segments,after.segments)
            assertEquals(before.directionPlans,after.directionPlans)
            assertEquals(before.directionLines,after.directionLines)
            assertEquals(before.slices.toSet(),after.slices.toSet())
            assertEquals(before.cardVersions,after.cardVersions)
            after.checkRuntime()
            val zip = ByteArrayOutputStream()
            assertEquals(1,f.maintenance.exportBooksZip(listOf(f.bookKey),zip))
            val preview = f.maintenance.previewBooksZip(zip.toByteArray().inputStream())
            val restored = f.maintenance.confirmImportBooksZip(preview.token)
            assertTrue(restored.second,restored.first)
            after.ledger().requireMatches(f.maintenance.snapshot(f.bookKey).ledger())
            val count = f.requests.size
            val replay = f.pipeline.ensureScript(branch.copy(generation=f.room.gate.generation()),front)
            assertTrue(replay is ScriptOutcome.Ready && replay.fromCache)
            assertEquals(count,f.requests.size)
        }
    }

    @Test fun ambiguousBooksAndUnavailableSourcesStayExplicitAndBrowseNeverCreatesAnIdentity() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val dao = f.db.raBuildDao
            val original = requireNotNull(dao.getIdentity(f.book.bookUrl))
            val second = original.copy(bookKey="other-book",bookUrl="https://offline.test/same-name")
            val alternate = original.copy(bookUrl="https://offline.test/source",sourceKey="B")
            dao.upsertIdentity(second)
            dao.upsertIdentity(alternate)
            val catalog = f.catalog
            catalog.setCurrentBookKey("")
            val before = dao.allIdentities().toSet()
            val list = catalog.cinemaSources()
            assertEquals(3,list.size)
            assertEquals(3,list.map { it.selectionLabel }.distinct().size)
            assertNull(catalog.selectedCinemaBook(list))
            catalog.setCurrentBookKey("absent")
            assertNull(catalog.selectedCinemaBook(list))
            assertEquals("absent",catalog.currentBookKey())
            catalog.selectCinemaBook(list.single { it.sourceKey=="B" })
            assertEquals(alternate.bookUrl,catalog.selectedCinemaBook(list)?.bookUrl)
            assertEquals(alternate.sourceKey,f.visual.albumKey(f.bookKey)?.sourceKey)
            assertEquals(emptyList<Int>(),f.room.cards.archiveRoster(f.bookKey,"B").chapters)
            assertEquals(2,catalog.booksWithData().size)
            assertEquals(before,dao.allIdentities().toSet())
            catalog.setCurrentBookKey(f.bookKey)
            assertEquals(f.sourceKey,catalog.selectedCinemaBook(list)?.sourceKey)
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun validNarrationIsReadableButMissingSpeechEvidenceCannotMasqueradeAsEmpty() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val text = "雨声渐远，天色初明。"
            f.response = { if (it.getString("model")=="stage1") """{"revisions":[],"newCards":[]}""" else f.defaultResponse(it) }
            val result = f.pipeline.ensureScript(f.input(0,text),front)
            assertTrue(result.toString(),result is ScriptOutcome.Ready)
            val book = f.bookKey
            val source = f.sourceKey
            val build = requireNotNull(f.room.chapters.build(book,source,0))
            assertEquals(mapOf(0 to 0),f.room.builds.lineCounts(book,source))
            assertTrue(f.room.builds.lineCounts(book,"foreign").isEmpty())
            f.room.chapters.verifyPublishedScript(build)
            val old = f.maintenance.snapshot(book)
            assertEquals(text,old.segments.single().text)
            assertTrue(old.directionLines.isEmpty())
            val zip = ByteArrayOutputStream()
            assertEquals(1,f.maintenance.exportBooksZip(listOf(book),zip))
            val preview = f.maintenance.previewBooksZip(zip.toByteArray().inputStream())
            val (ok,msg) = f.maintenance.confirmImportBooksZip(preview.token)
            assertTrue(msg,ok)
            old.ledger().requireMatches(f.maintenance.snapshot(book).ledger())
            f.db.chapterCardDao.deleteSlicesOfAnalysis(book,requireNotNull(build.analysisId))
            val error = runCatching { f.room.chapters.verifyPublishedScript(build) }.exceptionOrNull()
            val invalid = "本章剧本原片不完整，请重新分析"
            assertEquals(invalid,error?.message)
            assertEquals(invalid,runCatching { f.room.builds.segmentsOfChapter(book,source,0) }.exceptionOrNull()?.message)
            assertEquals(ScriptOutcome.Failed(invalid), f.pipeline.ensureScript(f.input(0,text),front))
            assertEquals(2,f.requests.size)
        }
    }

    @Test fun tenPublishedRostersAndSharedOpeningHaveIdenticalPortableLedgersInAFreshDatabase() = runBlocking {
        val bytes = ByteArrayOutputStream()
        lateinit var original: io.legado.app.data.repository.ExportBookV8
        CardFirstIntegrationFixture().use { f ->
            f.tenChapters()
            f.share(2)
            val id = f.room.cards.cards(f.bookKey).single().internalId
            io.legado.app.data.repository.RaCharacterRepository(f.room.cards).setDefaultVoice(id, "手选锁定", "voice-locked")
            f.room.cards.editAlias(f.bookKey, id, null, "砚先生")
            original = f.maintenance.snapshot(f.bookKey)
            val keys = listOf(f.bookKey)
            assertTrue(f.maintenance.estimateExportSizeBytes(keys, BookZipExportOptions()).core > 0)
            assertEquals(1, f.maintenance.exportBooksZip(keys, bytes))
            val ledger = bytes.manifest().ledger.single()
            assertEquals(11, ledger.chapters.size)
            assertEquals(6, ledger.chapters.count { it.script != null })
            original.ledger().requireMatches(ledger)
            original.ledger().requireMatches(f.maintenance.snapshot(f.bookKey).ledger())
        }
        CardFirstIntegrationFixture().use { fresh ->
            fresh.db.raBuildDao.deleteIdentity(fresh.book.bookUrl)
            assertTrue(fresh.db.characterCardDao.allCards(original.bookKey).isEmpty())
            val preview = fresh.maintenance.previewBooksZip(bytes.toByteArray().inputStream())
            val (ok, why) = fresh.maintenance.confirmImportBooksZip(preview.token)
            assertTrue(why, ok)
            val restored = fresh.maintenance.snapshot(original.bookKey)
            original.ledger().requireMatches(restored.ledger())
            restored.builds.filter { it.analysisId != null }.forEach {
                assertTrue(fresh.room.chapters.verifyPublishedScript(it).segments.isNotEmpty())
            }
            verifyReplay(fresh, restored)
            assertTrue(fresh.requests.isEmpty())
        }
    }

    @Test fun nonAdjacentLightDeleteUsesOnePreviewAndReportsPostCommitCleanupFailure() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            val m = f.maintenance
            for (index in 0..2) assertTrue(f.pipeline.ensureScript(f.input(index), front) is ScriptOutcome.Ready)
            val before = m.snapshot(book)
            val chapters = listOf(2, 0)
            val plan = m.previewChapters(book, f.sourceKey, chapters, null)
            assertEquals(listOf(0, 2), plan.exclusive)
            assertEquals(2, plan.affected)
            val dao = f.db.readAloudAudioDownloadDao
            for (n in 0..2) dao.upsert(io.legado.app.data.entities.ReadAloudAudioDownload(f.book.bookUrl, n, files = "test-$n"))
            val db = f.db.openHelper.writableDatabase
            db.execSQL("CREATE TRIGGER stop_cleanup BEFORE DELETE ON read_aloud_audio_downloads WHEN OLD.chapterIndex=2 BEGIN SELECT RAISE(ABORT,'cleanup'); END")
            val result = try { m.deleteChapters(book, f.sourceKey, chapters, preview = plan) }
                finally { db.execSQL("DROP TRIGGER stop_cleanup") }
            assertEquals("已删除 2 章，仍有资源待清理", result)
            val after = m.snapshot(book)
            after.checkRuntime()
            assertEquals(before.builds.single { it.chapterIndex == 1 }, after.builds.single { it.chapterIndex == 1 })
            assertEquals(before.segments.filter { it.chapterIndex == 1 }, after.segments)
            assertEquals(before.cardVersions.toSet(), after.cardVersions.toSet())
            for (ch in chapters) {
                val root = after.builds.single { it.chapterIndex == ch }
                assertEquals("CARDS_READY", root.state)
                assertNull(root.analysisId)
            }
            assertEquals(setOf(1,2), dao.getForBook(f.book.bookUrl).map { it.chapterIndex }.toSet())
            val generation = f.room.gate.generation()
            val replay = runCatching { m.deleteChapters(book, f.sourceKey, chapters, preview = plan) }.exceptionOrNull()
            assertEquals("章节已变化，请重新确认", replay?.message)
            assertEquals(generation, f.room.gate.generation())
            assertEquals("仅有名册或无有效剧本，未删除", m.deleteChapters(book, f.sourceKey, chapters))
            after.ledger().requireMatches(m.snapshot(book).ledger())
            assertEquals(1, m.exportBooksZip(listOf(book), ByteArrayOutputStream()))
        }
    }

    @Test fun mentionOnlyOriginAndSpeakingForkRemainSeparateThroughRemovalAndFreshImport() = runBlocking {
        val bytes = ByteArrayOutputStream()
        lateinit var image: io.legado.app.data.repository.ExportBookV8
        CardFirstIntegrationFixture().use { f ->
            val reply = JSONObject(f.newCardResponse())
            reply.getJSONArray("newCards").getJSONObject(0).getJSONArray("appearanceEv").getJSONObject(0)
                .put("kind", "提及").put("reason", "门外人提起了林砚")
            f.response = { req ->
                if (req.getString("model") == "stage1") reply.toString() else {
                    val total = f.user(req).getInt("sliceCount")
                    JSONObject().put("lines", JSONObject().apply {
                        for (n in 1..total) put(n.toString(), JSONArray().put("旁白"))
                    }).toString()
                }
            }
            assertTrue(f.pipeline.ensureScript(f.input(), front) is ScriptOutcome.Ready)
            val b = f.share(0)
            val before = f.maintenance.snapshot(f.bookKey)
            val original = before.analyses.single()
            assertTrue(before.segments.all { it.characterId == null })
            assertEquals("提及", requireNotNull(f.room.cards.decode(before.cardVersions.single().cardDocumentJson)).chapterPresence.single().kind)
            f.response = f::defaultResponse
            f.requests.clear()
            assertTrue(f.pipeline.ensureScript(b.copy(rebuildScript = true), front) is ScriptOutcome.Ready)
            assertEquals(listOf("stage3"), f.requests.map { it.getString("model") })
            val forked = f.maintenance.snapshot(f.bookKey)
            val fork = forked.builds.single { it.sourceKey == b.sourceKey }
            assertEquals(original.cardBuildId, fork.cardBuildId)
            assertNotEquals(original.id, fork.analysisId)
            assertEquals(original, forked.analyses.single { it.id == original.id })
            assertEquals(before.cardVersions, forked.cardVersions)
            assertEquals(before.segments, forked.segments.filter { it.analysisId == original.id })
            assertEquals(setOf(before.cards.single().internalId), forked.segments.filter { it.analysisId == fork.analysisId }.map { it.characterId }.toSet())
            f.maintenance.deleteChapters(f.bookKey, f.sourceKey, listOf(0))
            image = f.maintenance.snapshot(f.bookKey)
            assertEquals(fork, image.builds.single { it.sourceKey == b.sourceKey })
            assertEquals(before.cardVersions, image.cardVersions)
            assertEquals(fork.analysisId, image.analyses.single().id)
            assertEquals(1, f.maintenance.exportBooksZip(listOf(f.bookKey), bytes))
        }
        CardFirstIntegrationFixture().use { f ->
            f.db.raBuildDao.deleteIdentity(f.book.bookUrl)
            val preview = f.maintenance.previewBooksZip(bytes.toByteArray().inputStream())
            val (ok, why) = f.maintenance.confirmImportBooksZip(preview.token)
            assertTrue(why, ok)
            val restored = f.maintenance.snapshot(image.bookKey)
            image.ledger().requireMatches(restored.ledger())
            verifyReplay(f, restored)
            assertTrue(f.requests.isEmpty())
        }
    }
}
