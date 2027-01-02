package io.legado.app.feature.characterdetail

import android.app.Application
import androidx.compose.ui.unit.dp
import io.legado.app.support.menuEntry
import android.content.Context
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaChapterCardsEntity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.repository.*
import io.legado.app.data.repository.RaJsonCodec
import com.github.jing332.tts.store.TtsConfigStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.support.CardFirstIntegrationFixture
import io.legado.app.ui.theme.AppTheme
import io.legado.app.ui.ttssrv.CharacterManageScreen
import io.legado.app.ui.ttssrv.CharacterManageViewModel
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.runner.RunWith
import org.koin.core.context.loadKoinModules
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35],qualifiers="w400dp-h850dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class CardCharacterUiTest {
    @get:Rule val compose=createComposeRule()
    private lateinit var f:CardFirstIntegrationFixture
    private lateinit var id:String
    @Before fun setup() = runBlocking {
        stopKoin();f=CardFirstIntegrationFixture()
        val card=f.room.cards.createCard(f.bookKey,"已配人物","核心","男","青年",0,listOf("已配人物","有效别名"));id=card.internalId
        f.room.cards.createCard(f.bookKey,"未配人物","核心","女","青年",0,emptyList())
        f.room.cards.bindVoice(RaCardVoiceEntity(id,f.bookKey,voiceTag="男青年01"))
        f.catalog.setCurrentBookKey(f.bookKey)
        installArchiveViews(f)
        installActiveVoicePool("男青年01", "男青年02")
    }
    @After fun cleanup() { stopKoin();f.close() }
    private fun installActiveVoicePool(vararg tags: String) {
        File(f.base, "_store").mkdirs()
        File(f.base, "_store/readaloud_ext.json").writeText(
            JSONObject().put("activeVoiceBanks", JSONArray().put("核心")).toString(),
        )
        TtsConfigStore.voicesFile(f.app).writeText(JSONArray().put(
            JSONObject().put("group", JSONObject().put("id", "core").put("name", "核心").put("roleType", "核心"))
                .put("list", JSONArray(tags.map { tag -> JSONObject().put("id", tag).put("isEnabled", true)
                    .put("config", JSONObject().put("speechRule", JSONObject().put("tag", tag))) })),
        ).toString())
    }

    @Test fun configurationHeaderArrowAndExplicitSelectionKeepDistinctActions() {
        loadKoinModules(module { single<io.legado.app.domain.gateway.ReadAloudSettingsGateway> { f.aloud } })
        val file = TtsConfigStore.voicesFile(f.app)
        val tree = JSONArray(file.readText())
        val list = tree.getJSONObject(0).getJSONArray("list")
        repeat(list.length()) { list.getJSONObject(it).put("categoryPath", "少年组") }
        TtsConfigStore.publish(file, file.readText(), tree.toString())
        compose.setContent { AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine="md3",themeMode="1"))) {
            io.legado.app.ui.ttssrv.TtsServerCenterScreen(f.app) {}
        } }
        compose.onAllNodesWithText("配置列表").onFirst().performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithContentDescription("展开分组").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("少年组").assertDoesNotExist()
        compose.onNodeWithContentDescription("展开分组").assertWidthIsEqualTo(36.dp).performClick()
        compose.onNodeWithContentDescription("收起分组").assertWidthIsEqualTo(36.dp)
        compose.onNodeWithText("少年组").performClick()
        val more = f.app.getString(io.legado.app.R.string.more_menu)
        compose.onAllNodesWithContentDescription(more).onLast().performClick()
        compose.onNodeWithText("重置池类型").assertDoesNotExist()
        compose.onNodeWithText("导出分组").assertDoesNotExist()
        compose.onNodeWithText("在此组新建条目").assertHasClickAction()
        compose.onNodeWithText("重命名分组").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("少女组")
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("少女组").fetchSemanticsNodes().isNotEmpty() }
        val disk = runBlocking { TtsServerCenterRepository(f.app).loadGroups().single() }
        Assert.assertEquals("核心",disk.name)
        Assert.assertEquals(listOf("少女组","少女组"),disk.entries.map { it.categoryPath })
    }

    private fun archiveAndDetail(engine:String) {
        var detail by mutableStateOf<String?>(null)
        compose.setContent { AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine=engine,themeMode="1"))) {
            if(detail==null) BookCharacterArchiveRouteScreen(f.bookKey,{}, { detail=it })
            else CharacterDetailRouteScreen(f.bookKey,requireNotNull(detail),{}, { _,_,_-> }, { detail=it })
        } }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("已配人物").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("未配人物").assertIsDisplayed()
        compose.onNode(hasText("已配人物") and hasText("正式编号_1")).assertHasClickAction()
        compose.onNode(hasText("未配人物") and hasText("正式编号_2")).assertHasClickAction()
        compose.onNodeWithText("已配人物").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("detail-photo").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("section-默认声线"))
        compose.onNodeWithText("默认声线").assertExists()
        compose.onNodeWithText("男青年01").assertExists()
        compose.onNodeWithContentDescription("编辑人物信息").assertDoesNotExist()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("base-name"))
        compose.onNodeWithTag("base-name").performClick()
        compose.onNodeWithText("编辑基础信息").assertExists()
        compose.onNode(hasSetTextAction()).performTextReplacement("改后主名")
        compose.onNodeWithTag("base-save").assertHasClickAction().performClick()
        compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("base-name") and hasText("改后主名")).fetchSemanticsNodes().size == 1 }
        compose.runOnIdle { runBlocking {
            Assert.assertEquals("改后主名",f.room.cards.card(id)?.displayName)
            Assert.assertEquals("男青年01",f.room.cards.voice(id)?.voiceTag)
        } }
        compose.onNodeWithText("解除锁定").assertDoesNotExist()
        compose.onNodeWithText("锁定").assertDoesNotExist()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("section-默认声线"))
        compose.onNodeWithContentDescription("试听人物声线").assertHasClickAction()
        compose.onNodeWithText("音色池声线").performClick()
        compose.onNodeWithText("AI 设计专属音色").assertExists()
        compose.onNodeWithText("试听当前声线").assertDoesNotExist()
        compose.onNodeWithText("改用音色池声线").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("男青年02").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithContentDescription("试听").onLast().performClick()
        compose.onNodeWithText("男青年02").assertHasClickAction()
        Assert.assertEquals("男青年01",runBlocking { f.room.cards.voice(id)?.voiceTag })
        compose.onNodeWithText("男青年02").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("男青年02").fetchSemanticsNodes().size == 1 }
        compose.runOnIdle { runBlocking {
            val voice = requireNotNull(f.room.cards.voice(id))
            Assert.assertEquals("男青年02", voice.voiceTag)
            Assert.assertTrue(voice.locked)
            Assert.assertTrue(f.planA.overrides(f.bookKey, id).any { it.fieldKey == "voice" && it.locked && !it.deleted })
        } }
        compose.onNodeWithText("解除锁定").assertDoesNotExist()
    }
    private fun roleVisibility(engine:String) {
        var archive=""
        compose.setContent { AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine=engine,themeMode="1"))) {
            CharacterManageScreen(f.app,onBack={},onOpenCharacterArchive={ archive=it })
        } }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("已配人物").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("未配人物").assertDoesNotExist()
        compose.onNodeWithContentDescription("全部人物档案").performClick()
        compose.runOnIdle { Assert.assertEquals(f.bookKey,archive) }
        compose.onNodeWithText("已配人物").performClick()
        compose.onNodeWithContentDescription("人物档案").assertExists()
    }
    private fun lockedBaseFieldsAndLegalEnums(engine: String) {
        runBlocking {
            listOf("name" to "已配人物", "roleType" to "核心", "gender" to "男", "age" to "青年").forEach { (field, value) ->
                f.planA.applyUserOverride(f.bookKey, id, field, value, false, true)
            }
            f.planA.setOverride(f.bookKey, id, "deletedField", "已删覆盖", true, true)
        }
        compose.setContent { AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = engine, themeMode = "1"))) {
            CharacterDetailRouteScreen(f.bookKey, id, {}, { _, _, _ -> }, {})
        } }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("已锁", useUnmergedTree = true).fetchSemanticsNodes().size == 4 }
        compose.onAllNodesWithText("已锁", useUnmergedTree = true).assertCountEquals(4)
        compose.onNode(hasTestTag("base-gender") and hasText("男")).performClick()
        compose.onNodeWithText("编辑基础信息").assertExists()
        compose.onNodeWithTag("dropdown-gender").assert(hasText("男")).performClick()
        compose.onNode(menuEntry("男")).assertIsSelected()
        compose.onNode(menuEntry("女")).assertIsNotSelected().performClick()
        compose.onNodeWithTag("dropdown-gender").assert(hasText("女"))
        compose.onNodeWithTag("lock-gender").assertIsSelected()
        compose.onNodeWithText("未知", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("base-save").assertHasClickAction().performClick()
        compose.onNodeWithText("其他", useUnmergedTree = true).assertDoesNotExist()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("role-impact").fetchSemanticsNodes().size == 1 }
        Assert.assertEquals("男", runBlocking { f.room.cards.card(id)?.gender })
        compose.onNodeWithTag("role-save").assertHasClickAction().performClick()
        compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("base-gender") and hasText("女")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasTestTag("base-age") and hasText("青年")).assertExists()
        compose.onNode(hasTestTag("base-age") and hasText("青年")).performClick()
        compose.onNodeWithText("编辑基础信息").assertExists()
        compose.onNodeWithTag("dropdown-age").performScrollTo().performClick()
        listOf("幼年", "少年", "青年", "中年", "老年").forEach {
            compose.onNode(menuEntry(it)).assertExists().assertHasClickAction()
        }
        compose.onNodeWithText("未知", useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(menuEntry("青年")).assertIsSelected().performClick()
        compose.onNodeWithTag("base-save").assertHasClickAction().performClick()
    }
    @Test fun embeddedActorsIncludeUnvoicedChapterCardsButExcludeOtherChaptersAndArchive() {
        val other = runBlocking { f.room.cards.cards(f.bookKey).single { it.internalId != id }.internalId }
        runBlocking {
            f.db.raBuildDao.upsertBuild(RaChapterBuildEntity(f.bookKey, f.sourceKey, 3, "hash", "CARDS_READY", cardBuildId = "b3"))
            f.db.chapterCardDao.upsert(RaChapterCardsEntity("c3", f.bookKey, f.sourceKey, 3, "hash", "b3",
                cardIdsJson = RaJsonCodec.encode(listOf(other)), status = "CARDS_READY"))
            val all = RaCharacterRepository(f.room.cards).characters(f.bookKey)
            Assert.assertEquals(setOf(id, other), io.legado.app.ui.ttssrv.chapterActors(all, setOf(other), listOf(id, id)).map { it.id }.toSet())
        }
        compose.setContent { AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
            CharacterManageScreen(f.app, {}, embedded = true, chapter = f.book.bookUrl to 3)
        } }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("未配人物").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("未配人物").assertIsDisplayed()
        compose.onNodeWithText("已配人物").assertDoesNotExist()
        compose.onNodeWithContentDescription("全部人物档案").assertDoesNotExist()
        compose.onNodeWithContentDescription("搜索").assertIsDisplayed()
        listOf("演员", "剧本", "视听规划").forEach { compose.onNodeWithText(it).assertIsDisplayed() }
    }
    @Test fun actorChipAndDetailSheetsHaveExactlyThreeTwoAndFourActions() {
        runBlocking { f.room.cards.bindVoice(RaCardVoiceEntity(id, f.bookKey, voiceMode = "design_local", designModelId = "mimo-test")) }
        var detail by mutableStateOf(false)
        compose.setContent { AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
            if (detail) CharacterDetailRouteScreen(f.bookKey, id, {}, { _,_,_ -> }, {}) else CharacterManageScreen(f.app, {})
        } }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("专属声线").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("人形").assertDoesNotExist()
        compose.onNodeWithText("核心 · 人形").assertDoesNotExist()
        compose.onNodeWithText("专属声线").performClick()
        listOf("试听当前声线", "AI 设计专属音色", "改用音色池声线").forEach { compose.onNodeWithText(it).assertHasClickAction() }
        compose.onNodeWithText("试听文本").assertDoesNotExist()
        compose.onNodeWithText("角色：已配人物").assertDoesNotExist()
        compose.runOnIdle { detail = true }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("detail-photo").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("section-默认声线"))
        compose.onNodeWithContentDescription("试听人物声线").assertHasClickAction()
        compose.onNodeWithText("专属声线").performClick()
        compose.onNodeWithText("AI 重新设计专属音色").assertHasClickAction()
        compose.onNodeWithText("改用音色池声线").assertHasClickAction()
        compose.onNodeWithText("试听当前声线").assertDoesNotExist()
        compose.onNodeWithText("AI 重新设计专属音色").performClick()
        compose.onNodeWithTag("archive-detail").performScrollToNode(hasTestTag("detail-photo"))
        compose.onNodeWithTag("detail-photo").performClick()
        listOf("AI 生成基准大头照", "补全情绪差分图", "从相册换图", "清除寸照").forEach { compose.onNodeWithText(it).assertHasClickAction() }
    }

    @Test fun multiSelectCancellationAndStaleConfirmationRequireFreshConsent() {
        val other = runBlocking {
            f.room.cards.cards(f.bookKey).single { it.internalId!=id }.also {
                f.room.cards.bindVoice(RaCardVoiceEntity(it.internalId,f.bookKey,voiceTag="男青年02"))
            }
        }
        compose.setContent { AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine="md3"))) {
            CharacterManageScreen(f.app,onBack={})
        } }
        fun waitFor(text:String) = compose.waitUntil(20_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().size==1 }
        waitFor("未配人物")
        compose.onNodeWithText("已配人物").performClick()
        compose.onNodeWithText("未配人物").performClick()
        fun preview() {
            compose.onNodeWithContentDescription("删除").performClick()
            waitFor("永久删除 2 个角色？")
            compose.onNodeWithText("历史台词改为未指定角色，改用默认对白音",substring=true).assertExists()
            compose.onNodeWithText("声线 2 条",substring=true).assertExists()
        }
        preview()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("永久删除 2 个角色？").assertDoesNotExist()
        Assert.assertEquals(2,runBlocking { f.room.cards.cards(f.bookKey).size })
        preview()
        val vm=org.koin.core.context.GlobalContext.get().get<CharacterManageViewModel>()
        val old=requireNotNull(vm.uiState.value.preview)
        runBlocking { f.room.cards.updateDisplayName(f.bookKey,other.internalId,"同数变化") }
        compose.onNodeWithText("永久删除").performClick()
        // Pump the PAUSED host via the real dialog, not just a StateFlow poll. Same counts, different selection content.
        compose.waitUntil(20_000) {
            compose.onAllNodesWithText("所选角色：已配人物、同数变化", substring = true).fetchSemanticsNodes().size == 1 &&
                vm.uiState.value.preview?.let { it.token!=old.token }==true && !vm.uiState.value.deleting
        }
        compose.onNodeWithText("永久删除 2 个角色？").assertIsDisplayed()
        compose.onNodeWithText("永久删除").assertIsEnabled()
        compose.runOnIdle { vm.confirmDeletion(old) }
        Assert.assertEquals(2,runBlocking { f.room.cards.cards(f.bookKey).size })
        val fresh=requireNotNull(vm.uiState.value.preview)
        Assert.assertEquals(old.requested, fresh.requested)
        Assert.assertNotEquals(old.token, fresh.token)
        compose.onNodeWithText("永久删除").performClick()
        compose.runOnIdle { vm.confirmDeletion(fresh) }
        compose.waitUntil(20_000) {
            compose.onAllNodesWithText("永久删除 2 个角色？").fetchSemanticsNodes().isEmpty() &&
                !vm.uiState.value.deleting && runBlocking { f.room.cards.cards(f.bookKey).isEmpty() }
        }
        Assert.assertTrue(runBlocking { f.room.cards.voicesOfBook(f.bookKey).isEmpty() })
        compose.onNodeWithText("永久删除 2 个角色？").assertDoesNotExist()
    }

    @Test fun r4PreviewIsVisibleUntilAHandwrittenDesignIsSaved() {
        compose.setContent { AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine="md3"))) {
            CharacterDetailRouteScreen(f.bookKey,id,{}, { _,_,_-> }, {})
        } }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("detail-photo").fetchSemanticsNodes().isNotEmpty() }
        val list = compose.onNodeWithTag("archive-detail")
        val preview = "单人主体，画面仅此一人，年轻男子"
        list.performScrollToNode(hasText(preview))
        compose.onNodeWithText("画像 · 无原词 · 使用本地聚合").assertExists()
        compose.onNodeWithText(preview).assertExists()
        compose.onNodeWithText(preview).assertHasClickAction().performClick()
        compose.onNode(hasSetTextAction()).assertTextContains(preview).performTextReplacement("银白短发")
        compose.onNodeWithTag("design-save").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("画像 · 手动").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("银白短发").assertExists()
        compose.onNodeWithText(preview).assertDoesNotExist()
    }

    @Test fun archiveShowsDesignSourcesAndConfirmsBothImageGenerations() {
        val base = io.legado.app.data.entities.readaloud.RaVisualAssetEntity("baseline",f.bookKey,"portrait_base",id,
            styleCardId="style",source="user")
        val evolution = base.copy(id="change",kind="portrait_appearance",appearanceVersion=1,source="ai",referenceAssetId=base.id)
        val emotion = evolution.copy(id="smile",kind="portrait_emotion",emotionBucket="开心",referenceAssetId=evolution.id)
        runBlocking {
            val card=requireNotNull(f.room.cards.card(id))
            val doc=requireNotNull(f.room.cards.document(card)).copy(voiceDesign="低沉",voiceSource="手动",portraitDesign="眉目平和",portraitSource="模型")
            f.db.characterCardDao.upsertCard(card.copy(cardDocumentJson=f.room.cards.encode(doc)))
            f.db.raVisualDao.saveAssets(listOf(base,evolution,emotion))
        }
        compose.setContent { AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine="md3"))) {
            CharacterDetailRouteScreen(f.bookKey,id,{}, { _,_,_-> }, {})
        } }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("detail-photo").fetchSemanticsNodes().isNotEmpty() }
        val list=compose.onNodeWithTag("archive-detail")
        list.performScrollToNode(hasText("声音 · 手动"))
        compose.onNodeWithText("声音 · 手动").assertExists()
        list.performScrollToNode(hasText("画像 · 模型原词"))
        compose.onNodeWithText("画像 · 模型原词").assertExists()
        list.performScrollToNode(hasTestTag("detail-photo"))
        fun preview() {
            compose.onNodeWithTag("detail-photo").performClick()
            compose.onNodeWithText("清除寸照").performClick()
            compose.waitUntil(20_000) { compose.onAllNodesWithText("删除基准图及子图？").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("基准 1 张 + 演进 1 张 + 情绪 1 张，共 3 张",substring=true).assertExists()
        }
        preview();compose.onNodeWithText("取消").performClick()
        Assert.assertEquals(3,runBlocking { f.visual.assetsOfBook(f.bookKey).size })
        preview();compose.onNodeWithText("确认删除").performClick()
        compose.waitUntil(20_000) { runBlocking { f.visual.assetsOfBook(f.bookKey).isEmpty() } }
        Assert.assertEquals("男青年01",runBlocking { f.room.cards.voice(id)?.voiceTag })
    }

    @Test fun lockedBaseFieldsAndLegalEnumsMd3() = lockedBaseFieldsAndLegalEnums("md3")
    @Test fun lockedBaseFieldsAndLegalEnumsMiuix() = lockedBaseFieldsAndLegalEnums("miuix")
    @Test fun archiveDetailMd3()=archiveAndDetail("md3")
    @Test fun archiveDetailMiuix()=archiveAndDetail("miuix")
    @Test fun visibleSelectionAndArchiveEntryMd3()=roleVisibility("md3")
    @Test fun visibleSelectionAndArchiveEntryMiuix()=roleVisibility("miuix")
}

internal fun installArchiveViews(f: CardFirstIntegrationFixture) {
    loadKoinModules(module {
        single<Context> { f.app };single { f.app };single { f.catalog };single<RaCharacterGateway> { RaCharacterRepository(f.room.cards) }
        single { ReadAloudVoicePoolRepository(f.app) };single { RaVoiceAuditionRepository(f.app, get(), f.room.cards, f.aiVoice) }
        single { CharacterManageViewModel(f.room.builds, f.catalog, get(), get(), f.designs, get(), f.maintenance) }
        single { BookCharacterArchiveViewModel(f.room.cards, f.visual, f.catalog, io.legado.app.domain.model.readaloud.archive.ArchiveFilterStore()) }
        single { CharacterDetailViewModel(RaCharacterRepository(f.room.cards),f.catalog,f.identities,f.planA,
            f.room.chapters,f.room.cards,ReadAloudVoicePoolRepository(f.app),RaPortraitRepository(f.app),f.visual,
            get(), f.wordLibrary, f.portraitVisual, f.imageScheduler, f.designs) }
    })
}
