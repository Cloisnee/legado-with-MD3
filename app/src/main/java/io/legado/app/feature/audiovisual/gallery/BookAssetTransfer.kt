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
    fun format(bytes: Long) = android.text.format.Formatter.formatShortFileSize(context, bytes)
    var refs by rememberSaveable { mutableStateOf(true) }
    var portraits by rememberSaveable { mutableStateOf(true) }
    var shots by rememberSaveable { mutableStateOf(true) }
    var audio by rememberSaveable { mutableStateOf(false) }
    val options = BookZipExportOptions(refs, portraits, shots, audio)
    var showAssetMenu by remember { mutableStateOf(false) }
    var showExportAssetSheet by rememberSaveable { mutableStateOf(false) }
    var savedKeys by rememberSaveable { mutableStateOf(listOf<String>()) }
    var exportSel by remember { mutableStateOf(savedKeys.toSet()) }
    LaunchedEffect(exportSel) { savedKeys = exportSel.toList() }
    var pendingExportBooks by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(books) {
        if (books.isEmpty()) return@LaunchedEffect
        val existingKeys = books.mapTo(HashSet()) { it.bookKey }
        exportSel = exportSel.intersect(existingKeys)
    }
    LaunchedEffect(showExportAssetSheet, exportSel, options) {
        if (showExportAssetSheet) send(AssetsIntent.Estimate(exportSel.toList(), options))
    }
    val exportZipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            send(AssetsIntent.Export(pendingExportBooks, uri, options))
        } else send(AssetsIntent.CancelExport)
    }
    LaunchedEffect(assets.selectFolder, assets.transferring) {
        val token = assets.selectFolder ?: return@LaunchedEffect
        if (!assets.transferring) {
            send(AssetsIntent.FolderOpened(token))
            exportZipLauncher.launch(null)
        }
    }
    var consumed by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(assets.completed) {
        if (assets.completed != null && assets.completed != consumed) {
            consumed = assets.completed
            showExportAssetSheet = false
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
                    importZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                },
            )
        }
    }
    AppModalBottomSheet(
        animateContentSize = false,
        show = showExportAssetSheet,
        onDismissRequest = { if (!assets.transferring) showExportAssetSheet = false },
        title = "导出书籍资产（.zip）",
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (assets.transferring) {
                AppText("正在预检或回读资产包，请稍候…", Modifier.padding(16.dp))
                return@Column
            }
            val exportable = books
            val rows = assets.estimates.takeIf { assets.estimated?.options == options && it.keys == exportSel }.orEmpty()
            val known = rows.values.mapNotNull { (it as? EstimateRow.Known)?.bytes }
            val complete = known.size == exportSel.size && exportSel.isNotEmpty()
            val size = io.legado.app.data.repository.ExportSizeBreakdown(known.sumOf { it.core }, known.sumOf { it.voices },
                known.sumOf { it.portraits }, known.sumOf { it.shots }, known.sumOf { it.chapterAudio }, known.flatMap { it.omittedVoices })
            fun amount(bytes: Long) = if (known.isEmpty()) "—" else format(bytes)
            val all = exportable.isNotEmpty() && exportSel.size == exportable.size
            if (exportable.isEmpty()) AppText("暂无可导出的书籍", modifier = Modifier.padding(16.dp))
            else {
                AssetOption("全部书籍", all) {
                    exportSel = if (all) emptySet() else exportable.map { it.bookKey }.toSet()
                }
                exportable.forEach { b ->
                    val info = when (val row = rows[b.bookKey]) {
                        is EstimateRow.Known -> format(row.bytes.total)
                        is EstimateRow.Failed -> "失败：${row.reason} · 请取消勾选或重试"
                        else -> if (b.bookKey in exportSel) "计算中…" else "未选"
                    }
                    AssetOption("${b.name} · ${b.bookKey.takeLast(8)}", b.bookKey in exportSel, info) {
                        exportSel = if (b.bookKey in exportSel) exportSel - b.bookKey else exportSel + b.bookKey
                    }
                }
                AssetOption("核心分析数据（必选）", true, amount(size.core), enabled = false) {}
                AssetOption("角色专属参考音", refs, amount(size.voices)) { refs = !refs }
                if (size.omittedVoices.isNotEmpty()) AppText(
                    "以下角色的专属声线无法随包还原：${size.omittedVoices.joinToString("、")}", Modifier.padding(16.dp))
                AssetOption("人物大头照与情绪差分图", portraits, amount(size.portraits)) { portraits = !portraits }
                AssetOption("分镜场景图", shots, amount(size.shots)) { shots = !shots }
                AssetOption("已缓存章节朗读音频（可选）", audio, amount(size.chapterAudio)) { audio = !audio }
                TinySettingItem(
                    title = "开始打包导出", enabled = complete,
                    description = if (complete) "已选 ${exportSel.size} 本 · 预计 ${format(size.total)}（不含公共音效库） · 预检成功后选择保存目录"
                        else "已知 ${known.size}/${exportSel.size} 本 · 小计 ${amount(size.total)}",
                    onClick = {
                        if (all) pendingExportBooks = exportable.map { it.bookKey }
                        else pendingExportBooks = exportSel.toList()
                        send(AssetsIntent.Pack(pendingExportBooks, options))
                    },
                )
            }
        }
    }

    assets.pendingImport?.let { preview ->
        val cancel = { send(AssetsIntent.CancelImport(preview.token)) }
        AppAlertDialog(
            show = true, title = "整书替换前确认", onDismissRequest = cancel,
            content = { AppText(preview.summary, modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) },
            confirmText = "确认整书替换", onConfirm = { if (!assets.transferring) send(AssetsIntent.ConfirmImport(preview.token)) },
            dismissText = "取消", onDismiss = cancel,
        )
    }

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
