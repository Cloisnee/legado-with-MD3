package io.legado.app.help.readaloud.cardfirst

import android.app.Application
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.repository.*
import io.legado.app.data.repository.WordLibraryRepository.Companion.BARE_WORDS_FILE
import io.legado.app.data.repository.WordLibraryRepository.Companion.SPECIAL_WORDS_FILE
import io.legado.app.support.CardFirstIntegrationFixture
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class RoleEditRoomTest {
    private fun CardFirstIntegrationFixture.edits() = RoleEdits(room.cards,planA,wordLibrary,ReadAloudVoicePoolRepository(app),room.gate)
    private fun CardFirstIntegrationFixture.file(name: String) = File(base,"data/$name").also { it.parentFile?.mkdirs() }

    @Test fun simultaneousWritersAndDamagedOverlaysNeverOverwriteOlderWords() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val file = f.file(BARE_WORDS_FILE)
            val other = f.file(SPECIAL_WORDS_FILE)
            val repo = f.wordLibrary
            file.writeText("\uFEFF[\"巡道甲【第2章】\"]")
            val stamp = file.lastModified()
            val before = repo.snapshot()
            assertEquals("bare",before.exact("巡道甲"))
            file.writeText("\uFEFF[\"巡道乙【第2章】\"]")
            assertTrue(file.setLastModified(stamp))
            val after = repo.snapshot()
            assertNotEquals(before.revision,after.revision)
            assertEquals("bare",after.exact("巡道乙"))
            other.writeText("[\"巡道乙\"]")
            val conflict = repo.snapshot()
            assertEquals("conflict",conflict.exact("巡道乙"))
            assertEquals("核心",conflict.decide("巡道乙","核心").type)
            assertEquals("两份外挂词库归属冲突，请先确认",runCatching { repo.append(BARE_WORDS_FILE,listOf("巡道乙")) }.exceptionOrNull()?.message)
            assertTrue(other.delete())
            val counts = (1..16).map { i -> async(Dispatchers.IO) { repo.append(BARE_WORDS_FILE,listOf("星港站务${i%8}")) } }.awaitAll()
            assertEquals(8,counts.sum())
            val result = repo.snapshot()
            for (i in 0..7) assertEquals("bare",result.exact("星港站务$i"))
            assertFalse(file.readText().contains("【"))
            for (bad in listOf("", "[\"坏词\"", "{}", "[false]", "[null]").map { it.encodeToByteArray() } + listOf(byteArrayOf(0xc0.toByte()))) {
                file.writeBytes(bad)
                val error = runCatching { repo.append(BARE_WORDS_FILE,listOf("新词")) }.exceptionOrNull()
                assertTrue(error is IllegalArgumentException && error.message.orEmpty().contains(BARE_WORDS_FILE))
                assertArrayEquals(bad,file.readBytes())
            }
        }
    }

    @Test fun wordPreviewIsBookScopedVersionedAndRollsBackWithReceipt() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val cards = f.room.cards
            val book = f.bookKey
            val file = f.file(BARE_WORDS_FILE)
            file.writeText("[\"旧星港词\"]")
            val old = file.readBytes()
            val word = "巡星人"
            suspend fun create(name: String) = cards.createCard(book,name,"核心","男","青年",0,emptyList())
            val primary = create(word)
            val other = create("${word}A")
            val protected = create("${word}B")
            val remote = cards.createCard("other",word,"核心","男","青年",0,emptyList())
            val alias = cards.createCard(book,"江颜","核心","女","青年",0,listOf(word,"阿颜"))
            f.planA.setOverride(book,protected.internalId,"roleType","核心",false,false)
            val edits = f.edits()
            val plan = edits.preview(book,primary.internalId,"路人",false,"$word【第9章】")
            assertEquals(word,plan.word)
            assertEquals(setOf(primary,other,protected,alias),plan.rows.map { it.card }.toSet())
            assertEquals(listOf(word),plan.rows.single { !it.nameMatch }.hidden)
            assertNotNull(plan.rows.single { it.card == protected }.conflict)
            assertArrayEquals(old,file.readBytes())
            assertEquals(primary,cards.card(primary.internalId))
            val chosen = setOf(primary.internalId,alias.internalId)
            assertEquals("请先解决人工覆盖冲突",runCatching { edits.apply(plan,chosen + protected.internalId,emptySet()) }.exceptionOrNull()?.message)
            for (point in listOf("staged","replaced","transaction")) {
                f.wordLibrary.onPhase = { if (it == point) throw IOException("注入：$point") }
                assertEquals("注入：$point",runCatching { edits.apply(plan,chosen,emptySet()) }.exceptionOrNull()?.message)
                assertNull(WordLibraryRepository(f.app,f.db).snapshot().exact(word))
                assertArrayEquals(old,file.readBytes())
                assertEquals(primary,cards.card(primary.internalId)); assertEquals(alias,cards.card(alias.internalId))
                assertFalse(File(f.app.filesDir,"role-words.pending").exists())
            }
            f.wordLibrary.onPhase = null
            assertEquals(1,edits.apply(plan,chosen,emptySet()))
            assertEquals("路人",cards.card(primary.internalId)?.roleType)
            assertEquals("核心",cards.card(alias.internalId)?.roleType)
            assertEquals("[\"阿颜\"]",cards.card(alias.internalId)?.aliasesJson)
            assertEquals(other,cards.card(other.internalId)); assertEquals(remote,cards.card(remote.internalId))
            assertEquals(protected,cards.card(protected.internalId))
            assertFalse(file.readText().contains("【"))
            assertEquals("路人",f.wordLibrary.snapshot().decide("${word}A","核心").type)
            assertEquals(0,f.wordLibrary.append(BARE_WORDS_FILE,listOf(word)))
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun formOnlyEditChecksWordRevisionAndRollsBackItsLockWithTheHead() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val cards = f.room.cards
            val book = f.bookKey
            val card = cards.createCard(book, "林砚", "核心", "男", "青年", 0, listOf("阿砚"))
            val id = card.internalId
            val base = requireNotNull(cards.document(card)).base
            val draft = BaseEdit(card.cardRevision, base, emptySet(),
                BaseEdit.valuesOf(base) + ("bodyForm" to "非人形"), setOf("bodyForm"))
            val edits = f.edits()
            suspend fun preview() = edits.preview(book, id, "核心", false, edit = draft)
            val stale = preview()
            assertEquals(1, f.wordLibrary.append(BARE_WORDS_FILE, listOf("星港路引官")))
            val file = f.file(BARE_WORDS_FILE)
            val bytes = file.readBytes()
            assertEquals("档案、词库或音色池已变化，请重新预览", runCatching {
                edits.apply(stale, setOf(id), emptySet())
            }.exceptionOrNull()?.message)
            val plan = preview()
            assertNull(plan.word)
            assertEquals(setOf("bodyForm"), draft.changed)
            val sql = f.db.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER fail_form_write BEFORE UPDATE ON ra_card BEGIN SELECT RAISE(ABORT,'fail_form_write'); END")
            try {
                val failure = runCatching { edits.apply(plan, setOf(id), emptySet()) }.exceptionOrNull()
                assertTrue(failure?.message.orEmpty().contains("fail_form_write"))
            } finally { sql.execSQL("DROP TRIGGER fail_form_write") }
            assertEquals(card, cards.card(id))
            assertTrue(f.planA.overrides(book, id).isEmpty())
            assertEquals(0, edits.apply(plan, setOf(id), emptySet()))
            val saved = requireNotNull(cards.card(id))
            assertEquals(card.cardRevision + 1, saved.cardRevision)
            assertEquals(base.copy(bodyForm = base.bodyForm.copy(value = "非人形", reason = "用户手动修改")),
                requireNotNull(cards.document(saved)).base)
            val field = f.planA.overrides(book, id).single()
            assertEquals("bodyForm", field.fieldKey)
            assertEquals("非人形", field.value)
            assertTrue(field.locked && !field.deleted)
            assertArrayEquals(bytes, file.readBytes())
            assertEquals(plan.revision, f.wordLibrary.snapshot().revision)
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun typeChangeNeverWritesWordsOrReassignsProtectedVoices() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val cards = f.room.cards
            val edits = f.edits()
            val book = f.bookKey
            val revision = f.wordLibrary.snapshot().revision
            for (kind in listOf("user","locked","design_local","design_cloud","auto","absent")) {
                val card = cards.createCard(book,"邱月$kind","核心","女","青年",0,emptyList())
                val id = card.internalId
                val old = RaCardVoiceEntity(id,book,voiceTag="女青年03",voiceEntryId="entry",voiceRevision=13,
                    source=if (kind == "user") "user" else "auto", locked=kind=="locked",
                    voiceMode=if (kind.startsWith("design")) kind else "pool",
                    localRefPath=if (kind=="design_local") "ref/voice.mp3" else "",cloudVoiceId=if(kind=="design_cloud") "slot" else "")
                if (kind != "absent") cards.bindVoice(old)
                val plan = edits.preview(book,id,"特殊",false)
                assertEquals(kind == "auto",plan.current.canRedraw)
                assertEquals(card,cards.card(id))
                assertEquals(0,edits.apply(plan,setOf(id),emptySet()))
                assertEquals("特殊",f.planA.override(book,id,"roleType")?.value)
                assertEquals("特殊",cards.card(id)?.roleType)
                assertEquals(revision,f.wordLibrary.snapshot().revision)
                val voice = cards.voice(id)
                when(kind) {
                    "absent" -> assertNull(voice)
                    "auto" -> assertEquals(old.copy(source="user-keep",updatedAt=requireNotNull(voice).updatedAt),voice)
                    else -> assertEquals(old,voice)
                }
                assertEquals("档案、词库或音色池已变化，请重新预览", runCatching { edits.apply(plan,setOf(id),emptySet()) }.exceptionOrNull()?.message)
            }
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun numberedWordOnlyUpdatesTheSelectedHeadAndFutureCardsWithoutReinsertingAnything() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            val cards = f.room.cards
            val edits = f.edits()
            val name = "引星使B"
            suspend fun create(key: String = book, manual: Boolean = false) =
                cards.createCard(key,"$name【第5章】","核心","男","青年",9,emptyList(),manualType=manual)
            val first = create()
            val untouched = create()
            val remote = create("remote")
            val id = first.internalId
            assertEquals(name,first.displayName)
            assertNull(first.firstAppearanceIndex)
            val plan = edits.preview(book,id,"路人",false,"$name【第5章】")
            assertEquals(name,plan.word)
            assertEquals(setOf(id,untouched.internalId),plan.rows.map { it.id }.toSet())
            val sql = f.db.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER forbid_reinsert BEFORE INSERT ON ra_card BEGIN SELECT RAISE(ABORT,'head_must_update'); END")
            try {
                assertEquals(1,edits.apply(plan,setOf(id),emptySet()))
                assertEquals("路人",cards.card(id)?.roleType)
                assertEquals(name,cards.card(id)?.displayName)
                val revision = f.wordLibrary.snapshot().revision
                for (role in listOf("核心","特殊","路人")) {
                    assertEquals(0,edits.apply(edits.preview(book,id,role,false),setOf(id),emptySet()))
                    val saved = requireNotNull(cards.card(id))
                    assertEquals(role,saved.roleType)
                    assertEquals(name,saved.displayName)
                    assertEquals(first.cardNumber,saved.cardNumber)
                    assertEquals(revision,f.wordLibrary.snapshot().revision)
                }
            } finally { sql.execSQL("DROP TRIGGER forbid_reinsert") }
            assertEquals(untouched,cards.card(untouched.internalId))
            assertEquals(remote,cards.card(remote.internalId))
            assertEquals("路人",create().roleType)
            assertEquals("核心",create(manual=true).roleType)
            assertEquals("核心",f.wordLibrary.snapshot().decide("引星使A","核心").type)
            assertEquals("核心",f.wordLibrary.snapshot().decide("引星使","核心").type)
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun protectedCurrentCardCanStoreOnlyTheWordAndCannotBeSilentlyRewritten() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val cards = f.room.cards
            val word = "守辰者甲"
            val book = f.bookKey
            val actor = cards.createCard(book, word, "核心", "女", "青年", 0, emptyList(), manualType = true)
            val previous = f.maintenance.snapshot(book)
            val id = actor.internalId
            val edits = f.edits()
            val plan = edits.preview(book,id,"特殊",false,word)
            assertEquals("人工类型已保护，请先单独修改",plan.current.conflict)
            assertEquals("请先解决人工覆盖冲突",runCatching { edits.apply(plan,setOf(id),emptySet()) }.exceptionOrNull()?.message)
            assertNull(f.wordLibrary.snapshot().decide(word,"核心").hit)
            assertEquals(1,edits.apply(plan,emptySet(),emptySet()))
            previous.ledger().requireMatches(f.maintenance.snapshot(book).ledger())
            assertEquals("特殊",cards.createCard(book,word,"核心","女","青年",1,emptyList()).roleType)
            assertEquals(actor,cards.card(id))
            val typeOnly = edits.preview(book,id,"路人",false)
            assertEquals("请先解决人工覆盖冲突",runCatching { edits.apply(typeOnly,emptySet(),emptySet()) }.exceptionOrNull()?.message)
        }
    }

    @Test fun sameMediaSpellingKeepsModelTypeAndS2SeesClassificationBeforeNamedSurvivorIsRechecked() = runBlocking {
        val front = io.legado.app.help.readaloud.analysis.AiPriority.P0_CURRENT
        for (model in listOf("路人", "特殊", "核心")) CardFirstIntegrationFixture().use { f ->
            val names = listOf("员工", "顾客A", "星网AI", "车站广播", "撒因", "江颜")
            val items = org.json.JSONArray(names.mapIndexed { index, name ->
                val card = org.json.JSONObject(f.newCardResponse(name)).getJSONArray("newCards").getJSONObject(0)
                val base = card.getJSONObject("base")
                val type = when (name) { "车站广播" -> model; "撒因" -> "特殊"; else -> "核心" }
                base.getJSONObject("roleType").put("value", type)
                base.put("alias", org.json.JSONObject(base.getJSONObject("name").toString()).put("value", "殿下"))
                card.put("tempId", "临时编号_${index+1}")
            })
            f.response = { org.json.JSONObject().put("newCards", items).toString() }
            val request = f.input(0, "员工和顾客A打开星网AI，车站广播响起，撒因与江颜通过广播联系殿下。")
            assertTrue(f.pipeline.ensureCards(request, front) is CardsOutcome.Ready)
            val rows = f.room.cards.cards(f.bookKey).associateBy { io.legado.app.domain.gateway.RoleWords.clean(it.displayName) }
            assertEquals(names.toSet(), rows.keys)
            assertEquals(listOf("路人", "路人", "特殊", model, "特殊", "核心"), names.map { rows.getValue(it).roleType })
            assertTrue(rows.values.all { it.aliasesJson == "[]" })
            assertEquals("顾客A【第1章】", rows.getValue("顾客A").displayName)
            assertEquals(listOf("stage1"), f.requests.map { it.getString("model") })
            assertTrue(f.room.cards.voicesOfBook(f.bookKey).isEmpty())
        }
        CardFirstIntegrationFixture().use { f ->
            assertTrue(f.pipeline.ensureScript(f.input(0), front) is ScriptOutcome.Ready)
            val actor = f.room.cards.cards(f.bookKey).single()
            f.config.save(f.config.load().copy(coreHistoryChapters = 0))
            f.response = { req -> if (req.getString("model") == "stage1") f.newCardResponse("员工", true) else f.defaultResponse(req) }
            val request = f.input(1, "员工原来就是可能改名的林砚。")
            assertTrue(f.pipeline.ensureCards(request, front) is CardsOutcome.Ready)
            val sent = f.user(f.requests.single { it.getString("model") == "stage2" })
                .getJSONArray("groups").getJSONObject(0).getJSONObject("tempCard").getJSONObject("base")
            assertEquals("员工", sent.getString("name"))
            assertEquals("路人", sent.getString("roleType"))
            val survivor = f.room.cards.cards(f.bookKey).single()
            assertEquals(actor.internalId, survivor.internalId)
            assertEquals("林砚", survivor.displayName)
            assertEquals("核心", survivor.roleType)
            val manual = f.room.cards.createCard(f.bookKey, "院长", "核心", "男", "青年", 1, emptyList(), manualType = true)
            assertEquals("核心", manual.roleType)
            assertEquals("核心", f.planA.override(f.bookKey, manual.internalId, "roleType")?.value)
            f.maintenance.snapshot(f.bookKey).checkRuntime()
        }
    }

    @Test fun redrawRequiresConsentAndKeepsBorrowedAndUnrelatedVoiceRevisions() = runBlocking {
        CardFirstIntegrationFixture().use { f ->
            val book = f.bookKey
            val cards = f.room.cards
            val edits = f.edits()
            File(f.base, "_store/readaloud_ext.json").writeText("""{"activeVoiceBanks":["核心","路人"]}""")
            com.github.jing332.tts.store.TtsConfigStore.voicesFile(f.app).writeText("""[
                {"group":{"id":"c","name":"核心","roleType":"核心"},"list":[{"id":"c0","config":{"speechRule":{"tag":"男青年01"}}}]},
                {"group":{"id":"p","name":"路人","roleType":"路人"},"list":[{"id":"p0","config":{"speechRule":{"tag":"路人男青年01"}}}]}
            ]""")
            val ids = listOf("邱枫", "秦俊", "季霖").map { cards.createCard(book, it, "核心", "男", "青年", 0, emptyList()).internalId }
            val old = ids.mapIndexed { index, id -> RaCardVoiceEntity(id,book,voiceTag="男青年01",voiceEntryId="c0",
                voiceRevision=8,source="auto",voiceFromCardId=if (index == 2) ids[1] else null) }
            old.forEach { cards.bindVoice(it) }
            val plan = edits.preview(book, ids[0], "路人", false)
            assertEquals(listOf("路人男青年01" to "p0"), plan.current.choices)
            for (id in ids.drop(1)) {
                val protected = edits.preview(book, id, "路人", false)
                assertFalse(protected.current.canRedraw)
                val failure = runCatching { edits.apply(protected, setOf(id), setOf(id)) }.exceptionOrNull()
                assertEquals("声线不可重抽", failure?.message)
            }
            assertEquals(old, ids.map { cards.voice(it) })
            assertEquals(0, edits.apply(plan, setOf(ids[0]), setOf(ids[0])))
            val changed = requireNotNull(cards.voice(ids[0]))
            assertEquals("路人男青年01", changed.voiceTag)
            assertEquals("p0", changed.voiceEntryId)
            assertEquals(9L, changed.voiceRevision)
            assertEquals(old.drop(1), ids.drop(1).map { cards.voice(it) })
            assertEquals(plan.revision, f.wordLibrary.snapshot().revision)
            assertTrue(f.requests.isEmpty())
        }
    }

    @Test fun interruptedWordReplacementIsRecoveredFromTheDiskReceiptNotFromTheFileTimestamp() = runBlocking {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        val dbName = "words-${java.util.UUID.randomUUID()}.db"
        val root = com.github.jing332.compat.fs.TtsDirProvider.baseDir(app)
        val target = File(root, "data/$BARE_WORDS_FILE")
        val journal = File(app.filesDir, "role-words.pending")
        val backup = target.takeIf { it.exists() }?.readBytes()
        val before = """["灯市引路官"]""".encodeToByteArray()
        val after = """["灯市引路官","灯市领道官"]""".encodeToByteArray()
        try {
            target.parentFile!!.mkdirs()
            for (committed in listOf(false, true)) {
                val op = "words_${java.util.UUID.randomUUID()}"
                CardFirstIntegrationFixture(fileName = dbName).use { f ->
                    target.writeBytes(before)
                    f.wordLibrary.onPhase = { if (it == "staged") throw IOException("ENOSPC") }
                    val error = runCatching { f.wordLibrary.append(BARE_WORDS_FILE, listOf("灯市领道官")) }.exceptionOrNull()
                    assertEquals("ENOSPC", error?.message)
                    assertArrayEquals(before, target.readBytes())
                    assertFalse(journal.exists())
                    fun encode(bytes: ByteArray) = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                    journal.writeText(org.json.JSONObject().put("file", BARE_WORDS_FILE).put("id", op)
                        .put("old", encode(before)).put("next", encode(after)).toString())
                    target.writeBytes(if (committed) before else after)
                    if (committed) f.db.raPlanADao.upsertEvent(io.legado.app.data.entities.readaloud.RaIdentityEventEntity(
                        op, "@local/word-library", "WORD_COMMIT"))
                }
                CardFirstIntegrationFixture(fileName = dbName).use { f ->
                    val actual = f.wordLibrary.snapshot()
                    assertEquals("bare", actual.exact("灯市引路官"))
                    assertEquals(if (committed) "bare" else null, actual.exact("灯市领道官"))
                    assertArrayEquals(if (committed) after else before, target.readBytes())
                    assertFalse(journal.exists())
                    assertNull(f.db.raPlanADao.event("@local/word-library", op))
                    assertTrue(f.requests.isEmpty())
                }
            }
        } finally {
            journal.delete()
            app.deleteDatabase(dbName)
            if (backup == null) target.delete() else target.writeBytes(backup)
        }
    }
}
