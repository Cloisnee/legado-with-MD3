package io.legado.app.ui.book.cache.manage

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.ui.widget.components.tabRow.AppTabRow
import io.legado.app.feature.audiovisual.gallery.*
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.book.readaloud.cache.TtsCacheDialog
import io.legado.app.ui.book.readaloud.cache.TtsCacheEffect
import io.legado.app.ui.book.readaloud.cache.TtsCacheIntent
import io.legado.app.ui.book.readaloud.cache.TtsCacheUiState
import io.legado.app.ui.book.readaloud.cache.TtsCacheViewModel
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.series.SmallTonalButton
import io.legado.app.ui.widget.components.card.NormalCard
import io.legado.app.ui.widget.components.card.TextCard
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.icon.AppIcons
import io.legado.app.ui.widget.components.lazylist.FastScrollLazyColumn
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenu
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenuItem
import io.legado.app.ui.widget.components.progressIndicator.AppCircularProgressIndicator
import io.legado.app.ui.widget.components.progressIndicator.AppLinearProgressIndicator
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.DynamicTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.utils.toastOnUi
import org.koin.androidx.compose.koinViewModel

@Composable
fun BookCacheManageRouteScreen(
    onBackClick: () -> Unit,
    onOpenReadAloudLogs: () -> Unit = {},
    onAlbum: (String, Boolean) -> Unit,
    viewModel: BookCacheManageViewModel = koinViewModel(),
    audioViewModel: TtsCacheViewModel = koinViewModel(),
) {
    LaunchedEffect(Unit) {
        viewModel.onIntent(BookCacheManageIntent.Initialize)
    }
    val context = LocalContext.current
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is BookCacheManageEffect.ShowMessage -> context.toastOnUi(effect.message)
            }
        }
    }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val audioState by audioViewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(audioViewModel) {
        audioViewModel.effects.collect { effect ->
            when (effect) {
                is TtsCacheEffect.ShowToast -> context.toastOnUi(effect.message)
            }
        }
    }
    val assets = koinViewModel<BookVisualAssetsViewModel>()
    val gallery by assets.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(assets) {
        assets.onIntent(AssetsIntent.Refresh)
        assets.effects.collect { context.toastOnUi(it) }
    }
    BookCacheManageScreen(
        assets = gallery, send = assets::onIntent, onAlbum = onAlbum,
        state = state,
        onBackClick = onBackClick,
        onIntent = viewModel::onIntent,
        audioState = audioState,
        onAudioIntent = audioViewModel::onIntent,
        onOpenReadAloudLogs = onOpenReadAloudLogs,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BookCacheManageScreen(
    assets: AssetsUiState, send: (AssetsIntent) -> Unit, onAlbum: (String, Boolean) -> Unit,
    state: BookCacheManageUiState,
    onBackClick: () -> Unit,
    onIntent: (BookCacheManageIntent) -> Unit,
    audioState: TtsCacheUiState = TtsCacheUiState(),
    onAudioIntent: (TtsCacheIntent) -> Unit = {},
    onOpenReadAloudLogs: () -> Unit = {},
) {
    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()
    var pendingDeleteBook by remember { mutableStateOf<BookCacheBookItem?>(null) }
    var pendingDeleteChapter by remember { mutableStateOf<Pair<BookCacheBookItem, BookCacheChapterItem>?>(null) }
    var tab by rememberSaveable { mutableStateOf(0) }
    var audioCacheLoaded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(tab) {
        if (tab == 1 && !audioCacheLoaded) {
            onAudioIntent(TtsCacheIntent.LoadAudioCache)
            audioCacheLoaded = true
        }
    }
    val bookshelfSectionTitle = stringResource(R.string.cache_section_bookshelf)
    val bookshelfSectionEmptyText = stringResource(R.string.cache_empty_bookshelf)
    AppScaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = stringResource(R.string.cache_management),
                subtitle = listOfNotNull(
                    state.downloadSummary.takeIf { it.isNotBlank() },
                    audioState.audioQueueSummary.takeIf { it.isNotBlank() },
                ).joinToString(" · ").takeIf { it.isNotBlank() },
                navigationIcon = { TopBarNavigationButton(onClick = onBackClick) },
                bottomContent = { AppTabRow(listOf("书籍文本", "书籍音频", "书籍图集"), tab, { tab = it }, isScrollable = false) },
                actions = {
                    TopBarActionButton(
                        onClick = onOpenReadAloudLogs,
                        imageVector = Icons.Default.BugReport,
                        contentDescription = stringResource(R.string.tts_cache_manage)
                    )
                    BookAssetTransfer(assets.books, send)
                },
                scrollBehavior = scrollBehavior
            )
        },
    ) { paddingValues ->
        if (tab == 2) {
            BookVisualAssetsTab(assets.albums, paddingValues, onAlbum, send)
        } else if (state.isLoading && tab == 0) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                AppCircularProgressIndicator()
            }
        } else {
            FastScrollLazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = adaptiveContentPadding(
                    top = paddingValues.calculateTopPadding(),
                    bottom = paddingValues.calculateBottomPadding() + 24.dp
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (tab == 1) audioCacheSection(
                    books = audioState.books,
                    expandedBooks = audioState.expandedBooks,
                    onToggleExpanded = { onAudioIntent(TtsCacheIntent.ToggleBookExpanded(it)) },
                    onCacheBook = { onAudioIntent(TtsCacheIntent.CacheBook(it.book)) },
                    onStopBook = { onAudioIntent(TtsCacheIntent.StopBook(it.book)) },
                    onDeleteBook = { onAudioIntent(TtsCacheIntent.ShowDeleteBookDialog(it.book)) },
                    onCacheChapter = { book, ch -> onAudioIntent(TtsCacheIntent.CacheChapter(book, ch)) },
                    onStopChapter = { book, ch -> onAudioIntent(TtsCacheIntent.StopChapter(book, ch)) },
                    onDeleteChapter = { book, ch ->
                        onAudioIntent(TtsCacheIntent.ShowDeleteChapterDialog(book, ch))
                    },
                )
                else cacheSection(
                    title = bookshelfSectionTitle,
                    emptyText = bookshelfSectionEmptyText,
                    books = state.shelfBooks,
                    expandedBookUrls = state.expandedBookUrls,
                    chaptersByBookUrl = state.chaptersByBookUrl,
                    onToggleExpanded = { bookUrl ->
                        onIntent(BookCacheManageIntent.ToggleBookExpanded(bookUrl))
                    },
                    onIntent = onIntent,
                    onDeleteBook = { pendingDeleteBook = it },
                    onDeleteChapter = { book, chapter -> pendingDeleteChapter = book to chapter }
                )
            }
        }
    }

    val audioDialog = audioState.activeDialog
    DeleteAudioBookDialog(
        book = (audioDialog as? TtsCacheDialog.DeleteBookAudio)?.book,
        onConfirm = { onAudioIntent(TtsCacheIntent.DeleteBookAudio(it)) },
        onDismiss = { onAudioIntent(TtsCacheIntent.DismissDialog) },
    )
    DeleteAudioChapterDialog(
        target = (audioDialog as? TtsCacheDialog.DeleteChapterAudio)
            ?.let { it.book to it.chapterIndex },
        onConfirm = { book, chapter -> onAudioIntent(TtsCacheIntent.DeleteChapterAudio(book, chapter)) },
        onDismiss = { onAudioIntent(TtsCacheIntent.DismissDialog) },
    )

    DeleteBookCacheDialog(
        item = pendingDeleteBook,
        onConfirm = { item ->
            onIntent(BookCacheManageIntent.DeleteBookCache(item.bookUrl))
            pendingDeleteBook = null
        },
        onDismiss = { pendingDeleteBook = null }
    )
    DeleteChapterCacheDialog(
        item = pendingDeleteChapter,
        onConfirm = { book, chapter ->
            onIntent(
                BookCacheManageIntent.DeleteChapterCache(
                    book.bookUrl,
                    chapter.chapterUrl,
                    chapter.title,
                    chapter.index,
                )
            )
            pendingDeleteChapter = null
        },
        onDismiss = { pendingDeleteChapter = null }
    )
}

private fun LazyListScope.cacheSection(
    title: String,
    emptyText: String,
    books: List<BookCacheBookItem>,
    expandedBookUrls: Set<String>,
    chaptersByBookUrl: Map<String, List<BookCacheChapterItem>>,
    onToggleExpanded: (String) -> Unit,
    onIntent: (BookCacheManageIntent) -> Unit,
    onDeleteBook: (BookCacheBookItem) -> Unit,
    onDeleteChapter: (BookCacheBookItem, BookCacheChapterItem) -> Unit,
) {
    item(key = "$title-header") {
        AppText(
            text = title,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            style = LegadoTheme.typography.titleSmallEmphasized,
            color = LegadoTheme.colorScheme.primary
        )
    }
    if (books.isEmpty()) {
        item(key = "$title-empty") {
            TextCard(
                text = emptyText,
                modifier = Modifier.fillMaxWidth(),
                verticalPadding = 12.dp,
                horizontalPadding = 12.dp
            )
        }
    } else {
        books.forEach { item ->
            val bookUrl = item.bookUrl
            val expanded = expandedBookUrls.contains(bookUrl)
            item(key = "$title-book-$bookUrl") {
                BookCacheBookCard(
                    item = item,
                    expanded = expanded,
                    onToggleExpanded = { onToggleExpanded(bookUrl) },
                    onIntent = onIntent,
                    onDeleteBook = onDeleteBook,
                    modifier = Modifier.animateItem()
                )
            }
            if (expanded) {
                items(
                    items = chaptersByBookUrl[bookUrl].orEmpty(),
                    key = { chapter -> "$title-chapter-$bookUrl-${chapter.chapterUrl}" }
                ) { chapter ->
                    BookCacheChapterRow(
                        item = chapter,
                        modifier = Modifier.animateItem(),
                        onDownload = {
                            onIntent(
                                BookCacheManageIntent.DownloadChapter(
                                    bookUrl,
                                    chapter.index
                                )
                            )
                        },
                        onStop = {
                            onIntent(
                                BookCacheManageIntent.StopChapterDownload(
                                    bookUrl,
                                    chapter.index
                                )
                            )
                        },
                        onDelete = { onDeleteChapter(item, chapter) }
                    )
                }
            }
        }
    }
}

@Composable
private fun BookCacheBookCard(
    item: BookCacheBookItem,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onIntent: (BookCacheManageIntent) -> Unit,
    onDeleteBook: (BookCacheBookItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        label = "BookCacheExpandArrow"
    )
    val progressPercent = (item.progress * 100).toInt().coerceIn(0, 100)
    val statusSummary = stringResource(
        R.string.cache_download_status_summary,
        item.downloadingCount,
        item.waitingCount,
        item.pausedCount,
        item.errorCount
    )
    val progressDescription = stringResource(
        R.string.cache_progress_description,
        item.cachedCount,
        item.totalCount,
        progressPercent
    )
    val expandedState = stringResource(
        if (expanded) R.string.a11y_expanded else R.string.a11y_collapsed
    )
    val bookDescription = stringResource(
        R.string.a11y_cache_book_item,
        item.name,
        item.author,
        progressDescription,
        statusSummary
    )
    NormalCard(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = bookDescription
                stateDescription = expandedState
                role = Role.Button
            },
        onClick = onToggleExpanded,
        containerColor = LegadoTheme.colorScheme.surfaceContainer
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AppIcon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    modifier = Modifier
                        .size(20.dp)
                        .graphicsLayer(rotationZ = arrowRotation)
                )
                Column(modifier = Modifier.weight(1f)) {
                    AppText(
                        text = item.name,
                        style = LegadoTheme.typography.titleSmallEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    AppText(
                        text = item.author,
                        style = LegadoTheme.typography.labelSmallEmphasized,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                TextCard(
                    text = "${item.cachedCount}/${item.totalCount}",
                    backgroundColor = LegadoTheme.colorScheme.cardContainer,
                )
            }
            AppLinearProgressIndicator(
                progress = item.progress,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = progressDescription
                        progressBarRangeInfo = ProgressBarRangeInfo(item.progress, 0f..1f)
                    }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                AppText(
                    text = statusSummary,
                    modifier = Modifier.weight(1f),
                    style = LegadoTheme.typography.labelMediumEmphasized,
                    color = LegadoTheme.colorScheme.onSurfaceVariant
                )
                if (item.hasDownloadTask || item.cachedCount < item.totalCount) {
                    SmallTonalButton(
                        onClick = {
                            if (item.hasActiveDownload) {
                                onIntent(BookCacheManageIntent.StopBookDownload(item.bookUrl))
                            } else {
                                onIntent(BookCacheManageIntent.StartBookDownload(item.bookUrl))
                            }
                        },
                        icon = if (item.hasActiveDownload) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = when {
                            item.hasActiveDownload -> stringResource(
                                R.string.pause_book_download,
                                item.name
                            )
                            item.isPaused -> stringResource(
                                R.string.resume_book_download,
                                item.name
                            )
                            else -> stringResource(R.string.start_book_download, item.name)
                        }
                    )
                }
                SmallTonalButton(
                    onClick = { onDeleteBook(item) },
                    icon = Icons.Default.Delete,
                    contentDescription = stringResource(R.string.delete_book_cache, item.name)
                )
            }
        }
    }
}

@Composable
private fun BookCacheChapterRow(
    item: BookCacheChapterItem,
    modifier: Modifier = Modifier,
    onDownload: () -> Unit,
    onStop: () -> Unit,
    onDelete: () -> Unit,
) {
    val statusText = chapterStatusText(item)
    val chapterDescription = stringResource(
        R.string.a11y_cache_chapter_item,
        item.title,
        statusText
    )
    val chapterDownloadProgress = item.downloadProgress ?: 0f
    val downloadProgressDescription = item.progressLabel?.takeIf { it.isNotBlank() }
        ?: stringResource(
            R.string.cache_chapter_progress_description,
            (chapterDownloadProgress * 100).toInt().coerceIn(0, 100)
        )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                horizontal = 12.dp,
                vertical = 4.dp
            ),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .semantics(mergeDescendants = true) {
                    contentDescription = chapterDescription
                }
        ) {
            AppText(
                text = item.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = LegadoTheme.typography.titleSmallEmphasized
            )
            AppText(
                text = statusText,
                maxLines = 1,
                style = LegadoTheme.typography.labelSmall,
                color = if (item.isError) {
                    LegadoTheme.colorScheme.error
                } else if (item.isCached) {
                    LegadoTheme.colorScheme.primary
                } else {
                    LegadoTheme.colorScheme.onSurfaceVariant
                }
            )
            if (item.isDownloading) {
                AppLinearProgressIndicator(
                    progress = item.downloadProgress,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .semantics {
                            contentDescription = downloadProgressDescription
                            progressBarRangeInfo = ProgressBarRangeInfo(
                                chapterDownloadProgress,
                                0f..1f
                            )
                        }
                )
            }
        }
        if (item.isWaiting || item.isDownloading) {
            SmallTonalButton(
                onClick = onStop,
                icon = Icons.Default.Stop,
                contentDescription = stringResource(R.string.pause_chapter_download, item.title)
            )
        } else if (item.isPaused || !item.isCached) {
            SmallTonalButton(
                onClick = onDownload,
                icon = Icons.Default.Download,
                contentDescription = if (item.isPaused) {
                    stringResource(R.string.resume_chapter_download, item.title)
                } else {
                    stringResource(R.string.download_chapter, item.title)
                }
            )
        }
        SmallTonalButton(
            onClick = onDelete,
            icon = Icons.Default.Delete,
            contentDescription = stringResource(R.string.delete_chapter_cache, item.title)
        )
    }
}

@Composable
private fun chapterStatusText(item: BookCacheChapterItem): String {
    return when (
        resolveChapterCacheStatusKey(
            isDownloading = item.isDownloading,
            isWaiting = item.isWaiting,
            isPaused = item.isPaused,
            isError = item.isError,
            isCached = item.isCached,
            hasProgressLabel = !item.progressLabel.isNullOrBlank(),
        )
    ) {
        ChapterCacheStatusKey.ProgressLabel -> item.progressLabel.orEmpty()
        ChapterCacheStatusKey.Downloading -> stringResource(R.string.downloading)
        ChapterCacheStatusKey.ErrorWaitingRetry ->
            stringResource(R.string.download_error_waiting_retry)
        ChapterCacheStatusKey.Waiting -> stringResource(R.string.wait_download)
        ChapterCacheStatusKey.Paused -> stringResource(R.string.download_paused)
        ChapterCacheStatusKey.Error -> stringResource(R.string.download_error)
        ChapterCacheStatusKey.Cached -> stringResource(R.string.download_success)
        ChapterCacheStatusKey.NotCached -> stringResource(R.string.not_cached)
    }
}

@Composable
private fun DeleteAudioBookDialog(
    book: String?,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AppAlertDialog(
        show = book != null,
        onDismissRequest = onDismiss,
        title = stringResource(R.string.delete),
        text = stringResource(R.string.tts_audio_delete_book_message, book.orEmpty()),
        confirmText = stringResource(android.R.string.ok),
        onConfirm = { book?.let(onConfirm) },
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss,
    )
}

@Composable
private fun DeleteAudioChapterDialog(
    target: Pair<String, Int>?,
    onConfirm: (String, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AppAlertDialog(
        show = target != null,
        onDismissRequest = onDismiss,
        title = stringResource(R.string.delete),
        text = stringResource(R.string.tts_audio_delete_chapter_message, (target?.second ?: 0) + 1),
        confirmText = stringResource(android.R.string.ok),
        onConfirm = { target?.let { onConfirm(it.first, it.second) } },
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss,
    )
}

@Composable
private fun DeleteBookCacheDialog(
    item: BookCacheBookItem?,
    onConfirm: (BookCacheBookItem) -> Unit,
    onDismiss: () -> Unit,
) {
    AppAlertDialog(
        show = item != null,
        onDismissRequest = onDismiss,
        title = stringResource(R.string.delete),
        text = stringResource(R.string.delete_book_cache_message, item?.name.orEmpty()),
        confirmText = stringResource(android.R.string.ok),
        onConfirm = { item?.let(onConfirm) },
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss
    )
}

@Composable
private fun DeleteChapterCacheDialog(
    item: Pair<BookCacheBookItem, BookCacheChapterItem>?,
    onConfirm: (BookCacheBookItem, BookCacheChapterItem) -> Unit,
    onDismiss: () -> Unit,
) {
    AppAlertDialog(
        show = item != null,
        onDismissRequest = onDismiss,
        title = stringResource(R.string.delete),
        text = stringResource(R.string.delete_chapter_cache_message, item?.second?.title.orEmpty()),
        confirmText = stringResource(android.R.string.ok),
        onConfirm = { item?.let { onConfirm(it.first, it.second) } },
        dismissText = stringResource(android.R.string.cancel),
        onDismiss = onDismiss
    )
}
