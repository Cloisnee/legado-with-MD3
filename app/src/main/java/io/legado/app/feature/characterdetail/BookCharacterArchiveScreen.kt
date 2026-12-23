package io.legado.app.feature.characterdetail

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
import io.legado.app.ui.theme.adaptiveHorizontalPadding
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel

@androidx.compose.runtime.Stable
data class BookCharacterArchiveUiState(
    val rows: ImmutableList<CardArchiveRow> = persistentListOf(),
    val loading: Boolean = true,
    val error: String = "",
)

sealed interface BookCharacterArchiveIntent {
    data class Load(val bookKey: String) : BookCharacterArchiveIntent
}

class BookCharacterArchiveViewModel(
    private val cards: CharacterCardRepository,
    private val visual: io.legado.app.data.repository.RaVisualRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(BookCharacterArchiveUiState())
    val state = _state.asStateFlow()

    fun onIntent(intent: BookCharacterArchiveIntent) {
        when (intent) {
            is BookCharacterArchiveIntent.Load -> viewModelScope.launch {
                _state.value = BookCharacterArchiveUiState(loading = true)
                try {
                    val rows = cards.archiveRows(intent.bookKey)
                    val gallery = runCatching { visual.gallery(intent.bookKey).portraits.associate { it.id to it.path } }
                        .getOrDefault(emptyMap())
                    _state.value = BookCharacterArchiveUiState(
                        rows.map { it.copy(portraitPath = gallery[it.internalId].orEmpty().ifBlank { it.portraitPath }) }
                            .toImmutableList(),
                        loading = false,
                    )
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    _state.value = BookCharacterArchiveUiState(loading = false, error = error.localizedMessage.orEmpty())
                }
            }
        }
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
    var query by rememberSaveable(bookKey) { mutableStateOf("") }
    var search by rememberSaveable(bookKey) { mutableStateOf(false) }
    val filtered = state.rows.filter { row ->
        query.isBlank() || listOf(row.displayName, row.officialId, row.roleType, row.gender, row.ageBand,
            row.voiceLabel, row.aliases.joinToString(" "), row.summary).any { it.contains(query, ignoreCase = true) }
    }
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
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).adaptiveHorizontalPadding()) {
            if (search) SearchBar(
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                query = query,
                onQueryChange = { query = it },
                placeholder = "搜索人物/编号/别名/声线",
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (state.loading) item { AppText("正在读取人物卡…", Modifier.padding(12.dp)) }
                else if (state.error.isNotBlank()) item { AppText("读取失败：${state.error}", Modifier.padding(12.dp)) }
                else if (filtered.isEmpty()) item { AppText(if (state.rows.isEmpty()) "暂无人物档案" else "没有匹配的人物档案", Modifier.padding(12.dp)) }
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
}
