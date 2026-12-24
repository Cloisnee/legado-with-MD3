package io.legado.app.feature.audiovisual.gallery

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage

@Stable
internal data class AlbumPage(val id: String, val path: String, val title: String, val prompt: String, val user: Boolean, val category: String = "", val change: String = "")

@Composable
internal fun VisualLightboxDialog(album: List<AlbumPage>, start: String, portrait: Boolean, close: () -> Unit,
    evolve: () -> Unit, redraw: (AlbumPage) -> Unit, replace: (AlbumPage) -> Unit, delete: (AlbumPage) -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        var all by remember(start) { mutableStateOf(false) }
        val category = album.first { it.id == start }.category
        val group = album.filter { it.category == category }
        val pages = if (portrait && !all) group else album
        var position by remember(start) { mutableStateOf(start) }
        val pager = key(all, start) { rememberPagerState(pages.indexOfFirst { it.id == position }.coerceAtLeast(0)) { pages.size } }
        val page = pages[pager.currentPage.coerceIn(pages.indices)]
        Column(Modifier.fillMaxSize().background(Color(0xFF09090D)).testTag("lightbox").safeDrawingPadding(),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = .72f)).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = close) { Icon(Icons.Default.Close, "关闭", tint = Color.White) }
                Column(Modifier.weight(1f)) {
                    Text(page.title, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${pager.currentPage + 1} / ${pages.size}", color = Color.LightGray, style = MaterialTheme.typography.labelMedium)
                }
            }
            if (portrait) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("当前项（${group.size}张）", "本角色全部（${album.size}张）").forEachIndexed { index, title ->
                    val active = (index == 1) == all
                    Text(title, Modifier.background(Color.White.copy(alpha = if (active) .18f else .04f), CircleShape)
                        .clickable(enabled = !active) {
                            position = page.id.takeIf { index == 1 || page.category == category } ?: start
                            all = index == 1
                        }.padding(horizontal = 12.dp, vertical = 9.dp), color = if (active) Color.White else Color.LightGray,
                        style = MaterialTheme.typography.labelLarge)
                }
            }
            // 切相册时同步重建分页布局，避免旧的页数与新相册的 key 索引短暂交叉。
            key(pager) {
                HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth().testTag("pager"), key = { pages[it].id }) { index ->
                    val current = pages[index]
                    if (current.path.isBlank()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("暂无图片", color = Color.White) }
                    else AsyncImage(current.path, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                }
            }
            // Keep the evidence separate from both the album key and editable prompt.
            Text(listOf(page.change, page.prompt).filter(String::isNotBlank).joinToString("\n"),
                Modifier.padding(horizontal = 18.dp).heightIn(max = 62.dp).verticalScroll(key(page.id) { rememberScrollState() }),
                color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
            Row(Modifier.padding(top = 10.dp, bottom = 20.dp).testTag("capsule").background(Color(0xEE221F2C), CircleShape)
                .border(1.dp, Color.White.copy(alpha = .16f), CircleShape).padding(horizontal = 12.dp, vertical = 6.dp)) {
                if (portrait) IconButton(onClick = evolve) { Icon(Icons.Default.AutoAwesome, "演进外观", tint = Color.White) }
                if (!page.user) IconButton(onClick = { redraw(page) }) { Icon(Icons.Default.Refresh, "重画", tint = Color.White) }
                IconButton(onClick = { replace(page) }) { Icon(Icons.Default.PhotoLibrary, "相册替换", tint = Color.White) }
                IconButton(onClick = { delete(page) }) { Icon(Icons.Default.Delete, "删除", tint = Color(0xFFFFB4AB)) }
            }
        }
    }
}
