package io.legado.app.ui.widget.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.InputChip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.ui.widget.components.lazylist.FastScrollLazyColumn
import io.legado.app.ui.widget.components.text.AppText

/** 档案筛选、手动生图、剧本重析和视听更新共用。章节只以索引区分；全选只影响搜索命中集。 */
@Composable
internal fun ColumnScope.ChapterPicker(
    title: String, chapters: List<Int>, label: (Int) -> String, selected: Set<Int>,
    select: (Set<Int>) -> Unit, dismiss: () -> Unit, single: Boolean = false,
    shortLabel: ((Int) -> String)? = null, tag: String = "chapter",
    controls: (@Composable () -> Unit)? = null, badge: (@Composable (Int) -> Unit)? = null,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val labels = remember(chapters, label) { chapters.associateWith(label) }
    val hits = remember(chapters, labels, shortLabel, query) {
        val key = query.trim()
        if (key.isEmpty()) chapters else chapters.filter { n ->
            (n + 1).toString().contains(key) || labels.getValue(n).contains(key, true) ||
                shortLabel?.invoke(n)?.contains(key, true) == true
        }
    }
    val all = hits.isNotEmpty() && selected.containsAll(hits)
    PickToolbar(title, selected.size, { if (selected.isEmpty()) dismiss() else select(emptySet()) }, all,
        if (single) null else ({ select(if (all) selected - hits.toSet() else selected + hits) }))

    val filters: @Composable () -> Unit = {
        if (selected.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(selected.sorted(), key = { it }) { n ->
                InputChip(selected = true, onClick = { select(selected - n) },
                    label = { AppText("${shortLabel?.invoke(n) ?: "第${n + 1}章"} ×") })
            }
        }
        SearchBar(Modifier.fillMaxWidth().padding(bottom = 8.dp), query = query, onQueryChange = { query = it },
            autoFocus = false, shape = RoundedCornerShape(12.dp), placeholder = stringResource(R.string.roster_hint))
    }
    val scroll = rememberLazyListState()
    LaunchedEffect(hits, query) {
        val anchor = if (controls == null && query.isBlank()) hits.indexOf(selected.minOrNull()) else 0
        scroll.scrollToItem(anchor.coerceAtLeast(0))
    }
    // 有策略区时让它与搜索框一同滚动，避免横屏或键盘展开后挤掉章节和保存键。
    if (controls == null) filters()
    FastScrollLazyColumn(
        Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = if (controls == null) 420.dp else 640.dp)
            .testTag("$tag-list"), state = scroll,
    ) {
        if (controls != null) item(key = "controls") {
            Column { controls(); filters() }
        }
        if (hits.isEmpty()) item { AppText("没有匹配的章节", Modifier.padding(12.dp)) }
        items(hits, key = { it }) { n ->
            PickCard("${n + 1} · ${labels.getValue(n)}", n in selected, Modifier.testTag("$tag-$n"),
                trailing = { badge?.invoke(n) }) {
                select(when {
                    n in selected -> selected - n
                    single -> setOf(n)
                    else -> selected + n
                })
            }
        }
    }
}
