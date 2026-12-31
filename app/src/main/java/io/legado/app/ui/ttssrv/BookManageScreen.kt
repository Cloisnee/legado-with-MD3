package io.legado.app.ui.ttssrv

import android.app.Application
import io.legado.app.feature.audiovisual.AudioVisualRoute
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import io.legado.app.domain.model.readaloud.v4.ChapterRerun
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FindReplace
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.v4.RaBookSummary
import io.legado.app.domain.model.readaloud.v4.RaCharacterView
import io.legado.app.domain.model.readaloud.v4.RaScriptLineRow
import io.legado.app.help.readaloud.audio.AudioTagCodec
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.theme.adaptiveHorizontalPadding
import io.legado.app.ui.widget.components.ActionItem
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.DraggableSelectionHandler
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.SelectionBottomBar
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.checkBox.AppCheckbox
import io.legado.app.ui.widget.components.icon.AppIcons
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel

/**
 * 书籍管理（对照「角色管理」v36 插件书籍管理 + MD3 真身元素复刻）：
 *  - 搜索（书源式展开，搜本章剧本内容）· 书籍卡（切换）· 章节卡（章节列表）
 *  - 剧本卡片：前=标签（点=换角色：旁白 / 本章人物 / 历史核心·特殊 / ＋新增人物），后=文本
 *  - 多选换角色（长按进入多选）· 保存=重写剧本+缓存同步+剔除本章合并凭据
 *  - 章节删除：轻量（剧本/缓存/音频/DB 记录）/ 尾部连续章可选【回滚】（另含人物与合并账本逆向）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BookManageScreen(
    app: Application,
    onBack: () -> Unit,
    embedded: Boolean = false,
    initialChapter: Int? = null,
    // 宿主（剧本审查）提供的 bookUrl；null = 按当前书解析（二合一面）
    externalBookUrl: String? = null,
    refreshKey: Int = 0,
    hostTab: Int = 1,
    onHostTabSelected: (Int) -> Unit = {},
) {
    val context = LocalContext.current
    val vm: BookManageViewModel = koinViewModel()
    val plan = koinViewModel<io.legado.app.feature.audiovisual.AudioVisualPlanViewModel>()
    val state by vm.uiState.collectAsStateWithLifecycle()

    var searchMode by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var showBookMenu by remember { mutableStateOf(false) }
    var showChapterMenu by remember { mutableStateOf(false) }
    var showChapterSheet by remember { mutableStateOf(false) }
    var tagSearch by remember { mutableStateOf("") }

    val pending = remember { mutableStateMapOf<Int, String>() }
    val pendingIds = remember { mutableStateMapOf<Int, String>() }
    var selLines by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var tagPanelFor by remember { mutableStateOf<List<Int>?>(null) }

    var newCharDialog by remember { mutableStateOf(false) }
    var ncName by remember { mutableStateOf("") }
    var ncRole by remember { mutableStateOf("核心") }
    var ncGender by remember { mutableStateOf("男") }
    var ncVoice by remember { mutableStateOf("") }
    var bmPicker by remember { mutableStateOf<VoiceTagPickRequest?>(null) }

    var deleteChapterTarget by remember { mutableStateOf<Int?>(null) }
    var showDeleteBookSheet by remember { mutableStateOf(false) }
    var pendingDeleteBook by remember { mutableStateOf<String?>(null) }

    /** B19：章号显示统一 = 章节显示名（标题截到章；前言类原样；无标题回退 第N章；内部仍用 index 匹配） */
    fun chLabel(ch: Int): String = vm.chLabel(ch)
    fun chFullTitle(ch: Int): String = vm.chFullTitle(ch)

    fun applySpeakerTo(targets: List<Int>, speaker: String, characterId: String? = null) {
        targets.forEach {
            pending[it] = speaker
            pendingIds[it] = characterId.orEmpty()
        }
        tagPanelFor = null
    }

    fun savePending() {
        val ch = state.selectedChapter ?: return
        if (pending.isEmpty() || state.currentBookKey.isBlank()) return
        val changes = pending.toMap()
        val ids = pendingIds.toMap()
        vm.savePending(changes, ids)
        pending.clear()
        pendingIds.clear()
        selLines = emptySet()
    }

    fun tailMin(): Int = vm.tailMin()

    var showReanalysis by remember(state.currentBookKey, state.currentSourceKey, hostTab, embedded) { mutableStateOf(false) }
    if (showReanalysis) ChapterRerunSheet(hostTab == 2, state.chapters, state.selectedChapter, ::chFullTitle,
        dismiss = { showReanalysis = false }, snapshot = state.takeIf { hostTab == 1 },
        execute = { showReanalysis = false; vm.reanalyze(it) }) { selected, _ ->
        showReanalysis = false
        if (hostTab == 2) plan.onIntent(io.legado.app.feature.audiovisual.PlanIntent.Rerun(selected))
    }
    AppAlertDialog(show = state.rerunMessage != null, onDismissRequest = { if (!state.running) vm.dismissBatch() },
        title = "章节重析", text = state.rerunMessage.orEmpty(), confirmText = if (state.running) "停止重析" else "知道了",
        onConfirm = vm::dismissBatch, dismissText = "", onDismiss = { if (!state.running) vm.dismissBatch() })

    LaunchedEffect(Unit) {
        vm.configure(externalBookUrl, embedded, initialChapter)
        vm.effects.collect { context.toastOnUi(it) }
    }
    LaunchedEffect(refreshKey) { vm.load() }
    LaunchedEffect(state.currentBookKey, state.currentSourceKey, state.selectedChapter) {
        pending.clear()
        pendingIds.clear()
        selLines = emptySet()
    }

    val shown = state.lines.filter {
        query.isBlank() ||
            it.text.contains(query, ignoreCase = true) ||
            it.speaker.contains(query, ignoreCase = true)
    }

    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()
    val listState = rememberLazyListState()
    LaunchedEffect(hostTab) {
        selLines = emptySet()
        searchMode = false
        query = ""
        listState.scrollToItem(0)
    }


    AppScaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = if (selLines.isNotEmpty()) {
                    stringResource(R.string.list_selected_count, selLines.size, shown.size)
                } else {
                    "影视中心"
                },
                useCharMode = selLines.isNotEmpty(),
                subtitle = if (embedded) {
                    "当前书：${state.currentBookName} · ${state.selectedChapter?.let { chFullTitle(it) } ?: "-"}"
                } else {
                    "当前书：${state.currentBookName} · ${state.chapters.size} 章剧本"
                },
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    if (selLines.isNotEmpty()) {
                        TopBarNavigationButton(
                            onClick = { selLines = emptySet() },
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.cancel_select),
                        )
                    } else {
                        TopBarNavigationButton(onClick = onBack)
                    }
                },
                actions = {
                    CinemaActions(embedded, hostTab, onSearch = {
                        searchMode = !searchMode
                        if (!searchMode) query = ""
                    }, onRerun = { showReanalysis = true })
                },
                bottomContent = {
                    AnimatedVisibility(
                        modifier = Modifier.adaptiveHorizontalPadding(),
                        visible = searchMode && hostTab == 1,
                        enter = fadeIn(tween(180)) + expandVertically(tween(180)),
                        exit = fadeOut(tween(180)) + shrinkVertically(tween(180)),
                    ) {
                        SearchBar(
                            query = query,
                            onQueryChange = { query = it },
                            placeholder = "搜索本章剧本内容 / 标签",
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
                    bottom = padding.calculateBottomPadding() + 140.dp,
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
                                        Icon(Icons.Default.ArrowDropDown, contentDescription = "切换书籍")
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
                                    RoundDropdownMenuItem(
                                        text = "删除书籍",
                                        onClick = {
                                            dismiss()
                                            showDeleteBookSheet = true
                                        },
                                    )
                                }
                            }
                            Box(modifier = Modifier.weight(1f)) {
                                GlassCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    cornerRadius = 12.dp,
                                    containerColor = LegadoTheme.colorScheme.surfaceContainer,
                                    onClick = { showChapterMenu = true },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            AppText(
                                                text = state.selectedChapter?.let { chFullTitle(it) } ?: "未选择",
                                                style = LegadoTheme.typography.titleSmall,
                                                maxLines = 1,
                                            )
                                            AppText(
                                                text = "章节",
                                                style = LegadoTheme.typography.bodySmall,
                                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Icon(Icons.Default.ArrowDropDown, contentDescription = "章节列表")
                                    }
                                }
                                RoundDropdownMenu(
                                    expanded = showChapterMenu,
                                    onDismissRequest = { showChapterMenu = false },
                                ) { dismiss ->
                                    state.chapters.sorted().forEach { ch ->
                                        RoundDropdownMenuItem(
                                            text = chFullTitle(ch),
                                            onClick = {
                                                dismiss()
                                                vm.selectChapter(ch)
                                            },
                                            trailingIcon = if (ch == state.selectedChapter) {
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
                                    RoundDropdownMenuItem(
                                        text = "管理章节（删除 / 回滚）",
                                        onClick = {
                                            dismiss()
                                            showChapterSheet = true
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
                if (state.failure.isNotBlank() || state.loading && state.lines.isEmpty()) {
                    item(key = "load-result") { TinyClickableSettingItem(title = state.failure.ifBlank { "正在读取章节…" },
                        description = if (state.loading) "" else "点击重新读取", onClick = { if (!state.loading) vm.load() }) }
                } else if (state.selectionLost) {
                    item(key = "lost") { AppText(stringResource(R.string.script_lost)) }
                } else if (state.chapters.isEmpty()) {
                    item(key = "empty") {
                        TinyClickableSettingItem(
                            title = if (state.roots.isEmpty()) "暂无剧本" else "仅有人物名册，尚未生成剧本",
                            description = "朗读分析产出后自动出现（当前书：${state.currentBookName}）",
                            onClick = {},
                        )
                    }
                } else if (state.selectedChapter == null) {
                    item(key = "noselect") {
                        TinyClickableSettingItem(
                            title = "请选择章节",
                            description = "点上方章节卡选择要查看/修改的剧本",
                            onClick = { showChapterSheet = true },
                        )
                    }
                } else if (state.lines.isEmpty()) {
                    item(key = "blank") { AppText(stringResource(R.string.script_blank)) }
                } else if (hostTab == 2) {
                    item(key = "visual_$hostTab") {
                        AudioVisualRoute(state.currentBookKey, state.currentBookUrl, state.currentSourceKey,
                            state.selectedChapter, plan)
                    }
                } else {
                    if (shown.isEmpty()) item { AppText("没有匹配的台词") }
                    items(shown, key = { "ln_${it.segmentId}" }) { row ->
                        val displayedSpeaker = pending[row.absIndex] ?: row.speaker
                        val selActive = selLines.isNotEmpty()
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                        ) {
                            if (row.shotBadge.isNotEmpty()) {
                                AppText(row.shotBadge, style = LegadoTheme.typography.labelSmallEmphasized,
                                    color = LegadoTheme.colorScheme.tertiary, modifier = Modifier.padding(6.dp))
                            }
                            // 卡片上方独立一行小字：旁白 / 人物名（+情绪异色）
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AnimatedVisibility(
                                    visible = selActive,
                                    enter = fadeIn() + expandHorizontally(),
                                    exit = fadeOut() + shrinkHorizontally(),
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        AppCheckbox(
                                            checked = row.absIndex in selLines,
                                            onCheckedChange = null,
                                            includeStateSemantics = false,
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                    }
                                }
                                AppText(
                                    text = displayedSpeaker.ifBlank { "旁白" },
                                    style = if (displayedSpeaker.isBlank()) {
                                        LegadoTheme.typography.labelSmall
                                    } else {
                                        LegadoTheme.typography.labelSmallEmphasized
                                    },
                                    color = if (displayedSpeaker.isBlank()) {
                                        LegadoTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        LegadoTheme.colorScheme.primary
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.clickable(
                                        enabled = row.speaker.isNotEmpty(),
                                    ) {
                                        tagSearch = ""
                                        tagPanelFor = listOf(row.absIndex)
                                    },
                                )
                                if (row.emotion.isNotBlank()) {
                                    Spacer(modifier = Modifier.width(6.dp))
                                    AppText(
                                        text = row.emotion,
                                        style = LegadoTheme.typography.labelSmall,
                                        color = LegadoTheme.colorScheme.tertiary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (row.audio.isNotBlank()) {
                                    Spacer(modifier = Modifier.width(6.dp))
                                    ScriptAudioLabel(row.audio, Modifier.weight(1f))
                                }
                            }
                            GlassCard(
                                modifier = Modifier.fillMaxWidth(),
                                cornerRadius = 10.dp,
                                containerColor = if (row.absIndex in selLines) {
                                    LegadoTheme.colorScheme.secondaryContainer
                                } else {
                                    LegadoTheme.colorScheme.surfaceContainer
                                },
                                onClick = {
                                    if (row.speaker.isNotEmpty()) {
                                        selLines = if (row.absIndex in selLines) {
                                            selLines - row.absIndex
                                        } else {
                                            selLines + row.absIndex
                                        }
                                    }
                                },
                                onLongClick = null,
                            ) {
                                AppText(
                                    // B10.6：旁白/对话统一从卡片边界起始——显示层裁剪行首空白（全角空格等）
                                    text = row.text.trimStart { it.isWhitespace() || it == '\u3000' },
                                    style = LegadoTheme.typography.bodySmall,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }
                    }
                }
            }

            // 底部操作条
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AnimatedVisibility(
                    visible = hostTab == 1 && (selLines.isNotEmpty() || pending.isNotEmpty()),
                    enter = slideInVertically { it } + fadeIn(),
                    exit = slideOutVertically { it } + fadeOut(),
                ) {
                    SelectionBottomBar(
                        onSelectAll = { selLines = shown.map { it.absIndex }.toSet() },
                        onSelectInvert = {
                            val all = shown.map { it.absIndex }.toSet()
                            selLines = all - selLines
                        },
                        primaryAction = ActionItem("换角色", Icons.Default.Edit) {
                            if (selLines.isNotEmpty()) {
                                tagSearch = ""
                                tagPanelFor = selLines.toList()
                            }
                        },
                        directSecondaryActions = listOf(
                            ActionItem("复制", Icons.Default.ContentCopy) {
                                // 多选复制：文本格式对齐剧本页显示（旁白/人物+情绪+声效一行，台词一行）
                                val picked = shown
                                    .filter { it.absIndex in selLines }
                                    .sortedBy { it.absIndex }
                                if (picked.isNotEmpty()) {
                                    val text = picked.joinToString("\n\n") { row ->
                                        val sp = (pending[row.absIndex] ?: row.speaker)
                                            .ifBlank { "旁白" }
                                        buildString {
                                            append(sp)
                                            if (row.emotion.isNotBlank()) append(" ").append(row.emotion)
                                            if (row.audio.isNotBlank()) {
                                                append(" ").append(AudioTagCodec.chipsText(row.audio))
                                            }
                                            append('\n')
                                            append(row.text.trimStart { it.isWhitespace() || it == '\u3000' })
                                        }
                                    }
                                    val cm = context.getSystemService(
                                        android.content.ClipboardManager::class.java
                                    )
                                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("剧本", text))
                                    context.toastOnUi("已复制 ${picked.size} 行")
                                }
                            }
                        ),
                        secondaryActions = buildList {
                            if (pending.isNotEmpty()) {
                                add(
                                    ActionItem("放弃修改", Icons.Default.Close) {
                                        pending.clear()
                                        pendingIds.clear()
                                        selLines = emptySet()
                                    }
                                )
                            }
                        },
                        confirmAction = if (pending.isNotEmpty()) {
                            ActionItem("保存", Icons.Default.Check) { savePending() }
                        } else null,
                    )
                }
            }
            if (selLines.isNotEmpty()) {
                DraggableSelectionHandler(
                    listState = listState,
                    items = shown,
                    selectedIds = selLines.map { "ln_$it" }.toSet(),
                    onSelectionChange = { ids ->
                        selLines = ids.mapNotNull { it.removePrefix("ln_").toIntOrNull() }.toSet()
                    },
                    idProvider = { "ln_${it.absIndex}" },
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(60.dp)
                        .align(Alignment.TopStart),
                )
            }
        }
    }

    // ---------------- 章节列表（点选 / 删除） ----------------
    AppModalBottomSheet(
        animateContentSize = false,
        show = showChapterSheet,
        onDismissRequest = { showChapterSheet = false },
        title = "章节列表",
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            if (state.chapters.isEmpty()) {
                TinyClickableSettingItem(title = "（暂无已落库章节）", onClick = {})
            }
            state.chapters.sorted().forEach { ch ->
                TinyClickableSettingItem(
                    title = chFullTitle(ch),
                    description = if (ch == state.selectedChapter) "当前显示中" else null,
                    trailingContent = {
                        SmallPlainButton(
                            onClick = { deleteChapterTarget = ch },
                            icon = Icons.Default.Delete,
                            contentDescription = "删除章节",
                        )
                    },
                    onClick = {
                        vm.selectChapter(ch)
                        showChapterSheet = false
                    },
                )
            }
        }
    }

    AppAlertDialog(
        show = state.removalMessage != null, onDismissRequest = vm::dismissRemoval,
        title = if (state.removalConfirm) "确认操作范围" else "章节维护",
        text = state.removalMessage.orEmpty(), confirmText = if (state.removalConfirm) "确认" else "知道了",
        onConfirm = vm::confirmRemoval, dismissText = "关闭", onDismiss = vm::dismissRemoval,
    )
    // ---------------- 删除章节 ----------------
    AppModalBottomSheet(
        animateContentSize = false,
        show = deleteChapterTarget != null,
        onDismissRequest = { deleteChapterTarget = null },
        title = "删除${deleteChapterTarget?.let { chLabel(it) } ?: ""}",
    ) {
        val target = deleteChapterTarget
        if (target != null) {
            val eligible = target >= tailMin()
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                TinyClickableSettingItem(
                    title = "轻量删除（本章）",
                    description = "仅删除本来源剧本和独占缓存；保留人物卡与其他来源",
                    onClick = {
                        deleteChapterTarget = null
                        vm.deleteChapters(target, false)
                    },
                )
                if (eligible) {
                    TinyClickableSettingItem(
                        title = "回滚（恢复本章分析之前）",
                        description = "删除${chLabel(target)}起（连续尾章）的剧本、缓存、音频与分析记录/合并账本，并逆向人物出场与合并",
                        onClick = {
                            deleteChapterTarget = null
                            vm.deleteChapters(target, true)
                        },
                    )
                }
            }
        }
    }

    // ---------------- 删除书籍（全套资产清零） ----------------
    AppModalBottomSheet(
        animateContentSize = false,
        show = showDeleteBookSheet,
        onDismissRequest = { showDeleteBookSheet = false },
        title = "删除书籍",
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            val deletable = state.books.distinctBy { it.bookKey }
            if (deletable.isEmpty()) {
                TinyClickableSettingItem(title = "（暂无可删除的书籍）", onClick = {})
            }
            deletable.forEach { b ->
                TinyClickableSettingItem(
                    title = b.name,
                    description = if (b.bookKey == state.currentBookKey) "点按删除（当前书将回退）" else "点按删除该书全部数据",
                    onClick = { pendingDeleteBook = b.bookKey },
                )
            }
        }
    }
    AppAlertDialog(
        show = pendingDeleteBook != null,
        onDismissRequest = { pendingDeleteBook = null },
        title = "删除书籍",
        text = "将删除「${state.books.firstOrNull { it.bookKey == pendingDeleteBook }?.name ?: ""}」的分析数据与音频缓存（不动书架）；此操作不可恢复。",
        confirmText = "删除",
        onConfirm = {
            val b = pendingDeleteBook
            pendingDeleteBook = null
            showDeleteBookSheet = false
            if (b != null) vm.deleteBook(b)
        },
        dismissText = "取消",
        onDismiss = { pendingDeleteBook = null },
    )

    // ---------------- 换角色面板 ----------------
    AppModalBottomSheet(
        animateContentSize = false,
        show = tagPanelFor != null,
        onDismissRequest = { tagPanelFor = null },
        title = "换角色 · ${tagPanelFor?.size ?: 0} 行",
        endAction = {
            MediumTonalButton(
                onClick = {
                    ncName = ""
                    ncRole = "核心"
                    ncGender = "男"
                    ncVoice = ""
                    newCharDialog = true
                },
                icon = Icons.Default.Add,
                contentDescription = "新增人物",
            )
        },
    ) {
        val targets = tagPanelFor
        val ch = state.selectedChapter
        if (targets != null && ch != null) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                SearchBar(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    query = tagSearch,
                    onQueryChange = { tagSearch = it },
                    placeholder = "搜索人物（本章 / 历史）",
                    shape = RoundedCornerShape(12.dp),
                    autoFocus = false,
                )
                TinyClickableSettingItem(
                    title = "旁白",
                    description = "改为旁白发声（只改标记，不动文本）",
                    onClick = { applySpeakerTo(targets, "旁白", null) },
                )
                val thisChapter = state.records.filter {
                    it.id in state.chapterCardIds
                }.filter { tagSearch.isBlank() || it.name.contains(tagSearch, ignoreCase = true) }
                val history = state.records.filter {
                    it !in thisChapter && it.roletype in listOf("核心", "特殊")
                }.filter { tagSearch.isBlank() || it.name.contains(tagSearch, ignoreCase = true) }
                if (thisChapter.isNotEmpty()) {
                    AppText(
                        text = "— 本章人物 —",
                        style = LegadoTheme.typography.labelSmall,
                        color = LegadoTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                    thisChapter.forEach { r ->
                        TinyClickableSettingItem(
                            title = r.name,
                            description = "${r.roletype} · ${r.gender} · ${r.age}",
                            onClick = { applySpeakerTo(targets, r.name, r.id) },
                        )
                    }
                }
                if (history.isNotEmpty()) {
                    AppText(
                        text = "— 历史（核心/特殊） —",
                        style = LegadoTheme.typography.labelSmall,
                        color = LegadoTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                    history.forEach { r ->
                        TinyClickableSettingItem(
                            title = r.name,
                            description = "${r.roletype} · ${r.gender} · ${r.age}",
                            onClick = { applySpeakerTo(targets, r.name, r.id) },
                        )
                    }
                }
            }
        }
    }

    VoiceTagPickerSheet(
        show = bmPicker != null,
        request = bmPicker,
        repo = vm.pickerRepo,
        onDismiss = { bmPicker = null },
    )

    // ---------------- 新增人物 ----------------
    AppModalBottomSheet(
        animateContentSize = false,
        show = newCharDialog,
        onDismissRequest = { newCharDialog = false },
        title = "新增人物",
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
            ) {
                AppTextField(
                    value = ncName,
                    onValueChange = { ncName = it },
                    label = "主名",
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
            }
            SmallChoiceRow(
                label = "类型",
                options = listOf("核心", "特殊", "路人"),
                selected = ncRole,
                onSelect = { ncRole = it },
            )
            SmallChoiceRow(
                label = "性别",
                options = listOf("男", "女"),
                selected = ncGender,
                onSelect = { ncGender = it },
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppText(
                    text = "声线",
                    style = LegadoTheme.typography.labelSmall,
                    modifier = Modifier.width(52.dp),
                )
                BmVoiceChip(ncVoice) {
                    val age = when {
                        ncRole == "特殊" -> "系统"
                        ncGender == "女" -> "女青年"
                        else -> "男青年"
                    }
                    bmPicker = VoiceTagPickRequest(ncRole, ncGender, age, "选择声线") {
                        ncVoice = it
                    }
                }
            }
            TinyClickableSettingItem(
                title = "创建并标记",
                onClick = {
                    val ch = state.selectedChapter
                    val nm = ncName.trim()
                    if (ch == null || nm.isEmpty()) {
                        context.toastOnUi("主名不能为空")
                        return@TinyClickableSettingItem
                    }
                    val finalName = io.legado.app.domain.gateway.RoleWords.clean(nm)
                    val targets = (tagPanelFor ?: emptyList()).toList()
                    newCharDialog = false
                    vm.createCharacter(finalName, ncRole, ncGender, ncVoice, ch) { id, createdName ->
                        applySpeakerTo(targets, createdName, id)
                    }
                },
            )
        }
    }
}

// ---------------- 组件 ----------------

@Composable
private fun SmallChoiceRow(
    label: String,
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppText(
            text = label,
            style = LegadoTheme.typography.labelSmall,
            modifier = Modifier.width(52.dp),
        )
        options.forEach { opt ->
            SmallChoiceTag(
                text = opt,
                selected = opt == selected,
                onClick = { onSelect(opt) },
            )
            Spacer(modifier = Modifier.width(6.dp))
        }
    }
}

@Composable
private fun BmVoiceChip(voice: String, onClick: () -> Unit) {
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
private fun SmallChoiceTag(text: String, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) {
        LegadoTheme.colorScheme.primary
    } else {
        LegadoTheme.colorScheme.surfaceVariant
    }
    val fg = if (selected) {
        LegadoTheme.colorScheme.onPrimary
    } else {
        LegadoTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        AppText(
            text = text,
            style = LegadoTheme.typography.labelSmall,
            color = fg,
        )
    }
}
@Composable
internal fun CinemaActions(embedded: Boolean, tab: Int, onSearch: () -> Unit, onRerun: () -> Unit) {
    if (tab == 1) TopBarActionButton(onClick = onSearch, imageVector = Icons.Default.Search, contentDescription = "搜索")
    if (!embedded && tab in 1..2) TopBarActionButton(onClick = onRerun,
        imageVector = Icons.Default.FindReplace, contentDescription = "重析")
}

@Composable
internal fun ChapterRerunSheet(visual: Boolean, chapters: List<Int>, current: Int?, label: (Int) -> String,
    dismiss: () -> Unit, snapshot: BookManageUiState? = null, execute: ((ChapterRerun) -> Unit)? = null,
    submit: (Set<Int>, Boolean) -> Unit) {
    val frozen = remember(snapshot?.currentBookKey,snapshot?.currentSourceKey) { snapshot }
    var rebuild by remember { mutableStateOf(false) }
    var extend by remember { mutableStateOf(false) }
    val ordered = remember(chapters,rebuild,frozen) {
        (if (rebuild && frozen != null) frozen.roots.map { it.chapterIndex } else chapters).distinct().sorted()
    }
    var selected by remember(current) { mutableStateOf(setOfNotNull(current?.takeIf { it in ordered })) }
    val preview = remember(selected,rebuild,extend,frozen) { frozen?.let {
        runCatching { ChapterRerun.preview(it.currentBookUrl,it.currentBookKey,it.currentSourceKey,it.roots,selected,rebuild,extend) }.getOrNull()
    } }
    var detail by remember { mutableStateOf("") }
    AppModalBottomSheet(show = true, onDismissRequest = dismiss, modifier = Modifier.testTag("chapter-rerun"),
        title = if (visual) "自选章节更新视听规划" else "自选章节重析") {
        if (!visual) {
            listOf("仅重做剧本", "重做人物卡与剧本（完整流程）").forEachIndexed { index, title ->
                Row(Modifier.fillMaxWidth().clickable {
                    rebuild = index == 1
                    if (!rebuild) { extend = false; selected = selected.intersect(chapters.toSet()) }
                }.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.RadioButton(selected = (index == 1) == rebuild, onClick = null)
                    AppText(title, Modifier.padding(start = 10.dp))
                }
            }
        }
        if (rebuild && !visual) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { extend = !extend },verticalAlignment = Alignment.CenterVertically) {
                AppCheckbox(extend,onCheckedChange = null)
                AppText(stringResource(io.legado.app.R.string.rerun_more))
            }
        }
        if (preview != null) AppText(stringResource(io.legado.app.R.string.rerun_cost, preview.added.size,
            preview.added.size - preview.addedScripts, preview.addedScripts))
        val all = ordered.isNotEmpty() && selected.size == ordered.size
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            AppText("已选 ${selected.size} / ${ordered.size} 章", Modifier.weight(1f))
            androidx.compose.material3.TextButton(enabled = ordered.isNotEmpty(),
                onClick = { selected = if (all) emptySet() else ordered.toSet() }) { AppText(if (all) "取消全选" else "全选") }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 360.dp)) {
            items(ordered, key = { it }) { chapter ->
                val checked = chapter in selected
                Row(Modifier.fillMaxWidth().testTag("rerun-$chapter").clickable {
                    selected = if (checked) selected - chapter else selected + chapter
                }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppCheckbox(checked, onCheckedChange = null)
                    AppText(label(chapter), Modifier.weight(1f).padding(start = 10.dp), maxLines = 2)
                    val root = frozen?.roots?.firstOrNull { it.chapterIndex == chapter }
                    if (root != null && root.analysisId == null) AppText("仅卡")
                    if (root != null && root.reviewReasons != "[]") androidx.compose.material3.TextButton(onClick = {
                        detail = runCatching {
                            val rows = org.json.JSONArray(root.reviewReasons)
                            (0 until rows.length()).joinToString("\n") { n ->
                                val why = rows.getJSONObject(n)
                                val person = frozen.records.firstOrNull { it.id == why.optString("id") }?.name.orEmpty()
                                "${label(why.getInt("chapter"))} · $person · ${why.getString("kind")}"
                            }
                        }.getOrDefault("依赖记录读取失败")
                    }) { AppText("待复核") }
                }
            }
        }
        AppAlertDialog(show = detail.isNotEmpty(), onDismissRequest = { detail = "" }, title = "待复核 · 仍可播放",
            text = detail, confirmText = "知道了", onConfirm = { detail = "" }, dismissText = "", onDismiss = { detail = "" })
        androidx.compose.material3.FilledTonalButton(modifier = Modifier.fillMaxWidth(),
            enabled = selected.isNotEmpty() && (snapshot == null || preview != null && !snapshot.running),
            onClick = { if (execute != null && preview != null) execute(preview) else submit(selected.toSortedSet(), rebuild) }) {
            AppText(if (visual) "更新视听规划" else "确认重析")
        }
    }
}

/** Preserve chip spelling and clipboard text. Only the spoken explanation expands @ms. */
@Composable
internal fun ScriptAudioLabel(raw: String, modifier: Modifier = Modifier) {
    val label = AudioTagCodec.chipsText(raw)
    val spoken = AudioTagCodec.parse(raw).filter { it.type == AudioTagCodec.TYPE_SFX }.joinToString("；") { tag ->
        val delay = tag.value.substringAfterLast('@', "").toLongOrNull()
        val timing = when (delay) {
            null -> "未指定固定延迟"
            0L -> "从句首播放"
            else -> "从句首延迟 $delay 毫秒播放"
        }
        "${tag.name}，$timing"
    }
    AppText(text = label, style = LegadoTheme.typography.labelSmall,
        color = LegadoTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
        modifier = modifier.semantics { if (spoken.isNotEmpty()) contentDescription = "$label。$spoken" })
}
