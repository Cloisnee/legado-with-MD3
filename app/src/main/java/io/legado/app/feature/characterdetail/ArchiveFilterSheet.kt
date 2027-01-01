package io.legado.app.feature.characterdetail

import io.legado.app.ui.widget.components.*
import io.legado.app.ui.widget.components.icon.AppIcons
import io.legado.app.ui.widget.components.settingItem.TinyClickableSettingItem
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FilterAlt
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.InputChip
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.legado.app.domain.model.readaloud.archive.ArchiveFilter
import io.legado.app.domain.model.readaloud.archive.ArchiveFilterState
import io.legado.app.domain.model.readaloud.archive.ArchiveRoster
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.text.AppText
import androidx.compose.ui.res.stringResource
import io.legado.app.R
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.lazylist.FastScrollLazyColumn
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.topbar.TopBarActionButton

/** 档案右上角的筛选入口；有已提交条件时按钮说明带数量。 */
@Composable
internal fun ArchiveFilterAction(state: ArchiveFilterState, onClick: () -> Unit) {
    TopBarActionButton(
        onClick = onClick,
        imageVector = AppIcons.Filter,
        contentDescription = if (state.active) "筛选（${state.types.size + state.chapters.size} 项）" else "筛选",
    )
}

/** 顶部逐项可撤；章标直接引用名册给的说明。 */
@Composable
internal fun ArchiveAppliedChips(
    state: ArchiveFilterState,
    label: (Int) -> String,
    onOpen: () -> Unit,
    onChapter: (Int) -> Unit,
    onType: (String) -> Unit,
) {
    if (!state.active) return
    LazyRow(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(state.chapters.sorted(), key = { "chapter-$it" }) { chapter ->
            InputChip(selected = true, onClick = { onChapter(chapter) }, modifier = Modifier.testTag("filter-chapter-chip"),
                label = { AppText("${label(chapter)} ×", maxLines = 1) })
        }
        items(state.types.sorted(), key = { "type-$it" }) { type ->
            InputChip(selected = true, onClick = { onType(type) }, label = { AppText(type) },
                modifier = Modifier.testTag("filter-type-$type"))
        }
        item(key = "add") {
            TextButton(onClick = onOpen) { AppText("+ 筛选") }
        }
    }
}

@Composable
internal fun ArchiveFilterSheet(
    roster: ArchiveRoster, chapterLabel: (Int) -> String, initial: ArchiveFilterState,
    onDismiss: () -> Unit, visible: (String) -> Boolean = { true }, onConfirm: (ArchiveFilterState) -> Unit,
) {
    var draft by remember(roster.scope, initial) { mutableStateOf(initial) }
    var picking by remember { mutableStateOf(false) }
    var choosingTypes by remember { mutableStateOf(false) }
    AppModalBottomSheet(show = true, onDismissRequest = onDismiss, modifier = Modifier.testTag("archive-filter"),
        startAction = { IconButton(onDismiss, Modifier.testTag("filter-close")) { Icon(Icons.Default.Close, "关闭") } },
        title = stringResource(R.string.roster_filter)) {
        TinyClickableSettingItem(title = "章节", modifier = Modifier.testTag("filter-pick-chapter"),
            description = when (draft.chapters.size) {
                0 -> "全部章节"
                1 -> chapterLabel(draft.chapters.single())
                else -> "已选 ${draft.chapters.size} 章"
            }, onClick = { picking = true })
        TinyClickableSettingItem(title = stringResource(R.string.roster_type), modifier = Modifier.testTag("filter-types"),
            trailingContent = {
                androidx.compose.material3.Surface(shape = RoundedCornerShape(8.dp), color = LegadoTheme.colorScheme.surfaceContainerHigh) {
                    AppText(draft.types.joinToString("、").ifEmpty { "全部" }, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = LegadoTheme.typography.bodySmall)
                }
            }, onClick = { choosingTypes = true })
        if (ArchiveFilter.chapterLost(roster, draft)) AppText("部分章节已移除，请重新选章。", color = LegadoTheme.colorScheme.error)
        SheetSaveRow(stringResource(R.string.roster_count, ArchiveFilter.count(roster, draft, visible)), "filter-confirm") { onConfirm(draft) }
    }
    if (picking) ChapterPickSheet(roster.chapters, chapterLabel, draft.chapters, { picking = false }) {
        draft = draft.copy(chapters = it); picking = false
    }
    if (choosingTypes) {
        var pending by remember { mutableStateOf(draft) }
        val types = listOf("核心", "路人", "特殊")
        val all = pending.types.isEmpty() || pending.types.containsAll(types)
        AppModalBottomSheet(true, { choosingTypes = false }, title = "角色类型") {
            PickCard("全部", all) { pending = pending.copy(types = emptySet()) }
            types.forEach { name ->
                PickCard(name, name in pending.types, Modifier.testTag("filter-chip-$name")) { pending = pending.toggleType(name) }
            }
            SheetSaveRow("可多选", "types-commit", confirm = true) {
                draft = if (all) pending.copy(types = emptySet()) else pending
                choosingTypes = false
            }
        }
    }
}

/** 筛选与生图共用视觉，不共用候选范围、选择数和提交动作。 */
@Composable
internal fun ChapterPickSheet(
    chapters: List<Int>, chapterLabel: (Int) -> String, selected: Set<Int>, dismiss: () -> Unit,
    single: Boolean = false, title: String = stringResource(R.string.roster_pick), pick: (Set<Int>) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var pending by remember(chapters, selected) { mutableStateOf(selected.intersect(chapters.toSet())) }
    val labels = remember(chapters, chapterLabel) { chapters.associateWith(chapterLabel) }
    val hits = remember(labels, query) {
        val key = query.trim()
        chapters.filter { key.isEmpty() || (it + 1).toString().contains(key) || labels.getValue(it).contains(key, true) }
    }
    val all = hits.isNotEmpty() && pending.containsAll(hits)
    AppModalBottomSheet(show = true, onDismissRequest = dismiss, modifier = Modifier.testTag("chapter-pick"), animateContentSize = false) {
        PickToolbar(title, pending.size, { if (pending.isEmpty()) dismiss() else pending = emptySet() }, all,
            if (single) null else ({ pending = if (all) pending - hits.toSet() else pending + hits }))
        if (pending.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(pending.sorted(), key = { it }) { n ->
                InputChip(selected = true, onClick = { pending = pending - n }, label = { AppText("第${n+1}章 ×") })
            }
        }
        SearchBar(Modifier.fillMaxWidth().padding(bottom = 8.dp), query = query, onQueryChange = { query = it },
            autoFocus = false, shape = RoundedCornerShape(12.dp), placeholder = stringResource(R.string.roster_hint))
        val scroll = rememberLazyListState()
        LaunchedEffect(hits) {
            if (hits.isNotEmpty()) scroll.scrollToItem(if (query.isBlank()) hits.indexOf(selected.minOrNull()).coerceAtLeast(0) else 0)
        }
        if (hits.isEmpty()) AppText("没有匹配的章节", Modifier.padding(12.dp))
        FastScrollLazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 420.dp), state = scroll) {
            items(hits, key = { it }) { n ->
                PickCard("${n + 1} · ${labels.getValue(n)}", n in pending, Modifier.testTag("chapter-$n")) {
                    pending = when {
                        n in pending -> pending - n
                        single -> setOf(n)
                        else -> pending + n
                    }
                }
            }
        }
        if (!single || pending.isNotEmpty()) SheetSaveRow(if (single) "确认使用本章画风" else "空选为全部章节", "chapters-commit", single) {
            pick(pending)
        }
    }
}
