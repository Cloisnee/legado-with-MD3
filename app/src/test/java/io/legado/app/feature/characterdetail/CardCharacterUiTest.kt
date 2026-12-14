package io.legado.app.feature.characterdetail

import android.app.Application
import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.repository.*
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
        loadKoinModules(module {
            single<Context> { f.app };single { f.app };single { f.catalog };single<RaCharacterGateway> { RaCharacterRepository(f.room.cards) }
            single { ReadAloudVoicePoolRepository(f.app) };single { CharacterManageViewModel() }
            single { BookCharacterArchiveViewModel(f.room.cards) }
            single { CharacterDetailViewModel(RaCharacterRepository(f.room.cards),f.room.builds,f.catalog,f.identities,f.planA,
                f.room.chapters,f.room.cards,f.textProvider,ReadAloudVoicePoolRepository(f.app),RaPortraitRepository(f.app),
                RaVoiceAuditionRepository(f.app,ReadAloudVoicePoolRepository(f.app)),WordLibraryRepository(f.app)) }
        })
    }
    @After fun cleanup() { stopKoin();f.close() }
    private fun archiveAndDetail(engine:String) {
        var detail by mutableStateOf<String?>(null)
        compose.setContent { AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine=engine,themeMode="1"))) {
            if(detail==null) BookCharacterArchiveRouteScreen(f.bookKey,{}, { detail=it })
            else CharacterDetailRouteScreen(f.bookKey,requireNotNull(detail),{}, { _,_,_-> }, { detail=it })
        } }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("已配人物 · 正式编号_1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("未配人物 · 正式编号_2").assertExists()
        compose.onNodeWithText("已配人物 · 正式编号_1").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("默认声线").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("男青年01").assertExists()
        compose.onNodeWithContentDescription("编辑人物信息").performClick()
        compose.onNodeWithText("编辑主名").assertExists()
        compose.onNode(hasSetTextAction()).performTextReplacement("改后主名")
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("改后主名").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { runBlocking {
            Assert.assertEquals("改后主名",f.room.cards.card(id)?.displayName)
            Assert.assertEquals("男青年01",f.room.cards.voice(id)?.voiceTag)
        } }
        compose.onNodeWithText("解除锁定").assertDoesNotExist()
        compose.onNodeWithText("锁定").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("解除锁定").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { runBlocking { Assert.assertTrue(f.room.cards.voice(id)?.locked==true) } }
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
        compose.waitUntil(20_000) { compose.onAllNodesWithText("🔒", useUnmergedTree = true).fetchSemanticsNodes().size == 4 }
        compose.onAllNodesWithText("🔒", useUnmergedTree = true).assertCountEquals(4)
        compose.onNodeWithText("性别：男").performClick()
        compose.onNodeWithText("编辑性别").assertExists()
        compose.onNodeWithText("男", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("女", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("女", useUnmergedTree = true).performClick()
        compose.onNodeWithText("未知", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithText("性别：女").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("年龄：青年").assertExists()
        compose.onNodeWithText("年龄：青年").performClick()
        compose.onNodeWithText("编辑年龄").assertExists()
        listOf("幼年", "少年", "青年", "中年", "老年").forEach {
            compose.onNodeWithText(it, useUnmergedTree = true).assertExists()
        }
        compose.onNodeWithText("未知", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("保存").performClick()
    }
    @Test fun lockedBaseFieldsAndLegalEnumsMd3() = lockedBaseFieldsAndLegalEnums("md3")
    @Test fun lockedBaseFieldsAndLegalEnumsMiuix() = lockedBaseFieldsAndLegalEnums("miuix")
    @Test fun archiveDetailMd3()=archiveAndDetail("md3")
    @Test fun archiveDetailMiuix()=archiveAndDetail("miuix")
    @Test fun visibleSelectionAndArchiveEntryMd3()=roleVisibility("md3")
    @Test fun visibleSelectionAndArchiveEntryMiuix()=roleVisibility("miuix")
}
