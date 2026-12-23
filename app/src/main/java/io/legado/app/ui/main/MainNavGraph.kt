package io.legado.app.ui.main
import io.legado.app.model.ReadBook

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.metadata
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import io.legado.app.R
import io.legado.app.constant.BookType
import io.legado.app.core.ui.morph.BookCoverMorphAnchors
import io.legado.app.core.ui.morph.isAnchorVisibleInScreen
import io.legado.app.core.ui.player.PlayerMorphAppearance
import io.legado.app.core.ui.player.PlayerMorphHost
import io.legado.app.domain.model.BookSearchScope
import io.legado.app.domain.model.PlaybackCapsuleSource
import io.legado.app.domain.model.PlaybackCapsuleState
import io.legado.app.domain.model.settings.AppUiConfiguration
import io.legado.app.feature.reader.platform.ReaderPerfTrace
import io.legado.app.model.AudioPlay
import io.legado.app.model.Download
import io.legado.app.model.ReadAloudSessionStore
import io.legado.app.model.SourceCallBack
import io.legado.app.service.AudioPlayService
import io.legado.app.service.BaseReadAloudService
import io.legado.app.ui.about.AboutEffect
import io.legado.app.ui.about.AboutScreen
import io.legado.app.ui.about.AboutViewModel
import io.legado.app.ui.book.audio.AudioPlayEffect
import io.legado.app.ui.book.audio.AudioPlayIntent
import io.legado.app.ui.book.audio.AudioPlayScreenContent
import io.legado.app.ui.book.audio.AudioPlayViewModel
import io.legado.app.ui.book.bookmark.AllBookmarkRouteScreen
import io.legado.app.ui.book.cache.manage.BookCacheManageRouteScreen
import io.legado.app.ui.book.explore.ExploreShowIntent
import io.legado.app.ui.book.explore.ExploreShowRouteScreen
import io.legado.app.ui.book.explore.ExploreShowViewModel
import io.legado.app.ui.book.import.local.ImportBookRouteScreen
import io.legado.app.ui.book.import.remote.RemoteBookRouteScreen
import io.legado.app.ui.book.info.BookInfoRouteScreen
import io.legado.app.ui.book.info.BookInfoViewModel
import io.legado.app.ui.book.info.edit.BookInfoEditScreen
import io.legado.app.ui.book.info.edit.BookInfoEditViewModel
import io.legado.app.ui.book.manage.BookshelfManageRouteScreen
import io.legado.app.ui.book.manga.MangaReaderIntent
import io.legado.app.ui.book.manga.MangaReaderRouteScreen
import io.legado.app.ui.book.manga.MangaReaderViewModel
import io.legado.app.ui.book.read.ReadBookController
import io.legado.app.ui.book.read.ReadBookInitRequest
import io.legado.app.ui.book.read.ReadBookIntent
import io.legado.app.ui.book.read.ReadBookRouteScreen
import io.legado.app.ui.book.read.ReadBookViewModel
import io.legado.app.ui.book.read.ReaderSessionViewModel
import io.legado.app.ui.book.readRecord.ReadRecordOverviewRouteScreen
import io.legado.app.ui.book.readRecord.ReadRecordRouteScreen
import io.legado.app.ui.book.readaloud.ReadAloudPlayerOverlayBus
import io.legado.app.ui.book.readaloud.cache.TtsCacheRouteScreen
import io.legado.app.ui.book.readaloud.morph.ReadAloudMorphState
import io.legado.app.ui.book.readaloud.player.rememberPlayerThemeOverride
import io.legado.app.ui.book.search.SearchIntent
import io.legado.app.ui.book.search.SearchRouteScreen
import io.legado.app.ui.book.search.SearchViewModel
import io.legado.app.ui.book.searchContent.SearchContentRouteScreen
import io.legado.app.ui.book.searchContent.SearchContentViewModel
import io.legado.app.ui.book.source.debug.BookSourceDebugRoute
import io.legado.app.ui.book.source.debug.BookSourceDebugViewModel
import io.legado.app.ui.book.source.edit.BookSourceEditRoute
import io.legado.app.ui.book.source.edit.BookSourceEditViewModel
import io.legado.app.ui.book.source.manage.BookSourceRouteScreen
import io.legado.app.ui.book.toc.TocIntent
import io.legado.app.ui.book.toc.TocRouteScreen
import io.legado.app.ui.book.toc.TocViewModel
import io.legado.app.ui.book.toc.rule.TxtRuleRouteScreen
import io.legado.app.ui.book.toc.rule.preview.TxtTocRulePreviewRouteScreen
import io.legado.app.ui.browser.WebViewModel
import io.legado.app.ui.browser.WebViewRouteScreen
import io.legado.app.ui.config.ConfigNavScreen
import io.legado.app.ui.config.backupConfig.BackupConfigRouteScreen
import io.legado.app.ui.config.coverConfig.CoverAlbumManageRouteScreen
import io.legado.app.ui.config.coverConfig.CoverConfigRouteScreen
import io.legado.app.ui.config.customTheme.CustomThemeRouteScreen
import io.legado.app.ui.config.downloadCacheConfig.DownloadCacheConfigRouteScreen
import io.legado.app.ui.config.labConfig.LabConfigRouteScreen
import io.legado.app.ui.config.otherConfig.OtherConfigRouteScreen
import io.legado.app.ui.config.readConfig.ReadConfigRouteScreen
import io.legado.app.ui.config.themeConfig.ThemeConfigRouteScreen
import io.legado.app.ui.config.themeManage.ThemeManageRouteScreen
import io.legado.app.ui.dict.rule.DictRuleRouteScreen
import io.legado.app.ui.highlightTagRule.HighlightTagRuleRouteScreen
import io.legado.app.ui.login.SourceLoginIntent
import io.legado.app.ui.login.SourceLoginRoute
import io.legado.app.ui.login.SourceLoginType
import io.legado.app.ui.login.SourceLoginViewModel
import io.legado.app.ui.replace.ReplaceRuleRouteScreen
import io.legado.app.ui.replace.edit.ReplaceEditRouteScreen
import io.legado.app.ui.replace.edit.ReplaceEditViewModel
import io.legado.app.ui.rss.article.MainRouteRssSort
import io.legado.app.ui.rss.article.RssSortRouteScreen
import io.legado.app.ui.rss.favorites.RssFavoritesRouteScreen
import io.legado.app.ui.rss.read.MainRouteRssRead
import io.legado.app.ui.rss.read.RssReadRouteScreen
import io.legado.app.ui.rss.source.debug.RssSourceDebugRoute
import io.legado.app.ui.rss.source.debug.RssSourceDebugViewModel
import io.legado.app.ui.rss.source.edit.RssSourceEditRoute
import io.legado.app.ui.rss.source.edit.RssSourceEditViewModel
import io.legado.app.ui.rss.source.manage.RssSourceRouteScreen
import io.legado.app.ui.rss.subscription.RuleSubRouteScreen
import io.legado.app.ui.widget.components.changeSource.ChangeSourceSheet
import io.legado.app.utils.openUrl
import io.legado.app.utils.sendToClip
import io.legado.app.utils.startActivityForBook
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.toggleSystemBar
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * WebView 类页面（内置浏览器、订阅阅读）只做位移转场。
 *
 * WebView 是 AndroidView interop view：所在子树一旦被加上 graphicsLayer（fade 的 alpha、
 * scaleOut 的缩放），Compose 会把网页一并画进离屏 RenderNode
 * （`AndroidViewHolder.draw` → `AndroidComposeView.drawAndroidView`），Chromium 在这条绘制路径上
 * 不稳定，部分设备会表现为网页闪烁。`slideIntoContainer` / `slideOutOfContainer` 只改 layout
 * offset、不产生图层，所以这里保留默认的位移与时长，去掉 fade 与 scale。
 */
private fun webViewEntryMetadata(predictiveBackEnabled: Boolean) = metadata {
    put(NavDisplay.TransitionKey) {
        slideIntoContainer(
            towards = AnimatedContentTransitionScope.SlideDirection.Start,
            animationSpec = tween(durationMillis = 480, easing = FastOutSlowInEasing),
            initialOffset = { fullWidth -> fullWidth }
        ) togetherWith slideOutOfContainer(
            towards = AnimatedContentTransitionScope.SlideDirection.Start,
            animationSpec = tween(durationMillis = 480, easing = FastOutSlowInEasing),
            targetOffset = { fullWidth -> fullWidth / 4 }
        )
    }
    put(NavDisplay.PopTransitionKey) {
        slideIntoContainer(
            towards = AnimatedContentTransitionScope.SlideDirection.Start,
            animationSpec = tween(durationMillis = 480, easing = FastOutSlowInEasing),
            initialOffset = { fullWidth -> -fullWidth / 4 }
        ) togetherWith slideOutOfContainer(
            towards = AnimatedContentTransitionScope.SlideDirection.Start,
            animationSpec = tween(durationMillis = 480, easing = FastOutSlowInEasing),
            targetOffset = { fullWidth -> fullWidth }
        )
    }
    if (predictiveBackEnabled) {
        put(NavDisplay.PredictivePopTransitionKey) { _ ->
            slideIntoContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Start,
                animationSpec = tween(easing = FastOutSlowInEasing),
                initialOffset = { fullWidth -> -fullWidth / 4 }
            ) togetherWith slideOutOfContainer(
                towards = AnimatedContentTransitionScope.SlideDirection.Start,
                animationSpec = tween(easing = FastOutSlowInEasing),
                targetOffset = { fullWidth -> fullWidth }
            )
        }
    }
}

/** 全屏书页（阅读/漫画）走普通 nav3 场景：与文本阅读页同一段 600ms 交叉淡入淡出。 */
private fun readerEntryMetadata(predictiveBackEnabled: Boolean) = metadata {
    put(NavDisplay.TransitionKey) {
        fadeIn(animationSpec = tween(600)) togetherWith fadeOut(animationSpec = tween(600))
    }
    put(NavDisplay.PopTransitionKey) {
        fadeIn(animationSpec = tween(600)) togetherWith fadeOut(animationSpec = tween(600))
    }
    if (predictiveBackEnabled) {
        put(NavDisplay.PredictivePopTransitionKey) { _ ->
            fadeIn(animationSpec = tween(600)) togetherWith fadeOut(animationSpec = tween(600))
        }
    }
}

/** 详情页更快一档：它是「打开一本书」的第二段，下面还压着阅读页。 */
private fun bookInfoEntryMetadata(predictiveBackEnabled: Boolean) = metadata {
    put(NavDisplay.TransitionKey) {
        fadeIn(animationSpec = tween(300)) togetherWith fadeOut(animationSpec = tween(300))
    }
    put(NavDisplay.PopTransitionKey) {
        fadeIn(animationSpec = tween(300)) togetherWith fadeOut(animationSpec = tween(300))
    }
    if (predictiveBackEnabled) {
        put(NavDisplay.PredictivePopTransitionKey) { _ ->
            fadeIn(animationSpec = tween(300)) togetherWith fadeOut(animationSpec = tween(300))
        }
    }
}
/** Keep parent overlays composed while NavDisplay leaves animation to the search scene or player host. */
private fun modalOverlayEntryMetadata(): Map<String, Any> =
    ModalOverlaySceneStrategy.modalOverlay() + metadata {
        put(NavDisplay.TransitionKey) { EnterTransition.None togetherWith ExitTransition.None }
        put(NavDisplay.PopTransitionKey) { EnterTransition.None togetherWith ExitTransition.None }
        put(NavDisplay.PredictivePopTransitionKey) { _ ->
            EnterTransition.None togetherWith ExitTransition.None
        }
    }

/**
 * 听书播放弹层「经典控制」的目标判定：栈顶是阅读界面时把请求交给它，
 * 否则新开阅读界面。抽成纯函数以便单测覆盖这条分支。
 *
 * 播放弹层不在导航栈上，所以判据是「当前顶层」而不是「上一站」。
 */
internal fun isReaderOnTop(backStack: List<NavKey>): Boolean =
    backStack.lastOrNull() is MainRouteReadBook

@Composable
private fun ConsumeBookPageResult(
    route: NavKey,
    isTop: Boolean,
    tracker: MainNavRouteTracker,
    onResult: suspend (BookPageResult) -> Unit,
) {
    val results by tracker.bookPageResults.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val result = results[route]
    LaunchedEffect(route, isTop, result, lifecycleOwner) {
        if (isTop && result != null) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                if (tracker.currentRoute == route && tracker.bookPageResults.value[route] == result) {
                    onResult(result)
                    tracker.takeBookPageResult(route)
                }
            }
        }
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
fun MainActivity.mainEntryProvider(
    backStack: MutableList<NavKey>,
    configuration: AppUiConfiguration,
    showMangaUi: Boolean,
    useRail: Boolean,
    sharedTransitionScope: SharedTransitionScope,
    navigateToRoute: (NavKey) -> Unit,
    panesEnabled: Boolean,
    onNavigationRailWidthChanged: (androidx.compose.ui.unit.Dp) -> Unit,
    onNavigateBack: () -> Unit,
    /**
     * 「胶囊 ↔ 听书播放页」的形变状态。
     *
     * 主界面要把听书胶囊排在悬浮底栏同一行里，需要把胶囊的锚点上报给同一个进度源，
     * 所以这里透传（其余目的地不用）。
     */
    readAloudMorph: ReadAloudMorphState?,
    homePlaybackCapsuleEnabled: Boolean,
    capsuleAnchorPreview: io.legado.app.domain.model.PlaybackCapsuleState?,
) = mainPaneEntryProvider(backStack, panesEnabled, navRouteTracker, navigateToRoute) {
    entry<MainRouteToc> { route ->
        // VM 提到 entry 里，是为了让「规则列表选好的规则」能从这里回灌（SaveTocRegex）。
        val tocViewModel = koinViewModel<TocViewModel>()
        ConsumeBookPageResult(route, backStack.lastOrNull() == route, navRouteTracker) { result ->
            when (result) {
                is BookPageResult.TxtTocRuleChosen -> {
                    tocViewModel.onIntent(TocIntent.SaveTocRegex(result.rule))
                }

                else -> Unit
            }
        }
        TocRouteScreen(
            viewModel = tocViewModel,            bookUrl = route.bookUrl,
            initialPage = route.initialPage,
            onBackClick = { closeBookPage(backStack, route) },
            onChapterClick = { index ->
                closeBookPage(backStack, route, BookPageResult.ChapterSelected(index, 0))
            },
            onBookmarkClick = { index, position ->
                closeBookPage(backStack, route, BookPageResult.ChapterSelected(index, position))
            },
            onOpenReplaceRule = { editor ->
                onNavigateToRoute(editor?.let { MainRouteReplaceEdit(it) } ?: MainRouteReplaceRules(
                    route.bookUrl
                ))
            },
            onPickLocalTocRule = { regex ->
                onNavigateToRoute(
                    MainRouteTxtTocRule(
                        initialRule = regex,
                        pickForBookUrl = route.bookUrl,
                    )
                )
            },
        )
    }
    entry<MainRouteBookInfoEdit> { route ->        val viewModel = koinViewModel<BookInfoEditViewModel>()
        LaunchedEffect(route.bookUrl) { viewModel.loadBook(route.bookUrl) }
        BookInfoEditScreen(
            viewModel = viewModel,
            onBack = { closeBookPage(backStack, route) },
            onSave = {
                viewModel.save {
                    closeBookPage(
                        backStack,
                        route,
                        BookPageResult.InfoEdited
                    )
                }
            },
        )
    }
    entry<MainRouteReplaceRules> { route ->        ReplaceRuleRouteScreen(
            bookUrl = route.bookUrl,
            onBackClick = { closeBookPage(backStack, route) },
            onNavigateToEdit = { onNavigateToRoute(MainRouteReplaceEdit(it)) },
        )
    }
    entry<MainRouteReplaceEdit> { route ->        val viewModel =
            koinViewModel<ReplaceEditViewModel>(key = "replace_edit_${route.editor.sessionId}") {
                parametersOf(route.editor)
            }
        ReplaceEditRouteScreen(
            viewModel = viewModel,
            onBack = { closeBookPage(backStack, route) },
            onSaveSuccess = { closeBookPage(backStack, route) },
        )
    }
    entry<MainRouteWebView>(
        metadata = webViewEntryMetadata(configuration.appShell.predictiveBackEnabled)
    ) { route ->
        val viewModel = koinViewModel<WebViewModel>(
            key = "WebView:${route.url}:${route.sourceOrigin}:${route.sourceVerificationEnable}",
        )
        val browserIntent = remember(route) {
            Intent().apply {
                putExtra("title", route.title)
                putExtra("url", route.url)
                putExtra("sourceOrigin", route.sourceOrigin)
                putExtra("sourceName", route.sourceName)
                route.sourceType?.let { putExtra("sourceType", it) }
                putExtra("sourceVerificationEnable", route.sourceVerificationEnable)
                putExtra("refetchAfterSuccess", route.refetchAfterSuccess)
                putExtra("html", route.html)
            }
        }
        WebViewRouteScreen(
            intent = browserIntent,
            viewModel = viewModel,
            onFinish = onNavigateBack,
            onImportBookSource = { importUrl ->
                onNavigateToRoute(MainRouteBookSourceManage(importUrl))
            },
        )
    }
    entry<MainRouteSourceLogin>(
        metadata = ModalOverlaySceneStrategy.modalOverlay(),
    ) { route ->
        DisposableEffect(route) {
            MainActivity.hasActiveSourceLoginRoute = true
            onDispose {
                MainActivity.hasActiveSourceLoginRoute = false
            }
        }
        val viewModel = koinViewModel<SourceLoginViewModel>(
            key = "SourceLogin:${route.type}:${route.sourceKey}:${route.bookUrl}",
        )
        SourceLoginRoute(
            request = SourceLoginIntent.Initialize(route.type, route.sourceKey, route.bookUrl),
            viewModel = viewModel,
            host = this@mainEntryProvider,
            onBack = onNavigateBack,
        )
    }
    entry<MainRouteBookSourceManage> { route ->
        BookSourceRouteScreen(
            initialImportUrl = route.importUrl,
            closeAfterImport = route.importUrl != null,
            onImportClosed = onNavigateBack,
            onBackClick = onNavigateBack,
            onAddSource = { onNavigateToRoute(MainRouteBookSourceEdit()) },
            onEditSource = { onNavigateToRoute(MainRouteBookSourceEdit(it)) },
            onLoginSource = {
                onNavigateToRoute(MainRouteSourceLogin(SourceLoginType.BookSource, it))
            },
            onSearchSource = { sourceName, sourceUrl ->
                val scopeRaw = BookSearchScope.encodeSource(sourceName, sourceUrl)
                onNavigateToRoute(MainRouteSearch(null, scopeRaw))
            },
            onDebugSource = { sourceUrl ->
                onNavigateToRoute(MainRouteBookSourceDebug(sourceUrl))
            },
        )
    }
    entry<MainRouteBookSourceEdit> { route ->
        val viewModel = koinViewModel<BookSourceEditViewModel>(
            key = "BookSourceEdit:${route.sourceUrl.orEmpty()}",
        )
        BookSourceEditRoute(
            sourceUrl = route.sourceUrl,
            viewModel = viewModel,
            onBack = { savedSourceUrl ->
                if (backStack.size == 1) {
                    savedSourceUrl?.let {
                        this@mainEntryProvider.setResult(
                            android.app.Activity.RESULT_OK,
                            Intent().putExtra("origin", it),
                        )
                    }
                    this@mainEntryProvider.finish()
                } else onNavigateBack()
            },
            onLogin = {
                onNavigateToRoute(MainRouteSourceLogin(SourceLoginType.BookSource, it))
            },
            onDebug = { onNavigateToRoute(MainRouteBookSourceDebug(it)) },
            onSearch = { onNavigateToRoute(MainRouteSearch(null, it.toString())) },
        )
    }
    entry<MainRouteRssSourceManage> {
        RssSourceRouteScreen(
            onBackClick = onNavigateBack,
            onEditSource = { onNavigateToRoute(MainRouteRssSourceEdit(it.sourceUrl)) },
            onAddSource = { onNavigateToRoute(MainRouteRssSourceEdit()) },
        )
    }
    entry<MainRouteRssSourceEdit> { route ->
        val viewModel = koinViewModel<RssSourceEditViewModel>(
            key = "RssSourceEdit:${route.sourceUrl.orEmpty()}",
        )
        RssSourceEditRoute(
            sourceUrl = route.sourceUrl,
            viewModel = viewModel,
            onBack = { savedSourceUrl ->
                if (backStack.size == 1) {
                    savedSourceUrl?.let {
                        this@mainEntryProvider.setResult(
                            android.app.Activity.RESULT_OK,
                            Intent().putExtra("origin", it),
                        )
                    }
                    this@mainEntryProvider.finish()
                } else onNavigateBack()
            },
            onLogin = {
                onNavigateToRoute(MainRouteSourceLogin(SourceLoginType.RssSource, it))
            },
            onDebug = { onNavigateToRoute(MainRouteRssSourceDebug(it)) },
        )
    }
    entry<MainRouteBookSourceDebug> { route ->
        val viewModel = koinViewModel<BookSourceDebugViewModel>(
            key = "BookSourceDebug:${route.sourceUrl.orEmpty()}",
        )
        BookSourceDebugRoute(route.sourceUrl, viewModel, onNavigateBack)
    }
    entry<MainRouteRssSourceDebug> { route ->
        val viewModel = koinViewModel<RssSourceDebugViewModel>(
            key = "RssSourceDebug:${route.sourceUrl.orEmpty()}",
        )
        RssSourceDebugRoute(route.sourceUrl, viewModel, onNavigateBack)
    }
    entry<MainRouteHome> {
        val mainViewModel = koinViewModel<MainViewModel>()
        val mainUiState by mainViewModel.uiState.collectAsStateWithLifecycle()
        MainScreen(
            mainUiState = mainUiState,
            onIntent = mainViewModel::onIntent,
            effects = mainViewModel.effects,
            useRail = useRail,
            readAloudMorph = readAloudMorph,
            homePlaybackCapsuleEnabled = homePlaybackCapsuleEnabled,
            capsuleAnchorPreview = capsuleAnchorPreview,
            onNavigationRailWidthChanged = onNavigationRailWidthChanged,
            onMainDestinationChanged = {
                if (panesEnabled) onNavigateToRoute(MainRouteHome)
            },
            onOpenSettings = {
                onNavigateToRoute(MainRouteSettings)
            },
            onNavigateToSearch = { key ->
                onNavigateToRoute(
                    MainRouteSearch(
                        key = key?.trim()?.takeIf { it.isNotEmpty() }
                    )
                )
            },
            onNavigateToScopedSearch = { scopeRaw ->
                onNavigateToRoute(MainRouteSearch(key = null, scopeRaw = scopeRaw))
            },
            onNavigateToRemoteImport = {
                onNavigateToRoute(MainRouteImportRemote)
            },
            onNavigateToLocalImport = {
                onNavigateToRoute(MainRouteImportLocal)
            },
            onNavigateToCache = { groupId ->
                onNavigateToRoute(MainRouteCache(groupId))
            },
            onNavigateToBookCacheManage = {
                onNavigateToRoute(MainRouteBookCacheManage)
            },
            onNavigateToTtsServerCenter = {
                onNavigateToRoute(MainRouteTtsServerCenter)
            },
            onNavigateToReadAloudLogs = {
                onNavigateToRoute(MainRouteTtsCache)
            },
            onNavigateToReadAloudSettings = {
                onNavigateToRoute(MainRouteReadAloudSettings)
            },
            onNavigateToAiModelManage = {
                onNavigateToRoute(MainRouteAiModelManage)
            },
            onNavigateToAiAnalysisSettings = {
                onNavigateToRoute(MainRouteAiAnalysisSettings)
            },
            onNavigateToRoleScriptManage = {
                onNavigateToRoute(MainRouteRoleScriptManage)
            },
            onNavigateToAudioLibrary = {
                onNavigateToRoute(MainRouteAudioLibrary)
            },
            onOpenBookshelfBook = { book, sharedCoverKey ->
                if (book.isAudio) {
                    onNavigateToRoute(
                        MainRouteAudioPlay(
                            bookUrl = book.bookUrl,
                            sharedCoverKey = sharedCoverKey
                        )
                    )
                } else if (!book.isLocal && book.isImage && showMangaUi) {
                    onNavigateToRoute(
                        MainRouteReadManga(
                            bookUrl = book.bookUrl,
                            sharedCoverKey = sharedCoverKey
                        )
                    )
                } else {
                    onNavigateToRoute(
                        MainRouteReadBook(
                            bookUrl = book.bookUrl,
                            sharedCoverKey = sharedCoverKey,
                        )
                    )
                }
            },
            onNavigateToBackupSettings = {
                onNavigateToRoute(MainRouteSettingsBackup)
            },
            onNavigateToBookInfo = { name, author, bookUrl, origin, coverPath, sharedCoverKey ->
                onNavigateToRoute(
                    MainRouteBookInfo(
                        name = name,
                        author = author,
                        bookUrl = bookUrl,
                        origin = origin,
                        coverPath = coverPath,
                        sharedCoverKey = sharedCoverKey
                    )
                )
            },
            onNavigateToExploreShow = { title, sourceUrl, exploreUrl ->
                onNavigateToRoute(
                    MainRouteExploreShow(
                        title = title,
                        sourceUrl = sourceUrl,
                        exploreUrl = exploreUrl
                    )
                )
            },
            onNavigateToSourceLogin = { type, sourceUrl ->
                onNavigateToRoute(MainRouteSourceLogin(type, sourceUrl))
            },
            onNavigateToBookSourceManage = {
                onNavigateToRoute(MainRouteBookSourceManage())
            },
            onNavigateToReplaceRules = { onNavigateToRoute(MainRouteReplaceRules()) },
            onNavigateToBookSourceEdit = {
                onNavigateToRoute(MainRouteBookSourceEdit(it))
            },
            onNavigateToRssSourceManage = {
                onNavigateToRoute(MainRouteRssSourceManage)
            },
            onNavigateToRssSourceEdit = {
                onNavigateToRoute(MainRouteRssSourceEdit(it))
            },
            onNavigateToRssSort = { sourceUrl, sortUrl, key ->
                onNavigateToRoute(
                    MainRouteRssSort(
                        sourceUrl = sourceUrl,
                        sortUrl = sortUrl,
                        key = key
                    )
                )
            },
            onNavigateToRssRead = { title, origin, link, openUrl, startPage ->
                onNavigateToRoute(
                    MainRouteRssRead(
                        title = title,
                        origin = origin,
                        link = link,
                        openUrl = openUrl,
                        startPage = startPage
                    )
                )
            },
            onNavigateToRssFavorites = {
                onNavigateToRoute(MainRouteRssFavorites)
            },
            onNavigateToRuleSub = {
                onNavigateToRoute(MainRouteRuleSub)
            },
            onNavigateToReadRecord = {
                onNavigateToRoute(MainRouteReadRecord)
            },
            onNavigateToReadRecordOverview = {
                onNavigateToRoute(MainRouteReadRecordOverview)
            },
            onNavigateToHighlightTagRule = {
                onNavigateToRoute(MainRouteHighlightTagRule)
            },
            onNavigateToDictRule = {
                onNavigateToRoute(MainRouteDictRule)
            },
            onNavigateToTxtTocRule = {
                onNavigateToRoute(MainRouteTxtTocRule())
            },
            onNavigateToAllBookmark = {
                onNavigateToRoute(MainRouteAllBookmark)
            },
            onNavigateToAbout = {
                onNavigateToRoute(MainRouteAbout)
            },
            sharedTransitionScope = sharedTransitionScope,
            animatedVisibilityScope = LocalNavAnimatedContentScope.current,
        )
    }

    entry<MainRouteSettings> {
        ConfigNavScreen(
            onBackClick = { onNavigateBack() },
            onNavigateToOther = { pushRoute(MainRouteSettingsOther) },
            onNavigateToRead = { pushRoute(MainRouteSettingsRead) },
            onNavigateToCover = { pushRoute(MainRouteSettingsCover) },
            onNavigateToTheme = { pushRoute(MainRouteSettingsTheme) },
            onNavigateToBackup = { pushRoute(MainRouteSettingsBackup) },
            onNavigateToDownloadCache = { pushRoute(MainRouteSettingsDownloadCache) },
            onNavigateToLab = { pushRoute(MainRouteSettingsLabConfig) },        )
    }

    entry<MainRouteSettingsOther> {
        OtherConfigRouteScreen(onBackClick = { onNavigateBack() })
    }

    entry<MainRouteSettingsRead> {
        ReadConfigRouteScreen(onBackClick = { onNavigateBack() })
    }

    entry<MainRouteSettingsCover> {
        CoverConfigRouteScreen(
            onBackClick = { onNavigateBack() },
            onNavigateToCoverAlbums = {
                pushRoute(MainRouteSettingsCoverAlbums)
            },
        )
    }

    entry<MainRouteSettingsCoverAlbums> {
        CoverAlbumManageRouteScreen(onBackClick = { onNavigateBack() })
    }

    entry<MainRouteSettingsTheme> {
        ThemeConfigRouteScreen(
            onBackClick = { onNavigateBack() },
            onNavigateToCustomTheme = { pushRoute(MainRouteSettingsCustomTheme) },
            onNavigateToThemeManage = { pushRoute(MainRouteSettingsThemeManage) }
        )
    }

    entry<MainRouteSettingsBackup> {
        BackupConfigRouteScreen(onBackClick = { onNavigateBack() })
    }

    entry<MainRouteSettingsDownloadCache> {
        DownloadCacheConfigRouteScreen(onBackClick = { onNavigateBack() })
    }

    entry<MainRouteSettingsLabConfig> {
        LabConfigRouteScreen(onBackClick = { onNavigateBack() })
    }


    entry<MainRouteSettingsCustomTheme> {
        CustomThemeRouteScreen(
            onBackClick = { onNavigateBack() }
        )
    }

    entry<MainRouteSettingsThemeManage> {
        ThemeManageRouteScreen(onBackClick = { onNavigateBack() })
    }

    entry<MainRouteImportLocal> {
        ImportBookRouteScreen(
            onBackClick = { onNavigateBack() }
        )
    }

    entry<MainRouteImportRemote> {
        RemoteBookRouteScreen(
            onBackClick = { onNavigateBack() }
        )
    }

    entry<MainRouteCache> { route ->
        BookshelfManageRouteScreen(
            groupId = route.groupId,
            onBackClick = { onNavigateBack() },
            onOpenBookInfo = { name, author, bookUrl ->
                onNavigateToRoute(
                    MainRouteBookInfo(
                        name = name,
                        author = author,
                        bookUrl = bookUrl
                    )
                )
            }
        )
    }

    entry<MainRouteBookCacheManage> {
        BookCacheManageRouteScreen(
            onBackClick = { onNavigateBack() },
            onOpenReadAloudLogs = { onNavigateToRoute(MainRouteTtsCache) },
            onAlbum = { key, shots -> onNavigateToRoute(if (shots) MainRouteShotAlbum(key) else MainRoutePortraitAlbum(key)) },
        )
    }

    entry<MainRoutePortraitAlbum> { route ->
        io.legado.app.feature.audiovisual.gallery.AlbumRoute(route.bookKey, false, { onNavigateBack() }) {
            onNavigateToRoute(MainRouteCharacterDetail(route.bookKey, it))
        }
    }
    entry<MainRouteShotAlbum> { route ->
        io.legado.app.feature.audiovisual.gallery.AlbumRoute(route.bookKey, true, { onNavigateBack() }) {}
    }

    entry<MainRouteReadBook>(
        metadata = readerEntryMetadata(configuration.appShell.predictiveBackEnabled)
    ) { route ->
        run {  // [ttsrv] 私密闸门已剥离（隐私功能不入）
            ReaderPerfTrace.marker("nav.entry.begin")
            val readBookViewModel = koinViewModel<ReadBookViewModel>(
                key = "ReadBook:${route.bookUrl ?: "last-read"}"
            )
            ReaderPerfTrace.marker("nav.book-vm.ready")
            val readerSessionViewModel = koinViewModel<ReaderSessionViewModel>(
                key = "ReaderSession:${route.bookUrl ?: "last-read"}"
            )
            ReaderPerfTrace.marker("nav.viewmodels.ready")
            val controller = remember(readBookViewModel, readerSessionViewModel) {
                ReadBookController(
                    this@mainEntryProvider,
                    readBookViewModel,
                    readerSessionViewModel,
                    // 画布在首次组合就会请求分页，本路由要开哪本书必须随构造就位：
                    // 那期间 ReadBook 单例里可能还是上一本书的章节。
                    routeBookUrl = route.bookUrl,
                )
            }
            ReaderPerfTrace.marker("nav.controller.ready")
            val lifecycleOwner = LocalLifecycleOwner.current
            val initRequest = remember(route) {
                ReadBookInitRequest(
                    bookUrl = route.bookUrl,
                    inBookshelf = route.inBookshelf,
                    chapterChanged = route.chapterChanged,
                )
            }
            val effectsReady = remember(readBookViewModel) { CompletableDeferred<Unit>() }
            ConsumeBookPageResult(
                route,
                backStack.lastOrNull() == route,
                navRouteTracker
            ) { result ->
                effectsReady.await()
                when (result) {
                    is BookPageResult.ChapterSelected -> readBookViewModel.onIntent(
                        ReadBookIntent.OpenChapterResult(result.index, result.position)
                    )

                    is BookPageResult.TxtTocRuleChosen -> readBookViewModel.onIntent(
                        ReadBookIntent.TocRegexResult(result.rule)
                    )
                    BookPageResult.RulesClosed -> readBookViewModel.onIntent(ReadBookIntent.ReplaceRuleResult)
                    else -> Unit
                }
            }
            val bookInfoResults by navRouteTracker.bookInfoResults.collectAsStateWithLifecycle()
            LaunchedEffect(bookInfoResults[route], backStack.lastOrNull()) {
                if (backStack.lastOrNull() == route && bookInfoResults.containsKey(route)) {
                    effectsReady.await()
                    navRouteTracker.takeBookInfoResult(route)?.let { deleted ->
                        readBookViewModel.onIntent(ReadBookIntent.BookInfoResult(deleted))
                    }
                }
            }
            val readerResumeState = remember(controller, lifecycleOwner) { booleanArrayOf(false) }
            val collectorReady = remember(readBookViewModel) { booleanArrayOf(false) }
            // 是否跟随朗读位置：用户手动翻页/跳章后为 false，此时回阅读界面不回拉可见页。
            val readAloudSessionStore: ReadAloudSessionStore = org.koin.compose.koinInject()
            val readAloudFollow = remember(readBookViewModel) { booleanArrayOf(true) }
            LaunchedEffect(readAloudSessionStore) {
                readAloudSessionStore.state
                    .map { it.followReadAloudPosition }
                    .distinctUntilChanged()
                    .collect { readAloudFollow[0] = it }
            }
            fun resumeReader() {
                if (readerResumeState[0]) return
                readerResumeState[0] = true
                controller.onResume()
                readBookViewModel.onIntent(ReadBookIntent.OnResume)
                // 回到阅读界面时把可见页对齐到当前朗读位置：朗读期间用户可能进听书页跳段/跳章，
                // 服务驱动的是内部页游标，可见页需要显式回位，否则停在离开时那一页。
                // 只在跟随状态下做（用户手动翻页脱离后不回拉），语义与「回到朗读位置」一致。
                if (ReadBook.isCurrentBookReadAloud && readAloudFollow[0]) {
                    readBookViewModel.onIntent(ReadBookIntent.BackToSpeakingPosition)
                }
            }

            fun pauseReader() {
                if (!readerResumeState[0]) return
                readerResumeState[0] = false
                readBookViewModel.onIntent(ReadBookIntent.OnPause)
                controller.onPause()
            }

            ReadBookRouteScreen(
                viewModel = readBookViewModel,
                readerSessionViewModel = readerSessionViewModel,
                host = controller,
                controller = controller,
                sharedTransitionScope = sharedTransitionScope,
                animatedVisibilityScope = LocalNavAnimatedContentScope.current,
                sharedCoverKey = route.sharedCoverKey,
                isTopRoute = (backStack.lastOrNull() as? MainRouteReadBook)?.let {
                    route.bookUrl == null || it.bookUrl == route.bookUrl
                } ?: false,
                onEffectsReady = { effectsReady.complete(Unit) },
                onOpenToc = { bookUrl, page -> onNavigateToRoute(MainRouteToc(bookUrl, page)) },
                onOpenTocRulePreview = { bookUrl, tocRegex ->
                    onNavigateToRoute(
                        MainRouteTxtTocRulePreview(bookUrl = bookUrl, currentTocRegex = tocRegex)
                    )
                },
                onOpenReplaceRule = { bookUrl, editor ->
                    onNavigateToRoute(editor?.let { MainRouteReplaceEdit(it) }
                        ?: MainRouteReplaceRules(bookUrl))
                },
                onOpenBookInfo = { name, author, bookUrl ->
                    onNavigateToRoute(
                        MainRouteBookInfo(
                            name, author, bookUrl,
                            openRequestId = System.nanoTime(),
                        )
                    )
                },
                onOpenSearch = { word, bookUrl, autoFocus ->
                    onNavigateToRoute(
                        MainRouteSearchContent(
                            bookUrl = bookUrl,
                            searchWord = word,
                            searchResultIndex = readBookViewModel.uiState.value.searchResultIndex,
                            autoFocus = autoFocus,
                        )
                    )
                },
                onOpenScriptReview = { bookName, bookUrl, chapterIndex ->
                    onNavigateToRoute(MainRouteScriptReview(bookName, bookUrl, chapterIndex))
                },
                onOpenReadAloudPlayer = {
                    onNavigateToRoute(MainRouteReadAloudPlayer)
                },
                onOpenTtsCache = {
                    onNavigateToRoute(MainRouteTtsCache)
                },
                onNavigateBack = {
                    MainNavigator.navigateBack(
                        this@mainEntryProvider,
                        backStack,
                        navRouteTracker,
                        fromRoute = route,
                    )
                },
            )

            val pendingReadAloudStart = rememberSaveable(route) { mutableStateOf(route.startReadAloud) }
            DisposableEffect(controller, lifecycleOwner, pendingReadAloudStart) {
                activeReadBookInputHandler = controller
                activeReadBookRoute = route
                MainActivity.hasActiveReadBookRoute = true
                controller.onClose = { onNavigateBack() }
                controller.onStartContentLoadFinish = {
                    if (pendingReadAloudStart.value && ReadBook.readerChapterInputWindow.current != null) {
                        pendingReadAloudStart.value = false
                        if (!ReadBook.isCurrentBookReadAloud) ReadBook.readAloud()
                    }
                }

                val lifecycleObserver = LifecycleEventObserver { _, event ->
                    when (event) {
                        Lifecycle.Event.ON_RESUME -> {
                            if (collectorReady[0]) resumeReader()
                        }

                        Lifecycle.Event.ON_PAUSE -> pauseReader()
                        else -> Unit
                    }
                }
                lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
                onDispose {
                    pauseReader()
                    readBookViewModel.onIntent(ReadBookIntent.OnDispose)
                    lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
                    if (activeReadBookInputHandler === controller) {
                        activeReadBookInputHandler = null
                    }
                    if (activeReadBookRoute == route) {
                        activeReadBookRoute = null
                    }
                    MainActivity.hasActiveReadBookRoute = false
                    controller.onClose = null
                    controller.onStartContentLoadFinish = null
                    controller.clearTts()
                    this@mainEntryProvider.toggleSystemBar(configuration.appShell.showStatusBar)
                }
            }

            LaunchedEffect(route, readBookViewModel, lifecycleOwner) {
                // Resolving the book and applying its read style do not depend on launcher effects.
                // Start that I/O immediately; initData still waits below because it can emit effects.
                val initialBook = readBookViewModel.initReadBookConfig(initRequest)
                effectsReady.await()
                collectorReady[0] = true
                readBookViewModel.initData(initRequest, initialBook) {
                    readBookViewModel.markJustInitData()
                    controller.onRouteInitialized()
                    if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        resumeReader()
                    }
                }
            }
        }
    }

    entry<MainRouteReadManga>(
        metadata = readerEntryMetadata(configuration.appShell.predictiveBackEnabled)
    ) { route ->
        val mangaViewModel = koinViewModel<MangaReaderViewModel>(
            key = "ReadManga:${route.bookUrl ?: "last-read"}",
        )
        ConsumeBookPageResult(route, backStack.lastOrNull() == route, navRouteTracker) { result ->
            when (result) {
                is BookPageResult.ChapterSelected ->
                    mangaViewModel.onIntent(
                        MangaReaderIntent.OpenChapter(
                            result.index,
                            result.position
                        )
                    )

                BookPageResult.BookDeleted -> MainNavigator.navigateBack(
                    this@mainEntryProvider, backStack, navRouteTracker, fromRoute = route,
                )

                else -> Unit
            }
        }
        MangaReaderRouteScreen(
            bookUrl = route.bookUrl,
            inBookshelf = route.inBookshelf,
            chapterChanged = route.chapterChanged,
            openRequestId = route.openRequestId,
            viewModel = mangaViewModel,
            onOpenToc = { bookUrl, page -> onNavigateToRoute(MainRouteToc(bookUrl, page)) },
            restoreSystemBarsVisible = configuration.appShell.showStatusBar,
            sharedTransitionScope = sharedTransitionScope,
            animatedVisibilityScope = LocalNavAnimatedContentScope.current,
            sharedCoverKey = route.sharedCoverKey,
            isTopRoute = backStack.lastOrNull() == route,
            onFinish = {
                MainNavigator.navigateBack(
                    this@mainEntryProvider,
                    backStack,
                    navRouteTracker,
                    fromRoute = route,
                )
            },
            onOpenBookInfo = { name, author, bookUrl ->
                onNavigateToRoute(
                    MainRouteBookInfo(
                        name, author, bookUrl,
                        openRequestId = System.nanoTime(),
                    )
                )
            },
            onOpenSourceLogin = { sourceUrl ->
                onNavigateToRoute(MainRouteSourceLogin(SourceLoginType.BookSource, sourceUrl))
            },
            onOpenSourceEdit = { sourceUrl ->
                onNavigateToRoute(MainRouteBookSourceEdit(sourceUrl))
            },
            onOpenWebView = { title, url, sourceOrigin, sourceName, sourceType ->
                onNavigateToRoute(
                    MainRouteWebView(title, url, sourceOrigin, sourceName, sourceType)
                )
            },
        )
    }

    entry<MainRouteReadAloudPlayer>(metadata = modalOverlayEntryMetadata()) {
        LaunchedEffect(Unit) {
            ReadAloudPlayerOverlayBus.request(PlaybackCapsuleState(source = PlaybackCapsuleSource.ReadAloud))
            if (backStack.size > 1) onNavigateBack() else backStack[0] = MainRouteHome
        }
    }

    // 兼容已保存的导航栈。新入口在 MainActivity 直接打开同窗口播放浮层。
    entry<MainRouteAudioPlay>(metadata = modalOverlayEntryMetadata()) { route ->
        LaunchedEffect(route) {
            ReadAloudPlayerOverlayBus.request(
                PlaybackCapsuleState(
                    source = PlaybackCapsuleSource.AudioBook,
                    bookUrl = route.bookUrl.orEmpty(),
                    inBookshelf = route.inBookshelf,
                )
            )
            if (backStack.size > 1) onNavigateBack() else backStack[0] = MainRouteHome
        }
    }

    entry<MainRouteSearchContent>(
        metadata = modalOverlayEntryMetadata() + ModalOverlaySceneStrategy.searchSlide()
    ) { route ->
        val viewModel = koinViewModel<SearchContentViewModel>(
            key = "SearchContent:${route.bookUrl}",
            parameters = { parametersOf(route) }
        )
        SearchContentRouteScreen(
            viewModel = viewModel,
            isTopRoute = backStack.lastOrNull() == route,
            predictiveBackEnabled = configuration.appShell.predictiveBackEnabled,
            autoFocus = route.autoFocus,
            onBack = { onNavigateBack() },
        )
    }

    entry<MainRouteSearch> { route ->
        val searchViewModel = koinViewModel<SearchViewModel>()

        LaunchedEffect(route.key, route.scopeRaw, searchViewModel) {
            searchViewModel.onIntent(
                SearchIntent.Initialize(
                    key = route.key,
                    scopeRaw = route.scopeRaw
                )
            )
        }

        SearchRouteScreen(
            viewModel = searchViewModel,
            onBack = {
                onNavigateBack()
            },
            onOpenBookInfo = { name, author, bookUrl, origin, coverPath, sharedCoverKey ->
                onNavigateToRoute(
                    MainRouteBookInfo(
                        name = name,
                        author = author,
                        bookUrl = bookUrl,
                        origin = origin,
                        coverPath = coverPath,
                        sharedCoverKey = sharedCoverKey
                    )
                )
            },
            onOpenSourceManage = {
                onNavigateToRoute(MainRouteBookSourceManage())
            },
            sharedTransitionScope = sharedTransitionScope,
            animatedVisibilityScope = LocalNavAnimatedContentScope.current,
        )
    }

    entry<MainRouteRssSort> { route ->
        RssSortRouteScreen(
            sourceUrl = route.sourceUrl,
            initialSortUrl = route.sortUrl,
            initialSearchKey = route.key,
            onBackClick = { onNavigateBack() },
            onSearch = { key ->
                onNavigateToRoute(
                    MainRouteRssSort(
                        sourceUrl = route.sourceUrl,
                        key = key
                    )
                )
            },
            onOpenRead = { title, origin, link, openUrl ->
                if (link?.contains("@js:") == true) {
                    onNavigateToRoute(
                        MainRouteRssSort(
                            sourceUrl = origin,
                            sortUrl = link
                        )
                    )
                } else {
                    onNavigateToRoute(
                        MainRouteRssRead(
                            title = title,
                            origin = origin,
                            link = link,
                            openUrl = openUrl
                        )
                    )
                }
            },
            onEditSource = { onNavigateToRoute(MainRouteRssSourceEdit(it)) },
            onLogin = {
                onNavigateToRoute(MainRouteSourceLogin(SourceLoginType.RssSource, it))
            },
        )
    }

    entry<MainRouteRssRead>(
        metadata = webViewEntryMetadata(configuration.appShell.predictiveBackEnabled)
    ) { route ->
        RssReadRouteScreen(
            title = route.title,
            origin = route.origin,
            link = route.link,
            openUrl = route.openUrl,
            startPage = route.startPage,
            onBackClick = { onNavigateBack() },
            onOpenArticles = { sortUrl, targetOrigin ->
                onNavigateToRoute(
                    MainRouteRssSort(
                        sourceUrl = targetOrigin ?: route.origin,
                        sortUrl = sortUrl
                    )
                )
            }
        )
    }

    entry<MainRouteRssFavorites> {
        RssFavoritesRouteScreen(
            onBackClick = { onNavigateBack() },
            onOpenRead = { title, origin, link, openUrl ->
                onNavigateToRoute(
                    MainRouteRssRead(
                        title = title,
                        origin = origin,
                        link = link,
                        openUrl = openUrl
                    )
                )
            }
        )
    }

    entry<MainRouteRuleSub> {
        RuleSubRouteScreen(
            onBackClick = { onNavigateBack() },
            onImportBookSource = {
                onNavigateToRoute(MainRouteBookSourceManage(it))
            },
        )
    }

    entry<MainRouteReadRecord> {
        ReadRecordRouteScreen(
            onBackClick = { onNavigateBack() },
            onBookClick = { name, author ->
                lifecycleScope.launch {
                    val book = withContext(IO) {
                        io.legado.app.data.appDb.bookDao.getBook(name, author)
                    }
                    if (book != null) this@mainEntryProvider.startActivityForBook(book)
                    else {
                        onNavigateToRoute(MainRouteSearch(key = name))
                    }
                }
            },
            onSummaryClick = {
                onNavigateToRoute(MainRouteReadRecordOverview)
            }
        )
    }

    entry<MainRouteReadRecordOverview> {
        ReadRecordOverviewRouteScreen(
            onBackClick = { onNavigateBack() },
            onBookClick = { name, author ->
                lifecycleScope.launch {
                    val book = withContext(IO) {
                        io.legado.app.data.appDb.bookDao.getBook(name, author)
                    }
                    if (book != null) this@mainEntryProvider.startActivityForBook(book)
                    else {
                        onNavigateToRoute(MainRouteSearch(key = name))
                    }
                }
            }
        )
    }

    entry<MainRouteBookInfo>(
        metadata = bookInfoEntryMetadata(configuration.appShell.predictiveBackEnabled)
    ) { route ->
        val bookInfoViewModel = koinViewModel<BookInfoViewModel>(key = "BookInfo:${route.bookUrl}")
        ConsumeBookPageResult(route, backStack.lastOrNull() == route, navRouteTracker) { result ->
            when (result) {
                is BookPageResult.ChapterSelected -> bookInfoViewModel.onTocResult(
                    Triple(result.index, result.position, false)
                )

                BookPageResult.TocCancelled -> bookInfoViewModel.onTocResult(null)
                BookPageResult.InfoEdited -> bookInfoViewModel.onInfoEdited()
                else -> Unit
            }
        }
        BookInfoRouteScreen(
            bookUrl = route.bookUrl,
            name = route.name,
            author = route.author,
            origin = route.origin,
            coverPath = route.coverPath,
            viewModel = bookInfoViewModel,
            onOpenToc = { onNavigateToRoute(MainRouteToc(it)) },
            onOpenInfoEdit = { onNavigateToRoute(MainRouteBookInfoEdit(it)) },
            onBack = {
                MainNavigator.navigateBack(
                    this@mainEntryProvider,
                    backStack,
                    navRouteTracker,
                    fromRoute = route,
                )
            },
            onFinish = { resultCode, _ ->
                val parent = backStack.getOrNull(backStack.lastIndex - 1)
                val popped = MainNavigator.navigateBack(
                    this@mainEntryProvider,
                    backStack,
                    navRouteTracker,
                    fromRoute = route,
                )
                if (popped) {
                    if (parent is MainRouteReadBook) {
                        navRouteTracker.reportBookInfoResult(
                            parent,
                            resultCode == Activity.RESULT_OK
                        )
                    } else if (parent is MainRouteReadManga && resultCode == Activity.RESULT_OK) {
                        navRouteTracker.reportBookPageResult(parent, BookPageResult.BookDeleted)
                    }
                }
                popped
            },
            onOpenSearch = { keyword ->
                onNavigateToRoute(MainRouteSearch(key = keyword))
            },
            onOpenBookSourceEdit = { sourceUrl ->
                onNavigateToRoute(MainRouteBookSourceEdit(sourceUrl))
            },
            onOpenSourceLogin = { sourceUrl ->
                onNavigateToRoute(MainRouteSourceLogin(SourceLoginType.BookSource, sourceUrl))
            },
            onOpenReader = { bookUrl, inBookshelf, chapterChanged ->
                onNavigateToRoute(
                    MainRouteReadBook(
                        bookUrl = bookUrl,
                        inBookshelf = inBookshelf,
                        chapterChanged = chapterChanged,
                        // 与详情页封面登记在同一个 key 上，封面才能从详情页继续飞进阅读页。
                        sharedCoverKey = route.sharedCoverKey ?: bookCoverSharedElementKey(bookUrl),                    )
                )
            },
            onOpenMangaReader = { bookUrl, inBookshelf, chapterChanged ->
                onNavigateToRoute(
                    MainRouteReadManga(
                        bookUrl = bookUrl,
                        inBookshelf = inBookshelf,
                        chapterChanged = chapterChanged,
                        openRequestId = System.nanoTime(),
                        sharedCoverKey = route.sharedCoverKey ?: bookCoverSharedElementKey(bookUrl),                    )
                )
            },
            onOpenAudioPlay = { bookUrl, inBookshelf ->
                onNavigateToRoute(
                    MainRouteAudioPlay(
                        bookUrl = bookUrl,
                        inBookshelf = inBookshelf,
                        sharedCoverKey = bookInfoCoverSharedElementKey(
                            bookUrl,
                            route.openRequestId
                        ),
                    )
                )
            },
            onNavigateToBookInfo = { name, author, bookUrl, origin, coverPath ->
                onNavigateToRoute(MainRouteBookInfo(name, author, bookUrl, origin, coverPath))
            },
            onNavigateToExploreShow = { title, sourceUrl, exploreUrl ->
                onNavigateToRoute(MainRouteExploreShow(title, sourceUrl, exploreUrl))
            },
            sharedTransitionScope = sharedTransitionScope,
            animatedVisibilityScope = LocalNavAnimatedContentScope.current,
            sharedCoverKey = route.sharedCoverKey ?: bookCoverSharedElementKey(route.bookUrl),
            useCoverMorph = route.useCoverMorph,
            detailCoverKey = bookInfoCoverSharedElementKey(route.bookUrl, route.openRequestId),
            predictiveBackEnabled = configuration.appShell.predictiveBackEnabled,
            isTopRoute = backStack.lastOrNull() == route,
        )
    }

    entry<MainRouteTtsCache> {
        TtsCacheRouteScreen(
            onBackClick = { onNavigateBack() },
        )
    }

    entry<MainRouteTtsServerCenter> {
        io.legado.app.ui.ttssrv.TtsServerCenterRouteScreen(
            onBackClick = { onNavigateBack() },
        )
    }

    entry<MainRouteReadAloudSettings> {
        io.legado.app.ui.ttssrv.ReadAloudSettingsRouteScreen(
            onNavigateToAiModelManage = {
                if (backStack.getOrNull(backStack.lastIndex - 1) == MainRouteAiModelManage) onNavigateBack()
                else onNavigateToRoute(MainRouteAiModelManage)
            },
            onBackClick = { onNavigateBack() },
        )
    }

    entry<MainRouteAiModelManage> {
        io.legado.app.ui.ttssrv.AiModelManageRouteScreen(
            openAllocation = backStack.getOrNull(backStack.lastIndex - 1) == MainRouteReadAloudSettings,
            onNavigateToReadAloudSettings = {
                if (backStack.getOrNull(backStack.lastIndex - 1) == MainRouteReadAloudSettings) onNavigateBack()
                else onNavigateToRoute(MainRouteReadAloudSettings)
            },
            onBackClick = { onNavigateBack() },
        )
    }

    entry<MainRouteAiAnalysisSettings> {
        io.legado.app.ui.ttssrv.AiAnalysisSettingsRouteScreen(
            onBackClick = { onNavigateBack() },
        )
    }

    entry<MainRouteAudioLibrary> {
        io.legado.app.ui.ttssrv.AudioLibraryRouteScreen(
            onBackClick = { onNavigateBack() },
            onNavigateToRemote = { onNavigateToRoute(MainRouteAudioRemote) },
            onNavigateToEdit = { id -> onNavigateToRoute(MainRouteAudioEdit(id)) },
        )
    }

    entry<MainRouteAudioEdit> { route ->
        io.legado.app.ui.ttssrv.AudioEditRouteScreen(
            assetId = route.assetId,
            onBackClick = { onNavigateBack() },
        )
    }

    entry<MainRouteAudioRemote> {
        io.legado.app.ui.ttssrv.AudioRemoteRouteScreen(
            onBackClick = { onNavigateBack() },
        )
    }

    entry<MainRouteRoleScriptManage> {
        io.legado.app.ui.ttssrv.RoleScriptManageRouteScreen(
            onBackClick = { onNavigateBack() },
            onOpenCharacterDetail = { bookKey, characterId ->
                onNavigateToRoute(MainRouteCharacterDetail(bookKey, characterId))
            },
            onOpenCharacterArchive = { bookKey -> onNavigateToRoute(MainRouteBookCharacterArchive(bookKey)) },
        )
    }

    entry<MainRouteBookCharacterArchive> { route ->
        io.legado.app.feature.characterdetail.BookCharacterArchiveRouteScreen(
            bookKey = route.bookKey,
            onBackClick = { onNavigateBack() },
            onOpenCharacter = { id -> onNavigateToRoute(MainRouteCharacterDetail(route.bookKey, id)) },
        )
    }

    entry<MainRouteCharacterDetail> { route ->
        io.legado.app.feature.characterdetail.CharacterDetailRouteScreen(
            bookKey = route.bookKey,
            characterId = route.characterId,
            onBackClick = { onNavigateBack() },
            onOpenCharacter = { id -> onNavigateToRoute(MainRouteCharacterDetail(route.bookKey, id)) },
            onOpenChapter = { chapterIndex, bookName, bookUrl ->
                onNavigateToRoute(MainRouteScriptReview(bookName, bookUrl, chapterIndex))
            },
        )
    }

    entry<MainRouteScriptReview>(metadata = ModalOverlaySceneStrategy.pageSlide(onNavigateBack)) { route ->
        io.legado.app.ui.ttssrv.ScriptReviewRouteScreen(
            bookName = route.bookName,
            bookUrl = route.bookUrl,
            chapterIndex = route.chapterIndex,
            onBackClick = { onNavigateBack() },
            onOpenCharacterDetail = { bookKey, id -> onNavigateToRoute(MainRouteCharacterDetail(bookKey, id)) },
        )
    }

    entry<MainRouteExploreShow> { route ->
        val exploreViewModel = koinViewModel<ExploreShowViewModel>()

        LaunchedEffect(route.sourceUrl, route.exploreUrl, exploreViewModel) {
            exploreViewModel.onIntent(
                ExploreShowIntent.InitData(route.sourceUrl, route.exploreUrl)
            )
        }

        ExploreShowRouteScreen(
            viewModel = exploreViewModel,
            title = route.title ?: "探索",
            onBack = { onNavigateBack() },
            onBookClick = { book, sharedCoverKey ->
                onNavigateToRoute(
                    MainRouteBookInfo(
                        name = book.name,
                        author = book.author,
                        bookUrl = book.bookUrl,
                        origin = book.origin,
                        coverPath = book.coverUrl,
                        sharedCoverKey = sharedCoverKey
                    )
                )
            },
            sharedTransitionScope = sharedTransitionScope,
            animatedVisibilityScope = LocalNavAnimatedContentScope.current,
        )
    }

    entry<MainRouteHighlightTagRule> {
        HighlightTagRuleRouteScreen(
            onBackClick = { onNavigateBack() }
        )
    }

    // 以下三个原先各自是一个薄壳 Activity（只为 setContent 而存在）。改成普通目的地后，
    // 宽窗口下能与首页并排成右栏，也回到 NavDisplay 的统一转场里。

    entry<MainRouteDictRule> {
        DictRuleRouteScreen(onBackClick = { onNavigateBack() })
    }

    entry<MainRouteTxtTocRule> { route ->
        TxtRuleRouteScreen(
            initialRule = route.initialRule,
            // 选择模式：为打开它的目录页挑一条规则，选中即回传并退出。
            onPickRule = route.pickForBookUrl?.let {
                { rule ->
                    closeBookPage(backStack, route, BookPageResult.TxtTocRuleChosen(rule))
                }
            },
            onBackClick = { onNavigateBack() },
        )
    }

    entry<MainRouteTxtTocRulePreview> { route ->
        TxtTocRulePreviewRouteScreen(
            bookUrl = route.bookUrl,
            currentTocRegex = route.currentTocRegex,
            onBack = { onNavigateBack() },
            onApplyRule = { rule ->
                closeBookPage(backStack, route, BookPageResult.TxtTocRuleChosen(rule))
            },
            onOpenManagePage = { onNavigateToRoute(MainRouteTxtTocRule()) },
        )
    }

    entry<MainRouteAllBookmark> {
        AllBookmarkRouteScreen(onBack = { onNavigateBack() })
    }








    entry<MainRouteAbout> {
        val viewModel = koinViewModel<AboutViewModel>()
        val context = LocalContext.current
        LaunchedEffect(viewModel) {
            viewModel.effects.collectLatest { effect ->
                when (effect) {
                    is AboutEffect.OpenUrl -> context.openUrl(effect.url)
                    is AboutEffect.ShowToast -> context.toastOnUi(effect.message)
                    is AboutEffect.StartDownload -> Download.start(
                        context,
                        effect.url,
                        effect.fileName
                    )
                }
            }
        }
        AboutScreen(
            state = viewModel.uiState.collectAsStateWithLifecycle().value,
            onIntent = viewModel::onIntent,
            onBack = { onNavigateBack() },
        )
    }
}

/** 有声书的 Android 宿主动作；播放页与听书页共用同窗口形变组件。 */
@Composable
internal fun MainActivity.AudioPlayerMorphOverlay(
    bookUrl: String,
    inBookshelf: Boolean,
    morph: ReadAloudMorphState,
    visible: Boolean,
    awaitCapsuleAnchor: Boolean,
    predictiveBackEnabled: Boolean,
    onDismiss: () -> Unit,
) {
    // 浮层关闭后释放页面 VM；播放服务和会话继续保留，重新打开会重新同步书籍。
    val playerStoreOwner = remember {
        object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
    }
    DisposableEffect(playerStoreOwner) {
        onDispose { playerStoreOwner.viewModelStore.clear() }
    }
    val audioPlayViewModel = koinViewModel<AudioPlayViewModel>(
        key = "AudioPlay:${bookUrl}",
        viewModelStoreOwner = playerStoreOwner,
    )
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiState by audioPlayViewModel.uiState.collectAsStateWithLifecycle()
    var showAudioChangeSource by remember { mutableStateOf(false) }
    val sourceEditResult = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (it.resultCode == Activity.RESULT_OK) {
            audioPlayViewModel.onIntent(AudioPlayIntent.SourceEdited)
        }
    }

    fun copyAudioPlayUrl() {
        AudioPlay.book?.let {
            SourceCallBack.callBackBtn(
                this@AudioPlayerMorphOverlay,
                SourceCallBack.CLICK_COPY_PLAY_URL,
                AudioPlay.bookSource,
                it,
                AudioPlay.durChapter,
                BookType.audio,
                result = AudioPlayService.url,
            ) {
                sendToClip(AudioPlayService.url)
            }
        }
    }

    fun finishAudioPlay() {
        if (AudioPlay.inBookshelf) {
            SourceCallBack.callBackBook(
                SourceCallBack.END_READ,
                AudioPlay.bookSource,
                AudioPlay.book,
                AudioPlay.durChapter
            )
        }
        onDismiss()
    }

    LaunchedEffect(bookUrl, inBookshelf, audioPlayViewModel) {
        audioPlayViewModel.onIntent(
            AudioPlayIntent.Init(bookUrl.orEmpty(), inBookshelf)
        )
    }
    DisposableEffect(audioPlayViewModel, lifecycleOwner) {
        MainActivity.hasActiveAudioPlayRoute = true
        this@AudioPlayerMorphOverlay.activeAudioPlayViewModel = audioPlayViewModel
        AudioPlay.register(this@AudioPlayerMorphOverlay)
        onDispose {
            AudioPlay.unregister(this@AudioPlayerMorphOverlay)
            if (this@AudioPlayerMorphOverlay.activeAudioPlayViewModel === audioPlayViewModel) {
                this@AudioPlayerMorphOverlay.activeAudioPlayViewModel = null
            }
            MainActivity.hasActiveAudioPlayRoute = false
        }
    }
    LaunchedEffect(audioPlayViewModel) {
        audioPlayViewModel.effects.collectLatest { effect ->
            when (effect) {
                is AudioPlayEffect.OpenChangeSource -> showAudioChangeSource = true

                is AudioPlayEffect.OpenLogin -> startActivity(
                    MainActivity.createSourceLoginIntent(
                        this@AudioPlayerMorphOverlay,
                        SourceLoginType.BookSource,
                        effect.sourceUrl
                    )
                )

                AudioPlayEffect.CopyPlayUrl -> copyAudioPlayUrl()
                is AudioPlayEffect.OpenEditSource -> sourceEditResult.launch(
                    MainActivity.createBookSourceEditIntent(
                        this@AudioPlayerMorphOverlay,
                        effect.sourceUrl
                    )
                )

                is AudioPlayEffect.ShowToast -> toastOnUi(effect.message)
                is AudioPlayEffect.OpenBookReader -> {
                    startActivity(
                        MainActivity.createReadBookIntent(
                            this@AudioPlayerMorphOverlay,
                            effect.bookUrl
                        )
                    )
                    onDismiss()
                }

                AudioPlayEffect.Finish -> {
                    if (!morph.hasCapsuleAnchors) {
                        val anchor = BookCoverMorphAnchors.get(bookUrl)
                        if (anchor != null && !anchor.bounds.isEmpty && isAnchorVisibleInScreen(
                                anchor.bounds,
                                morph.screenBounds
                            )
                        ) {
                            morph.reportBookCoverAnchor(anchor.bounds, anchor.cornerRadiusPx)
                        }
                    }
                    morph.animateTo(0f)
                    finishAudioPlay()
                }
            }
        }
    }
    val refreshAudioAnchor = {
        if (!morph.hasCapsuleAnchors) {
            val anchor = BookCoverMorphAnchors.get(bookUrl)
            if (anchor != null && !anchor.bounds.isEmpty && isAnchorVisibleInScreen(
                    anchor.bounds,
                    morph.screenBounds
                )
            ) {
                morph.reportBookCoverAnchor(anchor.bounds, anchor.cornerRadiusPx)
            }
        }
    }
    LaunchedEffect(bookUrl, visible) {
        if (visible && morph.progress.value == 0f) {
            refreshAudioAnchor()
        }
    }
    PlayerMorphHost(
        appearance = PlayerMorphAppearance(
            uiState.bookName, uiState.author, uiState.coverPath,
            uiState.sourceOrigin, uiState.bgMode,
        ),
        playerTheme = rememberPlayerThemeOverride(
            uiState.bookName, uiState.author, uiState.coverPath, uiState.sourceOrigin,
        ),
        morph = morph,
        visible = visible,
        awaitCapsuleAnchor = awaitCapsuleAnchor,
        predictiveBackEnabled = predictiveBackEnabled,
        verticalDragEnabled = true,
        onBeforeCollapse = refreshAudioAnchor,
        backEnabled = uiState.activeSheet == null && !showAudioChangeSource,
        onDismiss = ::finishAudioPlay,
    ) { onCollapse ->
        AudioPlayScreenContent(
            state = uiState,
            onIntent = audioPlayViewModel::onIntent,
            onBack = onCollapse,
        )
    }
    val audioBook = AudioPlay.book
    if (showAudioChangeSource && audioBook != null) {
        ChangeSourceSheet(
            show = true,
            oldBook = audioBook,
            onDismissRequest = { showAudioChangeSource = false },
            onReplace = { source, book, toc, _ ->
                audioPlayViewModel.changeTo(source, book, toc)
            },
            onAddAsNew = { book, toc ->
                audioPlayViewModel.addToBookshelf(book, toc)
            },
        )
    }
}
