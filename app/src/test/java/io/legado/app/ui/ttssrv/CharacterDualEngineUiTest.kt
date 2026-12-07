package io.legado.app.ui.ttssrv

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.core.app.ApplicationProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.readaloud.RaArchiveEntryEntity
import io.legado.app.data.entities.readaloud.RaBookIdentityEntity
import io.legado.app.data.repository.HighlightRuleRepository
import io.legado.app.data.repository.RaBookMaintenanceRepository
import io.legado.app.data.repository.RaBuildRepository
import io.legado.app.data.repository.RaCharacterRepository
import io.legado.app.data.repository.RaDirectionRepository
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
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.feature.characterdetail.CharacterDetailRouteScreen
import io.legado.app.feature.characterdetail.CharacterDetailViewModel
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.readaloud.analysis.ChapterTextProvider
import io.legado.app.help.readaloud.fourstage.ArchiveSentence
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.ui.theme.AppTheme
import kotlinx.coroutines.flow.flowOf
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
 * N31～N34：MD3 / Miuix 双引擎真渲染，0 崩溃 + 寸照单入口 + 无重复「编辑主名」。
 * 数据用真实 Room + Repository + ViewModel，渲染真实 Route/Manage 页面。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class CharacterDualEngineUiTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var app: Application
    private lateinit var db: AppDatabase
    private lateinit var characters: RaCharacterRepository
    private val bookKey = "bk_uitest"
    private lateinit var characterId: String

    private val read = object : ReadSettingsGateway {
        override val currentSettings = ReadSettings(tocCountWords = false)
        override val settings = flowOf(currentSettings)
        override suspend fun update(transform: (ReadSettings) -> ReadSettings) = Unit
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.injectAsAppCtx()
        io.legado.app.help.config.AppConfigStore.init(app)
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
        val actor = kotlinx.coroutines.runBlocking {
            db.raBuildDao.upsertIdentity(RaBookIdentityEntity(
                bookUrl = book.bookUrl, bookKey = bookKey, sourceKey = "src",
                bookName = "测试书", author = "测试作者", chapterLabelsJson = "{}",
            ))
            characters.ensureCharacter(bookKey, "张三", "核心", "男", "男青年", 0,
                listOf("三哥"), "ACTIVE", "user", "default", "第1章")
        }
        characterId = actor.id
        kotlinx.coroutines.runBlocking {
            db.raArchiveDao.upsertEntry(RaArchiveEntryEntity(
                id = "are_uitest", bookKey = bookKey, characterId = actor.id, groupKey = "IDENTITY",
                title = "身份", operation = "summarize", summary = "渡口掌柜",
                sentencesJson = RaJsonCodec.encode(listOf(
                    ArchiveSentence("他是渡口掌柜。", listOf("p1"), listOf("ev_uitest")),
                )),
                grade = "A", state = "已确认", watermarkChapter = 0, baseRevision = 1, updatedBy = "S4",
            ))
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        db.close()
    }

    private fun theme(engine: String) = AppUiConfiguration(
        appShell = AppShellSettings(composeEngine = engine, themeMode = "1"),
    )

    @Test fun detailRendersUnderMaterial() = detail("material")
    @Test fun detailRendersUnderMiuix() = detail("miuix")

    private fun detail(engine: String) {
        val configuration = theme(engine)
        compose.setContent {
            AppTheme(configuration) {
                CharacterDetailRouteScreen(bookKey, characterId, onBackClick = {},
                    onOpenChapter = { _, _, _ -> }, onOpenCharacter = {})
            }
        }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("主名：张三").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        compose.onNodeWithText("人物寸照设置").fetchSemanticsNode()
        compose.onAllNodesWithText("从本地图库导入").assertCountEquals(0)
        compose.onAllNodesWithText("AI 文生图（预留）").assertCountEquals(0)
        compose.onAllNodesWithText("编辑主名").assertCountEquals(0)
        // Material3 的输入控件在 Robolectric 下带持续光标/标签动画，waitForIdle 会一直等。
        // 手动推进时钟只验证对话框内容与取消路径，结束后恢复自动时钟。
        compose.mainClock.autoAdvance = false
        compose.onAllNodesWithText("主名：张三").onFirst().performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("修改并锁定字段").fetchSemanticsNode()
        compose.onNodeWithText("取消").performClick()
        compose.mainClock.advanceTimeBy(500)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithText("人物寸照设置").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("从本地图库导入").fetchSemanticsNode()
        compose.onNodeWithText("关闭").performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText("从本地图库导入").assertCountEquals(0)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        compose.waitForIdle()
        compose.onNodeWithText("档案综述").fetchSemanticsNode()
        compose.onAllNodesWithText("依据1").onFirst().fetchSemanticsNode()
    }

    @Test fun characterManageRendersUnderMaterial() = manage("material")
    @Test fun characterManageRendersUnderMiuix() = manage("miuix")

    private fun manage(engine: String) {
        val configuration = theme(engine)
        compose.setContent { AppTheme(configuration) { CharacterManageScreen(app, onBack = {}) } }
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("张三", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        compose.onNodeWithText("角色管理").fetchSemanticsNode()
        compose.onAllNodesWithText("修改主名").assertCountEquals(0)
        compose.onAllNodesWithText("角色信息").assertCountEquals(0)
        compose.onAllNodesWithText("张三", substring = true).onFirst().fetchSemanticsNode()
    }

    @Test fun bookManageRendersUnderMaterial() = bookManage("material")
    @Test fun bookManageRendersUnderMiuix() = bookManage("miuix")

    private fun bookManage(engine: String) {
        val configuration = theme(engine)
        compose.setContent { AppTheme(configuration) { BookManageScreen(app, onBack = {}) } }
        compose.waitForIdle()
        compose.onAllNodesWithText("删除书籍").assertCountEquals(0)
    }
}
