package io.legado.app.help.readaloud.fourstage

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.v4.RaPlanKey
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfileKind
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.audio.AudioPlanStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** R3-P1-01/02：无证物任务释放队列与同版仅声线覆盖往返，保留全部归属拒收门禁。 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class FourStageRound3RoomTest {
    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var builds: RaBuildRepository
    private lateinit var chars: RaCharacterRepository
    private lateinit var models: AiModelRepository
    private lateinit var config: AnalysisConfigStore
    private lateinit var archives: RaArchiveService
    private lateinit var planA: RaPlanARepository
    private lateinit var maintenance: RaBookMaintenanceRepository

    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext()
        app.injectAsAppCtx()
        AudioPlanStore.remember(app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        chars = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, WordLibraryRepository(app))
        models = AiModelRepository(app)
        config = AnalysisConfigStore(app)
        archives = RaArchiveService(db, builds, chars, AiSpeechClient(models, config, AiRequestScheduler()), models, config)
        planA = RaPlanARepository(db, db.raPlanADao)
        maintenance = RaBookMaintenanceRepository(app, db, db.raBuildDao, db.raCharacterDao,
            ReadAloudAudioCacheRepository(app),
            ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds),
            builds, planA, db.raDirectionDao)
    }

    @After fun close() { db.close() }

    private suspend fun actor(book: String, name: String) = chars.ensureCharacter(
        book, name, "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit",
    )

    @Test fun `六个全撤证任务完成不发HTTP第七人正常整理且新证物可重新入队`() {
        val calls = AtomicInteger()
        val served = ArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            calls.incrementAndGet()
            try {
                val req = JSONObject(ex.requestBody.bufferedReader().use { it.readText() })
                val user = JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content"))
                val tasks = user.getJSONObject("chapters").getJSONObject("c1").getJSONArray("tasks")
                val updates = JSONArray()
                for (i in 0 until tasks.length()) {
                    val task = tasks.getJSONObject(i)
                    val key = task.getString("taskKey")
                    served.add(key)
                    val proof = task.getJSONArray("proofs").getJSONObject(0).getString("proofKey")
                    updates.put(JSONObject().put("taskKey", key).put("group", "IDENTITY").put("title", "身份")
                        .put("operation", "summarize").put("summary", "有效总结")
                        .put("sentences", JSONArray().put(JSONObject().put("text", "有效总结。")
                            .put("proofKeys", JSONArray().put(proof)))).put("periods", JSONArray()))
                }
                val reply = JSONObject().put("chapters", JSONObject().put("c1", JSONObject().put("updates", updates)))
                val bytes = JSONObject().put("choices", JSONArray().put(JSONObject().put("message",
                    JSONObject().put("content", reply.toString())))).toString().toByteArray()
                ex.responseHeaders.set("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            } finally { ex.close() }
        }
        server.start()
        try { runBlocking {
            val provider = AiProvider("p", "fixture", "http://127.0.0.1:${server.address.port}", "test")
            models.save(AiModelsConfig(listOf(provider),
                listOf(AiModelEntry("m", "p", "m", "m", requestAttempts = 1, validateRetries = 0)),
                AiStageAssignments(archive = listOf("m"))))
            config.save(AnalysisConfigStore.Config(archiveEnabled = true))
            val book = "bk_r3_queue"
            val aid = "a_r3_queue"
            db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity(
                aid, book, "src", 0, "h", SpeechAnalysisPipelineV4.RESOLVER_VERSION, "RESOLVED"))
            val suppressedActors = ArrayList<String>()
            val time = System.currentTimeMillis() - 60_000
            for (i in 1..7) {
                val ch = actor(book, "角色$i")
                db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity(
                    "$aid#L$i", aid, "L$i", "[\"角色$i\"]", "角色$i", characterId = ch.id, resolution = "RESOLVED")))
                val ev = RaEvidenceEntity("e_r3_$i", book, aid, 1, 0, 0, 4, "职业$i", "ATTRIBUTE",
                    subjectLocalId = "$aid#L$i", objectText = "职业$i", groupKey = "IDENTITY", subKind = "职业", grade = "A", state = "已确认")
                db.raBuildDao.upsertEvidence(listOf(ev))
                if (i <= 6) {
                    suppressedActors.add(ch.id)
                    planA.applyUserOverride(book, ch.id, "retract:" + RaPlanKey.of(ev.toDomain()), "", deleted = true, locked = true)
                }
                db.raArchiveDao.upsertTask(RaArchiveTaskEntity(
                    book, ch.id, "[\"IDENTITY\"]", "d$i", 0, "PENDING", 0, "", time + i))
            }
            val last = chars.charactersRaw(book).single { it.displayName == "角色7" }
            assertTrue(archives.processPending())
            assertEquals(0, calls.get())
            for (id in suppressedActors) {
                val task = db.raArchiveDao.task(book, id)!!
                assertEquals("DONE", task.status)
                assertEquals("无有效待整理证物", task.lastError)
                assertEquals(0, task.attempts)
                assertTrue(db.raArchiveDao.entriesOfCharacter(book, id).isEmpty())
            }
            assertEquals("PENDING", db.raArchiveDao.task(book, last.id)!!.status)
            assertTrue(archives.processPending())
            assertEquals(1, calls.get())
            assertEquals(1, served.size)
            assertEquals("DONE", db.raArchiveDao.task(book, last.id)!!.status)
            assertEquals(1, db.raArchiveDao.entriesOfCharacter(book, last.id).size)
            assertFalse(archives.processPending())
            assertEquals(1, calls.get())

            // 新章节、新证物重新唤醒先前无证物的任务，不需手工改任务状态。
            val id = suppressedActors.first()
            val local = db.raBuildDao.localSpeakersOfBook(book).single { it.characterId == id }
            db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("e_r3_new", book, aid, 2, 0, 0, 4,
                "新职业", "ATTRIBUTE", subjectLocalId = local.id, objectText = "新职业",
                groupKey = "IDENTITY", subKind = "职业", grade = "A", state = "已确认")))
            archives.enqueueChapter(book, 1)
            assertEquals("PENDING", db.raArchiveDao.task(book, id)!!.status)
            assertTrue(archives.processPending())
            assertEquals(2, calls.get())
            assertEquals(2, served.size)
            assertEquals("DONE", db.raArchiveDao.task(book, id)!!.status)
            val sentences = db.raArchiveDao.entriesOfCharacter(book, id).single().sentencesJson
            assertTrue(sentences.contains("e_r3_new"))
            assertTrue(db.raPlanADao.overrides(book, id).any { it.deleted })
        } } finally { server.stop(0) }
    }

    private data class VoiceFixture(val book: String, val actor: String, val voice: String)

    private suspend fun voiceFixture(): VoiceFixture {
        val book = "bk_r3_voice"
        db.raBuildDao.upsertIdentity(RaBookIdentityEntity("url_r3_voice", book, "src", bookName = "覆盖往返"))
        val ch = actor(book, "张三")
        val voice = "vp_r3_only"
        chars.saveVoiceProfile(RaVoiceProfile(voice, book, ch.id, RaVoiceProfileKind.DISGUISE,
            "老者音", "", "男老年_01", "", "", locked = true, source = "user"))
        return VoiceFixture(book, ch.id, voice)
    }

    private suspend fun exported(book: String): ExportPackageV5 {
        val out = ByteArrayOutputStream()
        assertEquals(1, maintenance.exportBooksJson(listOf(book), out))
        return RaJsonCodec.decode(out.toString(Charsets.UTF_8))
    }

    private suspend fun importAssets(data: ExportPackageV5) =
        maintenance.importBooksJson(RaJsonCodec.encode(data).byteInputStream())

    private suspend fun snapshot(f: VoiceFixture, characterId: String? = null, voice: String = f.voice): RaIdentityEventEntity {
        val row = RaSegmentOverrideEntity(f.book, 0, 0, "snapshot", characterId = characterId, voiceProfileId = voice)
        val body = MergeSnapshot(localSpeakers = emptyList(), localMentions = emptyList(), segments = emptyList(),
            aliases = emptyList(), attributes = emptyList(), relations = emptyList(), voiceProfiles = emptyList(),
            toAliases = emptyList(), toVoiceProfiles = emptyList(), overrides = listOf(row), fromStatus = "ACTIVE")
        return RaIdentityEventEntity("event_r3", f.book, "MERGE", sourceId = f.actor, targetId = f.actor,
            beforeJson = RaJsonCodec.encode(body))
    }

    @Test fun `生产保存仅声线覆盖导出重导后人物空值声线和锁完整保留`() = runBlocking {
        val f = voiceFixture()
        builds.saveOverride(f.book, 0, 0, "0:0:4", characterId = null, narrator = false, voiceProfileId = f.voice)
        val data = exported(f.book)
        val (ok, msg) = importAssets(data)
        assertTrue(msg, ok)
        val row = builds.overrides(f.book, 0).single()
        assertNull(row.characterId)
        assertFalse(row.narrator)
        assertEquals(f.voice, row.voiceProfileId)
        assertTrue(chars.voiceProfilesOf(f.actor).single { it.id == f.voice }.locked)
        assertEquals(data.books.single().overrides, exported(f.book).books.single().overrides)
    }

    @Test fun `仅声线覆盖伪造跨书方案拒收且整包零写入`() = runBlocking {
        val f = voiceFixture()
        builds.saveOverride(f.book, 0, 0, "0:0:4", characterId = null, narrator = false, voiceProfileId = f.voice)
        val foreign = actor("bk_r3_foreign", "李四")
        val data = exported(f.book)
        val book = data.books.single()
        val foreignVoice = book.voiceProfiles.single { it.id == f.voice }.copy(
            id = "vp_r3_foreign", bookKey = "bk_r3_foreign", characterId = foreign.id)
        db.raCharacterDao.upsertVoiceProfile(foreignVoice)
        val forged = book.copy(voiceProfiles = book.voiceProfiles + foreignVoice,
            overrides = book.overrides.map { it.copy(voiceProfileId = foreignVoice.id) },
            characters = book.characters.map { it.copy(displayName = "不得写入") })
        assertFalse(importAssets(data.copy(books = listOf(forged))).first)
        assertEquals("张三", db.raCharacterDao.character(f.actor)!!.displayName)
        assertEquals(f.voice, builds.overrides(f.book, 0).single().voiceProfileId)
        assertEquals(foreignVoice, db.raCharacterDao.voiceProfile(foreignVoice.id))
    }

    @Test fun `指定人物时仍拒收本书另一人物的声线`() = runBlocking {
        val f = voiceFixture()
        val other = actor(f.book, "李四")
        builds.saveOverride(f.book, 0, 0, "0:0:4", characterId = f.actor, narrator = false, voiceProfileId = f.voice)
        val data = exported(f.book)
        val book = data.books.single()
        val forged = book.copy(overrides = book.overrides.map { it.copy(characterId = other.id) })
        assertFalse(importAssets(data.copy(books = listOf(forged))).first)
        assertEquals(f.actor, builds.overrides(f.book, 0).single().characterId)
    }

    @Test fun `合并快照仅声线覆盖允许包内或现库同书方案`() = runBlocking {
        val f = voiceFixture()
        val event = snapshot(f)
        db.raPlanADao.upsertEvent(event)
        val data = exported(f.book)
        assertTrue(importAssets(data).first)
        val liveLookup = data.copy(books = data.books.map { it.copy(voiceProfiles = emptyList()) })
        assertTrue(importAssets(liveLookup).first)
        assertEquals(event.beforeJson, db.raPlanADao.event(f.book, event.id)!!.beforeJson)
    }

    @Test fun `合并快照仅声线覆盖仍拒收悬垂和跨书方案`() = runBlocking {
        val f = voiceFixture()
        val foreign = actor("bk_r3_foreign", "外书人")
        val own = db.raCharacterDao.voiceProfile(f.voice)!!
        db.raCharacterDao.upsertVoiceProfile(own.copy(id = "vp_r3_foreign", bookKey = "bk_r3_foreign", characterId = foreign.id))
        val data = exported(f.book)
        for (voice in listOf("vp_missing", "vp_r3_foreign")) {
            val book = data.books.single().copy(identityEvents = listOf(snapshot(f, voice = voice)),
                characters = data.books.single().characters.map { it.copy(displayName = "不得写入") })
            assertFalse(voice, importAssets(data.copy(books = listOf(book))).first)
            assertEquals("张三", db.raCharacterDao.character(f.actor)!!.displayName)
            assertTrue(db.raPlanADao.events(f.book, 10).isEmpty())
        }
    }

    @Test fun `合并快照指定人物时仍拒收另一人物的方案`() = runBlocking {
        val f = voiceFixture()
        val other = actor(f.book, "李四")
        val data = exported(f.book)
        val book = data.books.single().copy(identityEvents = listOf(snapshot(f, characterId = other.id)))
        assertFalse(importAssets(data.copy(books = listOf(book))).first)
        assertTrue(db.raPlanADao.events(f.book, 10).isEmpty())
    }
}
