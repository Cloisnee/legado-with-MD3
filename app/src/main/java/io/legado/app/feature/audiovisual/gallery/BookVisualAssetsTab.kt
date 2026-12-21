package io.legado.app.feature.audiovisual.gallery

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.lazylist.FastScrollLazyColumn
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import kotlinx.collections.immutable.ImmutableList

@Composable
internal fun BookVisualAssetsTab(albums: ImmutableList<BookAlbum>, padding: PaddingValues,
    open: (String, Boolean) -> Unit, send: (AssetsIntent) -> Unit) {
    var pending by remember { mutableStateOf<BookAlbum?>(null) }
    FastScrollLazyColumn(Modifier.fillMaxSize(),
        contentPadding = adaptiveContentPadding(
            top = padding.calculateTopPadding(),
            bottom = padding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (albums.isEmpty()) item(key = "gallery-empty") {
            AppText("暂无图集缓存", Modifier.fillMaxWidth().padding(vertical = 32.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                color = LegadoTheme.colorScheme.onSurfaceVariant)
        }
        items(albums, key = { it.key }) { album ->
            GlassCard(Modifier.fillMaxWidth(), cornerRadius = 18.dp) {
                Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(album.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("立绘 ${album.portraits.size} 张 · 分镜 ${album.shots.size} 张", style = MaterialTheme.typography.bodySmall)
                        }
                        FilledTonalIconButton(onClick = { pending = album }, colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer)) {
                            Icon(Icons.Default.DeleteOutline, "清空本书所有立绘与分镜图", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        AlbumTile("人物立绘", album.portraits) { open(album.key, false) }
                        AlbumTile("章节分镜", album.shots) { open(album.key, true) }
                    }
                }
            }
        }
    }
    pending?.let { book ->
        AppAlertDialog(show = true, title = "清空本书图片", text = "将删除《${book.name}》全部立绘、人物寸照与分镜图片，包含相册上传图。分镜脚本保留。此操作无法撤销。",
            onDismissRequest = { pending = null }, confirmText = "清空", onConfirm = { send(AssetsIntent.Clear(book.key)); pending = null },
            dismissText = "取消", onDismiss = { pending = null })
    }
}

@Composable
private fun RowScope.AlbumTile(title: String, paths: ImmutableList<String>, open: () -> Unit) {
    Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
        .testTag("album-$title").clickable(onClick = open)) {
        repeat(2) { y ->
            if (y > 0) Spacer(Modifier.height(2.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                repeat(2) { x ->
                    val index = y * 2 + x
                    Box(Modifier.weight(1f).height(52.dp).testTag("$title-$index").background(MaterialTheme.colorScheme.primaryContainer)) {
                        paths.getOrNull(index)?.let { AsyncImage(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(9.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            Text("${paths.size} 张 ›", style = MaterialTheme.typography.labelSmall)
        }
    }
}
