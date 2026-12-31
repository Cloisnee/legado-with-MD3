package io.legado.app.feature.characterdetail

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
        imageVector = Icons.Default.FilterAlt,
        contentDescription = if (state.active) "筛选（${state.types.size + if (state.chapter != null) 1 else 0} 项）" else "筛选",
    )
}

/** 顶部逐项可撤；章标直接引用名册给的说明。 */
@Composable
internal fun ArchiveAppliedChips(
    state: ArchiveFilterState,
    label: (Int) -> String,
    onOpen: () -> Unit,
    onChapter: () -> Unit,
    onType: (String) -> Unit,
) {
    if (!state.active) return
    val chapter = state.chapter
    LazyRow(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (chapter != null) {
            item(key = "chapter") {
                InputChip(selected = true, onClick = onChapter, modifier = Modifier.testTag("filter-chapter-chip"),
                    label = { AppText("${label(chapter)} ×", maxLines = 1) })
            }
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

/**
 * 草稿筛选：选章是单选弹层（可搜章号/标题），类型是多选；取消/遮罩/返回完全放弃草稿，
 * 只有「查看 N 人」才提交。千章目录不进横向 chip。
 */
@Composable
internal fun ArchiveFilterSheet(
    roster: ArchiveRoster,
    chapterLabel: (Int) -> String,
    initial: ArchiveFilterState,
    onDismiss: () -> Unit,
    visible: (String) -> Boolean = { true },
    onConfirm: (ArchiveFilterState) -> Unit,
) {
    var draft by remember(roster.scope, initial) { mutableStateOf(initial) }
    var picking by remember { mutableStateOf(false) }
    AppModalBottomSheet(show = true, onDismissRequest = onDismiss, modifier = Modifier.testTag("archive-filter"),
        title = stringResource(R.string.roster_filter)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                AppText("章节", style = LegadoTheme.typography.titleSmall)
                AppText("全部章节含手工、无图与未配音的人；单章按本源名册。", style = LegadoTheme.typography.bodySmall)
            }
            FilledTonalButton(onClick = { picking = true }, modifier = Modifier.testTag("filter-pick-chapter")) {
                AppText(draft.chapter?.let(chapterLabel) ?: stringResource(R.string.roster_any))
            }
        }
        AppText(stringResource(R.string.roster_type), Modifier.padding(top = 12.dp), style = LegadoTheme.typography.titleSmall)
        AppText("空选或全选都视为全部；按当前有效类型（人工优先）。", style = LegadoTheme.typography.bodySmall)
        LazyRow(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(roster.types, key = { it }) { type ->
                FilterChip(selected = type in draft.types, onClick = { draft = draft.toggleType(type) },
                    label = { AppText(type) }, modifier = Modifier.testTag("filter-chip-$type"))
            }
        }
        if (ArchiveFilter.chapterLost(roster, draft)) {
            val removed = requireNotNull(draft.chapter)
            AppText("第 ${removed + 1} 章已不在当前来源名册里，请换一章或看全部。",
                color = LegadoTheme.colorScheme.error, style = LegadoTheme.typography.bodySmall)
        }
        val count = ArchiveFilter.count(roster, draft, visible)
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("filter-cancel")) { AppText(stringResource(R.string.roster_cancel)) }
            TextButton(onClick = { draft = draft.cleared() }, modifier = Modifier.testTag("filter-reset")) { AppText(stringResource(R.string.roster_reset)) }
            FilledTonalButton(modifier = Modifier.weight(1f).testTag("filter-confirm"), onClick = { onConfirm(draft) }) {
                AppText(stringResource(R.string.roster_count, count))
            }
        }
    }
    if (picking) ChapterPickSheet(roster.chapters, chapterLabel, draft.chapter,
        dismiss = { picking = false }) { chapter ->
        draft = draft.withChapter(chapter)
        picking = false
    }
}

/** 独立选章弹层：可搜章号、短标与标题，懒加载并带快滚；定位已选。 */
@Composable
internal fun ChapterPickSheet(
    chapters: List<Int>,
    chapterLabel: (Int) -> String,
    selected: Int?,
    dismiss: () -> Unit,
    allOption: Boolean = true,
    title: String = stringResource(R.string.roster_pick),
    pick: (Int?) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val labels = remember(chapters, chapterLabel) { chapters.associateWith(chapterLabel) }
    val hits = remember(labels, query) {
        chapters.filter { chapter ->
            query.isBlank() || "${chapter + 1}".contains(query.trim()) ||
                labels.getValue(chapter).contains(query.trim(), ignoreCase = true)
        }
    }
    AppModalBottomSheet(show = true, onDismissRequest = dismiss, modifier = Modifier.testTag("chapter-pick"), title = title) {
        SearchBar(Modifier.fillMaxWidth(), query = query, onQueryChange = { query = it }, placeholder = stringResource(R.string.roster_hint))
        if (allOption) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { pick(null) }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            AppText(if (selected == null) "● 全部章节" else "○ 全部章节")
        }
        if (hits.isEmpty()) AppText("没有匹配的章节", Modifier.padding(12.dp))
        val scroll = rememberLazyListState()
        LaunchedEffect(hits, selected) {
            if (hits.isNotEmpty()) scroll.scrollToItem(if (query.isBlank() && selected != null) hits.indexOf(selected).coerceAtLeast(0) else 0)
        }
        FastScrollLazyColumn(Modifier.fillMaxWidth().weight(1f,fill=false).heightIn(max = 420.dp), state = scroll) {
            items(hits, key = { it }) { chapter ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("chapter-$chapter").clickable { pick(chapter) }
                    .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppText("${if (chapter == selected) "●" else "○"} ${chapter + 1} · ${labels.getValue(chapter)}", maxLines = 2)
                }
            }
        }
    }
}
