package io.legado.app.feature.characterdetail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp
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
) : ViewModel() {
    private val _state = MutableStateFlow(BookCharacterArchiveUiState())
    val state = _state.asStateFlow()

    fun onIntent(intent: BookCharacterArchiveIntent) {
        when (intent) {
            is BookCharacterArchiveIntent.Load -> viewModelScope.launch {
                _state.value = BookCharacterArchiveUiState(loading = true)
                try {
                    _state.value = BookCharacterArchiveUiState(cards.archiveRows(intent.bookKey).toImmutableList(), loading = false)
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
            row.voiceTag, row.aliases.joinToString(" "), row.summary).any { it.contains(query, ignoreCase = true) }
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
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            AppText("${row.displayName} · ${row.officialId}")
                            AppText("${row.roleType} · ${row.gender} · ${row.ageBand} · ${row.voiceTag.ifBlank { "未配音" }}")
                            val aliases = row.aliases.filter { it.isNotBlank() && it != row.displayName }.distinct()
                            if (aliases.isNotEmpty()) AppText("别名：${aliases.joinToString("、")}")
                            if (row.summary.isNotBlank()) AppText(row.summary)
                        }
                    }
                }
            }
        }
    }
}
