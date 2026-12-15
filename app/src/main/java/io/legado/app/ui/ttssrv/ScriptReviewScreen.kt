package io.legado.app.ui.ttssrv

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import io.legado.app.constant.AppLog
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.help.readaloud.analysis.ReadAloudBuildCoordinator
import io.legado.app.ui.widget.components.text.AppText
import org.koin.core.context.GlobalContext


/** 影视中心 · 演员、剧本、视听规划、图集。 */
@Composable
fun ScriptReviewRouteScreen(
    bookName: String,
    bookUrl: String,
    chapterIndex: Int,
    onBackClick: () -> Unit,
    onOpenCharacterDetail: (String, String) -> Unit = { _, _ -> },
    onOpenCharacterArchive: (String) -> Unit = {},
) {
    val context = LocalContext.current
    ScriptReviewScreen(
        app = context.applicationContext as Application,
        bookName = bookName,
        bookUrl = bookUrl,
        chapterIndex = chapterIndex,
        onBack = onBackClick,
        onOpenCharacterDetail = onOpenCharacterDetail,
        onOpenCharacterArchive = onOpenCharacterArchive,
    )
}

@Composable
fun ScriptReviewScreen(
    app: Application,
    bookName: String,
    bookUrl: String,
    chapterIndex: Int,
    onBack: () -> Unit,
    onOpenCharacterDetail: (String, String) -> Unit = { _, _ -> },
    onOpenCharacterArchive: (String) -> Unit = {},
) {
    val catalog = remember { GlobalContext.get().get<ReadAloudCatalogRepository>() }
    var ready by remember(bookName) { mutableStateOf(false) }
    var refreshKey by remember { mutableStateOf(0) }
    var tab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(0) }

    // 进入即把当前朗读书切换为「当前书」（bookKey 由 bookUrl 解析）
    LaunchedEffect(bookUrl) {
        runCatching {
            catalog.bookKeyByBookUrl(bookUrl)?.let(catalog::setCurrentBookKey)
        }
        ready = true
    }

    // 分析调度完成 → 刷新当前栏
    LaunchedEffect(Unit) {
        val scheduler = runCatching { GlobalContext.get().get<ReadAloudBuildCoordinator>() }.getOrNull()
        if (scheduler == null) {
            AppLog.put("剧本审查页·分析调度器不可用")
            return@LaunchedEffect
        }
        scheduler.events.collect { ev ->
            if (ev.bookUrl == bookUrl && ev.chapterIndex == chapterIndex) refreshKey++
        }
    }

    if (!ready) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            AppText(text = "正在准备当前书…")
        }
        return
    }

    when (tab) {
        0 -> CharacterManageScreen(
            app = app,
            onBack = onBack,
            embedded = true,
            refreshKey = refreshKey,
            hostTab = tab,
            onHostTabSelected = { tab = it },
            onOpenCharacterDetail = onOpenCharacterDetail,
            onOpenCharacterArchive = onOpenCharacterArchive,
        )
        else -> BookManageScreen(
            onOpenCharacterDetail = onOpenCharacterDetail,
            app = app,
            onBack = onBack,
            embedded = true,
            initialChapter = chapterIndex,
            externalBookUrl = bookUrl,
            refreshKey = refreshKey,
            hostTab = tab,
            onHostTabSelected = { tab = it },
        )
    }
}
