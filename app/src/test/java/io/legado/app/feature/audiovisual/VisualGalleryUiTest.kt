package io.legado.app.feature.audiovisual

import android.app.Application
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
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
            // Exercise the real Activity Result callback, including conversion to ReplacePortrait.
            dispatchResult(requestCode,pickedUri)
        }
    }
    private val owner=object:ActivityResultRegistryOwner { override val activityResultRegistry=registry }

    @Before fun setup() { fixture=CardFirstIntegrationFixture() }
    @After fun cleanup() { fixture.close() }

    private fun show(state:AudioVisualUiState) {
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine="md3",themeMode="1"))) {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        VisualGalleryTab(state,opened::add,intents::add)
                    }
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

    @Test fun compactPortraitCardKeepsNameActionsAndPickerResultVisibleAndClickable() {
        show(AudioVisualUiState(portraits=persistentListOf(RaVisualRepository.Portrait(cardId,name,""))))
        visiblePositiveWidth(name)
        visiblePositiveWidth("尚无立绘")
        visiblePositiveWidth("生成立绘").assertHasClickAction().performClick()
        assertEquals(PlanIntent.GeneratePortrait(cardId),intents.single())
        visiblePositiveWidth("详情").performClick()
        assertEquals(listOf(cardId),opened)
        visiblePositiveWidth("相册替换").assertHasClickAction().performClick()
        compose.runOnIdle {
            assertEquals(1,pickerLaunches)
            assertEquals(PlanIntent.ReplacePortrait(cardId,pickedUri),intents.last())
        }
    }

    @Test fun portraitFullscreenPreviewUsesChineseNameInsteadOfInternalUuid() {
        val asset=RaVisualAssetEntity("base-preview","book","portrait_base",cardId,styleCardId=VisualStyleStore.DEFAULT,status="READY",filePath="/preview.webp")
        show(AudioVisualUiState(portraits=persistentListOf(RaVisualRepository.Portrait(cardId,name,asset.filePath)),
            assets=persistentListOf(asset),hasImageModels=true))
        visiblePositiveWidth(name)
        compose.onNodeWithText("基准锚点").performClick()
        visiblePositiveWidth("$name · 基准锚点")
        compose.onAllNodes(hasText(cardId,substring=true)).assertCountEquals(0)
        visiblePositiveWidth("关闭").performClick()
        visiblePositiveWidth(name)
    }

    @Test fun compactStoryboardActionsStayVisibleAndTriggerTheirIntents() {
        val shot=RaStoryboardShotEntity("shot","plan","analysis","book",0,1,1,1,1,1,
            sceneName="庭院",imagePrompt="夜色庭院",styleCardId=VisualStyleStore.DEFAULT)
        show(AudioVisualUiState(visualShots=persistentListOf(shot),hasImageModels=true))
        compose.onNodeWithText("章节分镜").performClick()
        visiblePositiveWidth("补齐本章缺图").assertHasClickAction().performClick()
        visiblePositiveWidth("重绘本章分镜").assertHasClickAction().performClick()
        assertEquals(listOf(PlanIntent.FillShots,PlanIntent.RedrawShots),intents)
        visiblePositiveWidth("清理本书图片").performClick()
        visiblePositiveWidth("清理本书图片缓存")
        compose.onNodeWithText("清理",useUnmergedTree=true).performClick()
        compose.runOnIdle { assertEquals(PlanIntent.ClearBookImages,intents.last()) }
    }

    @Test fun compactCinemaTabsHaveFourTwoCharacterTitles() {
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell=AppShellSettings(composeEngine="md3", themeMode="1"))) {
                io.legado.app.ui.ttssrv.RoleScriptTabRow(0) {}
            }
        }
        val left = listOf("演员", "剧本", "规划", "图集").map { visiblePositiveWidth(it).fetchSemanticsNode().boundsInRoot.left }
        assertTrue(left.zipWithNext().all { (a, b) -> a < b })
        compose.onNodeWithText("视听规划").assertDoesNotExist()
    }
}
