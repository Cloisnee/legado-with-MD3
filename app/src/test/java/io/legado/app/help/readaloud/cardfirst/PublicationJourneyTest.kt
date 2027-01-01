package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.help.readaloud.analysis.AiPriority
import io.legado.app.support.CardFirstIntegrationFixture
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PublicationJourneyTest {
    private val front = AiPriority.P0_CURRENT
    private val back = AiPriority.P3_BACKGROUND
    private val b = "https://alternate.test/source"
    private val url = "https://alternate.test/book"
    private val data get() = JSONObject(requireNotNull(javaClass.getResourceAsStream("/task25/disguise.json"))
        .bufferedReader().use { it.readText() })
    private val audio get() = requireNotNull(javaClass.getResourceAsStream("/r3/quiet.mp3")).use { it.readBytes() }

    private fun CardFirstIntegrationFixture.other() = input(1).copy(bookUrl=url,sourceKey=b)
    private fun CardFirstIntegrationFixture.modelsSince(n: Int) = requests.drop(n).map { it.getString("model") }
    private fun CardFirstIntegrationFixture.reply(s1: String) {
        response = { req -> when (req.getString("model")) {
            "stage1" -> s1
            "stage2" -> {
                val groups = user(req).getJSONArray("groups")
                JSONObject().put("results",JSONArray(List(groups.length()) { i ->
                    JSONObject().put("tempId",groups.getJSONObject(i).getString("tempId")).put("decision","A")
                        .put("targetId",JSONObject.NULL).put("reason","本章有独立活动，不是候选旧人")
                })).toString()
            }
            else -> defaultResponse(req)
        } }
    }
    private fun revision(reason: String) = """{"revisions":[{"id":"正式编号_2","appearanceEv":[{"kind":"出场","slices":[1],"reason":"$reason"}]}],"newCards":[]}"""
    private suspend fun CardFirstIntegrationFixture.scene() = maintenance.snapshot(bookKey).also { it.checkRuntime() }
    private suspend fun CardFirstIntegrationFixture.reveal() {
        val sample = data
        val lines = sample.getJSONArray("chapter")
        val body = List(lines.length()) { CanonicalSpeechParagraph(it,lines.getString(it),it*80) }
        val chapter = input(4).copy(paragraphs=body,contentHash=SpeechIdentity.chapterContentHash(body))
        reply(sample.getJSONArray("cases").getJSONObject(0).getJSONObject("s1").toString())
        val n = requests.size
        val outcome = pipeline.ensureCards(chapter,back)
        assertTrue(outcome.toString(),outcome is CardsOutcome.Ready)
        assertTrue(modelsSince(n) in listOf(listOf("stage1"),listOf("stage1","stage2")))
        val state = scene()
        val pair = state.cards.filter { it.displayName in setOf("李四","李四(伪装张三)") }
        assertEquals(2,pair.size)
        val link = state.cardLinks.single()
        assertEquals(pair.map { it.internalId }.toSet(),setOf(link.lowCardId,link.highCardId))
        val views = state.cardVersions.filter { it.chapterIndex == 4 }.associate { it.displayName to
            requireNotNull(room.cards.decode(it.cardDocumentJson)).chapterPresence.single().kind }
        assertEquals(mapOf("李四" to "出场","李四(伪装张三)" to "提及"),views)
    }

    @Test fun manualCastOnSharedBatchNeverBecomesAnotherSourcesHistory() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            f.reply(f.newCardResponse("云舟"))
            assertTrue(f.pipeline.ensureScript(f.input(0,"云舟轻声道：“走吧。”"),front) is ScriptOutcome.Ready)
            val first = f.scene().cards.single()
            f.reply(f.newCardResponse("林砚"))
            assertTrue(f.pipeline.ensureScript(f.input(1),front) is ScriptOutcome.Ready)
            f.identities.onSourceChanged(f.book.bookUrl,url,b)
            assertTrue(f.pipeline.ensureScript(f.other(),front) is ScriptOutcome.Ready)
            val before = f.scene()
            val shared = before.builds.filter { it.chapterIndex == 1 }
            assertEquals(2,shared.size)
            assertEquals(1,shared.map { it.cardBuildId }.distinct().size)
            val segment = before.segments.first { it.chapterIndex == 1 }
            f.room.chapters.assign(book,1,listOf(segment.id),first.internalId,first.displayName,b)
            val after = f.scene()
            assertEquals(segment,after.segments.single { it.id == segment.id })
            val attached = after.cardVersions.single { it.chapterIndex == 1 && it.internalCardId == first.internalId }
            val doc = requireNotNull(f.room.cards.decode(attached.cardDocumentJson))
            assertTrue(doc.base.name.refs.isEmpty() && doc.summary.text.isEmpty() && doc.chapterPresence.isEmpty())
            suspend fun actor(source: String) = f.room.cards.historyCorpus(book,2,source).single { it.internalId == first.internalId }
            assertEquals(0,actor(f.sourceKey).lastAppearanceChapter)
            assertEquals(requireNotNull(f.room.cards.decode(first.cardDocumentJson)).summary,actor(f.sourceKey).document.summary)
            assertEquals(1,actor(b).lastAppearanceChapter)
            assertEquals("",actor(b).document.summary.text)
            f.maintenance.deleteChapters(book,b,listOf(1))
            assertEquals(-1,actor(b).lastAppearanceChapter)
            assertEquals(0,actor(f.sourceKey).lastAppearanceChapter)
            assertEquals(segment,f.scene().segments.single { it.id == segment.id })
            assertEquals(1,f.maintenance.exportBooksZip(listOf(book),ByteArrayOutputStream()))
        }
    }

    @Test fun earlierManualCastingCannotPublishFutureEvidenceOrBlockTailRollback() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            assertTrue(f.pipeline.ensureScript(f.input(0), front) is ScriptOutcome.Ready)
            f.reply(f.newCardResponse("云舟"))
            assertTrue(f.pipeline.ensureScript(f.input(2), front) is ScriptOutcome.Ready)
            val initial = f.scene()
            val later = initial.cards.single { it.displayName == "云舟" }
            val line = initial.segments.first { it.chapterIndex == 0 }
            val actual = requireNotNull(f.room.cards.decode(later.cardDocumentJson))
            assertTrue(actual.base.name.refs.any { it.chapterIndex == 2 })
            f.room.chapters.assign(book, 0, listOf(line.id), later.internalId, later.displayName, f.sourceKey)
            val mixed = f.scene()
            val early = mixed.cardVersions.single { it.chapterIndex == 0 && it.internalCardId == later.internalId }
            val cut = requireNotNull(f.room.cards.decode(early.cardDocumentJson))
            assertTrue(cut.base.name.refs.isEmpty() && cut.chapterPresence.isEmpty() && cut.events.isEmpty())
            assertTrue(cut.summary.text.isEmpty() && cut.firstAppearanceIndex == null)
            val label = mixed.originals.single { it.cardBuildId == early.cardBuildId }.label
            assertEquals(actual.withWitness(0, label, "S3"), f.room.cards.decode(mixed.cards.single { it.internalId == later.internalId }.cardDocumentJson))
            assertEquals(0,f.room.cards.historyCorpus(book,1,f.sourceKey).single { it.internalId == later.internalId }.lastAppearanceChapter)
            f.maintenance.deleteChapters(book, f.sourceKey, listOf(2), rollbackFrom = 2)
            val after = f.scene()
            assertEquals(later.internalId, after.segments.single { it.id == line.id }.characterId)
            val kept = after.cards.single { it.internalId == later.internalId }
            assertEquals(0, kept.currentChapter)
            assertEquals(0, kept.firstAppearanceIndex)
            assertEquals(label, kept.firstAppearanceLabel)
            assertTrue(requireNotNull(f.room.cards.decode(kept.cardDocumentJson)).base.name.refs.isEmpty())
            assertEquals(1, f.maintenance.exportBooksZip(listOf(book), ByteArrayOutputStream()))
        }
    }

    @Test fun wholeBaseEditsValidateOnceAndRejectStaleRoleAndWordReceipts() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val key = f.bookKey
            assertTrue(f.pipeline.ensureScript(f.input(), front) is ScriptOutcome.Ready)
            val original = f.scene().cards.single()
            val id = original.internalId
            val edits = RoleEdits(f.room.cards, f.planA, f.wordLibrary, ReadAloudVoicePoolRepository(f.app), f.room.gate)
            fun form(card: io.legado.app.data.entities.readaloud.RaCardEntity): BaseEdit {
                val base = requireNotNull(f.room.cards.decode(card.cardDocumentJson)).base
                return BaseEdit(card.cardRevision, base, emptySet(), mapOf("name" to "鸣潮客", "roleType" to "特殊",
                    "age" to "老年", "gender" to "女", "bodyForm" to "非人形"), setOf("name", "bodyForm"))
            }
            val draft = form(original)
            val bad = draft.copy(values = draft.values + ("gender" to "其他"))
            assertTrue(runCatching { edits.preview(key,id,"特殊",false,"鸣潮客",edit=bad) }.isFailure)
            assertTrue(runCatching { f.room.cards.updateBase(key,id,gender="其他") }.isFailure)
            assertTrue(runCatching { f.room.cards.createCard(key,"不可写入","特殊","其他","青年",0,emptyList()) }.isFailure)
            val stale = edits.preview(key,id,"特殊",false,"鸣潮客",edit=draft)
            assertEquals(original, f.scene().cards.single())
            f.room.cards.editAlias(key,id,null,"晚潮")
            val changed = f.scene().cards.single()
            assertTrue(runCatching { edits.apply(stale,setOf(id),emptySet()) }.isFailure)
            assertEquals(changed, f.scene().cards.single())
            assertNull(f.wordLibrary.snapshot().exact("鸣潮客"))
            val valid = edits.preview(key,id,"特殊",false,"鸣潮客",edit=form(changed))
            assertEquals(1, edits.apply(valid,setOf(id),emptySet()))
            val saved = f.scene().cards.single()
            val doc = requireNotNull(f.room.cards.decode(saved.cardDocumentJson))
            assertEquals(listOf("鸣潮客","特殊","女","老年","非人形"),
                listOf(saved.displayName,saved.roleType,saved.gender,saved.ageBand,doc.base.bodyForm.value))
            assertTrue(doc.base.aliases.any { it.value == "晚潮" })
            assertEquals(setOf("name","bodyForm"),f.planA.overrides(key,id).filter { it.fieldKey in BaseEdit.keys && it.locked }.map { it.fieldKey }.toSet())
            assertEquals("special", f.wordLibrary.snapshot().exact("鸣潮客"))
            assertTrue(runCatching { edits.apply(valid,setOf(id),emptySet()) }.isFailure)
            assertEquals(saved, f.scene().cards.single())
        }
    }

    @Test fun editedLaterChapterAndRetiredWitnessDoNotBlockExportOrRemoval() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val key = f.bookKey
            suspend fun publish(ch: Int, name: String, again: Boolean = false) {
                f.reply(f.newCardResponse(name))
                val outcome = f.pipeline.ensureScript(f.input(ch).copy(rebuildCards = again, rebuildScript = again), front)
                assertTrue(outcome.toString(), outcome is ScriptOutcome.Ready)
            }
            publish(0, "林砚")
            publish(1, "江栖")
            publish(2, "云舟")
            val first = f.scene().cards.single { it.displayName == "林砚" }
            val second = f.scene().cards.single { it.displayName == "江栖" }
            val third = f.scene().cards.single { it.displayName == "云舟" }
            f.room.cards.updateDisplayName(key, third.internalId, "云舟先生")
            val line = f.scene().segments.first { it.chapterIndex == 2 }
            f.room.chapters.assign(key, 2, listOf(line.id), first.internalId, first.displayName, f.sourceKey)
            assertEquals(first.internalId, f.scene().segments.first { it.id == line.id }.characterId)
            publish(1, "未来新人", true)
            val result = f.scene()
            assertEquals("云舟先生", result.cards.single { it.internalId == third.internalId }.displayName)
            assertTrue(result.cardVersions.single { it.internalCardId == second.internalId }.let { !it.isCurrent })
            assertEquals(0, result.cards.single { it.internalId == second.internalId }.appearanceCount)
            assertTrue(requireNotNull(f.room.cards.decode(result.cards.single { it.internalId == second.internalId }.cardDocumentJson)).chapterPresence.isEmpty())
            val original = result.cardVersions.first { it.internalCardId == first.internalId && it.chapterIndex == 0 }
            val other = result.cardVersions.first { it.internalCardId == third.internalId }
            val forged = requireNotNull(f.room.cards.decode(original.cardDocumentJson)).copy(
                chapterPresence = requireNotNull(f.room.cards.decode(other.cardDocumentJson)).chapterPresence)
            assertNotNull(result.copy(cards = result.cards.map { if (it.internalId == first.internalId)
                it.copy(cardDocumentJson = f.room.cards.encode(forged)) else it }).validateForImport())
            val out = ByteArrayOutputStream()
            assertEquals(1, f.maintenance.exportBooksZip(listOf(key), out))
            f.maintenance.deleteChapters(key, f.sourceKey, listOf(0))
            assertEquals("CARDS_READY", f.scene().builds.single { it.chapterIndex == 0 }.state)
            f.maintenance.confirmDelete(f.maintenance.previewDelete(key, listOf(second.internalId)))
            assertFalse(f.scene().cards.any { it.internalId == second.internalId })
            f.maintenance.deleteChapters(key, f.sourceKey, listOf(2), rollbackFrom = 2)
            assertTrue(f.scene().builds.all { it.chapterIndex < 2 })
        }
    }

    /** G14/G50: two genuine database closes. No reconstructed rows, no reset between operations. */
    @Test fun interruptedPublicationThroughSharedSourceAndPortablePlayback() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val name = "journey-${UUID.randomUUID()}.db"
        val base = TtsDirProvider.baseDir(app)
        val words = File(base,"data/${WordLibraryRepository.BARE_WORDS_FILE}")
        val saved = words.takeIf(File::isFile)?.readBytes()
        lateinit var before: ExportBookV8
        lateinit var second: ExportBookV8
        lateinit var cache: File
        lateinit var oldVoice: String
        lateinit var id: String
        var folder: File? = null
        try {
            CardFirstIntegrationFixture(fileName=name).use { f ->
                val book = f.bookKey
                folder = File(base,"data/audio/$book")
                f.reply(f.newCardResponse("张三"))
                assertTrue(f.pipeline.ensureScript(f.input(0,"张三随车队抵达北门。“在这里等我。”"),front) is ScriptOutcome.Ready)
                oldVoice = f.room.cards.cards(book).single().internalId
                RaCharacterRepository(f.room.cards).setDefaultVoice(oldVoice,"已锁定的原声A","voice-A")
                f.reply(f.newCardResponse())
                assertTrue(f.pipeline.ensureScript(f.input(1),front) is ScriptOutcome.Ready)
                id = f.room.cards.cards(book).single { it.displayName == "林砚" }.internalId
                f.identities.onSourceChanged(f.book.bookUrl,url,b)
                val requests = f.requests.size
                assertTrue(f.pipeline.ensureScript(f.other(),front) is ScriptOutcome.Ready)
                assertEquals(requests,f.requests.size)
                f.room.cards.editAlias(book,id,null,"阿砚")
                f.reply(revision("林砚本章在门口说话"))
                assertTrue(f.pipeline.ensureScript(f.input(2),front) is ScriptOutcome.Ready)
                assertTrue(f.pipeline.ensureCards(f.input(3),back) is CardsOutcome.Ready)
                cache = File(folder,"3/0001_older.mp3").apply { parentFile!!.mkdirs(); writeBytes(audio) }
                before = f.scene()
                assertEquals(1,before.builds.filter { it.chapterIndex == 1 }.map { it.analysisId }.distinct().size)
                val n = f.requests.size
                f.status = { if (it.getString("model") == "stage3") 401 else 200 }
                val outcome = f.pipeline.ensureScript(f.input(2).copy(rebuildCards=true,rebuildScript=true),front)
                assertTrue(outcome.toString(),outcome is ScriptOutcome.WaitingForModel)
                assertEquals(listOf("stage1","stage3"),f.modelsSince(n))
                before.ledger().requireMatches(f.scene().ledger())
                assertArrayEquals(audio,cache.readBytes())
            }
            CardFirstIntegrationFixture(fileName=name).use { f ->
                val book = f.bookKey
                assertEquals(before.bookKey,book)
                before.ledger().requireMatches(f.scene().ledger())
                verifyReplay(f,before)
                assertTrue(f.requests.isEmpty())
                f.reply(revision("林砚向屋里的人开口问好"))
                val result = f.pipeline.ensureScript(f.input(2).copy(rebuildCards=true,rebuildScript=true),front)
                assertTrue(result.toString(),result is ScriptOutcome.Ready)
                assertEquals(listOf("stage1","stage3"),f.modelsSince(0))
                val current = f.scene()
                val root = current.builds.single { it.chapterIndex == 2 }
                val old = before.builds.single { it.chapterIndex == 2 }
                assertNotEquals(root.cardBuildId,old.cardBuildId); assertNotEquals(root.analysisId,old.analysisId)
                assertEquals("SCRIPT_READY",root.state)
                val later = current.builds.single { it.chapterIndex == 3 }
                assertEquals("CARDS_READY",later.state)
                assertEquals(id,JSONArray(later.reviewReasons).getJSONObject(0).getString("id"))
                assertEquals(before.builds.single { it.chapterIndex == 3 }.cardBuildId,later.cardBuildId)
                val visitor = f.room.cards.createCard(book,"访灯人","核心","男","青年",2,emptyList())
                val edits = RoleEdits(f.room.cards,f.planA,f.wordLibrary,ReadAloudVoicePoolRepository(f.app),f.room.gate)
                val preview = edits.preview(book,visitor.internalId,"路人",false,"访灯人")
                assertEquals(1,edits.apply(preview,setOf(visitor.internalId),emptySet()))
                assertEquals("访灯人",f.room.cards.card(visitor.internalId)?.displayName)
                f.reveal()
                second = f.scene()
                val sql = f.db.openHelper.writableDatabase
                sql.execSQL("CREATE TRIGGER interrupt_remove BEFORE INSERT ON ra_identity_event WHEN NEW.op='ASSET_COMMIT' BEGIN SELECT RAISE(ABORT,'rollback_after_move'); END")
                val fault = runCatching { f.maintenance.deleteChapters(book,f.sourceKey,listOf(2)) }.exceptionOrNull()
                assertTrue(fault.toString(),fault?.message.orEmpty().contains("rollback_after_move"))
                sql.execSQL("DROP TRIGGER interrupt_remove")
                second.ledger().requireMatches(f.scene().ledger())
                assertArrayEquals(audio,cache.readBytes())
            }
            CardFirstIntegrationFixture(fileName=name).use { f ->
                val book = f.bookKey
                second.ledger().requireMatches(f.scene().ledger())
                assertEquals("bare",f.wordLibrary.snapshot().exact("访灯人"))
                val shared = second.builds.single { it.chapterIndex==1 && it.sourceKey==b }
                val outcome = f.pipeline.ensureScript(f.other().copy(rebuildScript=true),front)
                assertTrue(outcome.toString(),outcome is ScriptOutcome.Ready)
                assertEquals(listOf("stage3"),f.modelsSince(0))
                val after = f.scene()
                val fork = after.builds.single { it.chapterIndex==1 && it.sourceKey==b }
                assertEquals(shared.cardBuildId,fork.cardBuildId); assertNotEquals(shared.analysisId,fork.analysisId)
                assertEquals(shared.analysisId,after.builds.single { it.chapterIndex==1 && it.sourceKey==f.sourceKey }.analysisId)
                assertEquals(before.cardVersions.filter { it.internalCardId==oldVoice },after.cardVersions.filter { it.internalCardId==oldVoice })
                assertEquals(before.cardChanges.filter { it.internalCardId==oldVoice },after.cardChanges.filter { it.internalCardId==oldVoice })
                assertEquals(before.segments.filter { it.characterId==oldVoice },after.segments.filter { it.characterId==oldVoice })
                assertEquals(before.cardVoices.single { it.internalCardId==oldVoice },after.cardVoices.single { it.internalCardId==oldVoice })
                assertEquals(1,after.cardLinks.size)
                val options = BookZipExportOptions(includeChapterAudio=true)
                val size = f.maintenance.estimateExportSizeBytes(listOf(book),options)
                assertTrue(size.core > 0); assertEquals(audio.size.toLong(),size.chapterAudio)
                val out = ByteArrayOutputStream()
                assertEquals(1,f.maintenance.exportBooksZip(listOf(book),out,options))
                after.ledger().requireMatches(f.scene().ledger())
                val preview = f.maintenance.previewBooksZip(out.toByteArray().inputStream())
                val imported = f.maintenance.confirmImportBooksZip(preview.token)
                assertTrue(imported.second,imported.first)
                val restored = f.scene()
                after.ledger().requireMatches(restored.ledger())
                assertArrayEquals(audio,cache.readBytes())
                verifyReplay(f,restored)
                assertEquals(listOf("stage3"),f.modelsSince(0))
                f.maintenance.deleteChapters(book,f.sourceKey,listOf(2))
                val pruned = f.scene()
                assertEquals("CARDS_READY",pruned.builds.single { it.chapterIndex == 2 }.state)
                assertEquals(fork,pruned.builds.single { it.sourceKey == b })
                assertFalse(cache.exists())
            }
        } finally {
            app.deleteDatabase(name)
            if (saved == null) words.delete() else words.writeBytes(saved)
            folder?.deleteRecursively()
        }
    }
}
