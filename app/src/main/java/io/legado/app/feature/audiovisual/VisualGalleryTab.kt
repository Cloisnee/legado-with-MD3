package io.legado.app.feature.audiovisual

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.tabRow.AppTabRow
import io.legado.app.ui.widget.components.text.AppText

@Composable
internal fun VisualGalleryTab(state: AudioVisualUiState, open: (String) -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    AppTabRow(listOf("人物立绘", "章节分镜"), tab, { tab = it }, isScrollable = false)
    AppText("图像自动生成引擎将在 Phase 2 接入（已可在模型管理预配置图像平台与并发数）",
        modifier = Modifier.padding(12.dp), style = LegadoTheme.typography.bodySmall)
    if (tab == 0) {
        if (state.updates.isNotEmpty()) PlanSection("本章外观演进", state.updates)
        if (state.portraits.isEmpty()) AppText("暂无人物档案")
        state.portraits.forEach { person ->
            GlassCard(Modifier.fillMaxWidth(), onClick = { open(person.id) }) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (person.path.isNotEmpty()) AsyncImage(person.path, "${person.name}的寸照",
                        modifier = Modifier.size(60.dp, 80.dp), contentScale = ContentScale.Crop)
                    AppText("${person.name} · ${if (person.path.isEmpty()) "待生成" else "手动寸照"} · 点按换图",
                        modifier = Modifier.padding(start = 12.dp))
                }
            }
        }
    } else PlanSection("章节分镜 · 待生成", state.shots)
}
