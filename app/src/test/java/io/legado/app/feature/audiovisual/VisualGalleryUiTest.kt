package io.legado.app.feature.audiovisual

import android.app.Application
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.mutableStateOf
import io.legado.app.feature.audiovisual.gallery.AlbumScreen
import kotlinx.collections.immutable.persistentMapOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import io.legado.app.data.repository.RaVisualRepository
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.support.CardFirstIntegrationFixture
import io.legado.app.ui.theme.AppTheme
import io.legado.app.help.readaloud.visual.VisualStyleStore
import kotlinx.collections.immutable.persistentListOf
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35],qualifiers="w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class VisualGalleryUiTest {
    @get:Rule val compose=createComposeRule()
    private lateinit var fixture:CardFirstIntegrationFixture
    private val cardId="internal-uuid-not-a-display-name"
    private val name="林砚"
    private val pickedUri=Uri.parse("content://gallery/selected-portrait")
    private val intents=mutableListOf<PlanIntent>()
    private val opened=mutableListOf<String>()
    private var pickerLaunches=0
    private val registry=object:ActivityResultRegistry() {
        override fun <I,O> onLaunch(requestCode:Int,contract:ActivityResultContract<I,O>,input:I,options:ActivityOptionsCompat?) {
            pickerLaunches++
            // Exercise the real Activity Result callback, including conversion to ReplaceAsset.
            dispatchResult(requestCode,pickedUri)
        }
    }
    private val owner=object:ActivityResultRegistryOwner { override val activityResultRegistry=registry }

    @Before fun setup() { fixture=CardFirstIntegrationFixture() }
    @After fun cleanup() { fixture.close() }

    private fun show(state: AudioVisualUiState, shots: Boolean = false) {
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine="md3",themeMode="1"))) {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    AlbumScreen(state, shots, {}, opened::add, {}, intents::add)
                }
            }
        }
    }

    private fun visiblePositiveWidth(text:String):SemanticsNodeInteraction {
        val node=compose.onNodeWithText(text).assertIsDisplayed()
        assertTrue("$text must not be compressed to 0dp",node.fetchSemanticsNode().boundsInRoot.width>0f)
        assertTrue("$text must have positive height",node.fetchSemanticsNode().boundsInRoot.height>0f)
        return node
    }

    @Test fun galleryImageRemovalReportsGrandchildrenAndCarriesOnlyTheReviewedToken() {
        val plan=io.legado.app.data.repository.ImageImpact("book","base-preview",null,false,"token",1,1,2,0,1,0,4,0)
        show(AudioVisualUiState(deletion=plan))
        compose.onNodeWithText("删除基准图及子图？").assertIsDisplayed()
        compose.onNodeWithText("基准 1 张 + 演进 1 张 + 情绪 2 张，共 4 张",substring=true).assertIsDisplayed()
        compose.onNodeWithText("不影响人物、台词与声音",substring=true).assertExists()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertEquals(PlanIntent.ConfirmImage(null),intents.single()) }
        // Screen state is host-owned. Feeding the same preview a second time is a new explicit confirmation.
        compose.onNodeWithText("确认删除").performClick()
        compose.runOnIdle { assertEquals(listOf(PlanIntent.ConfirmImage(null),PlanIntent.ConfirmImage(plan)),intents) }
    }

    @Test fun compactPortraitCardKeepsNameActionsAndPickerResultVisibleAndClickable() {
        show(AudioVisualUiState(portraits=persistentListOf(RaVisualRepository.Portrait(cardId,name,"")), portraitTargets=persistentListOf(0)))
        visiblePositiveWidth(name)
        visiblePositiveWidth("尚无立绘")
        visiblePositiveWidth("生图").assertHasClickAction().performClick()
        assertTrue(intents.isEmpty())
        compose.onNodeWithTag("chapter-0").assertIsDisplayed().performClick()
        compose.onNodeWithTag("chapters-commit").assertIsDisplayed().performClick()
        assertEquals(PlanIntent.GeneratePortrait(cardId,0),intents.single())
        visiblePositiveWidth("详情").performClick()
        assertEquals(listOf(cardId),opened)
        compose.onNodeWithText("演进外观").assertDoesNotExist()
        compose.onNodeWithText("相册替换").assertDoesNotExist()
        assertEquals(0, pickerLaunches)
    }

    @Test fun portraitFullscreenPreviewUsesChineseNameInsteadOfInternalUuid() {
        val asset=RaVisualAssetEntity("base-preview","book","portrait_base",cardId,styleCardId=VisualStyleStore.DEFAULT,status="READY",filePath="/preview.webp")
        show(AudioVisualUiState(portraits=persistentListOf(RaVisualRepository.Portrait(cardId,name,asset.filePath)),
            assets=persistentListOf(asset),hasImageModels=true))
        visiblePositiveWidth(name)
        compose.onNodeWithText("基准大头照").performClick()
        visiblePositiveWidth("$name · 基准大头照 v0 · 第1章")
        compose.onNodeWithContentDescription("相册替换").assertHasClickAction().performClick()
        compose.runOnIdle {
            assertEquals(1, pickerLaunches)
            assertEquals(PlanIntent.ReplaceAsset(asset.id, pickedUri), intents.single())
        }
        compose.onAllNodes(hasText(cardId,substring=true)).assertCountEquals(0)
        compose.onNodeWithContentDescription("关闭").assertIsDisplayed().performClick()
        visiblePositiveWidth(name)
    }

    @Test fun failedOnlyPortraitRemainsVisibleAndRecoverable() {
        assertUnreadyPortraitCanBeRecovered("FAILED", "模型超时", "失败：模型超时")
    }

    @Test fun generatingOnlyPortraitRemainsVisibleAndRecoverableWithoutDuplicateGenerate() {
        assertUnreadyPortraitCanBeRecovered("GENERATING", "", "生成中")
    }

    private fun assertUnreadyPortraitCanBeRecovered(status: String, reason: String, statusLabel: String) {
        val asset = RaVisualAssetEntity("unready-base", "book", "portrait_base", cardId,
            styleCardId = VisualStyleStore.DEFAULT, status = status, failReason = reason)
        show(AudioVisualUiState(portraits = persistentListOf(RaVisualRepository.Portrait(cardId, name, "")),
            assets = persistentListOf(asset), hasImageModels = true, portraitTargets = persistentListOf(0)))
        val placeholder = visiblePositiveWidth(statusLabel).assertHasClickAction()
        listOf("演进外观", "相册替换").forEach { label ->
            compose.onAllNodes(hasText(label) or hasContentDescription(label)).assertCountEquals(0)
        }
        compose.onAllNodes(hasText("×", substring = true)).assertCountEquals(0)
        val expected = mutableListOf<PlanIntent>()
        if (status == "FAILED") {
            visiblePositiveWidth("生图").assertHasClickAction().performClick()
            assertTrue(intents.isEmpty())
            compose.onNodeWithTag("chapter-0").assertIsDisplayed().performClick()
            compose.onNodeWithTag("chapters-commit").assertIsDisplayed().performClick()
            expected += PlanIntent.GeneratePortrait(cardId,0)
        } else {
            compose.onNodeWithText("生图").assertDoesNotExist()
        }
        placeholder.performClick()
        compose.onNodeWithTag("lightbox").assertIsDisplayed()
        compose.onNodeWithContentDescription("相册替换").assertHasClickAction().performClick()
        expected += PlanIntent.ReplaceAsset(asset.id, pickedUri)
        compose.onNodeWithContentDescription("重画").assertHasClickAction().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("重试原立绘")
        compose.onNodeWithText("提交生成").performClick()
        expected += PlanIntent.RegenerateAsset(asset.id, "重试原立绘")
        compose.runOnIdle {
            assertEquals(1, pickerLaunches)
            assertEquals(expected, intents)
        }
        placeholder.performClick()
        compose.onNodeWithContentDescription("删除").assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(expected + PlanIntent.DeleteAsset(asset.id), intents) }
    }

    @Test fun latestUsableReadyPortraitCoversTheAlbumWithoutDroppingUnreadyVersions() {
        val base = RaVisualAssetEntity("old-base", "book", "portrait_base", cardId,
            styleCardId = VisualStyleStore.DEFAULT, status = "READY", filePath = "/base.webp")
        val ready = base.copy(id = "ready-appearance", kind = "portrait_appearance", appearanceVersion = 1, filePath = "/v1.webp")
        show(AudioVisualUiState(portraits = persistentListOf(RaVisualRepository.Portrait(cardId, name, base.filePath)),
            assets = persistentListOf(base, ready,
                ready.copy(id = "no-file", appearanceVersion = 2, filePath = ""),
                ready.copy(id = "evolving", appearanceVersion = 3, status = "PENDING", filePath = ""),
                ready.copy(id = "pending-emotion", kind = "portrait_emotion", emotionBucket = "愤怒", status = "PENDING", filePath = "")),
            hasImageModels = true))
        visiblePositiveWidth("×4")
        visiblePositiveWidth("待生成").assertHasClickAction()
        compose.onNodeWithTag("cover-ready-appearance", true).assertIsDisplayed()
        compose.onNodeWithTag("cover-no-file", true).assertDoesNotExist()
        compose.onNodeWithTag("cover-evolving", true).assertDoesNotExist()
        compose.onNodeWithText("基准大头照").performClick()
        visiblePositiveWidth("$name · 基准大头照 v1 · 第1章")
        visiblePositiveWidth("当前项（4张）")
        visiblePositiveWidth("本角色全部（5张）")
    }

    @Test fun compactStoryboardActionsStayVisibleAndTriggerTheirIntents() {
        val shot=RaStoryboardShotEntity("shot","plan","analysis","book",0,1,1,1,1,1,
            sceneName="庭院",imagePrompt="夜色庭院",styleCardId=VisualStyleStore.DEFAULT)
        val chapter = mutableStateOf(0)
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
                val index = chapter.value
                AlbumScreen(AudioVisualUiState(key = ChapterKey("book", "url", "source", index), bookName = "雾岛",
                    chapters = persistentMapOf(0 to "第一章", 1 to "第二章"),
                    visualShots = persistentListOf(shot.copy(chapterIndex = index, sceneName = if (index == 0) "庭院" else "山谷")),
                    hasImageModels = true), true, {}, opened::add, { chapter.value = it }, intents::add)
            }
        }
        visiblePositiveWidth("庭院")
        visiblePositiveWidth("切换章节").performClick()
        compose.onNodeWithText("第二章").performClick()
        visiblePositiveWidth("山谷")
        compose.onNodeWithText("庭院").assertDoesNotExist()
        compose.onNodeWithText("人物立绘").assertDoesNotExist()
        assertEquals(1, chapter.value)
        val menu = compose.onNodeWithContentDescription(fixture.app.getString(io.legado.app.R.string.menu))
        menu.assertIsDisplayed().performClick()
        visiblePositiveWidth("补齐本章缺图").assertHasClickAction().performClick()
        menu.performClick()
        visiblePositiveWidth("重绘本章分镜").assertHasClickAction().performClick()
        assertEquals(listOf(PlanIntent.FillShots, PlanIntent.RedrawShots), intents)
        compose.onNodeWithText("清理本书图片").assertDoesNotExist()
    }

    @Test fun pagerStopsAtCurrentCharacterAndEvolutionTargetsThatCharacter() {
        val base = RaVisualAssetEntity("a", "book", "portrait_base", cardId,
            styleCardId = VisualStyleStore.DEFAULT, status = "READY", filePath = "/a.webp")
        show(AudioVisualUiState(portraits = persistentListOf(RaVisualRepository.Portrait(cardId, name, base.filePath),
            RaVisualRepository.Portrait("b", "秦音", "/b.webp")), assets = persistentListOf(base,
            base.copy(id = "v", kind = "portrait_appearance", appearanceVersion = 1, effectiveChapter = 4,
                changeSummary = "眉间浅痣 · 第5章 [1]", promptText = "冻结后的画面", referenceAssetId = base.id),
            base.copy(id = "angry", kind = "portrait_emotion", emotionBucket = "愤怒"),
            base.copy(id = "b", internalCardId = "b", filePath = "/b.webp")), hasImageModels = true, portraitTargets = persistentListOf(0)))
        compose.onNodeWithText("生图").assertDoesNotExist()
        compose.onNodeWithText("相册替换").assertDoesNotExist()
        compose.onNodeWithText("演进外观").assertDoesNotExist()
        visiblePositiveWidth("×2")
        compose.onNodeWithTag("cover-v", true).assertIsDisplayed()
        compose.onAllNodesWithText("基准大头照")[0].performClick()
        visiblePositiveWidth("当前项（2张）")
        visiblePositiveWidth("本角色全部（3张）").performClick()
        visiblePositiveWidth("2 / 3")
        compose.onNodeWithTag("pager").performTouchInput { swipeLeft() }
        visiblePositiveWidth("3 / 3")
        visiblePositiveWidth("$name · 愤怒 v0 · 第1章")
        visiblePositiveWidth("当前项（2张）").performClick()
        visiblePositiveWidth("2 / 2")
        compose.onNodeWithTag("pager").performTouchInput { swipeRight() }
        visiblePositiveWidth("1 / 2")
        repeat(2) { compose.onNodeWithTag("pager").performTouchInput { swipeLeft() }; compose.waitForIdle() }
        visiblePositiveWidth("2 / 2")
        visiblePositiveWidth("$name · 基准大头照 v1 · 第5章")
        visiblePositiveWidth("眉间浅痣 · 第5章 [1]\n冻结后的画面")
        compose.onNodeWithContentDescription("演进外观").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("眉间多了一颗痣")
        compose.onNodeWithText("提交生成").performClick()
        compose.runOnIdle { assertEquals(PlanIntent.Evolve(cardId, "眉间多了一颗痣",0), intents.single()) }
    }

    @Test fun compactCinemaHasOnlyThreeTabsInCanonicalOrder() {
        val selected = mutableStateOf(0)
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine="md3", themeMode="1"))) {
                io.legado.app.ui.ttssrv.RoleScriptTabRow(selected.value) { selected.value = it }
            }
        }
        val left = listOf("演员", "剧本", "视听规划").mapIndexed { index, title ->
            val node = visiblePositiveWidth(title)
            node.performClick()
            compose.runOnIdle { assertEquals(index, selected.value) }
            node.fetchSemanticsNode().boundsInRoot.left
        }
        assertTrue(left.zipWithNext().all { (a, b) -> a < b })
        compose.onNodeWithText("图集").assertDoesNotExist()
        compose.onNodeWithText("规划").assertDoesNotExist()
    }
}
