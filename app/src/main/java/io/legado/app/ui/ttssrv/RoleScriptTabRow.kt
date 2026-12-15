package io.legado.app.ui.ttssrv

import androidx.compose.runtime.Composable
import io.legado.app.ui.widget.components.tabRow.AppTabRow

/** 影视中心 · 演员、剧本、视听规划、图集。 */
@Composable
fun RoleScriptTabRow(
    selectedTabIndex: Int,
    onTabSelected: (Int) -> Unit,
) {
    AppTabRow(
        tabTitles = listOf("演员", "剧本", "视听规划", "图集"),
        selectedTabIndex = selectedTabIndex,
        onTabSelected = onTabSelected,
        isScrollable = false,
    )
}
