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
internal fun AudioVisualRoute(book: String, url: String, source: String, chapter: Int?, gallery: Boolean,
    openCharacter: (String, String) -> Unit) {
    if (book.isBlank()) {
        AppText("暂无书籍，朗读分析后可查看", modifier = Modifier.padding(16.dp))
        return
    }
    val vm = koinViewModel<AudioVisualPlanViewModel>()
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
                gallery -> VisualGalleryTab(state, { openCharacter(book, it) }, vm::onIntent)
                else -> AudioVisualPlanTab(state, vm::onIntent)
            }
        }
    }
}

@Composable
private fun AudioVisualPlanTab(state: AudioVisualUiState, send: (PlanIntent) -> Unit) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    GlassCard(Modifier.fillMaxWidth(), cornerRadius = 12.dp) {
        TinyClickableSettingItem(title = state.style,
            description = listOf(state.era, "切换画风、锁定或编辑画风卡").filter(String::isNotEmpty).joinToString("\n"),
            onClick = { choosing = true })
        TinyDropdownSettingItem(title = "本书画幅", selectedValue = state.aspect,
            displayEntries = arrayOf("跟随全局（${state.defaultAspect}）", "自适应", "9:16 竖屏", "16:9 横屏"),
            entryValues = arrayOf("", "auto", "9:16", "16:9"), onValueChange = { send(PlanIntent.Aspect(it)) })
        if (state.key?.index != null) TinyClickableSettingItem(title = "重跑本章视听规划",
            description = "仅更新声音与分镜，不重新合成人声", onClick = { send(PlanIntent.Rerun) })
    }
    PlanSection("声音设计", state.sounds)
    PlanSection("分镜头脚本", state.shots)
    if (state.updates.isNotEmpty()) PlanSection("外观演进", state.updates)
    if (choosing) VisualStyleSheet(state, send) { choosing = false }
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

@Composable
private fun VisualStyleSheet(state: AudioVisualUiState, send: (PlanIntent) -> Unit, dismiss: () -> Unit) {
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    AppModalBottomSheet(show = true, title = if (editing == null) "画风卡" else "编辑画风卡",
        onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(12.dp)) {
            val id = editing
            if (id != null) {
                val card = state.cards.firstOrNull { it.id == id } ?: VisualStyleCard(id, "", "", "")
                StyleEditor(card, state.cards, send) { editing = null }
            } else {
                TinyClickableSettingItem(title = "解锁并跟随规划", onClick = { send(PlanIntent.Lock(null)); dismiss() })
                TinyClickableSettingItem(title = "新建画风卡", onClick = { editing = UUID.randomUUID().toString() })
                state.cards.forEach { card ->
                    Row(Modifier.fillMaxWidth()) {
                        TinyClickableSettingItem(title = "锁定 · ${card.name}", description = card.desc,
                            modifier = Modifier.weight(2f), onClick = { send(PlanIntent.Lock(card.id)); dismiss() })
                        TinyClickableSettingItem(title = "编辑", modifier = Modifier.weight(1f), onClick = { editing = card.id })
                    }
                }
                TinyDropdownSettingItem(title = "全局画幅", selectedValue = state.defaultAspect,
                    displayEntries = arrayOf("自适应", "9:16 竖屏", "16:9 横屏"), entryValues = arrayOf("auto", "9:16", "16:9"),
                    onValueChange = { send(PlanIntent.GlobalAspect(it)) })
                TinyDropdownSettingItem(title = "路人立绘", selectedValue = state.passerby,
                    displayEntries = arrayOf("按台词表情", "单张", "关闭"), entryValues = arrayOf("dialogue", "single", "off"),
                    onValueChange = { send(PlanIntent.Passerby(it)) })
            }
        }
    }
}

@Composable
private fun StyleEditor(card: VisualStyleCard, cards: ImmutableList<VisualStyleCard>, send: (PlanIntent) -> Unit, close: () -> Unit) {
    var name by rememberSaveable(card.id) { mutableStateOf(card.name) }
    var desc by rememberSaveable(card.id) { mutableStateOf(card.desc) }
    var art by rememberSaveable(card.id) { mutableStateOf(card.artPrompt) }
    var negative by rememberSaveable(card.id) { mutableStateOf(card.negativePrompt) }
    var skin by rememberSaveable(card.id) { mutableStateOf(card.dialogSkinId) }
    var color by rememberSaveable(card.id) { mutableStateOf(card.accentColor) }
    AppTextField(name, { name = it }, Modifier.fillMaxWidth(), label = "名称")
    AppTextField(desc, { desc = it }, Modifier.fillMaxWidth(), label = "画风描述")
    AppTextField(art, { art = it }, Modifier.fillMaxWidth(), label = "画风提示词")
    AppTextField(negative, { negative = it }, Modifier.fillMaxWidth(), label = "负面提示词")
    AppTextField(color, { color = it }, Modifier.fillMaxWidth(), label = "强调色 #RRGGBB")
    val skins = listOf("skin_scroll", "skin_glass", "skin_cyber", "skin_parchment", "skin_noir", "skin_galgame")
    TinyDropdownSettingItem(title = "对话框皮肤", selectedValue = skin, entryValues = skins.toTypedArray(),
        displayEntries = arrayOf("宣纸卷轴", "毛玻璃", "科技霓虹", "羊皮纸", "冷灰胶片", "轻漫柔边"), onValueChange = { skin = it })
    if (name.isNotBlank() && color.matches(Regex("#[0-9a-fA-F]{6}"))) {
        val edited = card.copy(name = name.trim(), desc = desc, artPrompt = art, negativePrompt = negative,
            dialogSkinId = skin, accentColor = color)
        TinyClickableSettingItem(title = "保存", onClick = { send(PlanIntent.Save(edited)); close() })
        if (card.builtin) TinyClickableSettingItem(title = "另存为自定义卡", onClick = {
            send(PlanIntent.Save(edited.copy(id = UUID.randomUUID().toString(), builtin = false)))
            close()
        })
    } else AppText("请填写名称和有效的强调色")
    if (card.builtin) TinyClickableSettingItem(title = "恢复默认", onClick = { send(PlanIntent.Restore(card.id)); close() })
    else if (cards.any { it.id == card.id }) TinyClickableSettingItem(title = "删除自定义卡", onClick = { send(PlanIntent.Delete(card.id)); close() })
    TinyClickableSettingItem(title = "取消", onClick = close)
}
