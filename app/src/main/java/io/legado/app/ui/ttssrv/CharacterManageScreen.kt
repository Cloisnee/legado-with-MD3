package io.legado.app.ui.ttssrv

import android.app.Application
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FindReplace
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.domain.model.readaloud.v4.RaCharacterView
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.theme.adaptiveHorizontalPadding
import io.legado.app.ui.widget.components.ActionItem
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.DraggableSelectionHandler
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.SelectionBottomBar
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.checkBox.AppCheckbox
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenu
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenuItem
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.TinyClickableSettingItem
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.toastOnUi
import org.koin.androidx.compose.koinViewModel

private val RaCharacterView.voiceLabel: String
    get() = if (voiceMode == "design_local" || voiceMode == "design_cloud") "专属声线" else voice

private val ROLES = listOf("全部", "路人", "核心", "特殊")

/**
 * 角色管理（v1.1 精简版）：
 *  - 搜索 · 书籍切换 · 类型筛选
 *  - 列表项：点选进入底栏直达操作（单选→人物档案图标；双选→合并与跟随图标；≥3→全选/反选/删除）
 *  - 列表项点音色标签：快捷试听 / 更换声线；原旧编辑弹层已全部迁入 CharacterDetailScreen 并拔除。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CharacterManageScreen(
    app: Application,
    onBack: () -> Unit,
    embedded: Boolean = false,
    chapter: Pair<String, Int>? = null,
    refreshKey: Int = 0,
    hostTab: Int = 0,
    onHostTabSelected: (Int) -> Unit = {},
    onOpenCharacterDetail: (String, String) -> Unit = { _, _ -> },
    onOpenCharacterArchive: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val vm: CharacterManageViewModel = koinViewModel()
    val state by vm.uiState.collectAsStateWithLifecycle()

    var searchMode by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var sel by remember { mutableStateOf<Set<String>>(emptySet()) }
    var mergeTargetPick by remember { mutableStateOf(false) }
    var showBookMenu by remember { mutableStateOf(false) }
    var showTypeMenu by remember { mutableStateOf(false) }

    // 快捷声线选择 / 试听（保留列表直接点音色标签入口）
    var picker by remember { mutableStateOf<VoiceTagPickRequest?>(null) }
    var auditionCharId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        vm.effects.collect { context.toastOnUi(it) }
    }
    LaunchedEffect(refreshKey, chapter) {
        vm.load(chapter)
    }

    fun recordById(id: String) = state.records.firstOrNull { it.id == id }

    fun toggleSel(id: String) {
        sel = if (id in sel) sel - id else sel + id
    }

    fun performMerge(targetId: String) {
        val followers = sel.filter { it != targetId }
        vm.mergeCharacters(followers, targetId)
        sel = emptySet()
    }

    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()
    val listState = rememberLazyListState()
    val visibleRecords = if (embedded) state.records else state.records.filter { it.voiceLabel.isNotBlank() }
    val filtered = visibleRecords.filter { r ->
        (state.roleFilter == "全部" || r.roletype == state.roleFilter) && run {
            if (query.isBlank()) {
                true
            } else {
                val q = query.lowercase()
                r.name.lowercase().contains(q) ||
                    r.aliases.lowercase().contains(q) ||
                    r.gender.lowercase().contains(q) ||
                    r.age.lowercase().contains(q) ||
                    r.voiceLabel.lowercase().contains(q)
            }
        }
    }.sortedByDescending { it.appearanceCount }

    LaunchedEffect(filtered.map { it.id }.toSet()) {
        val visibleIds = filtered.mapTo(HashSet()) { it.id }
        sel = sel.intersect(visibleIds)
    }

    AppScaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = if (sel.isNotEmpty()) {
                    stringResource(R.string.list_selected_count, sel.size, filtered.size)
                } else {
                    "影视中心"
                },
                useCharMode = sel.isNotEmpty(),
                subtitle = "当前书：${state.currentBookName} · ${visibleRecords.size} 个角色",
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    if (sel.isNotEmpty()) {
                        TopBarNavigationButton(
                            onClick = { sel = emptySet() },
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.cancel_select),
                        )
                    } else {
                        TopBarNavigationButton(onClick = onBack)
                    }
                },
                actions = {
                    TopBarActionButton(
                        onClick = {
                            searchMode = !searchMode
                            if (!searchMode) query = ""
                        },
                        imageVector = Icons.Default.Search,
                        contentDescription = "搜索",
                    )
                    if (!embedded) ArchiveAction { state.currentBookKey.takeIf { it.isNotBlank() }?.let(onOpenCharacterArchive) }
                },
                bottomContent = {
                    AnimatedVisibility(
                        modifier = Modifier.adaptiveHorizontalPadding(),
                        visible = searchMode,
                        enter = fadeIn(tween(180)) + expandVertically(tween(180)),
                        exit = fadeOut(tween(180)) + shrinkVertically(tween(180)),
                    ) {
                        SearchBar(
                            query = query,
                            onQueryChange = { query = it },
                            placeholder = "搜索：标签 / 名字 / 性别 / 年龄 / 声线",
                        )
                    }
                    RoleScriptTabRow(
                        selectedTabIndex = hostTab,
                        onTabSelected = onHostTabSelected,
                    )
                },
            )
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = adaptiveContentPadding(
                    top = padding.calculateTopPadding() + 8.dp,
                    bottom = padding.calculateBottomPadding() + 32.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (!embedded) {
                    item(key = "cards") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(modifier = Modifier.weight(2f)) {
                                GlassCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    cornerRadius = 12.dp,
                                    containerColor = LegadoTheme.colorScheme.surfaceContainer,
                                    onClick = { showBookMenu = true },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            AppText(
                                                text = state.currentBookName,
                                                style = LegadoTheme.typography.titleSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            AppText(
                                                text = "当前书籍（点按切换）",
                                                style = LegadoTheme.typography.bodySmall,
                                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Icon(
                                            imageVector = Icons.Default.ArrowDropDown,
                                            contentDescription = "切换书籍",
                                        )
                                    }
                                }
                                RoundDropdownMenu(
                                    expanded = showBookMenu,
                                    onDismissRequest = { showBookMenu = false },
                                ) { dismiss ->
                                    state.books.forEach { b ->
                                        RoundDropdownMenuItem(
                                            text = b.selectionLabel,
                                            onClick = {
                                                dismiss()
                                                if (b.bookKey != state.currentBookKey || b.sourceKey != state.currentSourceKey) {
                                                    sel = emptySet()
                                                    vm.selectBook(b)
                                                }
                                            },
                                            trailingIcon = if (b.bookKey == state.currentBookKey && b.sourceKey == state.currentSourceKey) {
                                                {
                                                    Icon(
                                                        imageVector = Icons.Default.Check,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                }
                                            } else null,
                                        )
                                    }
                                }
                            }
                            Box(modifier = Modifier.weight(1f)) {
                                GlassCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    cornerRadius = 12.dp,
                                    containerColor = LegadoTheme.colorScheme.surfaceContainer,
                                    onClick = { showTypeMenu = true },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            AppText(
                                                text = state.roleFilter,
                                                style = LegadoTheme.typography.titleSmall,
                                                maxLines = 1,
                                            )
                                            AppText(
                                                text = "类型",
                                                style = LegadoTheme.typography.bodySmall,
                                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Icon(
                                            imageVector = Icons.Default.ArrowDropDown,
                                            contentDescription = "类型筛选",
                                        )
                                    }
                                }
                                RoundDropdownMenu(
                                    expanded = showTypeMenu,
                                    onDismissRequest = { showTypeMenu = false },
                                ) { dismiss ->
                                    ROLES.forEach { t ->
                                        RoundDropdownMenuItem(
                                            text = t,
                                            onClick = {
                                                dismiss()
                                                vm.setRoleFilter(t)
                                                sel = emptySet()
                                            },
                                            trailingIcon = if (t == state.roleFilter) {
                                                {
                                                    Icon(
                                                        imageVector = Icons.Default.Check,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                }
                                            } else null,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (state.error != null) {
                    item(key = "error") {
                        TinyClickableSettingItem(title = stringResource(R.string.roster_retry), description = state.error.orEmpty(), onClick = { vm.load(chapter) })
                    }
                } else if (state.loading && state.records.isEmpty()) {
                    item(key = "loading") { AppText(stringResource(R.string.roster_loading)) }
                } else if (state.records.isEmpty()) {
                    item(key = "empty") {
                        TinyClickableSettingItem(title = "暂无角色数据", description = "朗读分析产出后自动出现", onClick = {})
                    }
                } else if (filtered.isEmpty()) {
                    item(key = "empty-voiceless") {
                        TinyClickableSettingItem(
                            title = when {
                                visibleRecords.isEmpty() -> "暂无已配音角色"
                                query.isNotBlank() -> stringResource(R.string.roster_search_empty)
                                embedded -> "本章没有匹配角色"
                                else -> stringResource(R.string.roster_type_empty)
                            },
                            description = if (visibleRecords.isEmpty()) "可点右上角查看全部人物档案" else stringResource(R.string.roster_clear),
                            onClick = { query = ""; vm.setRoleFilter("全部") },
                        )
                    }
                }

                items(filtered, key = { it.id }) { r ->
                    CharacterCardRow(
                        record = r,
                        selectionActive = sel.isNotEmpty(),
                        selected = r.id in sel,
                        onClick = { toggleSel(r.id) },
                        onLongClick = null,
                        onVoiceClick = { auditionCharId = r.id },
                    )
                }
            }
            AnimatedVisibility(
                visible = sel.isNotEmpty(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp)
                    .zIndex(1f),
                enter = slideInVertically { it } + fadeIn(),
                exit = slideOutVertically { it } + fadeOut(),
            ) {
                SelectionBottomBar(
                    onSelectAll = { sel = filtered.map { it.id }.toSet() },
                    onSelectInvert = {
                        val all = filtered.map { it.id }.toSet()
                        sel = all - sel
                    },
                    primaryAction = ActionItem("删除", Icons.Default.Delete) {
                        vm.previewDeletion(sel.toList())
                    },
                    secondaryActions = emptyList(),
                    directSecondaryActions = when (sel.size) {
                        1 -> listOf(ActionItem("人物档案", Icons.Default.Person) {
                            onOpenCharacterDetail(state.currentBookKey, sel.first())
                        })
                        2 -> listOf(ActionItem("合并与跟随", Icons.Default.Share) {
                            mergeTargetPick = true
                        })
                        else -> emptyList()
                    },
                )
            }
            if (sel.isNotEmpty()) {
                DraggableSelectionHandler(
                    listState = listState,
                    items = filtered,
                    selectedIds = sel,
                    onSelectionChange = { ids -> sel = ids.toSet() },
                    idProvider = { it.id },
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(60.dp)
                        .align(Alignment.TopStart),
                )
            }
        }
    }

    // ---------------- 合并与跟随（选择跟随角色） ----------------
    AppModalBottomSheet(
        animateContentSize = false,
        show = mergeTargetPick,
        onDismissRequest = { mergeTargetPick = false },
        title = "选择跟随角色",
    ) {
        Column {
            sel.forEach { id ->
                val r = recordById(id) ?: return@forEach
                TinyClickableSettingItem(
                    title = r.name,
                    description = "其余所选角色并入 ta（剧本同步 · 可撤销）",
                    onClick = {
                        mergeTargetPick = false
                        performMerge(id)
                    },
                )
            }
        }
    }

    // ---------------- 声线选择（共享组件） ----------------
    VoiceTagPickerSheet(
        show = picker != null,
        request = picker,
        repo = vm.pickerRepo,
        onDismiss = { picker = null },
    )

    AppModalBottomSheet(show = auditionCharId != null, onDismissRequest = { auditionCharId = null }, title = "角色声线") {
        auditionCharId?.let(::recordById)?.let { r ->
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TinyClickableSettingItem(title = "试听当前声线", onClick = { auditionCharId = null; vm.auditionCard(r.id) })
                TinyClickableSettingItem(title = "AI 设计专属音色", onClick = { auditionCharId = null; vm.redesign(r.id) })
                TinyClickableSettingItem(title = "改用音色池声线", onClick = {
                    auditionCharId = null
                    picker = VoiceTagPickRequest(r.roletype, r.gender, r.age.removePrefix(r.gender), "更换声线") { vm.setVoice(r.id, it) }
                })
            }
        }
    }

    state.preview?.takeIf { it.book==state.currentBookKey }?.let { plan ->
        AppAlertDialog(show = true, title = plan.title, onDismissRequest = vm::dismissDeletion,
            content = { androidx.compose.material3.Text(plan.description) },
            confirmText = "永久删除", confirmEnabled = !state.deleting,
            onConfirm = { vm.confirmDeletion(plan); sel = emptySet() }, dismissText = "取消", onDismiss = vm::dismissDeletion)
    }
}

// ---------------- 组件 ----------------

@Composable
private fun CharacterCardRow(
    record: RaCharacterView,
    selectionActive: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onVoiceClick: () -> Unit,
) {
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        cornerRadius = 12.dp,
        containerColor = if (selected) {
            LegadoTheme.colorScheme.secondaryContainer
        } else {
            LegadoTheme.colorScheme.surfaceContainer
        },
        onClick = onClick,
        onLongClick = onLongClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AnimatedVisibility(
                visible = selectionActive,
                enter = fadeIn() + expandHorizontally(),
                exit = fadeOut() + shrinkHorizontally(),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppCheckbox(
                        checked = selected,
                        onCheckedChange = null,
                        includeStateSemantics = false,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                AppText(
                    text = record.name,
                    style = LegadoTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val aliasLine = record.aliases.split("|").map { it.trim() }
                    .filter { it.isNotEmpty() && !isNoiseAlias(it, record) }
                    .joinToString("｜")
                if (aliasLine.isNotEmpty()) {
                    AppText(
                        text = aliasLine,
                        style = LegadoTheme.typography.bodySmall,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            VoiceChip(record.voiceLabel, onClick = onVoiceClick)
        }
    }
}

private fun isNoiseAlias(alias: String, record: RaCharacterView): Boolean =
    alias == record.gender || alias == record.age || alias in setOf(
        "男", "女", "系统", "旁白",
        "男童", "女童", "少年", "少女",
        "男青年", "女青年", "男中年", "女中年", "男老年", "女老年",
    )

@Composable
private fun VoiceChip(voice: String, onClick: () -> Unit) {
    val active = voice.isNotBlank()
    val bg = if (active) {
        LegadoTheme.colorScheme.primary.copy(alpha = 0.12f)
    } else {
        LegadoTheme.colorScheme.surfaceVariant
    }
    val fg = if (active) {
        LegadoTheme.colorScheme.primary
    } else {
        LegadoTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        AppText(
            text = voice.ifBlank { "未设置" },
            style = LegadoTheme.typography.labelSmall,
            color = fg,
        )
    }
}

@Composable
internal fun ArchiveAction(open: () -> Unit) {
    TopBarActionButton(onClick = open, imageVector = Icons.Default.Badge, contentDescription = "全部人物档案")
}
