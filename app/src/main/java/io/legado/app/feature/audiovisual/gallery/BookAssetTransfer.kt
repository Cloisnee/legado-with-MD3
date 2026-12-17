package io.legado.app.feature.audiovisual.gallery

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ImportExport
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import io.legado.app.domain.model.readaloud.v4.RaBookSummary
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.checkBox.AppCheckbox
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenu
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenuItem
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.TinyClickableSettingItem
import io.legado.app.ui.widget.components.topbar.TopBarActionButton

@Composable
internal fun BookAssetTransfer(books: List<RaBookSummary>, send: (AssetsIntent) -> Unit) {
    var showAssetMenu by remember { mutableStateOf(false) }
    var showExportAssetSheet by remember { mutableStateOf(false) }
    var exportSel by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingExportBooks by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var confirmImportAssets by remember { mutableStateOf(false) }
    LaunchedEffect(books) {
        val existingKeys = books.mapTo(HashSet()) { it.bookKey }
        exportSel = exportSel.intersect(existingKeys)
    }
    // 书籍分析数据导入导出书籍资产（JSON · SAF）
    val exportJsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            send(AssetsIntent.Export(pendingExportBooks, uri))
        }
    }
    val importJsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            send(AssetsIntent.Import(uri))
        }
    }
    Box {
        TopBarActionButton(
            onClick = { showAssetMenu = true },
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
                    exportSel = emptySet()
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
    // ---------------- 导出书籍分析（JSON，不含音频） ----------------
    AppModalBottomSheet(
        animateContentSize = false,
        show = showExportAssetSheet,
        onDismissRequest = { showExportAssetSheet = false },
        title = "导出书籍资产",
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            val exportable = books
            if (exportable.isEmpty()) {
                TinyClickableSettingItem(title = "（暂无可导出的书籍）", onClick = {})
            } else {
                TinyClickableSettingItem(
                    title = "导出全部书籍（${exportable.size} 本）",
                    description = "含人物身份 / 台词分析 / 发声方案（JSON，不含音频）",
                    onClick = {
                        showExportAssetSheet = false
                        pendingExportBooks = exportable.map { it.bookKey }
                        exportJsonLauncher.launch("legado-book-analysis.json")
                    },
                )
            }
            exportable.forEach { b ->
                TinyClickableSettingItem(
                    title = b.name,
                    trailingContent = {
                        AppCheckbox(
                            checked = b.bookKey in exportSel,
                            onCheckedChange = null,
                            includeStateSemantics = false,
                        )
                    },
                    onClick = {
                        exportSel = if (b.bookKey in exportSel) exportSel - b.bookKey else exportSel + b.bookKey
                    },
                )
            }
            if (exportSel.isNotEmpty()) {
                TinyClickableSettingItem(
                    title = "导出所选（${exportSel.size} 本）",
                    onClick = {
                        showExportAssetSheet = false
                        pendingExportBooks = exportSel.toList()
                        exportJsonLauncher.launch("legado-book-analysis.json")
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
        text = "将把 JSON 内的书籍分析数据写入本地（bookKey 冲突时覆盖），确认？",
        confirmText = "选择文件",
        onConfirm = {
            confirmImportAssets = false
            importJsonLauncher.launch(arrayOf("application/json", "*/*"))
        },
        dismissText = "取消",
        onDismiss = { confirmImportAssets = false },
    )

}
