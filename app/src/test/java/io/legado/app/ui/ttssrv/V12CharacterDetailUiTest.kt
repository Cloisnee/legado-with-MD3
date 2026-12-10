package io.legado.app.ui.ttssrv

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.*
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.readaloud.RaArchiveEntryEntity
import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.data.entities.readaloud.RaChapterAnalysisEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaEvidenceEntity
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.data.entities.readaloud.RaSplitRiskEntity
import io.legado.app.data.repository.HighlightRuleRepository
import io.legado.app.data.repository.RaArchiveStatusRepository
import io.legado.app.data.repository.RaBookMaintenanceRepository
import io.legado.app.data.repository.RaPortraitRepository
import io.legado.app.data.repository.RaVoiceAuditionRepository
import io.legado.app.data.repository.RaBuildRepository
import io.legado.app.data.repository.RaCharacterRepository
import io.legado.app.data.repository.RaDirectionRepository
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.data.repository.RaPlanARepository
import io.legado.app.data.repository.ReadAloudAudioCacheRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.data.repository.ReadStyleConfigStore
import io.legado.app.data.repository.ReadStyleRepository
import io.legado.app.data.repository.WordLibraryRepository
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.gateway.RaDirectionGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.readaloud.v4.RaAttributeObservation
import io.legado.app.domain.model.readaloud.v4.RaIds
import io.legado.app.domain.model.readaloud.v4.RaLinkKind
import io.legado.app.domain.model.readaloud.v4.RaRelationObservation
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfileKind
import io.legado.app.domain.model.readaloud.v4.VoiceProfileSelector
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.feature.characterdetail.CharacterDetailRouteScreen
import io.legado.app.feature.characterdetail.CharacterDetailViewModel
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.readaloud.analysis.ChapterTextProvider
import io.legado.app.help.readaloud.fourstage.ArchiveSentence
import io.legado.app.ui.theme.AppTheme
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import splitties.init.injectAsAppCtx

/**
 * N31～N34：MD3 / Miuix 双引擎真渲染（含大字号 1.35x + 15+ 观察属性 + 多声线 + 彩色文献引用
 * + 别名详情 + 寸照唯一入口 + 撤销合并确认框 + 角色/剧本底栏直达图标），全程 0 崩溃。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class V12CharacterDetailUiTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var characters: RaCharacterRepository
    private val bookKey = "bk_uitest"
    private lateinit var characterId: String
    private lateinit var secondId: String
    private lateinit var thirdId: String

    private val read = object : ReadSettingsGateway {
        override val currentSettings = ReadSettings(tocCountWords = false)
        override val settings = flowOf(currentSettings)
        override suspend fun update(transform: (ReadSettings) -> ReadSettings) = Unit
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
        db = androidx.room.Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries().build()
        val planA = RaPlanARepository(db, db.raPlanADao)
        val builds = RaBuildRepository(db, db.raBuildDao, db.raCharacterDao, db.raDirectionDao)
        val direction = RaDirectionRepository(db.raDirectionDao)
        val words = WordLibraryRepository(app)
        characters = RaCharacterRepository(db, db.raCharacterDao, db.raBuildDao, words)
        val catalog = ReadAloudCatalogRepository(db.bookDao, db.bookChapterDao, db.raBuildDao, builds)
        val voicePool = ReadAloudVoicePoolRepository(app)
        val texts = ChapterTextProvider(db.bookChapterDao, read)
        val maintenance = RaBookMaintenanceRepository(
            app, db, db.raBuildDao, db.raCharacterDao, ReadAloudAudioCacheRepository(app),
            catalog, builds, planA, db.raDirectionDao,
        )
        startKoin {
            modules(module {
                single<Context> { app }
                single { app }
                single { db }
                single { planA }
                single { builds }
                single<RaBuildGateway> { get<RaBuildRepository>() }
                single { direction }
                single<RaDirectionGateway> { get<RaDirectionRepository>() }
                single { words }
                single { characters }
                single<RaCharacterGateway> { get<RaCharacterRepository>() }
                single { RaPortraitRepository(app) }
                single { RaVoiceAuditionRepository(app, voicePool) }
                single { RaArchiveStatusRepository(app) }
                single { io.legado.app.help.readaloud.analysis.v4.VoiceCastingService(voicePool, characters) }
                single { io.legado.app.data.repository.AiModelRepository(app) }
                single { io.legado.app.help.readaloud.analysis.AnalysisConfigStore(app) }
                single { io.legado.app.help.readaloud.analysis.AiSpeechClient(get(), get(), io.legado.app.help.readaloud.analysis.AiRequestScheduler()) }
                single { io.legado.app.help.readaloud.fourstage.RaArchiveService(db, builds, characters, get(), get(), get()) }
                single { io.legado.app.help.readaloud.fourstage.RaArchiveProposalExecutor(db, characters, voicePool, get()) }
                single { catalog }
                single { voicePool }
                single { texts }
                single { maintenance }
                viewModelOf(::CharacterDetailViewModel)
                viewModelOf(::CharacterManageViewModel)
                viewModelOf(::BookManageViewModel)
            })
        }
        val style = ReadStyleConfigStore(ReadStyleRepository(HighlightRuleRepository(db.highlightRuleDao, app)))
        ReadBookConfig.initialize(style, read)
        val book = Book(bookUrl = "https://ui.invalid/book", name = "测试书", author = "测试作者", origin = "local")
        db.bookDao.insert(book)
        db.bookChapterDao.insert(BookChapter(url = "${book.bookUrl}/0", bookUrl = book.bookUrl, index = 0, title = "第1章"))
        runBlocking {
            db.raBuildDao.upsertIdentity(RaBookIdentityEntity(
                bookUrl = book.bookUrl, bookKey = bookKey, sourceKey = "src",
                bookName = "测试书", author = "测试作者", chapterLabelsJson = """{"0":"第1章"}""",
            ))
            val actor = characters.ensureCharacter(bookKey, "张三", "核心", "男", "青年", 0,
                listOf("三哥", "青衣客"), "ACTIVE", "user", "user", "第1章")
            val other = characters.ensureCharacter(bookKey, "李四", "核心", "男", "中年", 0,
                emptyList(), "ACTIVE", "ai", "inferred", "第1章")
            val third = characters.ensureCharacter(bookKey, "王五", "路人", "女", "青年", 0,
                emptyList(), "ACTIVE", "ai", "inferred", "第1章")
            characterId = actor.id
            secondId = other.id
            thirdId = third.id

            // 多声线方案：默认本音 + 伪装变声
            characters.setDefaultVoice(actor.id, "男青年_01", "v1")
            characters.saveVoiceProfile(RaVoiceProfile(
                id = RaIds.voiceProfile(), bookKey = bookKey, characterId = actor.id,
                kind = RaVoiceProfileKind.DISGUISE, label = "变声器老者音",
                castingKey = "核心|男|老年", voiceTag = "男老年_02",
                rangeJson = VoiceProfileSelector.encodeSliceRange(0, "h1", listOf(4..4)),
                stateKey = "DISGUISE|男|老年|变声器老者音",
            ))

            // 16 条属性观察覆盖多个主题分组（压测长内容滚动不崩溃）
            val attrs = listOf(
                "职业" to "渡口掌柜", "势力组织" to "青石帮", "籍贯出身" to "江南渡口",
                "身高体型" to "身材修长", "面部特征" to "左眉一道旧疤", "穿着配饰" to "青布长衫",
                "口头禅" to "莫慌", "习惯动作" to "摩挲旧账簿", "说话方式" to "低沉缓慢",
                "技能特长" to "撑船辨水", "武器道具" to "铁算盘", "财物经济" to "藏有旧银票",
                "核心目标" to "查清青石桥旧案", "恐惧顾忌" to "惧怕火光", "秘密" to "实为前朝密探",
                "立场倾向" to "护短守义",
            )
            attrs.forEachIndexed { idx, (k, v) ->
                characters.saveAttribute(RaAttributeObservation(
                    id = "att_ui_$idx", bookKey = bookKey, characterId = actor.id,
                    key = k, value = v, fromChapter = 0, source = "explicit", evidenceId = "ev_uitest",
                ))
            }

            // 社会关系与 SHARES_BODY 独立档案跳转
            characters.saveRelation(RaRelationObservation(
                id = "rel_ui_1", bookKey = bookKey, characterId = actor.id,
                relation = "师兄弟", targetCharacterId = other.id, targetText = "李四",
                fromChapter = 0, evidenceId = "ev_uitest", direction = "双向", grade = "A",
            ))
            characters.saveLink(io.legado.app.domain.model.readaloud.v4.RaIdentityLink(
                id = "lnk_sb_ui", bookKey = bookKey, aCharacterId = actor.id, bCharacterId = other.id,
                kind = RaLinkKind.SHARES_BODY, source = "ai",
            ))

            // 证物、分析与剧本行（支撑 BookManageScreen 与证据预览）
            db.raBuildDao.upsertAnalysis(RaChapterAnalysisEntity(
                id = "an_ui_0", bookKey = bookKey, sourceKey = "src", chapterIndex = 0,
                contentHash = "h1", resolverVersion = "v4.5-fourstage.1", status = "RESOLVED",
            ))
            db.raBuildDao.upsertBuild(RaChapterBuildEntity(
                bookKey = bookKey, sourceKey = "src", chapterIndex = 0,
                contentHash = "h1", state = "IDENTITY_READY", analysisId = "an_ui_0",
            ))
            db.raBuildDao.upsertSegments(listOf(
                RaSegmentEntity(
                    id = "seg_ui_1", analysisId = "an_ui_0", bookKey = bookKey, chapterIndex = 0,
                    paragraphIndex = 0, start = 0, end = 12, chapterPosition = 0,
                    text = "“凭票过渡，莫要耽搁。”", roleType = "Character", seq = 1,
                    surfaceName = "张三", characterId = actor.id, source = "ai",
                ),
            ))
            db.raBuildDao.upsertLocalSpeakers(listOf(
                io.legado.app.data.entities.readaloud.RaLocalSpeakerEntity(
                    id = "an_ui_0#L1", analysisId = "an_ui_0", localKey = "L1",
                    surfaceNames = "[\"张三\"]", primaryName = "张三", roleType = "核心", gender = "男", ageBand = "青年",
                    characterId = actor.id, resolution = "RESOLVED",
                ),
            ))
            db.raBuildDao.upsertEvidence(listOf(
                RaEvidenceEntity(
                    id = "ev_uitest", bookKey = bookKey, analysisId = "an_ui_0",
                    sourceChapter = 1, paragraphIndex = 0, start = 0, end = 9,
                    excerpt = "渡口的掌柜名叫张三。", type = "ATTRIBUTE",
                    subKind = "NAME", grade = "A", refsJson = "[29]",
                    subjectLocalId = "an_ui_0#L1", objectText = "渡口掌柜",
                    scope = "MAIN_TEXT", verified = true,
                ),
            ))

            // S4 综述 + 分裂风险 + 合并事件
            db.raArchiveDao.upsertEntry(RaArchiveEntryEntity(
                id = "are_uitest", bookKey = bookKey, characterId = actor.id, groupKey = "IDENTITY",
                title = "身份综述", operation = "summarize", summary = "渡口掌柜，曾守青石桥。",
                sentencesJson = RaJsonCodec.encode(listOf(
                    ArchiveSentence("他是渡口掌柜，曾守青石桥。", listOf("p1"), listOf("ev_uitest")),
                )),
                grade = "A", state = "已确认", watermarkChapter = 0, baseRevision = 1, updatedBy = "S4",
            ))
            db.raArchiveDao.upsertRisk(RaSplitRiskEntity(
                id = "risk_ui_1", bookKey = bookKey, characterId = actor.id,
                candidateCharacterId = other.id, surface = "青衫人", reason = "同场出现需核查",
            ))
            db.raPlanADao.upsertEvent(RaIdentityEventEntity(
                id = "ev_merge_ui", bookKey = bookKey, op = "MERGE",
                sourceId = third.id, targetId = actor.id, source = "AI",
                reason = "测试归并记录", evidenceIds = """["ev_uitest"]""",
            ))
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        db.close()
    }

    private fun open(engine: String, expectedEvidence: Int = 1) {
        val configuration = AppUiConfiguration(appShell = AppShellSettings(composeEngine = engine, themeMode = "1", fontScale = 14))
        compose.setContent { AppTheme(configuration) { CharacterDetailRouteScreen(bookKey, characterId, {}, { _, _, _ -> }, {}) } }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("主名").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertEquals(expectedEvidence, runBlocking { db.raBuildDao.archiveEvidence(bookKey, characterId, 40, 0).size })
    }
    private fun scrollTo(text: String) {
        compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).performScrollToNode(hasText(text, substring = true))
        compose.waitForIdle()
    }
    private fun exercise(engine: String) {
        open(engine)
        for (label in listOf("主名", "性别", "年龄段", "配音分类", "状态")) compose.onNodeWithText(label).assertExists()
        compose.onAllNodesWithText("未知", substring = true).assertCountEquals(0)
        compose.onNodeWithContentDescription("人物寸照设置").assertExists()
        compose.onNodeWithText("图库").assertDoesNotExist()
        compose.onNodeWithText("生图").assertDoesNotExist()
        compose.onNodeWithText("编辑主名").assertDoesNotExist()
        compose.onNodeWithText("主名").performClick()
        compose.onAllNodesWithText("A").onFirst().assertExists()
        compose.onNodeWithText("[第1章·29]").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("关闭").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("渡口的掌柜名叫张三。\n当前版本不可定位").assertExists()
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("保存并锁定").assertExists()
        compose.onNodeWithContentDescription("✕").performClick()
        println("UI $engine: opening name dialog")
        compose.onNodeWithText("主名").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("取消").assertDoesNotExist()
        compose.onNodeWithText("加入裸属").assertExists()
        compose.onNodeWithText("加入特殊").assertExists()
        compose.onNodeWithText("保存并锁定").assertExists()
        compose.onNodeWithContentDescription("✕").performClick()
        println("UI $engine: opening gender dialog")
        compose.onNodeWithText("性别").performClick()
        compose.onNodeWithText("未知").assertDoesNotExist()
        compose.onNodeWithText("保存并锁定").performClick()
        compose.waitUntil(15_000) { compose.waitForIdle(); runBlocking { db.raPlanADao.override(bookKey, characterId, "gender")?.locked == true } }
        compose.waitUntil(15_000) { compose.onAllNodesWithText("性别").fetchSemanticsNodes().size == 1 }
        println("UI $engine: opening gender dialog")
        compose.onNodeWithText("性别").performClick()
        compose.onNodeWithText("解锁并保存").assertExists()
        compose.onNodeWithText("女").performClick()
        compose.onNodeWithText("解锁并保存").performClick()
        compose.waitUntil(15_000) {
            compose.waitForIdle()
            runBlocking { characters.character(characterId)?.gender == "女" &&
                db.raPlanADao.override(bookKey, characterId, "gender")?.locked == false }
        }
        compose.waitUntil(15_000) { compose.onAllNodesWithText("性别").fetchSemanticsNodes().size == 1 }
        scrollTo("发声方案")
        compose.onAllNodesWithText("▶ 试听").fetchSemanticsNodes().also { assertTrue(it.isNotEmpty()) }
        println("UI $engine: archive tabs")
        scrollTo("全部卷宗")
        compose.onNodeWithText("全部卷宗").assertExists()
        scrollTo("身份综述")
        compose.onAllNodesWithText("依据1").assertCountEquals(0)
        compose.onAllNodesWithText("explicit", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("inferred", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("[第1章·29]").onFirst().assertExists()
        compose.onAllNodesWithText("[第1章·29]").onFirst().performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("关闭").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("渡口的掌柜名叫张三。\n当前版本不可定位").assertExists()
        compose.onNodeWithText("关闭").performClick()
        println("UI $engine: archive tabs")
        scrollTo("全部卷宗")
        compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
            .performScrollToNode(hasText("原始证物库 (1)"))
        compose.onNodeWithText("原始证物库 (1)").performClick()
        compose.onNodeWithText("全部章节").assertExists()
        compose.onNodeWithText("全部").assertExists()
        compose.onNodeWithText("[第1章·29]").assertExists()
        compose.onNode(hasText("A") and SemanticsMatcher("single grade label") { node ->
            node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.singleOrNull()?.text == "A"
        }).performClick()
        compose.onNodeWithText("[第1章·29]").assertExists()
    }
    /** V39：真实 Room 证物跨三章、四级，逐项验证等级/章节交集与二级原文。 */
    private fun rawEvidenceFilterCycle(engine: String) {
        runBlocking {
            val identity = db.raBuildDao.identitiesOf(bookKey).single()
            db.raBuildDao.upsertIdentity(identity.copy(chapterLabelsJson = """{"0":"第1章","1":"第2章","2":"第3章"}"""))
            val original = db.raBuildDao.evidenceRow("ev_uitest")!!
            db.raBuildDao.upsertEvidence(listOf(
                original.copy(id = "ev_filter_b", sourceChapter = 2, grade = "B", refsJson = "[17]", excerpt = "第二章B级证物全文。", verified = false),
                original.copy(id = "ev_filter_c", sourceChapter = 2, grade = "C", refsJson = "[18]", excerpt = "第二章C级证物全文。", verified = false),
                original.copy(id = "ev_filter_d", sourceChapter = 3, grade = "D", refsJson = "[19]", excerpt = "第三章D级证物全文。", verified = false),
            ))
            characters.saveAttribute(RaAttributeObservation(
                id = "attr_filter_pending", bookKey = bookKey, characterId = characterId,
                key = "职业身份", value = "第二章补充身份待归档", fromChapter = 1,
                source = "inferred", evidenceId = "ev_filter_b", grade = "B", refsJson = "[17]",
            ))
        }
        open(engine, expectedEvidence = 4)
        scrollTo("身份综述")
        compose.onNodeWithText("待归档新线索 (1)", substring = true).performScrollTo().assertExists()
        compose.onNodeWithText("第二章补充身份待归档").assertDoesNotExist()
        compose.onNodeWithText("待归档新线索 (1)", substring = true).performScrollTo().performClick()
        compose.onNodeWithText("第二章补充身份待归档").performScrollTo().assertExists()
        compose.onNodeWithText("待归档新线索 (1)", substring = true).performScrollTo().performClick()
        compose.onNodeWithText("第二章补充身份待归档").assertDoesNotExist()
        scrollTo("全部卷宗")
        compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
            .performScrollToNode(hasText("原始证物库 (4)"))
        compose.onNodeWithText("原始证物库 (4)").performClick()
        fun grade(value: String) {
            compose.onNode(hasText(value) and hasClickAction() and SemanticsMatcher("standalone evidence grade") { node ->
                node.config.getOrElse(SemanticsProperties.Text) { emptyList() }.singleOrNull()?.text == value
            }).performScrollTo().performClick()
            compose.waitForIdle()
        }
        val refs = linkedMapOf("A" to "[第1章·29]", "B" to "[第2章·17]", "C" to "[第2章·18]", "D" to "[第3章·19]")
        for ((g, label) in refs) {
            grade(g)
            compose.onNodeWithText(label).performScrollTo().assertExists()
            refs.values.filter { it != label }.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        }
        grade("全部")
        compose.onNodeWithText("全部章节").performScrollTo().performClick()
        compose.onNodeWithText("第2章").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("[第2章·17]").performScrollTo().assertExists()
        compose.onNodeWithText("[第2章·18]").performScrollTo().assertExists()
        compose.onNodeWithText("[第1章·29]").assertDoesNotExist()
        compose.onNodeWithText("[第3章·19]").assertDoesNotExist()
        grade("A")
        refs.values.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        grade("B")
        compose.onNodeWithText("[第2章·17]").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("关闭").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("第二章B级证物全文。\n当前版本不可定位").assertExists()
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("[第2章·17]").assertExists()
    }

    private fun proposalCycle(engine: String) {
        val proposalId = "proposal-ui"
        runBlocking {
            db.raArchiveDao.upsertProposal(io.legado.app.data.entities.readaloud.RaArchiveProposalEntity(
                proposalId, bookKey, characterId, null, "LONG_VOICE_SHIFT", 0, 0, "CAST_NEW", "跨章成长验收", "男", "老年", "核心",
                "[\"ev_uitest\"]", "后文明示成长，核查后提议增加老年声线"))
        }
        open(engine)
        scrollTo("一键执行订正（可撤销）")
        compose.onNodeWithText("暂不处理").assertExists()
        compose.onNodeWithText("一键执行订正（可撤销）").performClick()
        compose.waitUntil(15_000) { compose.waitForIdle(); runBlocking { db.raArchiveDao.proposal(proposalId)?.status == "APPLIED" } }
        compose.waitUntil(15_000) { compose.onAllNodesWithText("主名").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(runBlocking { characters.voiceProfilesOf(characterId).any { it.label == "跨章成长验收" } })
        scrollTo("撤销订正")
        compose.onNodeWithText("撤销订正").performClick()
        compose.waitUntil(15_000) { compose.waitForIdle(); runBlocking { db.raArchiveDao.proposal(proposalId)?.status == "PENDING" } }
        assertTrue(runBlocking { characters.voiceProfilesOf(characterId).none { it.label == "跨章成长验收" } })
        assertEquals(2, runBlocking { characters.voiceProfilesOf(characterId).size })
    }
    private fun splitMissingVoice(engine: String) {
        runBlocking {
            seedVoicePool()
            val loaded = org.koin.core.context.GlobalContext.get().get<ReadAloudVoicePoolRepository>().loadActiveVoiceGroups()
            println("V21 $engine actual pool=$loaded")
            assertTrue("seeded pool must be visible to the production reader", loaded.any { "男青年_自动补齐" in it.tags })
            val localId = "an_ui_0#L2"
            db.raBuildDao.upsertLocalSpeakers(listOf(io.legado.app.data.entities.readaloud.RaLocalSpeakerEntity(
                localId, "an_ui_0", "L2", "[\"赵奎\"]", "赵奎", "核心", "男", "青年", characterId = characterId, resolution = "RESOLVED")))
            db.raBuildDao.upsertSegments(listOf(RaSegmentEntity("seg-attach", "an_ui_0", bookKey, 0, 0, 0, 3, 0,
                "别认错", "Character", localSpeakerId = localId, characterId = characterId, source = "ai")))
            db.raPlanADao.upsertEvent(RaIdentityEventEntity("attach-v21", bookKey, "ATTACH", localId = localId,
                targetId = characterId, reason = "赵奎挂错来源"))
        }
        open(engine)
        scrollTo("拆开挂错来源")
        compose.onNodeWithText("拆开挂错来源").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("确认恢复独立档案").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("确定").performClick()
        compose.waitUntil(15_000) { compose.waitForIdle(); runBlocking { characters.charactersRaw(bookKey).any { it.displayName == "赵奎" } } }
        val restored = runBlocking { characters.charactersRaw(bookKey).single { it.displayName == "赵奎" } }
        println("V21 $engine restored=$restored initialProfiles=${runBlocking { characters.voiceProfilesOf(restored.id) }}")
        try {
            compose.waitUntil(15_000) { compose.waitForIdle(); runBlocking { characters.voiceProfilesOf(restored.id).any { it.kind == RaVoiceProfileKind.DEFAULT && it.voiceTag.isNotBlank() } } }
        } catch (failure: Throwable) {
            println("V21 $engine failed profiles=${runBlocking { characters.voiceProfilesOf(restored.id) }} toast=${org.robolectric.shadows.ShadowToast.getTextOfLatestToast()}")
            throw failure
        }
        assertTrue(runBlocking { characters.voiceProfilesOf(restored.id).single { it.kind == RaVoiceProfileKind.DEFAULT }.voiceTag.startsWith("男青年") })
        assertEquals(restored.id, runBlocking { db.raBuildDao.segment("seg-attach")!!.characterId })
    }
    private fun unmergeMissingVoice(engine: String) {
        runBlocking {
            seedVoicePool()
            db.raPlanADao.deleteEvent(bookKey, "ev_merge_ui")
            characters.mergeCharacters(thirdId, characterId, "V21无默认方案的真实合并")
            assertEquals("MERGED", characters.character(thirdId)!!.status.storageValue)
            assertTrue(characters.voiceProfilesOf(thirdId).isEmpty())
        }
        open(engine)
        scrollTo("撤销这次合并")
        compose.onNodeWithText("撤销这次合并").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("确认恢复独立档案").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("确定").performClick()
        compose.waitUntil(15_000) {
            compose.waitForIdle()
            runBlocking { characters.character(thirdId)?.status?.storageValue == "ACTIVE" &&
                characters.voiceProfilesOf(thirdId).any { it.kind == RaVoiceProfileKind.DEFAULT && it.voiceTag.isNotBlank() } }
        }
        val profile = runBlocking { characters.voiceProfilesOf(thirdId).single { it.kind == RaVoiceProfileKind.DEFAULT } }
        assertEquals("女青年_自动补齐", profile.voiceTag)
        assertEquals("e-ui-female", profile.voiceEntryId)
        println("V21 $engine unmerge restored an absent default voice: $profile")
    }
    private fun seedVoicePool() {
        val store = java.io.File(com.github.jing332.compat.fs.TtsDirProvider.baseDir(app), "_store").apply { mkdirs() }
        java.io.File(store, "readaloud_ext.json").writeText("{\"activeVoiceBanks\":[\"测试池\"]}")
        java.io.File(store, "voices.json").writeText("""[{"group":{"id":"g-ui","name":"测试池","roleType":"核心"},"list":[{"id":"e-ui","isEnabled":true,"config":{"speechRule":{"tag":"男青年_自动补齐","tagRuleId":"r1"},"source":{"pluginId":"p-ui"}}},{"id":"e-ui-female","isEnabled":true,"config":{"speechRule":{"tag":"女青年_自动补齐","tagRuleId":"r1"},"source":{"pluginId":"p-ui"}}}]}]""")
    }
    @Test fun V21_splitAttachmentAutomaticallyCastsMaterial() = splitMissingVoice("material")
    @Test fun V21_splitAttachmentAutomaticallyCastsMiuix() = splitMissingVoice("miuix")
    @Test fun V21_unmergeAutomaticallyCastsMaterial() = unmergeMissingVoice("material")
    @Test fun V21_unmergeAutomaticallyCastsMiuix() = unmergeMissingVoice("miuix")
    @Test fun V40_proposalMaterial() = proposalCycle("material")
    @Test fun V40_proposalMiuix() = proposalCycle("miuix")
    @Test fun V35To39_material() = exercise("material")
    @Test fun V35To39_miuix() = exercise("miuix")
    @Test fun V39_rawChapterAndAllGradeFiltersMaterial() = rawEvidenceFilterCycle("material")
    @Test fun V39_rawChapterAndAllGradeFiltersMiuix() = rawEvidenceFilterCycle("miuix")

    private fun aliasEvidenceCycle(engine: String) {
        runBlocking {
            val alias = db.raCharacterDao.aliasesOf(characterId).first { it.surface == "青衣客" }
            db.raCharacterDao.upsertAliases(listOf(alias.copy(status = "ACTIVE", source = "ai")))
            val original = db.raBuildDao.evidenceRow("ev_uitest")!!
            db.raBuildDao.upsertEvidence(listOf(original.copy(id = "ev_alias_a", subKind = "别名",
                objectText = "青衣客", grade = "A", refsJson = "[2]", excerpt = "青衣客原名张三。")))
        }
        open(engine, expectedEvidence = 2)
        scrollTo("青衣客")
        compose.onNodeWithText("青衣客").performClick()
        compose.onNodeWithText("别名：青衣客").assertExists()
        compose.onNodeWithText("生效中", substring = true).assertExists()
        compose.onNodeWithText("AI提取", substring = true).assertExists()
        compose.onAllNodesWithText("ACTIVE", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("ai", substring = true).assertCountEquals(0)
        compose.onNodeWithText("青衣客原名张三。").assertExists()
        compose.onNodeWithText("[第1章·2]").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("青衣客原名张三。\n当前版本不可定位").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("青衣客原名张三。\n当前版本不可定位").assertExists()
    }
    @Test fun V36_aliasChineseAndOriginalEvidenceMd3() = aliasEvidenceCycle("md3")
    @Test fun V36_aliasChineseAndOriginalEvidenceMiuix() = aliasEvidenceCycle("miuix")

    private fun coveredSecondaryObservationCycle(engine: String) {
        runBlocking {
            val original = db.raBuildDao.evidenceRow("ev_uitest")!!
            val sharedAnchors = org.json.JSONArray().put(org.json.JSONObject().put("factKey", "same-observation")).toString()
            db.raBuildDao.upsertEvidence(listOf(original.copy(anchorsJson = sharedAnchors),
                original.copy(id = "ev_secondary", refsJson = "[6]", anchorsJson = sharedAnchors)))
            val entry = db.raArchiveDao.entriesOfCharacter(bookKey, characterId).first { it.groupKey == "IDENTITY" }
            db.raArchiveDao.upsertEntry(entry.copy(sentencesJson = RaJsonCodec.encode(listOf(
                ArchiveSentence("综述已覆盖同一事实的第二行。", listOf("p2"), listOf("ev_secondary")),
            ))))
            characters.attributesOf(characterId).forEach { row ->
                characters.saveAttribute(row.copy(evidenceIdsJson = """["ev_uitest","ev_secondary"]"""))
            }
            val evidenceBacked = characters.attributesOf(characterId).filter { it.evidenceId == "ev_uitest" }
            assertEquals("16条有证物的观察必须完整读回（基础字段无证物不冒充观察）", 16, evidenceBacked.size)
            assertTrue("同一factKey的完整多证物必须真正从仓库读回", evidenceBacked.all {
                org.json.JSONArray(it.evidenceIdsJson).let { a -> (0 until a.length()).map(a::getString) }.containsAll(listOf("ev_uitest", "ev_secondary"))
            })
        }
        open(engine, expectedEvidence = 2)
        scrollTo("身份综述")
        compose.onNodeWithText("综述已覆盖同一事实的第二行。").assertExists()
        compose.onAllNodesWithText("待归档新线索", substring = true).assertCountEquals(0)
    }
    @Test fun V17_secondaryObservationAlreadyArchivedMd3() = coveredSecondaryObservationCycle("md3")
    @Test fun V17_secondaryObservationAlreadyArchivedMiuix() = coveredSecondaryObservationCycle("miuix")

    private fun rawEvidencePaginationCycle(engine: String) {
        runBlocking {
            val original = db.raBuildDao.evidenceRow("ev_uitest")!!
            db.raBuildDao.upsertEvidence((1..40).map { i -> original.copy(id = "ev_many_$i", sourceChapter = 2,
                refsJson = "[$i]", excerpt = "第二章大批量证物$i。") })
        }
        open(engine, expectedEvidence = 40) // 夹具完整有 41 条，archiveEvidence 的 limit 明确为 40。
        scrollTo("全部卷宗")
        compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
            .performScrollToNode(hasText("原始证物库 (41)"))
        compose.onNodeWithText("原始证物库 (41)").performClick()
        scrollTo("加载更多证物")
        compose.onNodeWithText("加载更多证物").performClick()
        compose.onNodeWithText("加载更多证物").assertDoesNotExist()
        // 先筛全量较新的第2章，再切回在首页32条之外的第1章。
        scrollTo("全部章节")
        compose.onNodeWithText("全部章节").performClick()
        compose.onNodeWithText("第2章").performClick()
        scrollTo("加载更多证物") // 切换筛选自动收回32条，因此40条仍需加载更多。
        compose.onNodeWithText("加载更多证物").assertExists()
        scrollTo("章节")
        compose.onNodeWithText("章节").performClick()
        compose.onNodeWithText("第1章").performClick()
        compose.onNodeWithText("[第1章·29]").performScrollTo().assertExists()
        compose.onNodeWithText("加载更多证物").assertDoesNotExist()
    }
    @Test fun V39_filterBeforePaginationAndResetMd3() = rawEvidencePaginationCycle("md3")
    @Test fun V39_filterBeforePaginationAndResetMiuix() = rawEvidencePaginationCycle("miuix")

}
