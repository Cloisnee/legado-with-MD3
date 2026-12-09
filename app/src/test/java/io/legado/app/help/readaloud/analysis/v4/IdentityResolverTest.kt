package io.legado.app.help.readaloud.analysis.v4

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaEvidenceEntity
import io.legado.app.data.repository.RaCharacterRepository
import io.legado.app.data.repository.WordLibraryRepository
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaEvidenceScope
import io.legado.app.domain.model.readaloud.v4.RaEvidenceType
import io.legado.app.domain.model.readaloud.v4.RaLocalMention
import io.legado.app.domain.model.readaloud.v4.RaLocalSpeaker
import io.legado.app.domain.model.readaloud.v4.RaResolution
import io.legado.app.domain.model.readaloud.v4.RaVerdict
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class IdentityResolverTest {

    private lateinit var db: AppDatabase
    private lateinit var characters: RaCharacterRepository
    private lateinit var resolver: IdentityResolver

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val wordLibrary = WordLibraryRepository(context)
        characters = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, wordLibrary)
        resolver = IdentityResolver(characters, wordLibrary)
    }

    @After
    fun tearDown() = db.close()

    private fun speaker(
        analysisId: String,
        localKey: String,
        primary: String,
        names: List<String>,
        chapter: Int,
        roleType: String = "核心",
        batchEntityId: String? = null,
    ) = RaLocalSpeaker(
        id = "$analysisId#$localKey",
        analysisId = analysisId,
        localKey = localKey,
        surfaceNames = (names + primary).distinct(),
        primaryName = primary,
        roleType = roleType,
        gender = "男",
        ageBand = "男青年",
        batchEntityId = batchEntityId,
    )

    @Test
    fun `linked speaker writes new alias so next chapter links back`() = runBlocking {
        val bookKey = "bk_test"
        val first = resolver.resolve(bookKey, 0, speaker("a1", "L1", "沈孤鸿", emptyList(), 0))
        val second = resolver.resolve(
            bookKey,
            4,
            speaker("a2", "L1", "沈孤鸿", listOf("沈七"), 4),
        )
        assertEquals(first.characterId, second.characterId)
        assertTrue(characters.aliasesOf(first.characterId).any { it.surface == "沈七" })

        val third = resolver.resolve(bookKey, 8, speaker("a3", "L1", "沈七", emptyList(), 8))
        assertEquals(first.characterId, third.characterId)
        assertEquals(1, characters.characters(bookKey).size)
    }

    @Test
    fun `generic names never trigger a link by themselves`() = runBlocking {
        val bookKey = "bk_generic"
        resolver.resolve(bookKey, 0, speaker("a1", "L1", "师兄", emptyList(), 0))
        resolver.resolve(bookKey, 1, speaker("a2", "L1", "师兄", emptyList(), 1))
        // 泛称不参与链接；V4-1 每章各自新建（路人），但不会因“泛称命中”误并到核心人物
        assertEquals(2, characters.characters(bookKey).size)
    }

    @Test
    fun `multiple candidates without arbiter create independent provisional`() = runBlocking {
        val bookKey = "bk_multi"
        val a = characters.ensureCharacter(
            bookKey, "甲", "核心", "男", "男青年", 0, listOf("老三"), "ACTIVE", "ai", "inferred",
        )
        characters.ensureCharacter(
            bookKey, "乙", "核心", "男", "男青年", 1, listOf("老三"), "ACTIVE", "ai", "inferred",
        )
        repeat(5) { chapter ->
            val result = resolver.resolve(
                bookKey,
                chapter + 10,
                speaker("a${chapter + 10}", "L1", "老三", emptyList(), chapter + 10),
            )
            // A 策略：多候选且无裁决能力时不把未知者吸附到已有 ACTIVE
            assertTrue(result.characterId != a.id)
            assertEquals(RaResolution.PROVISIONAL, result.resolution)
        }
    }

    private fun evidence(
        bookKey: String,
        speaker: RaLocalSpeaker,
        type: RaEvidenceType,
        objectText: String,
        assertion: String = "AFFIRM",
    ) = RaEvidence(
        id = "ev_${type.storageValue}_${speaker.analysisId}_${speaker.localKey}",
        bookKey = bookKey,
        analysisId = speaker.analysisId,
        sourceChapter = 99,
        paragraphIndex = 0,
        start = 0,
        end = 1,
        excerpt = if (type == RaEvidenceType.ALIAS_EQUAL) "${speaker.primaryName}就是$objectText" else "原文",
        type = type,
        subjectLocalId = speaker.id,
        objectText = objectText,
        scope = RaEvidenceScope.MAIN_TEXT,
        verified = true,
        assertion = assertion,
    )

    /**
     * 2026-12-04 验收协议升级（P0-2）：SAME 裁决现在要求两端证物——本地章内证物 + 可查活的历史档案证物
     * （`IdentityResolver.applyChapter` 的 `live` 校验）。这里插入一条历史章的分析/发布记录与证据行，
     * 供 `liveEvidenceByIds` 命中。断言目标不变：有效的双端证据才允许链接到既有候选人。
     */
    private suspend fun remoteEvidence(bookKey: String, id: String, name: String): RaEvidence {
        db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity("hist", bookKey, "src", 0, "h", "v", "RESOLVED"))
        db.raBuildDao.upsertBuild(RaChapterBuildEntity(bookKey, "src", 0, "h", "IDENTITY_READY", "hist"))
        db.raBuildDao.upsertEvidence(
            listOf(
                RaEvidenceEntity(
                    id = id, bookKey = bookKey, analysisId = "hist", sourceChapter = 0, paragraphIndex = 0,
                    start = 0, end = name.length, excerpt = "${name}推开院门", type = "ALIAS_EQUAL",
                    objectText = name, scope = "MAIN_TEXT", verified = true, assertion = "AFFIRM", support = "DIRECT",
                ),
            ),
        )
        return RaEvidence(
            id = id, bookKey = bookKey, analysisId = "hist", sourceChapter = 0, paragraphIndex = 0,
            start = 0, end = name.length, excerpt = "${name}推开院门", type = RaEvidenceType.ALIAS_EQUAL,
            objectText = name, scope = RaEvidenceScope.MAIN_TEXT, verified = true,
        )
    }

    private fun fakeArbiter(answer: (String) -> IdentityAnswer) = object : IdentityArbiter {
        override suspend fun decide(
            bookKey: String,
            questions: List<IdentityQuestion>,
        ): List<IdentityAnswer> = questions.map { answer(it.key) }
    }

    @Test
    fun `alias equal evidence links existing character`() = runBlocking {
        val bookKey = "bk_evidence"
        val existing = characters.ensureCharacter(
            bookKey, "沈孤鸿", "核心", "男", "男青年", 0, listOf("青衫客"), "ACTIVE", "ai", "inferred",
        )
        val speaker = speaker("a1", "L1", "沈七", emptyList(), 99)
        val result = resolver.resolveChapter(
            bookKey = bookKey,
            chapterIndex = 99,
            chapterLabel = "第100章",
            speakers = listOf(speaker),
            mentions = emptyList(),
            evidence = listOf(evidence(bookKey, speaker, RaEvidenceType.ALIAS_EQUAL, "青衫客")),
        )
        assertEquals(existing.id, result.resolutions["L1"]?.characterId)
    }

    @Test
    fun `contradiction blocks fast link`() = runBlocking {
        val bookKey = "bk_contra"
        val existing = characters.ensureCharacter(
            bookKey, "沈孤鸿", "核心", "男", "男青年", 0, listOf("沈七"), "ACTIVE", "ai", "inferred",
        )
        val speaker = speaker("a1", "L1", "沈七", emptyList(), 99)
        val result = resolver.resolveChapter(
            bookKey = bookKey,
            chapterIndex = 99,
            chapterLabel = "第100章",
            speakers = listOf(speaker),
            mentions = emptyList(),
            evidence = listOf(evidence(bookKey, speaker, RaEvidenceType.CONTRADICTION, "沈孤鸿")),
        )
        assertTrue(result.resolutions["L1"]?.characterId != existing.id)
    }

    @Test
    fun `same verdict links the chosen candidate`() = runBlocking {
        val bookKey = "bk_same"
        val target = characters.ensureCharacter(
            bookKey, "沈孤鸿", "核心", "男", "男青年", 0, listOf("青衫客"), "ACTIVE", "ai", "inferred",
        )
        characters.ensureCharacter(
            bookKey, "林雪儿", "核心", "女", "少女", 1, listOf("青衫客"), "ACTIVE", "ai", "inferred",
        )
        val spk = speaker("a1", "L1", "青衫客", emptyList(), 99)
        val localEv = evidence(bookKey, spk, RaEvidenceType.ALIAS_EQUAL, "沈孤鸿")
        val remoteEv = remoteEvidence(bookKey, "remote_same", "沈孤鸿")
        val resolverWithArbiter = IdentityResolver(
            characters,
            WordLibraryRepository(ApplicationProvider.getApplicationContext<Application>()),
            CharacterCardProjector(),
            fakeArbiter { key ->
                IdentityAnswer(key, RaVerdict.SAME, target.id, 0.9f, "证据充分", emptyList(),
                    evidenceIds = listOf(localEv.id, remoteEv.id))
            },
        )
        val result = resolverWithArbiter.resolveChapter(
            bookKey = bookKey,
            chapterIndex = 99,
            chapterLabel = "第100章",
            speakers = listOf(spk),
            mentions = emptyList(),
            evidence = listOf(localEv),
        )
        assertEquals(target.id, result.resolutions["L1"]?.characterId)
    }

    @Test
    fun `different verdict creates new character and cannot links`() = runBlocking {
        val bookKey = "bk_diff"
        // 共享别名「阿七」但主名不同；本地反证指向被否定者的主名「沈孤鸿」。
        // 注意：不能用「青衫客」这类泛称做共享别名——词库会把它按泛称过滤，既不参与召回也不入强名集。
        val a = characters.ensureCharacter(
            bookKey, "沈孤鸿", "核心", "男", "男青年", 0, listOf("阿七"), "ACTIVE", "ai", "inferred",
        )
        characters.ensureCharacter(
            bookKey, "林雪儿", "核心", "女", "少女", 1, listOf("林姑娘"), "ACTIVE", "ai", "inferred",
        )
        val spk = speaker("a1", "L1", "阿七", emptyList(), 99)
        val localEv = evidence(bookKey, spk, RaEvidenceType.CONTRADICTION, "沈孤鸿", assertion = "DENY")
        val resolverWithArbiter = IdentityResolver(
            characters,
            WordLibraryRepository(ApplicationProvider.getApplicationContext<Application>()),
            CharacterCardProjector(),
            fakeArbiter { key ->
                IdentityAnswer(key, RaVerdict.DIFFERENT, a.id, 0.9f, "明确不是同一人", emptyList(),
                    evidenceIds = listOf(localEv.id))
            },
        )
        val result = resolverWithArbiter.resolveChapter(
            bookKey = bookKey,
            chapterIndex = 99,
            chapterLabel = "第100章",
            speakers = listOf(spk),
            mentions = emptyList(),
            evidence = listOf(localEv),
        )
        val created = result.resolutions["L1"]?.characterId
        assertTrue(created != null && created != a.id)
        assertTrue(
            characters.linksOfBook(bookKey).any {
                it.kind == io.legado.app.domain.model.readaloud.v4.RaLinkKind.CANNOT &&
                    (it.aCharacterId == created || it.bCharacterId == created)
            },
        )
    }

    @Test
    fun `unknown verdict creates a provisional character`() = runBlocking {
        val bookKey = "bk_unknown"
        characters.ensureCharacter(
            bookKey, "沈孤鸿", "核心", "男", "男青年", 0, listOf("青衫客"), "ACTIVE", "ai", "inferred",
        )
        characters.ensureCharacter(
            bookKey, "林雪儿", "核心", "女", "少女", 1, listOf("青衫客"), "ACTIVE", "ai", "inferred",
        )
        val resolverWithArbiter = IdentityResolver(
            characters,
            WordLibraryRepository(ApplicationProvider.getApplicationContext<Application>()),
            null,
            fakeArbiter { key ->
                IdentityAnswer(key, RaVerdict.UNKNOWN, null, 0.4f, "证据不足", emptyList())
            },
        )
        val speaker = speaker("a1", "L1", "青衫客", emptyList(), 99)
        val result = resolverWithArbiter.resolveChapter(
            bookKey = bookKey,
            chapterIndex = 99,
            chapterLabel = "第100章",
            speakers = listOf(speaker),
            mentions = emptyList(),
            evidence = emptyList(),
        )
        assertEquals(RaResolution.PROVISIONAL, result.resolutions["L1"]?.resolution)
        assertEquals("PROVISIONAL", characters.character(result.resolutions["L1"]!!.characterId)?.status?.storageValue)
    }

    @Test
    fun `two same-name speakers in one chapter stay two characters`() = runBlocking {
        val bookKey = "bk_same_chapter"
        val existing = characters.ensureCharacter(
            bookKey, "沈七", "核心", "男", "男青年", 0, emptyList(), "ACTIVE", "ai", "inferred",
        )
        val result = resolver.resolveChapter(
            bookKey = bookKey,
            chapterIndex = 1,
            chapterLabel = "第2章",
            speakers = listOf(
                speaker("a1", "L1", "沈七", emptyList(), 1),
                speaker("a1", "L2", "沈七", emptyList(), 1),
            ),
            mentions = emptyList(),
            evidence = emptyList(),
        )
        assertEquals(existing.id, result.resolutions["L1"]?.characterId)
        assertTrue(result.resolutions["L2"]?.characterId != existing.id)
    }

    @Test
    fun `relation target is not a candidate for the speaker`() = runBlocking {
        val bookKey = "bk_relation"
        val target = characters.ensureCharacter(
            bookKey, "林雪儿", "核心", "女", "少女", 0, emptyList(), "ACTIVE", "ai", "inferred",
        )
        val speaker = speaker("a1", "L1", "师兄", emptyList(), 1)
        val result = resolver.resolveChapter(
            bookKey = bookKey,
            chapterIndex = 1,
            chapterLabel = "第2章",
            speakers = listOf(speaker),
            mentions = emptyList(),
            evidence = listOf(evidence(bookKey, speaker, RaEvidenceType.RELATION, "林雪儿|师兄妹")),
        )
        assertTrue(result.resolutions["L1"]?.characterId != target.id)
    }

    @Test
    fun `ambiguous mention does not attach aliases to an arbitrary character`() = runBlocking {
        val bookKey = "bk_mention"
        characters.ensureCharacter(
            bookKey, "沈孤鸿", "核心", "男", "男青年", 0, listOf("沈公子"), "ACTIVE", "ai", "inferred",
        )
        characters.ensureCharacter(
            bookKey, "沈孤雁", "核心", "男", "男青年", 0, listOf("沈公子"), "ACTIVE", "ai", "inferred",
        )
        val mention = RaLocalMention(
            id = "a5#M1",
            analysisId = "a5",
            localKey = "M1",
            surfaceNames = listOf("沈公子", "沈大侠"),
            primaryName = "沈公子",
        )
        resolver.resolveChapter(
            bookKey = bookKey,
            chapterIndex = 5,
            chapterLabel = "第6章",
            speakers = listOf(speaker("a5", "L1", "路人甲", emptyList(), 5)),
            mentions = listOf(mention),
            evidence = emptyList(),
        )
        assertTrue(characters.charactersRaw(bookKey).none { c ->
            characters.aliasesOf(c.id).any { it.surface == "沈大侠" }
        })
    }

    @Test
    fun `different verdict writes cannot and stops repeated arbitration`() = runBlocking {
        val bookKey = "bk_cannot"
        // 两人主名不同、共享称呼「阿七」：可进入仲裁且能指定被否定的 target。
        val a = characters.ensureCharacter(
            bookKey, "沈孤鸿", "核心", "男", "男青年", 0, listOf("阿七"), "ACTIVE", "ai", "inferred",
        )
        characters.ensureCharacter(
            bookKey, "林雪儿", "核心", "女", "少女", 1, listOf("林姑娘"), "ACTIVE", "ai", "inferred",
        )
        var asked = 0
        var currentEvidenceId = ""
        val arbiter = fakeArbiter { key ->
            asked++
            IdentityAnswer(key, RaVerdict.DIFFERENT, a.id, 0.9f, "不同人", emptyList(),
                evidenceIds = listOf(currentEvidenceId))
        }
        val withArbiter = IdentityResolver(
            characters,
            WordLibraryRepository(ApplicationProvider.getApplicationContext<Application>()),
            CharacterCardProjector(),
            arbiter,
        )
        // P0-2 协议升级：DIFFERENT 需指定被否定的目标并给出本地反证（CONTRADICTION+DENY）。
        val spk3 = speaker("a2", "L1", "阿七", emptyList(), 2)
        val ev3 = evidence(bookKey, spk3, RaEvidenceType.CONTRADICTION, "沈孤鸿", assertion = "DENY")
        currentEvidenceId = ev3.id
        val first = withArbiter.resolveChapter(
            bookKey, 2, "第3章", listOf(spk3),
            emptyList(), listOf(ev3),
        )
        val created = first.resolutions["L1"]!!.characterId
        // 第二次出场：前台带上已建立的人物外键，CANNOT 约束应阻止再次把「阿七」仲裁回沈孤鸿。
        val spk4 = speaker("a3", "L1", "阿七", emptyList(), 3).copy(characterId = created)
        val ev4 = evidence(bookKey, spk4, RaEvidenceType.CONTRADICTION, "沈孤鸿", assertion = "DENY")
        currentEvidenceId = ev4.id
        val second = withArbiter.resolveChapter(
            bookKey, 3, "第4章", listOf(spk4),
            emptyList(), listOf(ev4),
        )
        assertTrue(second.resolutions["L1"]?.characterId != a.id)
        assertEquals(1, asked)
        assertTrue(characters.linksOfBook(bookKey).any { it.kind == io.legado.app.domain.model.readaloud.v4.RaLinkKind.CANNOT && (it.aCharacterId == a.id || it.bCharacterId == a.id) })
    }

    @Test
    fun `cannot pair appearing in same chapter links each original character`() = runBlocking {
        val bookKey = "bk_cannot_same_chapter"
        val a = characters.ensureCharacter(
            bookKey, "沈孤鸿", "核心", "男", "男青年", 0, emptyList(), "ACTIVE", "ai", "inferred",
        )
        val b = characters.ensureCharacter(
            bookKey, "林雪儿", "核心", "女", "少女", 1, emptyList(), "ACTIVE", "ai", "inferred",
        )
        characters.saveCannotLink(bookKey, a.id, b.id, "user")
        val result = resolver.resolveChapter(
            bookKey, 2, "第3章",
            listOf(speaker("a2", "L1", "沈孤鸿", emptyList(), 2), speaker("a2", "L2", "林雪儿", emptyList(), 2)),
            emptyList(), emptyList(),
        )
        assertEquals(a.id, result.resolutions["L1"]?.characterId)
        assertEquals(b.id, result.resolutions["L2"]?.characterId)
    }

    @Test
    fun `second same-name speaker in one chapter stays provisional`() = runBlocking {
        val bookKey = "bk_same_chapter_provisional"
        val existing = characters.ensureCharacter(
            bookKey, "沈七", "核心", "男", "男青年", 0, emptyList(), "ACTIVE", "ai", "inferred",
        )
        val result = resolver.resolveChapter(
            bookKey, 1, "第2章",
            listOf(speaker("a1", "L1", "沈七", emptyList(), 1), speaker("a1", "L2", "沈七", emptyList(), 1)),
            emptyList(), emptyList(),
        )
        assertEquals(existing.id, result.resolutions["L1"]?.characterId)
        assertEquals(RaResolution.PROVISIONAL, result.resolutions["L2"]?.resolution)
    }

    @Test
    fun `unknown same-name group does not grow after recheck limit`() = runBlocking {
        val bookKey = "bk_unknown_group"
        characters.ensureCharacter(
            bookKey, "沈七", "核心", "男", "男青年", 0, emptyList(), "ACTIVE", "ai", "inferred",
        )
        characters.ensureCharacter(
            bookKey, "沈七", "核心", "男", "男青年", 1, emptyList(), "ACTIVE", "ai", "inferred",
        )
        val arbiter = fakeArbiter { key ->
            IdentityAnswer(key, RaVerdict.UNKNOWN, null, 0.3f, "不确定", emptyList())
        }
        val withArbiter = IdentityResolver(
            characters,
            WordLibraryRepository(ApplicationProvider.getApplicationContext<Application>()),
            CharacterCardProjector(),
            arbiter,
        )
        repeat(8) { chapter ->
            withArbiter.resolveChapter(
                bookKey, chapter + 2, "第${chapter + 3}章",
                listOf(speaker("a${chapter + 2}", "L1", "沈七", emptyList(), chapter + 2)),
                emptyList(), emptyList(),
            )
        }
        assertTrue(characters.provisionalCharacters(bookKey).size <= 1)
    }

    @Test
    fun `passerby with same name in two chapters creates two characters`() = runBlocking {
        val bookKey = "bk_passersby"
        val first = resolver.resolve(
            bookKey, 0, speaker("p1", "L1", "弟子A", emptyList(), 0, roleType = "路人"),
        )
        val second = resolver.resolve(
            bookKey, 1, speaker("p2", "L1", "弟子A", emptyList(), 1, roleType = "路人"),
        )
        assertTrue(first.characterId != second.characterId)
        assertEquals(2, characters.characters(bookKey).size)
    }

    @Test
    fun `passerby still links on explicit alias equal evidence`() = runBlocking {
        val bookKey = "bk_passersby_alias"
        val existing = characters.ensureCharacter(
            bookKey, "沈孤鸿", "核心", "男", "男青年", 0, listOf("青衫客"), "ACTIVE", "ai", "inferred",
        )
        val passerby = speaker("p1", "L1", "店伙计", emptyList(), 99, roleType = "路人")
        val result = resolver.resolveChapter(
            bookKey = bookKey,
            chapterIndex = 99,
            chapterLabel = "第100章",
            speakers = listOf(passerby),
            mentions = emptyList(),
            evidence = listOf(evidence(bookKey, passerby, RaEvidenceType.ALIAS_EQUAL, "青衫客")),
        )
        assertEquals(existing.id, result.resolutions["L1"]?.characterId)
    }

    @Test
    fun `batch entity links across chapters as one character`() = runBlocking {
        val bookKey = "bk_batch_entity"
        val first = speaker("c1", "B1", "青衫客", emptyList(), 92, batchEntityId = "B1")
        val second = speaker("c2", "B1", "沈孤鸿", emptyList(), 93, batchEntityId = "B1")
        val out = resolver.resolveBatch(
            bookKey,
            listOf(
                IdentityResolver.BatchChapterInput(92, "第93章", listOf(first), emptyList(), batchId = "batch-1"),
                IdentityResolver.BatchChapterInput(93, "第94章", listOf(second), emptyList(), batchId = "batch-1"),
            ),
        )
        assertEquals(1, characters.characters(bookKey).size)
        assertEquals(out[first.id]?.characterId, out[second.id]?.characterId)
    }

    @Test
    fun `ambiguous batch peer cannot bypass a user cannot link`() = runBlocking {
        val book = "bk_batch_cannot"
        suspend fun person(name: String) = characters.ensureCharacter(
            book, name, "核心", "男", "男青年", 0, listOf("蒙面客"), "ACTIVE", "user", "default",
        )
        val a = person("张三")
        val b = person("李四")
        characters.saveCannotLink(book, a.id, b.id, "user")
        val first = speaker("c1", "B1", "张三", emptyList(), 0, batchEntityId = "B1").copy(
            characterId = a.id, resolution = RaResolution.RESOLVED,
        )
        val second = speaker("c2", "B1", "蒙面客", emptyList(), 1, batchEntityId = "B1")
        val resolved = resolver.resolveBatch(book, listOf(
            IdentityResolver.BatchChapterInput(0, "第1章", listOf(first), emptyList(), batchId = "response", publish = false),
            IdentityResolver.BatchChapterInput(1, "第2章", listOf(second), emptyList(), batchId = "response"),
        ))
        assertEquals(a.id, resolved.getValue(first.id).characterId)
        assertTrue(resolved.getValue(second.id).characterId != a.id)
        assertEquals("user", characters.linksOfBook(book).single().source)
    }

    @Test
    fun `batch passersby with same name get separate characters`() = runBlocking {
        val bookKey = "bk_batch_passersby"
        val first = speaker("p1", "B1", "弟子A", emptyList(), 0, roleType = "路人", batchEntityId = "B1")
        val second = speaker("p2", "B2", "弟子A", emptyList(), 1, roleType = "路人", batchEntityId = "B2")
        val out = resolver.resolveBatch(
            bookKey,
            listOf(
                IdentityResolver.BatchChapterInput(0, "第1章", listOf(first), emptyList()),
                IdentityResolver.BatchChapterInput(1, "第2章", listOf(second), emptyList()),
            ),
        )
        assertTrue(out[first.id]?.characterId != out[second.id]?.characterId)
        assertEquals(2, characters.characters(bookKey).size)
    }
    @Test
    fun `parallel chapters publish one core identity and one default profile`() = runBlocking {
        val bookKey = "bk_concurrent"
        val results = kotlinx.coroutines.coroutineScope {
            (0..3).map { chapter ->
                async(kotlinx.coroutines.Dispatchers.Default) {
                    resolver.resolve(bookKey, chapter,
                        speaker("parallel$chapter", "L1", "沈孤鸿", emptyList(), chapter))
                }
            }.map { it.await() }
        }
        assertEquals(1, results.map { it.characterId }.distinct().size)
        assertEquals(1, characters.characters(bookKey).size)
        val casting = VoiceCastingService(
            io.legado.app.data.repository.ReadAloudVoicePoolRepository(ApplicationProvider.getApplicationContext()),
            characters,
        )
        kotlinx.coroutines.coroutineScope {
            results.map { result ->
                async(kotlinx.coroutines.Dispatchers.Default) {
                    casting.ensureDefaultProfiles(bookKey, listOf(characters.character(result.characterId)!!), "并发章")
                }
            }.forEach { it.await() }
        }
        assertEquals(1, characters.voiceProfiles(bookKey).size)
    }

    @Test
    fun `same bkey in same response never merges passersby across chapters`() = runBlocking {
        val first = speaker("p1", "B1", "弟子A", emptyList(), 2, "路人", "response#B1")
        val second = speaker("p2", "B1", "弟子A", emptyList(), 5, "路人", "response#B1")
        val out = resolver.resolveBatch("bk_road_same_key", listOf(
            IdentityResolver.BatchChapterInput(2, "第3章", listOf(first), emptyList()),
            IdentityResolver.BatchChapterInput(5, "第6章", listOf(second), emptyList()),
        ))
        assertTrue(out[first.id]?.characterId != out[second.id]?.characterId)
        val names = characters.charactersRaw("bk_road_same_key").map { it.displayName }.toSet()
        assertEquals(setOf("弟子A【第3章】", "弟子A【第6章】"), names)
    }

    @Test
    fun `identity published between fast lookup and recall links before entering unknown arbitration`() = runBlocking {
        val bookKey = "bk_publish_during_recall"
        var aliasLookups = 0
        var publishedId: String? = null
        val gateway = object : io.legado.app.domain.gateway.RaCharacterGateway by characters {
            override suspend fun charactersByAliases(
                bookKey: String,
                normalizedNames: Collection<String>,
            ): List<io.legado.app.domain.model.readaloud.v4.RaCharacterAlias> {
                aliasLookups++
                if (aliasLookups == 2) {
                    // 第1次快链查询为空，第2次（召回）前模拟另一章刚完成原子发布。
                    publishedId = characters.ensureCharacter(
                        bookKey, "沈孤鸿", "核心", "男", "男青年", 0,
                        emptyList(), "ACTIVE", "ai", "default",
                    ).id
                }
                return characters.charactersByAliases(bookKey, normalizedNames)
            }
        }
        val localResolver = IdentityResolver(
            gateway, WordLibraryRepository(ApplicationProvider.getApplicationContext<Application>()),
        )
        val result = localResolver.resolve(bookKey, 1,
            speaker("published-second", "L1", "沈孤鸿", emptyList(), 1))
        assertEquals(publishedId, result.characterId)
        assertEquals(RaResolution.RESOLVED, result.resolution)
        assertEquals(1, characters.charactersRaw(bookKey).size)
        assertTrue(characters.provisionalCharacters(bookKey).isEmpty())
    }

    @Test
    fun `chapter mention equality links the speaker before allocation`() = runBlocking {
        val bookKey = "bk_mention_alias"
        val zhang = characters.ensureCharacter(
            bookKey, "张三", "核心", "男", "男青年", 0,
            listOf("张三"), "ACTIVE", "ai", "default",
        )
        val mention = RaLocalMention(
            id = "a5#M1",
            analysisId = "a5",
            localKey = "M1",
            surfaceNames = listOf("张三"),
            primaryName = "张三",
        )
        val evidence = listOf(
            RaEvidence(
                id = "e1", bookKey = bookKey, analysisId = "a5", sourceChapter = 5,
                paragraphIndex = 3, start = 0, end = 9, excerpt = "原来张三就是青衣客。",
                type = RaEvidenceType.ALIAS_EQUAL, subjectLocalId = "a5#M1", objectText = "青衣客",
                verified = true, assertion = "AFFIRM", support = "DIRECT", grade = "A",
                anchorsJson = """[{"at":"p4","p":3,"start":0,"end":9,"quote":"原来张三就是青衣客。","kind":"ALIAS_EQUAL","subject":"张三"}]""",
            ),
            // ObservationProjection 对 M→s 的对称等价会给发话人补同源同锚证据（生产路径自动生成）。
            RaEvidence(
                id = "e2", bookKey = bookKey, analysisId = "a5", sourceChapter = 5,
                paragraphIndex = 3, start = 0, end = 9, excerpt = "原来张三就是青衣客。",
                type = RaEvidenceType.ALIAS_EQUAL, subjectLocalId = "a5#L1", objectText = "张三",
                verified = true, assertion = "AFFIRM", support = "DIRECT", grade = "A",
                anchorsJson = """[{"at":"p4","p":3,"start":0,"end":9,"quote":"原来张三就是青衣客。","kind":"ALIAS_EQUAL","subject":"青衣客"}]""",
            ),
        )
        resolver.resolveChapter(
            bookKey = bookKey,
            chapterIndex = 4,
            chapterLabel = "第5章",
            speakers = listOf(speaker("a5", "L1", "青衣客", emptyList(), 4)),
            mentions = listOf(mention),
            evidence = evidence,
        )
        val rows = characters.charactersRaw(bookKey).filter { it.status == io.legado.app.domain.model.readaloud.v4.RaCharacterStatus.ACTIVE }
        assertEquals("M1 与 s1 必须收敛为同一 characterId", 1, rows.size)
        assertEquals(zhang.id, rows.single().id)
    }

}
