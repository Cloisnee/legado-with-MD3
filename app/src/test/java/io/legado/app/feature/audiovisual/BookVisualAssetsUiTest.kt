package io.legado.app.feature.audiovisual

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import io.legado.app.help.config.AppConfigStore
import org.junit.Before
import splitties.init.injectAsAppCtx
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.legado.app.domain.model.settings.AppShellSettings
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.feature.audiovisual.gallery.AssetsIntent
import io.legado.app.feature.audiovisual.gallery.BookAlbum
import io.legado.app.feature.audiovisual.gallery.BookVisualAssetsTab
import io.legado.app.feature.audiovisual.gallery.AssetsUiState
import io.legado.app.ui.book.cache.manage.BookCacheManageScreen
import io.legado.app.ui.book.cache.manage.BookCacheManageUiState
import io.legado.app.ui.book.readaloud.cache.TtsCacheUiState
import io.legado.app.ui.theme.AppTheme
import kotlinx.collections.immutable.persistentListOf
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35], qualifiers = "zh-rCN-w360dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class BookVisualAssetsUiTest {
    @get:Rule val compose = createComposeRule()

    @Before fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.injectAsAppCtx()
        AppConfigStore.init(app)
    }

    @Test fun bookAssetsManagementKeepsOnlyCanonicalActionsAndSwitchesAllThreeTabs() {
        val book = BookAlbum("book-key", "测试书", persistentListOf("portrait.webp"), persistentListOf("shot.webp"),
            io.legado.app.data.repository.ImageImpact("book-key", null,null,true,"test",1,1,2,1,1,1,4,0))
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
                BookCacheManageScreen(
                    assets = AssetsUiState(books = persistentListOf(), albums = persistentListOf(book)),
                    send = {}, onAlbum = { _, _ -> }, state = BookCacheManageUiState(isLoading = false),
                    onBackClick = {}, onIntent = {}, audioState = TtsCacheUiState(loading = false),
                )
            }
        }
        compose.onNodeWithContentDescription("朗读日志").assertExists()
        compose.onNodeWithContentDescription("导入导出书籍资产").assertExists()
        compose.onNodeWithContentDescription("搜索").assertDoesNotExist()
        compose.onNodeWithText("筛选").assertDoesNotExist()
        compose.onNodeWithText("未在架").assertDoesNotExist()
        fun tab(title: String) = compose.onNode(hasText(title) and isSelectable())
        tab("书籍文本").assertIsSelected().assertIsDisplayed()
        tab("书籍音频").performClick().assertIsSelected()
        compose.onNodeWithText("暂无音频缓存").assertIsDisplayed()
        compose.onAllNodesWithText("书籍音频").assertCountEquals(1)
        tab("书籍图集").performClick().assertIsSelected()
        compose.onNodeWithTag("album-人物立绘").assertIsDisplayed()
        compose.onNodeWithTag("album-章节分镜").assertIsDisplayed()
        tab("书籍文本").performClick().assertIsSelected()
        compose.onNodeWithText("书架书籍").assertDoesNotExist()
        compose.onNodeWithText("暂无文本缓存").assertIsDisplayed()
    }

    @Test fun emptyGalleryMatchesTextAndAudioCacheEmptyRows() {
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
                BookCacheManageScreen(
                    assets = AssetsUiState(), send = {}, onAlbum = { _, _ -> },
                    state = BookCacheManageUiState(isLoading = false), onBackClick = {}, onIntent = {},
                    audioState = TtsCacheUiState(loading = false),
                )
            }
        }
        fun tab(title: String) = compose.onNode(hasText(title) and isSelectable())
        tab("书籍文本").assertIsSelected()
        compose.onNodeWithText("暂无文本缓存").assertIsDisplayed()
        tab("书籍音频").performClick()
        compose.onNodeWithText("暂无音频缓存").assertIsDisplayed()
        tab("书籍图集").performClick()
        compose.onNodeWithText("暂无图集缓存").assertIsDisplayed()
    }

    @Test fun bookAlbumKeepsTwoIndependentPhotoContainersAndClearKeepsIntentScoped() {
        val opened = mutableListOf<Pair<String, Boolean>>()
        val intents = mutableListOf<AssetsIntent>()
        val book = BookAlbum("book-key", "测试书", persistentListOf("portrait.webp"), persistentListOf("shot.webp"),
            io.legado.app.data.repository.ImageImpact("book-key", null,null,true,"test",1,1,2,1,1,1,4,0))
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
                BookVisualAssetsTab(persistentListOf(book), androidx.compose.foundation.layout.PaddingValues(),
                    { key, shots -> opened += key to shots }, intents::add)
            }
        }
        compose.onNodeWithText("测试书").assertIsDisplayed()
        compose.onNodeWithTag("album-人物立绘").assertIsDisplayed().assertHasClickAction().performClick()
        compose.runOnIdle { assertTrue(opened.contains("book-key" to false)) }
        compose.onNodeWithTag("album-章节分镜").assertIsDisplayed().assertHasClickAction().performClick()
        compose.runOnIdle { assertTrue(opened.contains("book-key" to true)) }
        compose.onNodeWithContentDescription("清空本书所有立绘与分镜图").performClick()
        compose.onNodeWithText("清空本书图片").assertIsDisplayed()
        compose.onNodeWithText("分镜脚本保留", substring = true).assertIsDisplayed()
        assertTrue(intents.isEmpty())
        compose.onNodeWithText("基准 1 张 + 演进 1 张 + 情绪 2 张，共 4 张",substring=true).assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertTrue(intents.isEmpty()) }
        compose.onNodeWithContentDescription("清空本书所有立绘与分镜图").performClick()
        compose.onNodeWithText("清空").performClick()
        compose.runOnIdle { assertTrue(intents.single() == AssetsIntent.Clear("book-key",book.impact)) }
    }

    @Test fun transferFailureIsPersistentCopyableDialogNotAToast() {
        val intents = mutableListOf<AssetsIntent>()
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
                BookCacheManageScreen(assets = AssetsUiState(transferError = "导入书籍资产失败" to "文件损坏，请重新选择"),
                    send = intents::add, onAlbum = { _, _ -> }, state = BookCacheManageUiState(isLoading = false),
                    onBackClick = {}, onIntent = {}, audioState = TtsCacheUiState(loading = false))
            }
        }
        compose.onNode(isDialog()).assertExists()
        compose.onNodeWithText("导入书籍资产失败").assertIsDisplayed()
        compose.onNodeWithText("文件损坏，请重新选择").assertIsDisplayed()
        compose.onNodeWithText("复制原因").assertHasClickAction()
        compose.onNodeWithText("我知道了").performClick()
        compose.runOnIdle { assertTrue(intents.single() == AssetsIntent.DismissTransferError) }
    }
    private fun previewIntent(button: String, expected: AssetsIntent) {
        val intents = mutableListOf<AssetsIntent>()
        val preview = io.legado.app.data.repository.BookImportPreview("once", "参考音将移除 2 个")
        compose.setContent {
            AppTheme(AppUiConfiguration(appShell = AppShellSettings(composeEngine = "md3", themeMode = "1"))) {
                BookCacheManageScreen(assets = AssetsUiState(pendingImport = preview),
                    send = intents::add, onAlbum = { _, _ -> }, state = BookCacheManageUiState(isLoading = false),
                    onBackClick = {}, onIntent = {}, audioState = TtsCacheUiState(loading = false))
            }
        }
        compose.onNodeWithText("参考音将移除 2 个").assertIsDisplayed()
        compose.runOnIdle { assertTrue(intents.isEmpty()) }
        compose.onNodeWithText(button).performClick()
        compose.runOnIdle { assertTrue(intents.single() == expected) }
    }
    @Test fun cancelPreviewNeverSendsConfirm() = previewIntent("取消", AssetsIntent.CancelImport("once"))
    @Test fun confirmOnlySendsTheDisplayedSession() = previewIntent("确认整书替换", AssetsIntent.ConfirmImport("once"))

}
