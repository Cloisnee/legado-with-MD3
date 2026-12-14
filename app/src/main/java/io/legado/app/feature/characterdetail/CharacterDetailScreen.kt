package io.legado.app.feature.characterdetail

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Checkbox
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil3.compose.AsyncImage
import io.legado.app.data.entities.readaloud.RaCardChangeEntity
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import io.legado.app.data.repository.CardArchiveRow
import io.legado.app.data.repository.CharacterCardRepository
import io.legado.app.data.repository.ChapterCardRepository
import io.legado.app.data.repository.RaPlanARepository
import io.legado.app.data.repository.RaPortraitRepository
import io.legado.app.data.repository.RaVoiceAuditionRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.data.repository.WordLibraryRepository
import io.legado.app.domain.gateway.RaBookIdentityGateway
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.cards.CardAliasProjection
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardFact
import io.legado.app.domain.model.readaloud.cards.CardRef
import io.legado.app.domain.model.readaloud.v4.RaCharacter
import io.legado.app.domain.model.readaloud.v4.RaCharacterStatus
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile
import io.legado.app.help.readaloud.analysis.ChapterTextProvider
import io.legado.app.ui.theme.adaptiveHorizontalPadding
import io.legado.app.ui.ttssrv.VoiceTagPickRequest
import io.legado.app.ui.ttssrv.VoiceTagPickerSheet
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.settingItem.TinyClickableSettingItem
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.ChapterLabels
import io.legado.app.utils.toastOnUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.koin.androidx.compose.koinViewModel

@Stable
internal data class CardSplitTarget(
    val segmentId: String,
    val chapterIndex: Int,
    val text: String,
    val sliceNoStart: Int,
    val sliceNoEnd: Int,
    val paragraphIndex: Int,
    val start: Int,
    val end: Int,
)

@Stable
internal data class CardReferencePreview(
    val ref: CardRef,
    val slices: ImmutableList<RaChapterSliceEntity> = persistentListOf(),
)

@Stable
internal data class CharacterDetailUiState(
    val bookKey: String = "",
    val sourceKey: String = "",
    val bookTitle: String = "",
    val bookUrl: String = "",
    val actor: RaCharacter? = null,
    val document: CardDocument? = null,
    val aliases: ImmutableList<String> = persistentListOf(),
    val lockedFields: ImmutableSet<String> = kotlinx.collections.immutable.persistentSetOf(),
    val linkedCharacters: ImmutableList<RaCharacter> = persistentListOf(),
    val allCards: ImmutableList<CardArchiveRow> = persistentListOf(),
    val voice: RaVoiceProfile? = null,
    val changes: ImmutableList<RaCardChangeEntity> = persistentListOf(),
    val speechChapters: ImmutableList<Int> = persistentListOf(),
    val chapterLabels: Map<Int, String> = emptyMap(),
    val splitTargets: ImmutableList<CardSplitTarget> = persistentListOf(),
    val preview: CardReferencePreview? = null,
    val portraitPath: String = "",
    val loading: Boolean = true,
    val busy: Boolean = false,
)

internal sealed interface ArchiveIntent {
    data class Load(val bookKey: String, val id: String) : ArchiveIntent
    data class EditBase(val key: String, val value: String, val locked: Boolean) : ArchiveIntent
    data class AddAlias(val alias: String) : ArchiveIntent
    data class RemoveAlias(val alias: String) : ArchiveIntent
    data class ChooseVoice(val tag: String, val locked: Boolean) : ArchiveIntent
    data object ToggleVoiceLock : ArchiveIntent
    data class Audition(val tag: String) : ArchiveIntent
    data class SetPortrait(val uri: Uri) : ArchiveIntent
    data object ClearPortrait : ArchiveIntent
    data class AddWord(val word: String, val special: Boolean) : ArchiveIntent
    data class MergeInto(val targetId: String) : ArchiveIntent
    data object UndoMerge : ArchiveIntent
    data class Split(val name: String, val segmentIds: Set<String>) : ArchiveIntent
    data class OpenReference(val ref: CardRef) : ArchiveIntent
    data object CloseReference : ArchiveIntent
}

class CharacterDetailViewModel(
    private val characters: RaCharacterGateway,
    private val builds: RaBuildGateway,
    private val catalog: ReadAloudCatalogRepository,
    private val identities: RaBookIdentityGateway,
    private val planA: RaPlanARepository,
    private val chapterCards: ChapterCardRepository,
    private val cards: CharacterCardRepository,
    private val texts: ChapterTextProvider,
    internal val voicePool: ReadAloudVoicePoolRepository,
    private val portraits: RaPortraitRepository,
    private val auditions: RaVoiceAuditionRepository,
    private val words: WordLibraryRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(CharacterDetailUiState())
    internal val state = _state.asStateFlow()
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 16)
    internal val notices = _notices.asSharedFlow()

    internal fun onIntent(intent: ArchiveIntent) {
        when (intent) {
            is ArchiveIntent.Load -> load(intent.bookKey, intent.id)
            is ArchiveIntent.EditBase -> editBase(intent)
            is ArchiveIntent.AddAlias -> addAlias(intent.alias)
            is ArchiveIntent.RemoveAlias -> removeAlias(intent.alias)
            is ArchiveIntent.ChooseVoice -> chooseVoice(intent)
            ArchiveIntent.ToggleVoiceLock -> toggleVoiceLock()
            is ArchiveIntent.Audition -> audition(intent.tag)
            is ArchiveIntent.SetPortrait -> setPortrait(intent.uri)
            ArchiveIntent.ClearPortrait -> clearPortrait()
            is ArchiveIntent.AddWord -> addWord(intent)
            is ArchiveIntent.MergeInto -> mergeInto(intent.targetId)
            ArchiveIntent.UndoMerge -> undoMerge()
            is ArchiveIntent.Split -> split(intent)
            is ArchiveIntent.OpenReference -> openReference(intent.ref)
            ArchiveIntent.CloseReference -> _state.value = _state.value.copy(preview = null)
        }
    }

    private fun load(bookKey: String, id: String) {
        viewModelScope.launch {
            _state.value = CharacterDetailUiState(bookKey = bookKey, loading = true)
            val actor = characters.character(id)
            if (actor == null) {
                _state.value = CharacterDetailUiState(bookKey = bookKey, loading = false)
                return@launch
            }
            val document = characters.document(id)
            val identitiesForBook = identities.identitiesOf(bookKey)
            val book = catalog.booksWithData().firstOrNull { it.bookKey == bookKey }
            val activeIdentity = identitiesForBook.firstOrNull { it.bookUrl == book?.bookUrl }
                ?: identitiesForBook.firstOrNull()
            val sourceKey = activeIdentity?.sourceKey.orEmpty()
            val labels = catalog.chapterShortLabelsByBookKey(bookKey)
            val chapterRows = chapterCards.chapterCardsOfBook(bookKey).filter { row ->
                row.sourceKey == sourceKey && parseIds(row.cardIdsJson).contains(id)
            }
            val splitTargets = buildList {
                chapterRows.forEach { row ->
                    val build = builds.getBuild(bookKey, row.sourceKey, row.chapterIndex) ?: return@forEach
                    if (build.state.name != "SCRIPT_READY" && build.state.storageValue != "SCRIPT_READY") return@forEach
                    builds.segments(build.analysisId ?: return@forEach).filter { it.characterId == id }.forEach { seg ->
                        add(CardSplitTarget(seg.id, row.chapterIndex, seg.text, seg.sliceNoStart, seg.sliceNoEnd, seg.paragraphIndex, seg.start, seg.end))
                    }
                }
            }
            val voice = characters.voiceProfilesOf(id).firstOrNull()
            _state.value = CharacterDetailUiState(
                bookKey = bookKey,
                sourceKey = sourceKey,
                bookTitle = book?.name ?: "已下架书籍",
                bookUrl = book?.bookUrl ?: activeIdentity?.bookUrl.orEmpty(),
                actor = actor,
                document = document,
                aliases = characters.aliasesOf(id).map { it.surface }.let {
                    CardAliasProjection.visible(actor.displayName, it).toImmutableList()
                },
                lockedFields = planA.overrides(bookKey, id)
                    .filter { it.locked && !it.deleted }
                    .map { it.fieldKey }.toImmutableSet(),
                linkedCharacters = characters.linkedCharacters(bookKey, id).toImmutableList(),
                allCards = cards.archiveRows(bookKey).toImmutableList(),
                voice = voice,
                changes = cards.changesOfCard(bookKey, id).toImmutableList(),
                speechChapters = chapterRows.map { it.chapterIndex }.distinct().sorted().toImmutableList(),
                chapterLabels = labels,
                splitTargets = splitTargets.toImmutableList(),
                portraitPath = actor.portraitPath,
                loading = false,
            )
        }
    }

    private fun editBase(intent: ArchiveIntent.EditBase) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            runCatching {
                val key = when (intent.key) {
                    "name" -> "name"
                    "roleType" -> "roleType"
                    "gender" -> "gender"
                    else -> "age"
                }
                val oldValue = when (intent.key) {
                    "name" -> actor.displayName
                    "roleType" -> actor.roleType
                    "gender" -> actor.gender
                    else -> actor.ageBand
                }
                planA.applyUserOverride(
                    state.bookKey, actor.id, key, intent.value, deleted = false, locked = intent.locked,
                    reason = "人物档案手动编辑",
                ) {
                    when (intent.key) {
                        "name" -> characters.updateDisplayName(actor.id, intent.value)
                        "roleType" -> characters.updateAttributes(actor.id, intent.value, actor.gender, actor.ageBand)
                        "gender" -> characters.updateAttributes(actor.id, actor.roleType, intent.value, actor.ageBand)
                        else -> characters.updateAttributes(actor.id, actor.roleType, actor.gender, intent.value)
                    }
                }
                cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "FIELD", "用户修改${intent.key}: $oldValue → ${intent.value}")
            }.onFailure { _notices.emit("保存失败：${it.localizedMessage ?: it.javaClass.simpleName}") }
            load(state.bookKey, actor.id)
        }
    }

    private fun addAlias(raw: String) {
        val state = _state.value
        val actor = state.actor ?: return
        val alias = raw.trim()
        if (alias.isBlank()) return
        viewModelScope.launch {
            runCatching {
                require(CardAliasProjection.normalize(alias) != CardAliasProjection.normalize(actor.displayName)) { "别名不能与主名相同" }
                val updated = state.aliases + alias
                characters.replaceAliases(state.bookKey, actor.id, updated, actor.lastChapter, "user")
                planA.applyUserOverride(state.bookKey, actor.id, "alias:${CardAliasProjection.normalize(alias)}", alias, false, true)
                cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "ALIAS_ADD", "手动添加别名：$alias")
            }.onFailure { _notices.emit("添加别名失败：${it.localizedMessage ?: it.javaClass.simpleName}") }
            load(state.bookKey, actor.id)
        }
    }

    private fun removeAlias(alias: String) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            val updated = state.aliases.filterNot { it == alias }
            characters.replaceAliases(state.bookKey, actor.id, updated, actor.lastChapter, "user")
            planA.applyUserOverride(state.bookKey, actor.id, "alias:${CardAliasProjection.normalize(alias)}", alias, deleted = true, locked = true)
            cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "ALIAS_REMOVE", "手动删除别名：$alias")
            load(state.bookKey, actor.id)
        }
    }

    private suspend fun voiceEntry(tag: String): Pair<String, String> =
        voicePool.loadActivePoolTagEntries()[tag] ?: ("" to "")

    private fun chooseVoice(intent: ArchiveIntent.ChooseVoice) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            runCatching {
                val (entryId, _) = voiceEntry(intent.tag)
                planA.applyUserOverride(state.bookKey, actor.id, "voice", intent.tag, false, intent.locked) {
                    characters.setDefaultVoice(actor.id, intent.tag, entryId)
                    characters.setVoiceProfileLocked(actor.id, intent.locked)
                }
                cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "VOICE", "手动设置声线：${intent.tag}")
            }.onFailure { _notices.emit("设置声线失败：${it.localizedMessage ?: it.javaClass.simpleName}") }
            load(state.bookKey, actor.id)
        }
    }

    private fun toggleVoiceLock() {
        val state = _state.value
        val voice = state.voice ?: return
        val actor = state.actor ?: return
        viewModelScope.launch {
            val locked = !voice.locked
            characters.setVoiceProfileLocked(actor.id, locked)
            planA.setOverride(state.bookKey, actor.id, "voice", voice.voiceTag, false, locked)
            cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "VOICE_LOCK", if (locked) "锁定声线" else "解除声线锁定")
            load(state.bookKey, actor.id)
        }
    }

    private fun audition(tag: String) {
        viewModelScope.launch {
            when (val result = auditions.audition(tag, "你好，这是一段人物档案试听。")) {
                RaVoiceAuditionRepository.Outcome.Playing -> _notices.emit("开始试听：$tag")
                is RaVoiceAuditionRepository.Outcome.Failed -> _notices.emit(result.message)
            }
        }
    }

    private fun setPortrait(uri: Uri) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            runCatching {
                val path = portraits.save(state.bookKey, actor.id, uri)
                characters.setPortraitPath(actor.id, path)
                cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "PORTRAIT", "更新人物寸照")
            }.onFailure { _notices.emit("寸照保存失败：${it.localizedMessage ?: it.javaClass.simpleName}") }
            load(state.bookKey, actor.id)
        }
    }

    private fun clearPortrait() {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            portraits.delete(state.bookKey, actor.id)
            characters.setPortraitPath(actor.id, "")
            cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "PORTRAIT", "清除人物寸照")
            load(state.bookKey, actor.id)
        }
    }

    private fun addWord(intent: ArchiveIntent.AddWord) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            val file = if (intent.special) WordLibraryRepository.SPECIAL_WORDS_FILE else WordLibraryRepository.BARE_WORDS_FILE
            val count = words.append(file, listOf(intent.word))
            _notices.emit(if (count > 0) "已加入${if (intent.special) "特殊" else "裸属"}词库" else "词库已有该词或写入失败")
            cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "WORD_LIBRARY", "加入词库：${intent.word}")
        }
    }

    private fun mergeInto(targetId: String) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            runCatching {
                characters.mergeCharacters(actor.id, targetId, "用户手动合并")
                cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "MERGE", "手动合并到 $targetId")
            }.onFailure { _notices.emit("合并失败：${it.localizedMessage ?: it.javaClass.simpleName}") }
            load(state.bookKey, actor.id)
        }
    }

    private fun undoMerge() {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            characters.unmergeCharacter(actor.id)
            cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "UNMERGE", "撤销人物合并")
            load(state.bookKey, actor.id)
        }
    }

    private fun split(intent: ArchiveIntent.Split) {
        val state = _state.value
        val actor = state.actor ?: return
        val targets = state.splitTargets.filter { it.segmentId in intent.segmentIds }
        if (targets.isEmpty()) {
            viewModelScope.launch { _notices.emit("至少选择一句需要拆出的台词") }
            return
        }
        viewModelScope.launch {
            runCatching {
                val created = characters.ensureCharacter(
                    state.bookKey,
                    intent.name.trim(),
                    actor.roleType,
                    actor.gender,
                    actor.ageBand,
                    targets.minOf { it.chapterIndex },
                    emptyList(),
                )
                targets.groupBy { it.chapterIndex }.forEach { (chapter, chapterTargets) ->
                    builds.assignSegments(
                        bookKey = state.bookKey,
                        chapterIndex = chapter,
                        segmentIds = chapterTargets.map { it.segmentId },
                        characterId = created.id,
                        displayName = created.displayName,
                    )
                    chapterTargets.forEach { target ->
                        builds.saveOverride(
                            bookKey = state.bookKey,
                            chapterIndex = chapter,
                            paragraphIndex = target.paragraphIndex,
                            textHash = io.legado.app.domain.model.readaloud.spanOverrideKey(target.text, target.start, target.end),
                            characterId = created.id,
                            narrator = false,
                        )
                    }
                }
                chapterCards.attachManualCardToChapters(
                    state.bookKey, state.sourceKey, targets.map { it.chapterIndex }.toSet(), created.id,
                )
                cards.recordChange(state.bookKey, actor.id, targets.minOf { it.chapterIndex }, "SPLIT", "手动拆分 ${targets.size} 句为 ${created.displayName}")
                cards.recordChange(state.bookKey, created.id, targets.minOf { it.chapterIndex }, "SPLIT_FROM", "从 ${actor.displayName} 手动拆出")
                val nextVoice = characters.voiceProfilesOf(actor.id).firstOrNull()
                if (nextVoice != null) {
                    characters.setDefaultVoice(created.id, nextVoice.voiceTag, nextVoice.voiceEntryId)
                    characters.setVoiceProfileLocked(created.id, false)
                }
                _notices.emit("已拆出人物：${created.displayName}")
            }.onFailure { _notices.emit("拆分失败：${it.localizedMessage ?: it.javaClass.simpleName}") }
            load(state.bookKey, actor.id)
        }
    }

    private fun openReference(ref: CardRef) {
        viewModelScope.launch {
            val slices = chapterCards.sliceContext(ref)
            _state.value = _state.value.copy(preview = CardReferencePreview(ref, slices.toImmutableList()))
        }
    }

    private fun parseIds(json: String): Set<String> = runCatching {
        val array = JSONArray(json)
        buildSet { for (i in 0 until array.length()) array.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
    }.getOrDefault(emptySet())
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun CharacterDetailRouteScreen(
    bookKey: String,
    characterId: String,
    onBackClick: () -> Unit,
    onOpenChapter: (Int, String, String) -> Unit,
    onOpenCharacter: (String) -> Unit,
) {
    val context = LocalContext.current
    val vm: CharacterDetailViewModel = koinViewModel(key = "$bookKey/$characterId")
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(bookKey, characterId) { vm.onIntent(ArchiveIntent.Load(bookKey, characterId)) }
    LaunchedEffect(vm) { vm.notices.collect { context.toastOnUi(it) } }

    var editField by rememberSaveable { mutableStateOf<String?>(null) }
    var editValue by rememberSaveable { mutableStateOf("") }
    var editLocked by rememberSaveable { mutableStateOf(true) }
    var addAlias by rememberSaveable { mutableStateOf(false) }
    var aliasDraft by rememberSaveable { mutableStateOf("") }
    var portraitDialog by rememberSaveable { mutableStateOf(false) }
    var addWordDialog by rememberSaveable { mutableStateOf(false) }
    var wordDraft by rememberSaveable { mutableStateOf("") }
    var wordSpecial by rememberSaveable { mutableStateOf(false) }
    var mergeDialog by rememberSaveable { mutableStateOf(false) }
    var mergeTarget by rememberSaveable { mutableStateOf("") }
    var splitDialog by rememberSaveable { mutableStateOf(false) }
    var splitName by rememberSaveable { mutableStateOf("") }
    var splitSelection by remember { mutableStateOf<Set<String>>(emptySet()) }
    var voiceRequest by remember { mutableStateOf<VoiceTagPickRequest?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.onIntent(ArchiveIntent.SetPortrait(uri))
    }
    val actor = state.actor
    val document = state.document
    val voice = state.voice
    val voicePool = vm.voicePool

    fun openEdit(key: String, value: String) {
        editField = key
        editValue = value
        editLocked = true
    }

    AppScaffold(
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = actor?.displayName ?: "人物档案",
                subtitle = "《${state.bookTitle.ifBlank { "书籍" }}》 · ${actor?.let { "正式人物" } ?: ""}",
                navigationIcon = { TopBarNavigationButton(onClick = onBackClick) },
                actions = {
                    if (actor != null) {
                        TopBarActionButton(
                            onClick = { editField = "name"; editValue = actor.displayName; editLocked = true },
                            imageVector = Icons.Default.Edit,
                            contentDescription = "编辑人物信息",
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).adaptiveHorizontalPadding(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (actor == null || document == null) {
                item { AppText(if (state.loading) "正在读取人物档案…" else "角色不存在或档案损坏") }
            } else {
                item("base") {
                    GlassCard(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Surface(
                                modifier = Modifier.size(112.dp).clickable { portraitDialog = true },
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                if (state.portraitPath.isNotBlank()) {
                                    AsyncImage(state.portraitPath, contentDescription = "人物寸照", contentScale = ContentScale.Crop)
                                } else {
                                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                        AppText("寸照")
                                        AppText("点击设置", style = io.legado.app.ui.theme.LegadoTheme.typography.bodySmall)
                                    }
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                BaseField("正式编号", actor.id.takeIf { it.startsWith("正式编号_") } ?: state.allCards.firstOrNull { it.internalId == actor.id }?.officialId.orEmpty(), false) {}
                                BaseField("主名", actor.displayName, "name" in state.lockedFields) { openEdit("name", actor.displayName) }
                                BaseField("类型", actor.roleType, "roleType" in state.lockedFields) { openEdit("roleType", actor.roleType) }
                                BaseField("性别", actor.gender, "gender" in state.lockedFields) { openEdit("gender", actor.gender) }
                                BaseField("年龄", actor.ageBand, "age" in state.lockedFields) { openEdit("age", actor.ageBand) }
                            }
                        }
                    }
                }
                item("voice") {
                    GlassCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            AppText("默认声线")
                            AppText(voice?.voiceTag?.ifBlank { "未配音" } ?: "未配音")
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                SmallPlainButton(
                                    onClick = { voiceRequest = VoiceTagPickRequest(actor.roleType, actor.gender, actor.ageBand, "选择人物声线") { tag -> vm.onIntent(ArchiveIntent.ChooseVoice(tag, true)) } },
                                    text = "选择/更换",
                                )
                                if (voice?.voiceTag?.isNotBlank() == true) {
                                    SmallPlainButton(onClick = { vm.onIntent(ArchiveIntent.Audition(voice.voiceTag)) }, text = "试听")
                                    SmallPlainButton(onClick = { vm.onIntent(ArchiveIntent.ToggleVoiceLock) }, text = if (voice.locked) "解除锁定" else "锁定")
                                }
                            }
                        }
                    }
                }
                item("summary") {
                    FactSection("人物综述") {
                        FactLine(document.summary.text.ifBlank { "暂无综述" }, document.summary.refs, state.chapterLabels, vm::onIntent)
                    }
                }
                item("aliases") {
                    FactSection("别名") {
                        if (state.aliases.isEmpty()) AppText("暂无别名")
                        state.aliases.forEach { alias ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                AppText(alias, Modifier.weight(1f))
                                SmallPlainButton(onClick = { vm.onIntent(ArchiveIntent.RemoveAlias(alias)) }, text = "删除")
                            }
                        }
                        SmallPlainButton(onClick = { addAlias = true; aliasDraft = "" }, text = "＋ 添加别名")
                    }
                }
                item("details") {
                    FactSection("七项详细信息") {
                        val labels = listOf(
                            "identity" to "身份", "faction" to "势力", "ability" to "能力",
                            "appearance" to "外貌", "personality" to "性格", "speech" to "说话方式", "behavior" to "行为",
                        )
                        labels.forEach { (key, label) ->
                            val facts = document.details.fields()[key].orEmpty()
                            if (facts.isNotEmpty()) {
                                AppText(label, style = io.legado.app.ui.theme.LegadoTheme.typography.titleSmall)
                                facts.forEach { fact -> FactLine("${fact.value}（${fact.reason}）", fact.refs, state.chapterLabels, vm::onIntent) }
                            }
                        }
                    }
                }
                item("relations") {
                    FactSection("社会关系") {
                        if (document.relations.isEmpty()) AppText("暂无社会关系")
                        document.relations.forEach { relation ->
                            Column {
                                val target = relation.targetId?.let { id -> state.allCards.firstOrNull { it.internalId == id } }
                                AppText("${target?.displayName ?: relation.targetName} · ${relation.relation}",
                                    modifier = if (relation.targetId != null) Modifier.clickable { onOpenCharacter(relation.targetId) } else Modifier)
                                if (relation.reason.isNotBlank()) AppText(relation.reason)
                                RefButtons(relation.refs, state.chapterLabels, vm::onIntent)
                            }
                        }
                    }
                }
                item("events") {
                    FactSection("事件轨迹") {
                        val events = document.events.sortedByDescending { it.chapterIndex }
                        if (events.isEmpty()) AppText("暂无事件记录")
                        events.forEach { event ->
                            AppText("${chapterLabel(event.chapterIndex, state.chapterLabels)} · ${event.text}")
                            RefButtons(event.refs, state.chapterLabels, vm::onIntent)
                        }
                    }
                }
                item("doubts") {
                    FactSection("附属疑点") {
                        if (document.doubts.isEmpty()) AppText("暂无未决疑点")
                        document.doubts.forEach { fact -> FactLine("${fact.value}（${fact.reason}）", fact.refs, state.chapterLabels, vm::onIntent) }
                    }
                }
                item("linked") {
                    FactSection("关联人物") {
                        if (state.linkedCharacters.isEmpty()) AppText("暂无关联人物")
                        state.linkedCharacters.forEach { linked ->
                            val linkedDoc = state.allCards.firstOrNull { it.internalId == linked.id }
                            TinyClickableSettingItem(
                                title = "${linked.displayName} · ${state.allCards.firstOrNull { it.internalId == linked.id }?.officialId.orEmpty()}",
                                description = linkedDoc?.summary.orEmpty(),
                                onClick = { onOpenCharacter(linked.id) },
                            )
                        }
                        SmallPlainButton(onClick = { mergeDialog = true; mergeTarget = "" }, text = "合并到另一人物")
                        if (actor.status == RaCharacterStatus.MERGED) {
                            SmallPlainButton(onClick = { vm.onIntent(ArchiveIntent.UndoMerge) }, text = "撤销本次合并")
                        }
                        SmallPlainButton(onClick = { splitDialog = true; splitSelection = emptySet(); splitName = "" }, text = "手动拆分所选台词")
                        SmallPlainButton(onClick = { addWordDialog = true; wordDraft = "" }, text = "加入裸属/特殊词库")
                    }
                }
                item("changes") {
                    FactSection("变更记录") {
                        state.changes.forEach { change ->
                            AppText("${chapterLabel(change.chapterIndex, state.chapterLabels)} · ${change.op} · ${change.reason}")
                        }
                    }
                }
                item("chapters") {
                    FactSection("出场章节") {
                        if (state.speechChapters.isEmpty()) AppText("暂无已绑定剧本")
                        state.speechChapters.forEach { chapter ->
                            SmallPlainButton(
                                onClick = { onOpenChapter(chapter, state.bookTitle, state.bookUrl) },
                                text = chapterLabel(chapter, state.chapterLabels),
                            )
                        }
                    }
                }
            }
        }
    }

    if (editField != null) {
        val nameState = androidx.compose.foundation.text.input.rememberTextFieldState(initialText = editValue)
        val effectiveValue = if (editField == "name") nameState.text.toString() else editValue
        AppAlertDialog(
            show = true,
            onDismissRequest = { editField = null },
            title = when (editField) { "name" -> "编辑主名"; "roleType" -> "编辑类型"; "gender" -> "编辑性别"; else -> "编辑年龄" },
            content = {
                if (editField in setOf("roleType", "gender", "age")) {
                    val options = when (editField) {
                        "roleType" -> listOf("核心", "路人", "特殊")
                        "gender" -> listOf("男", "女")
                        else -> listOf("幼年", "少年", "青年", "中年", "老年")
                    }
                    options.forEach { option ->
                        Row(Modifier.fillMaxWidth().clickable { editValue = option }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = editValue == option, onClick = { editValue = option })
                            AppText(option)
                        }
                    }
                } else {
                    AppTextField(state = nameState, label = "主名", lineLimits = androidx.compose.foundation.text.input.TextFieldLineLimits.SingleLine)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = editLocked, onCheckedChange = { editLocked = it })
                    AppText("锁定此字段，AI 后续不覆盖")
                }
            },
            confirmText = "保存",
            confirmEnabled = effectiveValue.isNotBlank(),
            onConfirm = { editField?.let { vm.onIntent(ArchiveIntent.EditBase(it, effectiveValue, editLocked)) }; editField = null },
            onDismiss = { editField = null },
        )
    }

    if (addAlias) AppAlertDialog(
        show = true, onDismissRequest = { addAlias = false }, title = "添加别名",
        content = { AppTextField(value = aliasDraft, onValueChange = { aliasDraft = it }, label = "别名", singleLine = true) },
        confirmText = "添加", confirmEnabled = aliasDraft.isNotBlank(),
        onConfirm = { vm.onIntent(ArchiveIntent.AddAlias(aliasDraft)); addAlias = false }, onDismiss = { addAlias = false },
    )

    if (portraitDialog) AppAlertDialog(
        show = true, onDismissRequest = { portraitDialog = false }, title = "人物寸照",
        text = "选择本地图片，或清除当前寸照。",
        confirmText = "选择图片", onConfirm = { portraitDialog = false; picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        dismissText = "清除寸照", onDismiss = { vm.onIntent(ArchiveIntent.ClearPortrait); portraitDialog = false },
    )

    if (addWordDialog) AppAlertDialog(
        show = true, onDismissRequest = { addWordDialog = false }, title = "加入词库",
        content = {
            AppTextField(value = wordDraft, onValueChange = { wordDraft = it }, label = "词条", singleLine = true)
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = !wordSpecial, onClick = { wordSpecial = false }); AppText("裸属词")
                RadioButton(selected = wordSpecial, onClick = { wordSpecial = true }); AppText("特殊词")
            }
        },
        confirmText = "加入", confirmEnabled = wordDraft.isNotBlank(),
        onConfirm = { vm.onIntent(ArchiveIntent.AddWord(wordDraft, wordSpecial)); addWordDialog = false },
        onDismiss = { addWordDialog = false },
    )

    if (mergeDialog && actor != null) AppAlertDialog(
        show = true, onDismissRequest = { mergeDialog = false }, title = "合并人物",
        text = "将当前卡重定向到目标卡，关联关系与声线以目标卡为准。",
        content = {
            state.allCards.filter { it.internalId != actor.id }.forEach { row ->
                Row(Modifier.fillMaxWidth().clickable { mergeTarget = row.internalId }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = mergeTarget == row.internalId, onClick = { mergeTarget = row.internalId })
                    AppText("${row.displayName} · ${row.officialId}")
                }
            }
        },
        confirmText = "合并", confirmEnabled = mergeTarget.isNotBlank(),
        onConfirm = { vm.onIntent(ArchiveIntent.MergeInto(mergeTarget)); mergeDialog = false },
        onDismiss = { mergeDialog = false },
    )

    if (splitDialog && actor != null) AppAlertDialog(
        show = true, onDismissRequest = { splitDialog = false }, title = "手动拆分人物台词",
        text = "选择需要改归属的原始剧本行；新人物卡会保留原文编号和实际台词归属。",
        content = {
            AppTextField(value = splitName, onValueChange = { splitName = it }, label = "新人物主名", singleLine = true)
            if (state.splitTargets.isEmpty()) AppText("当前人物暂无可拆分的已发布台词")
            state.splitTargets.forEach { target ->
                Row(Modifier.fillMaxWidth().clickable {
                    splitSelection = if (target.segmentId in splitSelection) splitSelection - target.segmentId else splitSelection + target.segmentId
                }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = target.segmentId in splitSelection, onCheckedChange = {
                        splitSelection = if (it) splitSelection + target.segmentId else splitSelection - target.segmentId
                    })
                    Column {
                        AppText("${chapterLabel(target.chapterIndex, state.chapterLabels)} · ${target.text}")
                        AppText("切片 ${target.sliceNoStart}–${target.sliceNoEnd}", style = io.legado.app.ui.theme.LegadoTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmText = "拆分并重新归属", confirmEnabled = splitName.isNotBlank() && splitSelection.isNotEmpty(),
        onConfirm = { vm.onIntent(ArchiveIntent.Split(splitName, splitSelection)); splitDialog = false },
        onDismiss = { splitDialog = false },
    )

    state.preview?.let { preview ->
        AppAlertDialog(
            show = true,
            onDismissRequest = { vm.onIntent(ArchiveIntent.CloseReference) },
            title = "${chapterLabel(preview.ref.chapterIndex, state.chapterLabels)} · 切片 ${preview.ref.sliceNo}",
            text = if (preview.slices.isEmpty()) "参考文/推断，无本章切片" else null,
            content = {
                preview.slices.forEach { slice ->
                    AppText("${if (slice.sliceNo == preview.ref.sliceNo) "▶ " else ""}[${slice.sliceNo}] ${slice.text}")
                }
            },
            confirmText = "关闭",
            onConfirm = { vm.onIntent(ArchiveIntent.CloseReference) },
        )
    }

    VoiceTagPickerSheet(
        show = voiceRequest != null,
        request = voiceRequest,
        repo = voicePool,
        onDismiss = { voiceRequest = null },
    )
}

@Composable
private fun BaseField(label: String, value: String, locked: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        AppText("$label：$value", Modifier.weight(1f))
        if (locked) AppText("🔒") else AppText("✎")
    }
}

@Composable
private fun FactSection(title: String, content: @Composable () -> Unit) {
    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            AppText(title, style = io.legado.app.ui.theme.LegadoTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun FactLine(
    text: String,
    refs: List<CardRef>,
    labels: Map<Int, String>,
    onIntent: (ArchiveIntent) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        AppText(text)
        RefButtons(refs, labels, onIntent)
    }
}

@Composable
private fun RefButtons(refs: List<CardRef>, labels: Map<Int, String>, onIntent: (ArchiveIntent) -> Unit) {
    if (refs.isEmpty()) {
        AppText("参考文/推断，无本章切片", style = io.legado.app.ui.theme.LegadoTheme.typography.bodySmall)
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        refs.distinct().forEach { ref ->
            SmallPlainButton(
                onClick = { onIntent(ArchiveIntent.OpenReference(ref)) },
                text = "[${chapterLabel(ref.chapterIndex, labels)}·${ref.sliceNo}]",
            )
        }
    }
}

private fun chapterLabel(index: Int, labels: Map<Int, String>): String =
    labels[index] ?: ChapterLabels.of(null, index)
