package io.legado.app.help.readaloud.fourstage

import android.app.Application
import android.graphics.Bitmap
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.gateway.RaBuildInput
import io.legado.app.domain.gateway.RaSliceRow
import io.legado.app.domain.model.readaloud.*
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.analysis.v4.*
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.playback.SpeechVoiceSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/**
 * Round 2 safety assertions, with historical inputs projected by the test-only v1.2 fixture.
 * Every safety assertion is preserved; obsolete mode axes are conservatively mapped to D;
 * never modifies repository sources or lowers assertions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class FourStageRound2AdversarialTest {
    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var builds: RaBuildRepository
    private lateinit var chars: RaCharacterRepository
    private lateinit var words: WordLibraryRepository
    private lateinit var models: AiModelRepository
    private lateinit var config: AnalysisConfigStore
    private lateinit var ai: AiSpeechClient
    private lateinit var archives: RaArchiveService
    private lateinit var planA: RaPlanARepository
    private lateinit var maintenance: RaBookMaintenanceRepository

    @Before fun setup() {
        app = ApplicationProvider.getApplicationContext(); app.injectAsAppCtx(); AudioPlanStore.remember(app)
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        words = WordLibraryRepository(app)
        chars = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        models = AiModelRepository(app); config = AnalysisConfigStore(app)
        ai = AiSpeechClient(models, config, AiRequestScheduler())
        archives = RaArchiveService(db, builds, chars, ai, models, config)
        planA = RaPlanARepository(db, db.raPlanADao)
        val catalog = ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds)
        maintenance = RaBookMaintenanceRepository(
            app, db, db.raBuildDao, db.raCharacterDao,
            ReadAloudAudioCacheRepository(app), catalog, builds, planA, db.raDirectionDao,
        )
    }

    @After fun teardown() { db.close() }

    private fun paras(vararg p: String) = p.mapIndexed { i, t -> CanonicalSpeechParagraph(i, t, 0) }
    private fun person(key: String, name: String, says: List<Int>, aliases: List<JSONObject> = emptyList(),
                       gender: String = """{"value":"未知","state":"存疑","grade":null,"refs":[]}""") = JSONObject().apply {
        put("key", key); put("name", name); put("roleType", "核心")
        put("says", JSONArray(says)); put("mentions", JSONArray())
        put("aliases", JSONArray(aliases))
        put("gender", JSONObject(gender))
        put("age", JSONObject("""{"value":"未知","state":"存疑","grade":null,"refs":[]}"""))
    }
    private fun observe(
        people: List<JSONObject>,
        facts: List<JSONObject> = emptyList(),
        edges: List<JSONObject> = emptyList(),
        voices: List<JSONObject> = emptyList(),
    ) = FourStageV12Fixture.upgrade(JSONObject().put("chapters", JSONObject().put("c1", JSONObject().apply {
        put("people", JSONArray(people)); put("facts", JSONArray(facts))
        put("edges", JSONArray(edges)); put("risks", JSONArray()); put("voices", JSONArray(voices))
    })).toString())

    private fun ref(url: String): AiSpeechClient.ModelRef = AiSpeechClient.ModelRef(
        model = AiModelEntry("m", "p", "m", "m", requestAttempts = 1, validateRetries = 0),
        provider = AiProvider("p", "audit", url, "test"),
    )

    private fun serve(body: (JSONObject) -> Pair<String, Boolean>, action: (String, AtomicInteger) -> Unit) {
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { ex ->
            calls.incrementAndGet()
            try {
                val req = JSONObject(ex.requestBody.bufferedReader().use { it.readText() })
                val (content, isSse) = body(req)
                val bytes = if (isSse) content.toByteArray() else JSONObject().put(
                    "choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))),
                ).toString().toByteArray()
                ex.responseHeaders.set("Content-Type", if (isSse) "text/event-stream" else "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            } finally { ex.close() }
        }
        server.start()
        try { action("http://127.0.0.1:${server.address.port}", calls) } finally { server.stop(0) }
    }

    private fun sseChunks(vararg chunks: String, finish: String? = "stop") = buildString {
        for (c in chunks) {
            append("data: ")
            append(JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject().put("content", c)))).toString())
            append("\n\n")
        }
        if (finish != null) {
            append("data: ")
            append(JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject()).put("finish_reason", finish))).toString())
            append("\n\ndata: [DONE]\n\n")
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    // --- R2-01: Streaming multi-slot commits c1 BEFORE closed.prefix is confirmed, so duplicate c1 in chunk 2 still commits c1 ---
    @Test fun r2_01_streaming_must_not_commit_slot_before_next_slot_arrives_when_duplicate_slot_follows() {
        val chunk1 = """{"chapters":{"c1":{"lines":{"1":["旁白"]}}"""
        val chunk2 = ""","c1":{"lines":{"1":["张三","平静","自然朗读"]}},"c2":{"lines":{"1":["旁白"]}}}}"""
        serve({ sseChunks(chunk1, chunk2, finish = "stop") to true }) { url, calls ->
            runBlocking {
                val texts = (0..1).map { BatchAnalysisRunner.ChapterText(it, "第${it + 1}章", paras("正文。"), "", "", "h$it") }
                val commits = ArrayList<Int>()
                val res = FourStageRunner(ai).scripts(
                    texts, listOf(ref(url)), "test",
                    AiSchedulerContext(AiTaskKind.STAGE1, AiPriority.P0_CURRENT, "bk", listOf(0, 1), preemptible = false),
                ) { commits.add(it.text.chapterIndex) }
                println("R2-01 calls=${calls.get()} commits=$commits accepted=${res.keys}")
                assertEquals("duplicate c1 slot in multi-slot stream must yield 0 commits", emptyList<Int>(), commits)
            }
        }
    }

    // --- R2-02: S2 external edge escape hatch + unknown-mode alias bypass ---
    @Test fun r2_02_external_edge_and_unknown_mode_alias_must_not_produce_verified_identity_proof() {
        val badEdge = JSONObject("""{"left":"L1","right":"L99","rightName":"李四","kind":"SAME","mode":"叙述","polarity":"肯定","grade":"A","refs":[[1,1]]}""")
        val badAlias = JSONObject("""{"surface":"王五","type":"绰号","refs":[[1,1]],"grade":"A","mode":"胡乱瞎编","polarity":"肯定"}""")
        val raw = observe(
            people = listOf(person("L1", "张三", listOf(1), aliases = listOf(badAlias))),
            edges = listOf(badEdge),
        )
        val res = ObservationContract.decode(raw, "c1", 1, mapOf(1 to "张三"))
        val text = BatchAnalysisRunner.ChapterText(0, "第1章", paras("“你好。”"), "", "", "h")
        val slices = ChapterSlicer.slice(text.paragraphs)
        val lines = ScriptContract.decode("""{"chapters":{"c1":{"lines":{"1":["张三","平静","自然朗读"]}}}}""", "c1", 1).lines
        val assembly = ScriptAssembly.assemble(text.paragraphs, slices, lines)
        val payload = ObservationAdapter.toStage2Payload(res, assembly, slices, 0)
        println("R2-02 edges=${res.edges} aliasGrades=${res.people.flatMap { it.base.aliases }.map { it.ev.grade }} verifiedEv=${payload.evidence.filter { it.verified }}")
        assertTrue("02 §3.4#5 forbids edge right outside current people", res.edges.isEmpty())
        assertTrue("illegal mode alias must not emit verified ALIAS_EQUAL", payload.evidence.none { it.verified && it.objectText == "王五" })
    }

    // --- R2-03: Cross-book import still overwrites Book B's ra_user_override, ra_identity_event, ra_split_risk ---
    @Test fun r2_03_import_must_not_overwrite_other_book_user_override_event_or_split_risk() = runBlocking {
        // Seed Book B victim rows
        val chB = chars.ensureCharacter("bookB", "李四", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit")
        db.raPlanADao.upsertOverride(RaUserOverrideEntity(id = "ov_shared", bookKey = "bookB", subjectKey = chB.id, fieldKey = "gender", value = "男", locked = true))
        db.raPlanADao.upsertEvent(RaIdentityEventEntity(id = "ev_shared", bookKey = "bookB", op = "FIELD", sourceId = chB.id, targetId = chB.id))
        db.raArchiveDao.upsertRisk(RaSplitRiskEntity(id = "risk_shared", bookKey = "bookB", characterId = chB.id, surface = "老李", reason = "B书原风险"))

        // Craft valid v5 package for Book A reusing the same primary keys
        val chA = RaCharacterEntity(id = "chr_a1", bookKey = "bookA", displayName = "张三", gender = "男", ageBand = "青年", status = "ACTIVE", firstChapter = 0, lastChapter = 0)
        val pkg = ExportPackageV5(
            books = listOf(
                ExportBookV5(
                    bookKey = "bookA",
                    characters = listOf(chA),
                    userOverrides = listOf(RaUserOverrideEntity(id = "ov_shared", bookKey = "bookA", subjectKey = "chr_a1", fieldKey = "gender", value = "女", locked = true)),
                    identityEvents = listOf(RaIdentityEventEntity(id = "ev_shared", bookKey = "bookA", op = "FIELD", sourceId = "chr_a1", targetId = "chr_a1")),
                    splitRisks = listOf(RaSplitRiskEntity(id = "risk_shared", bookKey = "bookA", characterId = "chr_a1", surface = "阿三", reason = "A书覆盖")),
                ),
            ),
        )
        val json = RaJsonCodec.encode(pkg)
        val (ok, msg) = maintenance.importBooksJson(ByteArrayInputStream(json.toByteArray()))
        val bOv = db.raPlanADao.overridesOfBook("bookB")
        val bEv = db.raPlanADao.events("bookB", 50)
        val bRisk = db.raArchiveDao.risksOfBook("bookB")
        println("R2-03 import=($ok,$msg) bOv=${bOv.size} bEv=${bEv.size} bRisk=${bRisk.size}")
        assertFalse("cross-book PK collision on userOverride/identityEvent/splitRisk must reject import", ok)
        assertEquals("Book B userOverride must survive intact", 1, bOv.size)
        assertEquals("Book B identityEvent must survive intact", 1, bEv.size)
        assertEquals("Book B splitRisk must survive intact", 1, bRisk.size)
    }

    // --- R2-04: Multi-book package duplicate bookKey & foreign MergeSnapshot inside identityEvents ---
    @Test fun r2_04_import_must_reject_duplicate_bookKey_and_foreign_merge_snapshot() = runBlocking {
        val foreignSnap = RaJsonCodec.encode(
            MergeSnapshot(
                localSpeakers = emptyList(), localMentions = emptyList(), segments = emptyList(),
                aliases = listOf(RaCharacterAliasEntity(bookKey = "bookB", normalized = "lisi", surface = "李四", characterId = "chr_b_victim", firstChapter = 0)),
                attributes = emptyList(), relations = emptyList(), voiceProfiles = emptyList(),
                toAliases = emptyList(), toVoiceProfiles = emptyList(), overrides = emptyList(), fromStatus = "ACTIVE",
            ),
        )
        val chA = RaCharacterEntity(id = "chr_a2", bookKey = "bookA", displayName = "甲", gender = "男", ageBand = "青年", status = "ACTIVE", firstChapter = 0, lastChapter = 0)
        val pkgSnap = ExportPackageV5(
            books = listOf(
                ExportBookV5(
                    bookKey = "bookA",
                    characters = listOf(chA),
                    identityEvents = listOf(RaIdentityEventEntity(id = "ev_snap", bookKey = "bookA", op = "MERGE", sourceId = "chr_a2", targetId = "chr_a2", beforeJson = foreignSnap)),
                ),
            ),
        )
        val (okSnap, msgSnap) = maintenance.importBooksJson(ByteArrayInputStream(RaJsonCodec.encode(pkgSnap).toByteArray()))
        val pkgDupBook = ExportPackageV5(
            books = listOf(
                ExportBookV5(bookKey = "bookDup", characters = listOf(RaCharacterEntity(id = "chr_d1", bookKey = "bookDup", displayName = "一", gender = "男", ageBand = "青年", status = "ACTIVE", firstChapter = 0, lastChapter = 0))),
                ExportBookV5(bookKey = "bookDup", characters = listOf(RaCharacterEntity(id = "chr_d2", bookKey = "bookDup", displayName = "二", gender = "男", ageBand = "青年", status = "ACTIVE", firstChapter = 0, lastChapter = 0))),
            ),
        )
        val (okDup, msgDup) = maintenance.importBooksJson(ByteArrayInputStream(RaJsonCodec.encode(pkgDupBook).toByteArray()))
        println("R2-04 foreignSnap=($okSnap,$msgSnap) dupBook=($okDup,$msgDup)")
        assertFalse("MergeSnapshot referencing another bookKey/characterId must be rejected", okSnap)
        assertFalse("duplicate bookKey in one package must be rejected", okDup)
    }

    // --- R2-05: Real valid JPEG portrait rejected by readIntBe(4B) bug AND 12-byte fake WebP accepted ---
    @Test fun r2_05_real_jpeg_must_pass_and_fake_12byte_webp_must_fail() = runBlocking {
        // Build a 100% valid real JPEG via minimal JFIF + SOF0(8x8) + EOI (standard valid JPEG header/SOF0)
        val validJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), // SOI
            0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, // APP0 len=16
            'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
            0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
            0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, // SOF0 len=11
            0x08, 0x00, 0x08, 0x00, 0x08, 0x01, 0x01, 0x11, 0x00, // 8x8
            0xFF.toByte(), 0xD9.toByte(), // EOI
        )
        val chJ = RaCharacterEntity(id = "chr_jpg", bookKey = "bookJpg", displayName = "图甲", gender = "男", ageBand = "青年", status = "ACTIVE", firstChapter = 0, lastChapter = 0)
        val pkgJpg = ExportPackageV5(
            books = listOf(
                ExportBookV5(
                    bookKey = "bookJpg",
                    characters = listOf(chJ),
                    portraits = listOf(ExportPortraitV5("chr_jpg", sha256(validJpeg), Base64.getEncoder().encodeToString(validJpeg))),
                ),
            ),
        )
        val (okJpg, msgJpg) = maintenance.importBooksJson(ByteArrayInputStream(RaJsonCodec.encode(pkgJpg).toByteArray()))

        val fakeWebp = "RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(Charsets.ISO_8859_1)
        val chW = RaCharacterEntity(id = "chr_webp", bookKey = "bookWebp", displayName = "图乙", gender = "男", ageBand = "青年", status = "ACTIVE", firstChapter = 0, lastChapter = 0)
        val pkgWebp = ExportPackageV5(
            books = listOf(
                ExportBookV5(
                    bookKey = "bookWebp",
                    characters = listOf(chW),
                    portraits = listOf(ExportPortraitV5("chr_webp", sha256(fakeWebp), Base64.getEncoder().encodeToString(fakeWebp))),
                ),
            ),
        )
        val (okWebp, msgWebp) = maintenance.importBooksJson(ByteArrayInputStream(RaJsonCodec.encode(pkgWebp).toByteArray()))
        println("R2-05 validJpeg=($okJpg,$msgJpg) fakeWebp=($okWebp,$msgWebp)")
        assertTrue("valid JPEG portrait must be accepted, got: $msgJpg", okJpg)
        assertFalse("12-byte fake WebP with zero payload must be rejected", okWebp)
    }

    // --- R2-06: Cross-source reuse writes sourceKey into ra_chapter_slice.bookKey, breaking export & deleteBook ---
    @Test fun r2_06_cross_source_reuse_must_keep_bookKey_on_copied_slices() = runBlocking {
        val bookKey = "bk_reuse_r2"
        val srcA = "https://src-a.example/book/1"
        val srcB = "https://src-b.example/book/2"
        val hash = "hash_same_text"
        val aidA = SpeechIdentity.analysisId(bookKey, srcA, 0, hash, SpeechAnalysisPipelineV4.RESOLVER_VERSION)
        val ch = chars.ensureCharacter(bookKey, "张三", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit")
        val analysis = RaAnalysis(aidA, bookKey, srcA, 0, hash, SpeechAnalysisPipelineV4.RESOLVER_VERSION, RaAnalysisStatus.RESOLVED, origin = RaAnalysisOrigin.FOREGROUND, observationJson = """{"speakers":[]}""")
        val sp = RaLocalSpeaker(id = "$aidA#L1", analysisId = aidA, localKey = "L1", surfaceNames = listOf("张三"), primaryName = "张三", characterId = ch.id, resolution = RaResolution.RESOLVED)
        val seg = RaSegment(
            id = SpeechIdentity.segmentId(aidA, 0, 0, 4), analysisId = aidA, bookKey = bookKey,
            chapterIndex = 0, paragraphIndex = 0, start = 0, end = 4, chapterPosition = 0,
            text = "“你好”", roleType = SpeechRoleType.Character, seq = 1, localSpeakerId = sp.id,
            characterId = ch.id, surfaceName = "张三", source = SpeechResolutionSource.Ai,
            sliceNoStart = 1, sliceNoEnd = 1, sliceNosJson = "[1]",
        )
        val buildA = RaChapterBuild(bookKey, srcA, 0, hash, RaChapterState.IDENTITY_READY, aidA)
        val sliceRows = listOf(RaSliceRow(1, 0, 1, 0, 4, "“你好”", "张三", "平静", "自然朗读", 0))
        builds.saveAnalysisBundle(
            analysis, listOf(seg), listOf(sp), emptyList(), emptyList(), buildA,
            slices = sliceRows, sliceSplitterVersion = ChapterSlicer.VERSION, sliceContentHash = hash,
        )
        val buildB = RaChapterBuild(bookKey, srcB, 0, hash, RaChapterState.IDENTITY_READY, null)
        val reusedFromSource = builds.reuseAnalysis(buildB, SpeechAnalysisPipelineV4.RESOLVER_VERSION, RaBuildInput(builds.generation()), allowCrossSource = true)
        assertNotNull("cross-source reuse should succeed", reusedFromSource)
        val reusedAnalysisId = builds.getBuild(bookKey, srcB, 0)?.analysisId
        assertNotNull("reused build must have analysisId", reusedAnalysisId)
        val copied = db.raArchiveDao.slicesOfAnalysis(reusedAnalysisId!!)
        println("R2-06 reusedFrom=$reusedFromSource reusedAnalysisId=$reusedAnalysisId copiedBookKeys=${copied.map { it.bookKey }} expected=$bookKey")
        assertTrue("copied slices must exist", copied.isNotEmpty())
        assertTrue("copied slices must carry bookKey=$bookKey, not sourceKey=$srcB", copied.all { it.bookKey == bookKey })
        maintenance.deleteBook(bookKey, "重用测试书")
        val leftovers = db.raArchiveDao.slicesOfAnalysis(reusedAnalysisId)
        println("R2-06 leftovers after deleteBook=${leftovers.size}")
        assertEquals("deleteBook must delete reused chapter slices too", 0, leftovers.size)
    }

    // --- R2-07: Level-1 segment override voiceProfileId ignored + manual full-book ("") range dead + narrower chapter span conflict ---
    @Test fun r2_07_level1_voiceProfileId_and_manual_fullbook_and_narrow_chapter_range() = runBlocking {
        // (a) Full-book manual non-DEFAULT profile (rangeJson = parseChapterRange("") == "")
        val defP = RaVoiceProfile("vp_def", "bk", "c1", RaVoiceProfileKind.DEFAULT, "本音", "", "男青年_01", "", "", locked = false)
        val fullBookManual = RaVoiceProfile("vp_manual_all", "bk", "c1", RaVoiceProfileKind.DISGUISE, "全书伪装", "", "男老年_01", "", VoiceProfileSelector.parseChapterRange("")!!, locked = true, source = "user")
        val pickedFull = VoiceProfileSelector.select(listOf(defP, fullBookManual), chapterIndex = 0, paragraphIndex = 0, sliceNo = 1)
        // (b) Narrower chapter range (5) vs wider chapter range (1-10)
        val wide = RaVoiceProfile("vp_wide", "bk", "c1", RaVoiceProfileKind.DISGUISE, "1-10章", "", "男老年_01", "", VoiceProfileSelector.parseChapterRange("1-10")!!, locked = true, source = "user")
        val narrow = RaVoiceProfile("vp_narrow", "bk", "c1", RaVoiceProfileKind.DISGUISE, "第5章", "", "男老年_02", "", VoiceProfileSelector.parseChapterRange("5")!!, locked = true, source = "user")
        val pickedNarrow = VoiceProfileSelector.select(listOf(defP, wide, narrow), chapterIndex = 4, paragraphIndex = 0, sliceNo = 1)
        // (c) Level-1 ra_segment_override.voiceProfileId
        val ch = chars.ensureCharacter("bk_l1", "张三", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit")
        val vpDef = RaVoiceProfile("vp_l1_def", "bk_l1", ch.id, RaVoiceProfileKind.DEFAULT, "本音", "", "v_def", "", "", locked = false)
        val vpSpec = RaVoiceProfile("vp_l1_spec", "bk_l1", ch.id, RaVoiceProfileKind.CUSTOM, "单句指定", "", "v_spec", "", "", locked = false)
        chars.saveVoiceProfile(vpDef); chars.saveVoiceProfile(vpSpec)
        val seg = RaSegment(
            id = "seg_1", analysisId = "a1", bookKey = "bk_l1", chapterIndex = 0, paragraphIndex = 0,
            start = 0, end = 4, chapterPosition = 0, text = "“你好”", roleType = SpeechRoleType.Character,
            seq = 1, localSpeakerId = "a1#L1", characterId = ch.id, surfaceName = "张三",
            source = SpeechResolutionSource.User, voiceProfileId = vpSpec.id, sliceNoStart = 1, sliceNoEnd = 1,
        )
        db.raBuildDao.upsertOverride(RaSegmentOverrideEntity("bk_l1", 0, 0, "0:0:4", ch.id, narrator = false, voiceProfileId = vpSpec.id))
        val voiceSource = object : SpeechVoiceSource {
            override suspend fun narrator() = ReadAloudVoice("v_nar", "旁白", "tts", "e", "s", "{}", "旁白")
            override suspend fun byTag(tag: String) = ReadAloudVoice(tag, tag, "tts", "e", "s", "{}", tag)
            override suspend fun defaultDialog(gender: String, seed: Int) = ReadAloudVoice("v_dlg", "默认", "tts", "e", "s", "{}", "默认")
        }
        val plan = BuildSpeechPlanUseCase(chars, voiceSource).invoke("bk_l1", listOf(seg))
        println("R2-07 fullBook=${pickedFull?.id} narrow=${pickedNarrow?.id} level1Voice=${plan.single().voice?.id}")
        assertEquals("manual locked full-book ('') profile must take effect", fullBookManual.id, pickedFull?.id)
        assertEquals("narrower locked chapter range (5) must win over wider (1-10)", narrow.id, pickedNarrow?.id)
        assertEquals("Level-1 segment voiceProfileId override must win over DEFAULT", "v_spec", plan.single().voice?.id)
    }

    // --- R2-08: D-grade rumor gender overwrites confirmed A-grade gender ---
    @Test fun r2_08_d_grade_gender_must_not_overwrite_confirmed_a_grade_gender() = runBlocking {
        val bookKey = "bk_gender_r2"
        val ch = chars.ensureCharacter(bookKey, "张三", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit")
        db.raCharacterDao.updateGenderFacts(ch.id, "男", "已确认", "A", System.currentTimeMillis())

        val raw = observe(
            people = listOf(
                person("L1", "张三", listOf(1), gender = """{"value":"女","state":"存疑","grade":"D","refs":[[1,1]]}"""),
            ),
        )
        val obs = ObservationContract.decode(raw, "c1", 1, mapOf(1 to "张三"))
        val text = BatchAnalysisRunner.ChapterText(0, "第1章", paras("“谣传他是女的。”"), "", "", "h2")
        val slices = ChapterSlicer.slice(text.paragraphs)
        val lines = ScriptContract.decode("""{"chapters":{"c1":{"lines":{"1":["张三","平静","自然朗读"]}}}}""", "c1", 1).lines
        val assembly = ScriptAssembly.assemble(text.paragraphs, slices, lines)
        val s2 = ObservationAdapter.toStage2Payload(obs, assembly, slices, 1)
        val aid = "a_gender_2"
        val ev = ObservationAssembly.buildEvidence(aid, bookKey, s2.evidence)
        val (attrs, rels) = ObservationAssembly.collectObservations(bookKey, 1, s2.speakers, mapOf("L1" to ch.id), ev)
        val analysis = RaAnalysis(aid, bookKey, "src", 1, "h2", SpeechAnalysisPipelineV4.RESOLVER_VERSION, RaAnalysisStatus.RESOLVED)
        val build = RaChapterBuild(bookKey, "src", 1, "h2", RaChapterState.IDENTITY_READY, aid)
        builds.saveAnalysisBundle(analysis, emptyList(), emptyList(), emptyList(), ev, build, attributes = attrs, relations = rels)
        val after = db.raCharacterDao.character(ch.id)!!
        println("R2-08 after gender=${after.gender} state=${after.genderState} grade=${after.genderGrade}")
        assertEquals("D-grade gender rumor must NOT overwrite A-grade confirmed 男", "男", after.gender)
    }

    // --- R2-09: S3 v1.1 decoder misses duplicate keys, accepts empty chapters={}, skips candidate anchor, and AI settings still shows old S3 prompt ---
    @Test fun r2_09_s3_v11_contract_guards_and_prompt_consistency() {
        val speaker = RaLocalSpeaker("a#L1", "a", "L1", listOf("青衣客"), "青衣客")
        val cardA = RaCharacterCard("c1", "张三", emptyList(), "核心", "男", "青年", 0, 0, emptyList(), emptyList(), emptyList(), emptyList())
        val cardB = RaCharacterCard("c2", "李四", emptyList(), "核心", "男", "青年", 0, 0, emptyList(), emptyList(), emptyList(), emptyList())
        val proofOnlySubject = RaEvidence("e1", "bk", "a", 1, 0, 0, 5, "青衣客就是张三", RaEvidenceType.ALIAS_EQUAL, subjectLocalId = speaker.id, objectText = "张三", verified = true, support = "DIRECT", assertion = "AFFIRM", grade = "A")
        val q = IdentityQuestion("Q1", "第1章", speaker, listOf(proofOnlySubject), "", listOf(cardA, cardB), independentNames = mapOf("c1" to setOf("张三"), "c2" to setOf("李四")))

        // (a) Duplicate verdict key inside v1.1 S3 JSON
        val dupRaw = """{"chapters":{"c1":{"decisions":[{"questionId":"Q1","verdict":"UNKNOWN","verdict":"SAME","candidateKey":"K1","proofKeys":["p1"],"confidence":0.95,"reason":"dup"}]}}}"""
        val dupOut = validateIdentityDecisions(dupRaw, listOf(q))

        // (b) Empty chapters={} missing decisions array
        val emptyOut = validateIdentityDecisions("""{"chapters":{}}""", listOf(q))

        // (c) SAME targeting K2 (李四) with proof only mentioning 张三 (zero candidate anchor for K2!)
        val wrongCandRaw = """{"chapters":{"c1":{"decisions":[{"questionId":"Q1","verdict":"SAME","candidateKey":"K2","proofKeys":["p1"],"confidence":0.95,"reason":"wrong"}]}}}"""
        val wrongCand = validateIdentityDecisions(wrongCandRaw, listOf(q)).data?.single()

        // (d) Settings defaultPrompt("resolve") & protocolExample("resolve")
        val uiPrompt = SpeechAnalysisPipelineV4.defaultPrompt("resolve")
        val uiExample = V4Prompts.protocolExample("resolve")

        println("R2-09 dupData=${dupOut.data} emptyData=${emptyOut.data} wrongCand=${wrongCand?.verdict}/${wrongCand?.characterId} uiPromptIsV11=${uiPrompt == FourStagePrompts.DEFAULT_S3} uiExampleHasChapters=${uiExample.contains("\"chapters\"")}")
        assertTrue("duplicate verdict key in S3 JSON must not accept SAME", dupOut.data == null || dupOut.data!!.single().verdict == RaVerdict.UNKNOWN)
        assertNull("empty chapters={} missing decisions array must reject envelope", emptyOut.data)
        assertEquals("SAME to K2 without candidate anchor for K2 must downgrade to UNKNOWN", RaVerdict.UNKNOWN, wrongCand?.verdict)
        assertEquals("settings default resolve prompt must match FourStagePrompts.DEFAULT_S3", FourStagePrompts.DEFAULT_S3, uiPrompt)
        assertTrue("settings resolve protocolExample must show v1.1 chapters envelope", uiExample.contains("\"chapters\""))
    }

    // --- R2-10a: S4 enqueueChapter silently drops new chapter when task is RUNNING ---
    @Test fun r2_10a_s4_enqueue_during_running_must_not_lose_new_chapter() = runBlocking {
        val actor = chars.ensureCharacter("bk_run", "柳砚", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity("a0", "bk_run", "src", 0, "h0", SpeechAnalysisPipelineV4.RESOLVER_VERSION, "RESOLVED"))
        db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("a0#L1", "a0", "L1", """["柳砚"]""", "柳砚", characterId = actor, resolution = "RESOLVED")))
        db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("e0", "bk_run", "a0", 1, 0, 0, 4, "渡口掌柜", "ATTRIBUTE", subjectLocalId = "a0#L1", objectText = "掌柜", groupKey = "IDENTITY", subKind = "职业", grade = "A", state = "已确认")))
        archives.enqueueChapter("bk_run", 0)
        // Simulate task claimed (RUNNING)
        db.raArchiveDao.claimTask("bk_run", actor, System.currentTimeMillis())
        assertEquals("RUNNING", db.raArchiveDao.task("bk_run", actor)?.status)

        // New chapter 1 arrives with APPEARANCE evidence while ch0 is RUNNING
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity("a1", "bk_run", "src", 1, "h1", SpeechAnalysisPipelineV4.RESOLVER_VERSION, "RESOLVED"))
        db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("a1#L1", "a1", "L1", """["柳砚"]""", "柳砚", characterId = actor, resolution = "RESOLVED")))
        db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("e1", "bk_run", "a1", 2, 0, 0, 4, "左眉有疤", "APPEARANCE", subjectLocalId = "a1#L1", objectText = "左眉有疤", groupKey = "APPEARANCE", subKind = "面部特征", grade = "A", state = "已确认")))
        archives.enqueueChapter("bk_run", 1)

        val task = db.raArchiveDao.task("bk_run", actor)!!
        println("R2-10a task after ch1 enqueue during RUNNING: status=${task.status} wm=${task.watermarkChapter} groups=${task.targetGroupsJson}")
        assertTrue("new chapter APPEARANCE group must be recorded even while prior S4 is RUNNING", task.targetGroupsJson.contains("APPEARANCE"))
        assertEquals("watermarkChapter must advance to 1", 1, task.watermarkChapter)
    }

    // --- R2-10b: S4 disabled/fenced mid-flight leaves task stuck in RUNNING instead of PENDING ---
    @Test fun r2_10b_s4_disabled_midflight_must_release_running_task_for_reenable() {
        val arrived = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        serve({ req ->
            arrived.complete(Unit)
            runBlocking { release.await() }
            val t = JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content"))
                .getJSONObject("chapters").getJSONObject("c1").getJSONArray("tasks").getJSONObject(0)
            JSONObject().put("chapters", JSONObject().put("c1", JSONObject().put("updates", JSONArray().put(
                JSONObject().put("taskKey", t.getString("taskKey")).put("group", "IDENTITY").put("title", "身份")
                    .put("operation", "summarize").put("summary", "掌柜")
                    .put("sentences", JSONArray().put(JSONObject().put("text", "掌柜。").put("proofKeys", JSONArray().put("p1"))))
                    .put("periods", JSONArray()),
            )))).toString() to false
        }) { url, _ ->
            runBlocking {
                val actor = chars.ensureCharacter("bk_dis", "柳砚", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
                db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity("ad0", "bk_dis", "src", 0, "h0", SpeechAnalysisPipelineV4.RESOLVER_VERSION, "RESOLVED"))
                db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("ad0#L1", "ad0", "L1", """["柳砚"]""", "柳砚", characterId = actor, resolution = "RESOLVED")))
                db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("ed0", "bk_dis", "ad0", 1, 0, 0, 4, "渡口掌柜", "ATTRIBUTE", subjectLocalId = "ad0#L1", objectText = "掌柜", groupKey = "IDENTITY", subKind = "职业", grade = "A", state = "已确认")))
                models.save(AiModelsConfig(listOf(ref(url).provider), listOf(ref(url).model), AiStageAssignments(archive = listOf("m"))))
                config.save(AnalysisConfigStore.Config(archiveEnabled = true))
                archives.enqueueChapter("bk_dis", 0)

                val job = async { archives.processPending() }
                arrived.await()
                config.save(AnalysisConfigStore.Config(archiveEnabled = false))
                release.complete(Unit)
                job.await()

                val taskAfterDisable = db.raArchiveDao.task("bk_dis", actor)!!
                config.save(AnalysisConfigStore.Config(archiveEnabled = true))
                val due = db.raArchiveDao.dueTasks(6, System.currentTimeMillis())
                println("R2-10b taskAfterDisable=${taskAfterDisable.status} dueImmediatelyAfterReenable=${due.size}")
                assertNotEquals("task must not remain stuck in RUNNING after disable/abort", "RUNNING", taskAfterDisable.status)
                assertEquals("task must be immediately consumable when re-enabled", 1, due.size)
            }
        }
    }

    // --- R2-10c: S4 locked archive entry causes infinite PENDING retry loop ---
    @Test fun r2_10c_s4_locked_group_must_not_loop_pending_forever() {
        serve({ req ->
            val t = JSONObject(req.getJSONArray("messages").getJSONObject(1).getString("content"))
                .getJSONObject("chapters").getJSONObject("c1").getJSONArray("tasks").getJSONObject(0)
            JSONObject().put("chapters", JSONObject().put("c1", JSONObject().put("updates", JSONArray().put(
                JSONObject().put("taskKey", t.getString("taskKey")).put("group", "IDENTITY").put("title", "身份")
                    .put("operation", "summarize").put("summary", "AI改写")
                    .put("sentences", JSONArray().put(JSONObject().put("text", "AI改写。").put("proofKeys", JSONArray().put("p1"))))
                    .put("periods", JSONArray()),
            )))).toString() to false
        }) { url, calls ->
            runBlocking {
                val actor = chars.ensureCharacter("bk_lock", "柳砚", "核心", "男", "青年", 0, emptyList(), "ACTIVE", "ai", "explicit").id
                db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity("al0", "bk_lock", "src", 0, "h0", SpeechAnalysisPipelineV4.RESOLVER_VERSION, "RESOLVED"))
                db.raBuildDao.upsertLocalSpeakers(listOf(RaLocalSpeakerEntity("al0#L1", "al0", "L1", """["柳砚"]""", "柳砚", characterId = actor, resolution = "RESOLVED")))
                db.raBuildDao.upsertEvidence(listOf(RaEvidenceEntity("el0", "bk_lock", "al0", 1, 0, 0, 4, "渡口掌柜", "ATTRIBUTE", subjectLocalId = "al0#L1", objectText = "掌柜", groupKey = "IDENTITY", subKind = "职业", grade = "A", state = "已确认")))
                // User locks IDENTITY archive entry using the exact production archiveEntryId
                val realEntryId = "ae_" + SpeechIdentity.cachedBodyHash("bk_lock|$actor|IDENTITY").take(32)
                db.raArchiveDao.upsertEntry(RaArchiveEntryEntity(realEntryId, "bk_lock", actor, "IDENTITY", "用户标题", "用户锁内容", "[]", "[]", "user", "A", "用户编辑", locked = true, updatedBy = "用户"))
                models.save(AiModelsConfig(listOf(ref(url).provider), listOf(ref(url).model), AiStageAssignments(archive = listOf("m"))))
                config.save(AnalysisConfigStore.Config(archiveEnabled = true))
                archives.enqueueChapter("bk_lock", 0)

                archives.processPending()
                val task1 = db.raArchiveDao.task("bk_lock", actor)!!
                archives.processPending()
                println("R2-10c calls=${calls.get()} task1Status=${task1.status} err=${task1.lastError}")
                assertEquals("locked group must NOT leave task stuck in PENDING re-calling AI forever", "DONE", task1.status)
            }
        }
    }

    // --- R2-11: VoiceStateBinder still drops evidenceIds & continuity ---
    @Test fun r2_11_voice_state_binder_must_pass_evidence_ids() {
        val voice = VoiceObs(
            sub = "L1", kind = "DISGUISE", label = "老者变声",
            targetGender = "男", targetAgeBand = "老年", targetRoleType = "核心",
            targetKey = null, apply = listOf(1..1), ev = EvidenceMap(mapOf("A" to listOf(1))),
            continuity = "continues",
        )
        val slices = listOf(ChapterSlice(1, 0, 1, 0, 5, "“老夫来了”"))
        val specs = VoiceStateBinder.specs(listOf(voice), mapOf("L1" to "chr_1"), slices)
        println("R2-11 spec=${specs.singleOrNull()}")
        assertTrue("VoiceStateSpec must carry non-empty evidenceIds from voice.refs", specs.single().evidenceIds.isNotEmpty())
    }

    // --- R2-12: EditVoiceRange dialog prefills raw JSON which parseChapterRange immediately rejects ---
    @Test fun r2_12_edit_voice_range_roundtrip_from_stored_rangeJson() {
        val stored = VoiceProfileSelector.parseChapterRange("2-3")!!
        // CharacterDetailScreen.kt:1055 sets rangeEditDraft = profile.rangeJson, then EditVoiceRange calls parseChapterRange(rangeEditDraft)
        val reParsed = VoiceProfileSelector.parseChapterRange(stored)
        println("R2-12 stored=$stored reParsed=$reParsed")
        assertNotNull("re-saving an unmodified existing chapter rangeJson must succeed (or UI must format stored rangeJson back to '2-3')", reParsed)
    }

    // --- R2-13: Singleton RaVoiceAuditionRepository holds released MediaPlayer after first screen closes ---
    @Test fun r2_13_audition_repository_must_remain_usable_after_release() {
        val repo = RaVoiceAuditionRepository(app, ReadAloudVoicePoolRepository(app))
        fun retainedPlayers(): List<Any> = RaVoiceAuditionRepository::class.java.declaredFields.mapNotNull { f ->
            f.isAccessible = true
            when (val v = f.get(repo)) {
                is android.media.MediaPlayer -> v
                is Lazy<*> -> if (v.isInitialized()) v.value as? android.media.MediaPlayer else null
                is java.util.concurrent.atomic.AtomicReference<*> -> v.get() as? android.media.MediaPlayer
                else -> null
            }
        }
        repo.release()
        val afterRelease = retainedPlayers()
        println("R2-13 retainedReleasedPlayersAfterRelease=${afterRelease.size}")
        assertTrue(
            "singleton RaVoiceAuditionRepository must drop/null MediaPlayer on release() instead of retaining a permanently released instance",
            afterRelease.isEmpty(),
        )
    }

    // --- R2-14: Positive sanity control (R1 fixed items hold cleanly on this harness) ---
    @Test fun r2_14_sanity_valid_v5_package_roundtrip_with_valid_png_passes() = runBlocking {
        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        val png = out.toByteArray()
        val ch = RaCharacterEntity(id = "chr_ok", bookKey = "bookOk", displayName = "正常人", gender = "男", ageBand = "青年", status = "ACTIVE", firstChapter = 0, lastChapter = 0)
        val pkg = ExportPackageV5(
            books = listOf(
                ExportBookV5(
                    bookKey = "bookOk",
                    characters = listOf(ch),
                    portraits = listOf(ExportPortraitV5("chr_ok", sha256(png), Base64.getEncoder().encodeToString(png))),
                ),
            ),
        )
        val (ok, msg) = maintenance.importBooksJson(ByteArrayInputStream(RaJsonCodec.encode(pkg).toByteArray()))
        println("R2-14 sanity PNG import=($ok,$msg)")
        assertTrue("valid PNG v5 package must import cleanly: $msg", ok)
    }
}
