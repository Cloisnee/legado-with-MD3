package io.legado.app.feature.audiovisual.gallery

import io.legado.app.data.repository.BookZipExportOptions
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.legado.app.ui.widget.components.text.AppText

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ImportExport
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.checkBox.AppCheckbox
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenu
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenuItem
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.TinySettingItem
import io.legado.app.ui.widget.components.topbar.TopBarActionButton

@Composable
internal fun BookAssetTransfer(assets: AssetsUiState, send: (AssetsIntent) -> Unit) {
    val context = LocalContext.current
    val books = assets.books
    val size = assets.estimate
    fun format(bytes: Long) = android.text.format.Formatter.formatShortFileSize(context, bytes)
    var refs by rememberSaveable { mutableStateOf(true) }
    var portraits by rememberSaveable { mutableStateOf(true) }
    var shots by rememberSaveable { mutableStateOf(true) }
    var audio by rememberSaveable { mutableStateOf(false) }
    val options = BookZipExportOptions(refs, portraits, shots, audio)
    var showAssetMenu by remember { mutableStateOf(false) }
    var showExportAssetSheet by remember { mutableStateOf(false) }
    var exportSel by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingExportBooks by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var confirmImportAssets by remember { mutableStateOf(false) }
    LaunchedEffect(books) {
        val existingKeys = books.mapTo(HashSet()) { it.bookKey }
        exportSel = exportSel.intersect(existingKeys)
    }
    LaunchedEffect(showExportAssetSheet, exportSel, options) {
        if (showExportAssetSheet) send(AssetsIntent.Estimate(exportSel.toList(), options))
    }
    val exportZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            send(AssetsIntent.Export(pendingExportBooks, uri, options))
        }
    }
    val importZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            send(AssetsIntent.Import(uri))
        }
    }
    Box {
        TopBarActionButton(
            onClick = { if (!assets.transferring) showAssetMenu = true },
            imageVector = Icons.Default.ImportExport,
            contentDescription = "导入导出书籍资产",
        )
        RoundDropdownMenu(
            expanded = showAssetMenu,
            onDismissRequest = { showAssetMenu = false },
        ) {
            RoundDropdownMenuItem(
                text = "导出书籍资产",
                onClick = {
                    showAssetMenu = false
                    refs = true; portraits = true; shots = true; audio = false
                    exportSel = books.map { it.bookKey }.toSet()
                    showExportAssetSheet = true
                },
            )
            RoundDropdownMenuItem(
                text = "导入书籍资产",
                onClick = {
                    showAssetMenu = false
                    confirmImportAssets = true
                },
            )
        }
    }
    AppModalBottomSheet(
        animateContentSize = false,
        show = showExportAssetSheet,
        onDismissRequest = { showExportAssetSheet = false },
        title = "导出书籍资产（.zip）",
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            val exportable = books
            val all = exportable.isNotEmpty() && exportSel.size == exportable.size
            if (exportable.isEmpty()) AppText("暂无可导出的书籍", modifier = Modifier.padding(16.dp))
            else {
                AssetOption("全部书籍", all) {
                    exportSel = if (all) emptySet() else exportable.map { it.bookKey }.toSet()
                }
                exportable.forEach { b ->
                    AssetOption(b.name, b.bookKey in exportSel) {
                        exportSel = if (b.bookKey in exportSel) exportSel - b.bookKey else exportSel + b.bookKey
                    }
                }
                AssetOption("核心分析数据（必选）", true, format(size.core), enabled = false) {}
                AssetOption("角色专属参考音", refs, format(size.voices)) { refs = !refs }
                AssetOption("人物大头照与情绪差分图", portraits, format(size.portraits)) { portraits = !portraits }
                AssetOption("分镜场景图", shots, format(size.shots)) { shots = !shots }
                AssetOption("已缓存章节朗读音频（可选）", audio, format(size.chapterAudio)) { audio = !audio }
                TinySettingItem(
                    title = "开始打包导出", enabled = exportSel.isNotEmpty(),
                    description = "已选 ${exportSel.size} 本 · 预计 ${format(size.total)}（不含公共音效库）",
                    onClick = {
                        if (all) pendingExportBooks = exportable.map { it.bookKey }
                        else pendingExportBooks = exportSel.toList()
                        val selected = exportable.singleOrNull { it.bookKey in exportSel }
                        val name = selected?.name?.replace('/', '_')?.replace('\\', '_')
                        showExportAssetSheet = false
                        exportZipLauncher.launch(if (name.isNullOrBlank()) "legado-book-assets.zip" else "${name}_资产包.zip")
                    },
                )
            }
        }
    }

    // ---------------- 导入确认 ----------------
    AppAlertDialog(
        show = confirmImportAssets,
        onDismissRequest = { confirmImportAssets = false },
        title = "导入书籍资产",
        text = "请选择 .zip 书籍资产包。导入将替换同一本书的分析数据及媒体，包括包内未勾选的旧缓存。确认继续？",
        confirmText = "选择文件",
        onConfirm = {
            confirmImportAssets = false
            importZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
        },
        dismissText = "取消",
        onDismiss = { confirmImportAssets = false },
    )

    assets.transferError?.let { (title, detail) ->
        AppAlertDialog(
            show = true, title = title, onDismissRequest = {},
            content = { AppText(detail, modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) },
            confirmText = "我知道了", onConfirm = { send(AssetsIntent.DismissTransferError) },
            dismissText = "复制原因", onDismiss = {
                context.getSystemService(android.content.ClipboardManager::class.java)
                    ?.setPrimaryClip(android.content.ClipData.newPlainText(title, detail))
            },
        )
    }
}

@Composable
private fun AssetOption(title: String, checked: Boolean, size: String = "", enabled: Boolean = true, toggle: () -> Unit) {
    TinySettingItem(
        title = title, enabled = enabled, description = size, onClick = toggle,
        trailingContent = { AppCheckbox(checked = checked, onCheckedChange = null, includeStateSemantics = false, enabled = enabled) },
    )
}
