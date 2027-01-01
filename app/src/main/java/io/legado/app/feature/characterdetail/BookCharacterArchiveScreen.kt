package io.legado.app.feature.characterdetail

import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.legado.app.ui.theme.LegadoTheme
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import io.legado.app.data.repository.CardArchiveRow
import io.legado.app.data.repository.CharacterCardRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.domain.model.readaloud.archive.ArchiveFilter
import io.legado.app.domain.model.readaloud.archive.ArchiveFilterState
import io.legado.app.domain.model.readaloud.archive.ArchiveFilterStore
import io.legado.app.domain.model.readaloud.archive.ArchiveRoster
import io.legado.app.domain.model.readaloud.archive.ArchiveScope
import io.legado.app.ui.theme.adaptiveHorizontalPadding
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel

@androidx.compose.runtime.Stable
data class BookCharacterArchiveUiState(
    val rows: ImmutableList<CardArchiveRow> = persistentListOf(),
    val roster: ArchiveRoster? = null,
    val chapters: ImmutableMap<Int, String> = persistentMapOf(),
    val filter: ArchiveFilterState = ArchiveFilterState(),
    val loading: Boolean = true,
    val error: String = "",
)

sealed interface BookCharacterArchiveIntent {
    data class Load(val bookKey: String) : BookCharacterArchiveIntent
}

class BookCharacterArchiveViewModel(
    private val cards: CharacterCardRepository,
    private val visual: io.legado.app.data.repository.RaVisualRepository,
    private val catalog: ReadAloudCatalogRepository,
    private val filters: ArchiveFilterStore,
) : ViewModel() {
    private val _state = MutableStateFlow(BookCharacterArchiveUiState())
    val state = _state.asStateFlow()

    private var request = 0L
    private var loading: kotlinx.coroutines.Job? = null
    fun onIntent(intent: BookCharacterArchiveIntent) {
        val token = ++request
        loading?.cancel()
        when (intent) {
            is BookCharacterArchiveIntent.Load -> loading = viewModelScope.launch {
                _state.value = _state.value.takeIf { it.roster?.scope?.bookKey == intent.bookKey }?.copy(loading=true,error="") ?: BookCharacterArchiveUiState()
                try {
                    val sources = catalog.cinemaSources()
                    val summary = requireNotNull(catalog.selectedCinemaBook(sources, intent.bookKey)) { "请在影视中心重新选择书籍和来源" }
                    val roster = cards.archiveRoster(intent.bookKey, summary.sourceKey)
                    val labels = visual.archiveLabels(summary.bookUrl)
                    val rows = cards.archiveRows(intent.bookKey)
                    val gallery = visual.archiveCovers(intent.bookKey)
                    if (request != token) return@launch
                    _state.value = BookCharacterArchiveUiState(
                        rows.map { it.copy(portraitPath = gallery[it.internalId].orEmpty().ifBlank { it.portraitPath }) }
                            .toImmutableList(),
                        roster = roster,
                        chapters = labels.toImmutableMap(),
                        filter = filters.get(roster.scope),
                        loading = false,
                    )
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    if (request == token) _state.value = _state.value.copy(loading = false, error = error.localizedMessage ?: "读取失败")
                }
            }
        }
    }

    /** 只有确认才进这里；两个页面共用同一作用域的已提交条件。 */
    fun commit(scope: ArchiveScope, value: ArchiveFilterState) {
        if (scope != _state.value.roster?.scope) return
        filters.put(scope, value)
        _state.value = _state.value.copy(filter = value)
    }
}

@Composable
fun BookCharacterArchiveRouteScreen(
    bookKey: String,
    onBackClick: () -> Unit,
    onOpenCharacter: (String) -> Unit,
) {
    val vm: BookCharacterArchiveViewModel = koinViewModel(key = "book-archive/$bookKey")
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(bookKey) { vm.onIntent(BookCharacterArchiveIntent.Load(bookKey)) }
    BookCharacterArchiveScreen(bookKey,state,onBackClick,onOpenCharacter,
        retry = { vm.onIntent(BookCharacterArchiveIntent.Load(bookKey)) }, commit = vm::commit)
}

@Composable
internal fun BookCharacterArchiveScreen(
    bookKey: String,
    state: BookCharacterArchiveUiState,
    onBackClick: () -> Unit,
    onOpenCharacter: (String) -> Unit,
    retry: () -> Unit,
    commit: (ArchiveScope, ArchiveFilterState) -> Unit,
) {
    val scope = state.roster?.scope?.key ?: bookKey
    var query by rememberSaveable(scope) { mutableStateOf("") }
    var search by rememberSaveable(scope) { mutableStateOf(false) }
    var filtering by rememberSaveable(scope) { mutableStateOf(false) }
    val roster = state.roster
    val chapterLabel: (Int) -> String = { index -> state.chapters[index] ?: "第 ${index + 1} 章" }
    val matched = roster?.let { ArchiveFilter.apply(it, state.filter) }?.toHashSet()
    val matches = state.rows.filter { row ->
        query.isBlank() || listOf(row.displayName, row.officialId, row.roleType, row.gender, row.ageBand,
            row.voiceLabel, row.aliases.joinToString(" "), row.summary).any { it.contains(query, ignoreCase = true) }
    }.mapTo(hashSetOf()) { it.internalId }
    val filtered = state.rows.filter { it.internalId in matches && (matched == null || it.internalId in matched) }
    AppScaffold(
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = "全部人物档案",
                subtitle = "共 ${state.rows.size} 张人物卡",
                navigationIcon = { TopBarNavigationButton(onClick = onBackClick) },
                actions = {
                    TopBarActionButton(
                        onClick = { search = !search; if (!search) query = "" },
                        imageVector = Icons.Default.Search,
                        contentDescription = "搜索",
                    )
                    if (roster != null) ArchiveFilterAction(state.filter, onClick = { filtering = true })
                },
                bottomContent = {
                    AnimatedVisibility(search, Modifier.adaptiveHorizontalPadding(),
                        enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                        SearchBar(query = query, onQueryChange = { query = it }, placeholder = "搜索人物/编号/别名/声线")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).adaptiveHorizontalPadding()) {
            ArchiveAppliedChips(state.filter, chapterLabel, onOpen = { filtering = true },
                onChapter = { ch -> roster?.let { commit(it.scope, state.filter.copy(chapters = state.filter.chapters - ch)) } }, onType = { type ->
                    roster?.let { commit(it.scope, state.filter.withoutType(type)) }
                })
            if (roster != null && ArchiveFilter.chapterLost(roster, state.filter)) {
                AppText("已选章节已不在当前来源名册里，请重新选择章节或看全部。",
                    Modifier.padding(horizontal = 12.dp, vertical = 4.dp), color = LegadoTheme.colorScheme.error)
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("archive-list"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (state.loading) item { AppText("正在读取人物卡…", Modifier.padding(12.dp)) }
                else if (state.error.isNotBlank()) item { AppText("读取失败：${state.error} · 重试", Modifier.clickable(onClick = retry).padding(12.dp)) }
                else if (filtered.isEmpty()) item {
                    val reason = when {
                        state.rows.isEmpty() -> "暂无人物档案"
                        roster != null && filtered.isEmpty() && ArchiveFilter.chapterLost(roster, state.filter) -> "已选章节已移除，没有可显示的人"
                        else -> "没有符合筛选的人物档案"
                    }
                    AppText(reason, Modifier.padding(12.dp))
                }
                items(filtered, key = { it.internalId }) { row ->
                    GlassCard(Modifier.fillMaxWidth().clickable { onOpenCharacter(row.internalId) }) {
                        Row(
                            Modifier.fillMaxWidth().padding(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.Top,
                        ) {
                            Column(Modifier.weight(1f), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth().aspectRatio(1f).testTag("archive-photo").clip(RoundedCornerShape(12.dp)),
                                    shape = RoundedCornerShape(12.dp),
                                    color = LegadoTheme.colorScheme.surfaceContainerHighest,
                                ) {
                                    if (row.portraitPath.isNotBlank()) {
                                        AsyncImage(row.portraitPath, contentDescription = "${row.displayName}大头照", contentScale = ContentScale.Crop)
                                    } else {
                                        Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                                            AppText(row.displayName.take(1).ifBlank { "人" }, style = LegadoTheme.typography.headlineLarge)
                                        }
                                    }
                                }
                                Surface(Modifier.testTag("archive-number"), shape = CircleShape, color = LegadoTheme.colorScheme.secondaryContainer) {
                                    AppText(row.officialId, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = LegadoTheme.typography.labelSmall)
                                }
                            }
                            Column(Modifier.weight(2f).testTag("archive-info"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                AppText(row.displayName, style = LegadoTheme.typography.titleMediumEmphasized)
                                AppText("${row.roleType} · ${row.gender} · ${row.ageBand}", style = LegadoTheme.typography.bodySmall)
                                AppText("声线：${row.voiceLabel.ifBlank { "未配音" }}", style = LegadoTheme.typography.bodySmall)
                                val aliases = row.aliases.filter { it.isNotBlank() && it != row.displayName }.distinct()
                                if (aliases.isNotEmpty()) AppText("别名：${aliases.joinToString("、")}", style = LegadoTheme.typography.bodySmall)
                                if (row.summary.isNotBlank()) {
                                    AppText(row.summary, maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (filtering) roster?.let { active ->
        ArchiveFilterSheet(active, chapterLabel, state.filter, onDismiss = { filtering = false }, visible = matches::contains) {
            commit(active.scope, it)
            filtering = false
        }
    }
}
