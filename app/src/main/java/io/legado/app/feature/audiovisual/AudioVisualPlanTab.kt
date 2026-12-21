package io.legado.app.feature.audiovisual

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.help.readaloud.visual.VisualStyleCard
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.TinyClickableSettingItem
import io.legado.app.ui.widget.components.settingItem.TinyDropdownSettingItem
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.utils.toastOnUi
import kotlinx.collections.immutable.ImmutableList
import org.koin.androidx.compose.koinViewModel
import java.util.UUID

@Composable
internal fun AudioVisualRoute(book: String, url: String, source: String, chapter: Int?, vm: AudioVisualPlanViewModel) {
    if (book.isBlank()) {
        TinyClickableSettingItem(
            title = "暂无视听规划",
            description = "朗读分析产出后自动出现",
            onClick = {},
        )
        return
    }
    val preview by vm.preview.collectAsStateWithLifecycle()
    val key = ChapterKey(book, url, source, chapter)
    val context = LocalContext.current
    val state by vm.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(vm, key) { vm.onIntent(PlanIntent.Open(key)) }
    LaunchedEffect(vm) { vm.effects.collect { context.toastOnUi(it) } }
    key(key) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                state.key != key -> AppText("正在读取本章…")
                state.error != null -> TinyClickableSettingItem(title = "重新加载", description = state.error,
                    onClick = { vm.onIntent(PlanIntent.Open(key)) })
                else -> AudioVisualPlanTab(state, preview, vm::onIntent)
            }
        }
    }
}

@Composable
internal fun AudioVisualPlanTab(state: AudioVisualUiState, preview: StylePreview, send: (PlanIntent) -> Unit) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    PlanStyleCards(state, send) { choosing = true }
    if (state.sounds.isEmpty() && state.shots.isEmpty() && state.updates.isEmpty()) {
        TinyClickableSettingItem(
            title = "暂无视听规划",
            description = "朗读分析产出后自动出现，或点右上角重析生成",
            onClick = {},
        )
    } else {
        if (state.sounds.isNotEmpty()) PlanSection("声音设计", state.sounds)
        if (state.shots.isNotEmpty()) PlanSection("分镜头脚本", state.shots)
        if (state.updates.isNotEmpty()) PlanSection("外观演进", state.updates)
    }
    if (choosing) VisualStyleSheet(state, preview, send) { choosing = false }
}

@Composable
internal fun PlanSection(title: String, rows: ImmutableList<PlanRow>) {
    GlassCard(Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AppText(title, style = LegadoTheme.typography.titleSmall, color = LegadoTheme.colorScheme.primary)
            if (rows.isEmpty()) AppText("本章暂无记录", style = LegadoTheme.typography.bodySmall)
            rows.forEach { row ->
                AppText(row.title, style = LegadoTheme.typography.labelSmallEmphasized)
                if (row.detail.isNotBlank()) AppText(row.detail, style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
