package io.legado.app.feature.audiovisual.gallery

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import io.legado.app.data.repository.typeLabel
import io.legado.app.domain.model.readaloud.archive.ArchiveFilter
import io.legado.app.domain.model.readaloud.archive.ArchiveFilterState
import io.legado.app.feature.characterdetail.ArchiveAppliedChips
import io.legado.app.feature.characterdetail.ArchiveFilterAction
import io.legado.app.feature.characterdetail.ArchiveFilterSheet
import io.legado.app.feature.characterdetail.ChapterPickSheet
import io.legado.app.R
import androidx.compose.ui.res.stringResource
import io.legado.app.feature.audiovisual.*
import kotlinx.collections.immutable.toImmutableList
import io.legado.app.ui.widget.components.*
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.toastOnUi
import org.koin.androidx.compose.koinViewModel

@Composable
internal fun AlbumRoute(book: String, shots: Boolean, back: () -> Unit, open: (String) -> Unit) {
    val vm = koinViewModel<AudioVisualPlanViewModel>()
    val state by vm.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var chapter by rememberSaveable(book) { mutableStateOf<Int?>(null) }
    LaunchedEffect(book, chapter, shots) { vm.onIntent(PlanIntent.Album(book, chapter, shots)) }
    LaunchedEffect(vm) { vm.effects.collect { context.toastOnUi(it) } }
    AlbumScreen(state, shots, back, open, { chapter = it }, vm::onIntent, vm::commitFilter)
}

@Composable
internal fun AlbumScreen(state: AudioVisualUiState, shots: Boolean, back: () -> Unit, open: (String) -> Unit,
    switch: (Int) -> Unit, send: (PlanIntent) -> Unit, commit: (ArchiveFilterState) -> Unit = {}) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var filtering by rememberSaveable(state.roster?.scope?.key, shots) { mutableStateOf(false) }
    BackHandler(expanded) { expanded = false }
    val index = state.key?.index
    val label = index?.let { state.chapters[it] }
    val roster = state.roster.takeUnless { shots }
    val chapterLabel: (Int) -> String = { number -> state.chapters[number] ?: "第 ${number + 1} 章" }
    val allowed = roster?.let { ArchiveFilter.apply(it, state.filter) }?.toHashSet()
    val shown = if (allowed == null) state.portraits else state.portraits.filter { it.id in allowed }.toImmutableList()
    AppScaffold(topBar = {
        GlassMediumFlexibleTopAppBar(title = if (shots) "章节分镜" else "人物立绘",
            subtitle = if (shots && label != null) "${state.bookName} · $label" else state.bookName,
            navigationIcon = { TopBarNavigationButton(onClick = back) },
            actions = { if (shots) FilledTonalButton(onClick = { choosing = true }) { Text("切换章节") }
                else if (roster != null) ArchiveFilterAction(state.filter) { filtering = true } })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (!shots && roster != null) ArchiveAppliedChips(state.filter, chapterLabel, onOpen = { filtering = true },
                onChapter = { commit(state.filter.copy(chapters = state.filter.chapters - it)) }, onType = { commit(state.filter.withoutType(it)) })
            if (!shots && roster != null && ArchiveFilter.chapterLost(roster,state.filter)) {
                Text(androidx.compose.ui.res.stringResource(io.legado.app.R.string.roster_missing),
                    Modifier.fillMaxWidth().clickable { filtering = true }.padding(12.dp))
            } else if (!shots && roster != null && shown.isEmpty() && state.filter.active) {
                Text(androidx.compose.ui.res.stringResource(io.legado.app.R.string.roster_empty),
                    Modifier.fillMaxWidth().clickable { commit(state.filter.cleared()) }.padding(12.dp))
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                key(index, shots, roster?.scope) { AlbumContent(state, shots, open, send, shown) }
                if (shots && state.visualShots.isNotEmpty()) AppFloatingActionButtonMenu(expanded, { expanded = it }, listOf(
                    FabMenuItem(Icons.Default.AutoAwesome, "补齐本章缺图") { send(PlanIntent.FillShots) },
                    FabMenuItem(Icons.Default.Refresh, "重绘本章分镜") { send(PlanIntent.RedrawShots) },
                ), Modifier.align(Alignment.BottomEnd).padding(16.dp).testTag("shot-fab"))
            }
        }
    }
    if (!shots && roster != null && filtering) ArchiveFilterSheet(roster, chapterLabel, state.filter,
        onDismiss = { filtering = false }) {
        commit(it)
        filtering = false
    }
    if (choosing) AppModalBottomSheet(show = true, title = "切换章节", onDismissRequest = { choosing = false }) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
            items(state.chapters.keys.sorted()) { number ->
                Text(state.chapters.getValue(number), Modifier.fillMaxWidth().clickable {
                    choosing = false
                    expanded = false
                    switch(number)
                }.padding(14.dp), color = if (index == number) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

private fun RaVisualAssetEntity.label() = when (kind) {
    "portrait_base", "portrait_appearance" -> "基准大头照"
    else -> emotionBucket
}

private fun statusText(status: String, reason: String) = when (status) {
    "READY" -> "已就绪"
    "GENERATING" -> "生成中"
    "FAILED" -> "失败：${reason.take(60)}"
    else -> "待生成"
}

@Composable
private fun AlbumContent(state: AudioVisualUiState, shots: Boolean, open: (String) -> Unit, send: (PlanIntent) -> Unit,
    people: kotlinx.collections.immutable.ImmutableList<io.legado.app.data.repository.RaVisualRepository.Portrait>) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(selected) {
        if (!shots && state.roster != null) send(PlanIntent.Expand(state.assets.firstOrNull { it.id == selected }?.internalCardId))
    }
    var generating by rememberSaveable { mutableStateOf<String?>(null) }
    var evolve by rememberSaveable { mutableStateOf<String?>(null) }
    var redraw by rememberSaveable { mutableStateOf<String?>(null) }
    var prompt by rememberSaveable { mutableStateOf("") }
    var pickImage by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            pickImage?.let { send(if (shots) PlanIntent.ReplaceShot(it, uri) else PlanIntent.ReplaceAsset(it, uri)) }
        }
        pickImage = null
    }
    fun pick() = picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    val versions = remember(state.assets) { state.assets.filter { it.kind.startsWith("portrait_") }
        .sortedWith(compareBy<RaVisualAssetEntity> { when (it.kind) { "portrait_base" -> 0; "portrait_appearance" -> 1; else -> 2 } }
            .thenBy { it.appearanceVersion }.thenBy { it.emotionBucket }).groupBy { it.internalCardId } }
    LazyColumn(Modifier.fillMaxSize().testTag(if (shots) "shots-list" else "portraits-list"), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 110.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (state.error != null) item { Text(state.error) }
        if (!state.hasImageModels) item { Text("未配置图像合成模型，可在人物档案或大图预览中换图", style = MaterialTheme.typography.bodySmall) }
        items(state.imageTasks) { Text(it) }
        if (!shots) {
            if (people.isEmpty() && state.error == null && !state.filter.active) item {
                Text(if (state.key == null) androidx.compose.ui.res.stringResource(io.legado.app.R.string.roster_loading) else "暂无人物档案")
            }
            items(people, key = { it.id }) { person ->
                val rows = versions[person.id].orEmpty()
                val base = rows.firstOrNull { it.kind == "portrait_base" }
                val hasActiveBase = rows.any { it.kind == "portrait_base" && it.status in setOf("READY", "GENERATING") }
                val groups = rows.groupBy { it.label() }
                GlassCard(Modifier.fillMaxWidth(), cornerRadius = 18.dp) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable(enabled = rows.isNotEmpty()) { selected = (base ?: rows.first()).id }, contentAlignment = Alignment.Center) {
                                if (person.path.isBlank()) Text(person.name.take(1)) else AsyncImage(person.path, person.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            }
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(person.name, style = MaterialTheme.typography.titleSmall)
                                Text(if (rows.isEmpty()) "尚无立绘" else "本角色相册 · 共 ${rows.size} 张", style = MaterialTheme.typography.bodySmall)
                            }
                            if (!hasActiveBase) TextButton(onClick = { generating = person.id }) { Text("生图") }
                            TextButton(onClick = { open(person.id) }) { Text("详情") }
                        }
                        if (rows.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            groups.forEach { (category, history) ->
                                val cover = history.filter { it.status == "READY" && it.filePath.isNotBlank() }
                                    .maxByOrNull { it.appearanceVersion }
                                val row = cover ?: history.maxBy { it.appearanceVersion }
                                Column(Modifier.width(86.dp).clickable { selected = row.id }, horizontalAlignment = Alignment.CenterHorizontally) {
                                    Box(Modifier.size(86.dp).clip(RoundedCornerShape(11.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                                        if (cover != null) {
                                            AsyncImage(cover.filePath, null, Modifier.fillMaxSize().testTag("cover-${cover.id}"), contentScale = ContentScale.Crop)
                                        } else {
                                            Text(statusText(row.status, row.failReason), Modifier.padding(6.dp),
                                                style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                        }
                                        if (history.size > 1) Text("×${history.size}", Modifier.align(Alignment.TopEnd)
                                            .padding(4.dp).background(Color.Black.copy(alpha = .72f), RoundedCornerShape(8.dp))
                                            .padding(horizontal = 6.dp, vertical = 2.dp), color = Color.White, style = MaterialTheme.typography.labelSmall)
                                    }
                                    Text(category, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        } else {
            if (state.visualShots.isEmpty()) item { Text("本章还没有分镜，请先完成视听规划") }
            items(state.visualShots.chunked(2)) { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    pair.forEach { shot ->
                        GlassCard(Modifier.weight(1f).testTag("shot-${shot.shotNo}").clickable { selected = shot.id }, cornerRadius = 13.dp) {
                            Column {
                                Box(Modifier.fillMaxWidth().height(120.dp).background(MaterialTheme.colorScheme.surfaceVariant)) {
                                    if (shot.imagePath.isNotBlank()) AsyncImage(shot.imagePath, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                    else Text(statusText(shot.status, shot.failReason), Modifier.align(Alignment.Center), style = MaterialTheme.typography.bodySmall)
                                    val badge = Modifier.padding(6.dp).background(Color(0xA0000000), RoundedCornerShape(6.dp)).padding(4.dp)
                                    Text("镜${shot.shotNo} · ${shot.typeLabel}", badge, color = Color.White, style = MaterialTheme.typography.labelSmall)
                                    Text(shot.aspect, Modifier.align(Alignment.TopEnd).then(badge), color = Color.White, style = MaterialTheme.typography.labelSmall)
                                }
                                Column(Modifier.padding(9.dp)) {
                                    Text(shot.sceneName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                                    Text("${shot.startLine}–${shot.endLine}行", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
    state.deletion?.let { plan ->
        io.legado.app.ui.widget.components.alert.AppAlertDialog(show=true,title=plan.title,text=plan.summary,
            onDismissRequest={ send(PlanIntent.ConfirmImage(null)) },dismissText="取消",onDismiss={ send(PlanIntent.ConfirmImage(null)) },
            confirmText="确认删除",onConfirm={ send(PlanIntent.ConfirmImage(plan)) })
    }
    selected?.let { id ->
        val person = state.assets.firstOrNull { it.id == id }?.internalCardId
        val name = state.portraits.firstOrNull { it.id == person }?.name ?: "人物立绘"
        val pages = if (shots) state.visualShots.filter { it.chapterIndex == state.key?.index }.map {
            AlbumPage(it.id, it.imagePath, "镜${it.shotNo} · ${it.sceneName} (${it.typeLabel})", it.imagePrompt, it.modelId == "user")
        } else versions[person].orEmpty().map {
            AlbumPage(it.id, it.filePath, "$name · ${it.label()} v${it.appearanceVersion} · ${state.chapters[it.effectiveChapter] ?: io.legado.app.utils.ChapterLabels.of(null,it.effectiveChapter)}",
                it.promptText, it.source == "user", category = it.label(),
                change = if (it.kind == "portrait_appearance") it.changeSummary else "")
        }
        if (pages.any { it.id == id }) VisualLightboxDialog(pages, id, person != null && !shots, { selected = null },
            { evolve = person; prompt = "" }, { redraw = it.id; prompt = it.prompt }, { pickImage = it.id; pick() }, {
                send(if (shots) PlanIntent.DeleteShot(it.id) else PlanIntent.DeleteAsset(it.id))
                selected = null
            })
    }
    if (!shots) generating?.let { person ->
        val title = stringResource(R.string.portrait_pick_target)
        if (state.portraitTargets.isEmpty()) {
            AppModalBottomSheet(show = true, title = title, onDismissRequest = { generating = null }) {
                Text(stringResource(R.string.portrait_no_plan), Modifier.padding(16.dp))
            }
        } else ChapterPickSheet(state.portraitTargets,
            { number -> state.chapters[number] ?: io.legado.app.utils.ChapterLabels.of(null, number) },
            selected = emptySet(), dismiss = { generating = null }, single = true, title = title) { chosen ->
            send(PlanIntent.GeneratePortrait(person, chosen.single()))
            generating = null
        }
    }
    if (evolve != null || redraw != null) AppModalBottomSheet(show = true,
        onDismissRequest = { evolve = null; redraw = null }, title = when { evolve != null -> "演进人物外观"; shots -> "重绘分镜"; else -> "重画人物立绘" }) {
        Column(Modifier.imePadding().verticalScroll(rememberScrollState())) {
            OutlinedTextField(prompt, { prompt = it }, Modifier.fillMaxWidth().heightIn(min = 110.dp), label = { Text("外观变化或提示词") })
            val target = state.key?.index?.takeIf { it in state.portraitTargets } ?: state.portraitTargets.lastOrNull()
            if (evolve != null) Text(if (target == null) stringResource(R.string.portrait_no_plan)
                else state.chapters[target] ?: io.legado.app.utils.ChapterLabels.of(null, target))
            Button(enabled = prompt.isNotBlank() && (evolve == null || target != null), onClick = {
                evolve?.let { send(PlanIntent.Evolve(it, prompt, requireNotNull(target))) }
                redraw?.let { send(if (shots) PlanIntent.RegenerateShot(it, prompt) else PlanIntent.RegenerateAsset(it, prompt)) }
                evolve = null; redraw = null; selected = null
            }) { Text("提交生成") }
        }
    }
}
