package io.legado.app.feature.characterdetail

import io.legado.app.help.readaloud.visual.isNonHuman
import io.legado.app.help.readaloud.visual.subjectPrefix
import io.legado.app.help.readaloud.visual.portraitBody
import io.legado.app.data.repository.BaseEdit
import io.legado.app.ui.widget.components.SheetSaveRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
import io.legado.app.help.readaloud.voice.VoiceDesignService
import io.legado.app.help.readaloud.visual.PortraitVisualService
import io.legado.app.help.readaloud.visual.ImageSynthScheduler

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.em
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
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.PathEffect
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
import io.legado.app.data.repository.RaVisualRepository
import io.legado.app.data.repository.RaVoiceAuditionRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.data.repository.WordLibraryRepository
import io.legado.app.data.repository.RoleEdits
import io.legado.app.data.repository.RolePreview
import io.legado.app.domain.gateway.RoleWords
import kotlinx.coroutines.CancellationException
import io.legado.app.domain.gateway.RaBookIdentityGateway
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.cards.CardAliasProjection
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardRef
import io.legado.app.domain.model.readaloud.v4.RaCharacter
import io.legado.app.domain.model.readaloud.v4.RaCharacterStatus
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile
import io.legado.app.ui.theme.adaptiveHorizontalPadding
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.ttssrv.VoiceTagPickRequest
import io.legado.app.ui.ttssrv.VoiceTagPickerSheet
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.TinyClickableSettingItem
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.ChapterLabels
import io.legado.app.utils.toastOnUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.koin.androidx.compose.koinViewModel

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
    val lockedFields: ImmutableSet<String> = persistentSetOf(),
    val linkedCharacters: ImmutableList<RaCharacter> = persistentListOf(),
    val allCards: ImmutableList<CardArchiveRow> = persistentListOf(),
    val voice: RaVoiceProfile? = null,
    val referenceSeconds: Int? = null,
    val mergedSources: ImmutableList<CharacterCardRepository.MergedSource> = persistentListOf(),
    val changes: ImmutableList<RaCardChangeEntity> = persistentListOf(),
    val speechChapters: ImmutableList<Int> = persistentListOf(),
    val chapterLabels: ImmutableMap<Int, String> = persistentMapOf(),
    val preview: CardReferencePreview? = null,
    val portraitPath: String = "",
    val portraitPreviewPrompt: String = "",
    val portraitPrefix: String = "",
    val revision: Long = 0L,
    val targetChapter: Int? = null,
    val chapterChoices: ImmutableList<Int> = persistentListOf(),
    val deletion: io.legado.app.data.repository.ImageImpact? = null,
    val loading: Boolean = true,
)

internal sealed interface ArchiveIntent {
    data class Load(val bookKey: String, val id: String) : ArchiveIntent
    data class SaveBase(val edit: BaseEdit, val wordType: String?) : ArchiveIntent
    data class EditBase(val key: String, val value: String, val locked: Boolean) : ArchiveIntent
    data class AddAlias(val alias: String) : ArchiveIntent
    data class SaveAlias(val oldAlias: String, val newAlias: String) : ArchiveIntent
    data class RemoveAlias(val alias: String) : ArchiveIntent
    data class ReleaseAlias(val alias: String) : ArchiveIntent
    data object UndoMerge : ArchiveIntent
    data class UndoMergeSource(val id: String) : ArchiveIntent
    data class AddWord(val word: String, val special: Boolean, val alias: Boolean = false) : ArchiveIntent
    data class ApplyRole(val preview: RolePreview, val selected: Set<String>, val redraw: Set<String>) : ArchiveIntent
    data object DismissRole : ArchiveIntent
    data class ChooseVoice(val tag: String) : ArchiveIntent
    data object Audition : ArchiveIntent
    data object Redesign : ArchiveIntent
    data object GenerateBase : ArchiveIntent
    data object GenerateEmotions : ArchiveIntent
    data class SetPortrait(val uri: Uri) : ArchiveIntent
    data object ClearPortrait : ArchiveIntent
    data class ConfirmImage(val plan:io.legado.app.data.repository.ImageImpact?) : ArchiveIntent
    data class ChooseChapter(val index:Int) : ArchiveIntent
    data class OpenReference(val ref: CardRef) : ArchiveIntent
    data object CloseReference : ArchiveIntent
}

class CharacterDetailViewModel(
    private val characters: RaCharacterGateway,
    private val catalog: ReadAloudCatalogRepository,
    private val identities: RaBookIdentityGateway,
    private val planA: RaPlanARepository,
    private val chapterCards: ChapterCardRepository,
    private val cards: CharacterCardRepository,
    internal val voicePool: ReadAloudVoicePoolRepository,
    private val portraits: RaPortraitRepository,
    private val visual: RaVisualRepository,
    private val auditions: RaVoiceAuditionRepository,
    private val words: WordLibraryRepository,
    private val images: PortraitVisualService,
    private val imageTasks: ImageSynthScheduler,
    private val designs: VoiceDesignService,
) : ViewModel() {
    private val edits = RoleEdits(cards,planA,words,voicePool,chapterCards.generationGate)
    private val _preview = MutableStateFlow<RolePreview?>(null)
    internal val preview = _preview.asStateFlow()
    @Volatile private var previewSequence = 0L
    private val _baseSaves = MutableStateFlow(0L)
    internal val baseSaves = _baseSaves.asStateFlow()
    private val _state = MutableStateFlow(CharacterDetailUiState())
    internal val state = _state.asStateFlow()
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 16)
    internal val notices = _notices.asSharedFlow()

    init {
        viewModelScope.launch {
            imageTasks.events.collect { event ->
                val state = _state.value
                val actor = state.actor ?: return@collect
                if (event.bookKey == state.bookKey && "|portrait|" in event.taskKey &&
                    event.state in setOf("READY", "FAILED") && visual.asset(event.taskKey.substringAfterLast('|'))?.internalCardId == actor.id) {
                    if (event.state == "FAILED") _notices.emit(event.message.ifBlank { "画像生成失败" })
                    load(state.bookKey, actor.id)
                }
            }
        }
        viewModelScope.launch {
            designs.scheduler.events.collect { event ->
                val state = _state.value
                if (event.book == state.bookKey && event.id == state.actor?.id) load(event.book, event.id)
            }
        }
    }

    override fun onCleared() { auditions.release() }

    internal fun onIntent(intent: ArchiveIntent) {
        when (intent) {
            is ArchiveIntent.Load -> load(intent.bookKey, intent.id)
            is ArchiveIntent.EditBase -> editBase(intent)
            is ArchiveIntent.SaveBase -> previewRole(intent.wordType ?: intent.edit.values.getValue("roleType"),
                "roleType" in intent.edit.locks, intent.wordType?.let { intent.edit.values.getValue("name") }, edit = intent.edit)
            is ArchiveIntent.AddAlias -> editAlias(null, intent.alias)
            is ArchiveIntent.SaveAlias -> editAlias(intent.oldAlias, intent.newAlias)
            is ArchiveIntent.RemoveAlias -> editAlias(intent.alias, null)
            is ArchiveIntent.ReleaseAlias -> releaseAlias(intent.alias)
            ArchiveIntent.UndoMerge -> undoMerge()
            is ArchiveIntent.UndoMergeSource -> {
                val state = _state.value
                val actor = state.actor ?: return
                if (state.mergedSources.none { it.fromInternalId == intent.id }) return
                viewModelScope.launch {
                    cards.unmerge(state.bookKey, intent.id)
                    load(state.bookKey, actor.id)
                }
            }
            is ArchiveIntent.AddWord -> previewRole(if (intent.special) "特殊" else "路人",false,intent.word,intent.alias)
            is ArchiveIntent.ApplyRole -> applyRole(intent)
            ArchiveIntent.DismissRole -> { previewSequence++; _preview.value = null }
            is ArchiveIntent.ChooseVoice -> chooseVoice(intent.tag)
            ArchiveIntent.Audition, ArchiveIntent.Redesign, ArchiveIntent.GenerateBase, ArchiveIntent.GenerateEmotions -> {
                val state = _state.value
                val id = state.actor?.id ?: return
                val book = state.bookKey
                viewModelScope.launch {
                    val message = when (intent) {
                        ArchiveIntent.Audition -> when (val result = auditions.auditionCard(book, id)) {
                            is RaVoiceAuditionRepository.Outcome.Playing -> "开始试听 · ${result.source}"
                            is RaVoiceAuditionRepository.Outcome.Failed -> result.message
                        }
                        ArchiveIntent.Redesign -> designs.redesign(book, id).fold({ "专属音色已生成" }, { it.message ?: "设计失败，已保留原声线" })
                        ArchiveIntent.GenerateBase -> images.generateBasePortraitNow(book,id,state.targetChapter,state.sourceKey).fold({ "已提交基准大头照" }, { it.message ?: "生图失败" })
                        else -> images.generateEmotionPortraitsNow(book,id,state.targetChapter,state.sourceKey).fold({ if (it == 0) "情绪差分图已齐全" else "已提交 $it 张情绪差分图" }, { it.message ?: "生图失败" })
                    }
                    _notices.emit(message)
                }
            }
            is ArchiveIntent.SetPortrait -> setPortrait(intent.uri)
            ArchiveIntent.ClearPortrait -> clearPortrait(null)
            is ArchiveIntent.ConfirmImage -> {
                val plan=_state.value.deletion ?: return
                _state.value=_state.value.copy(deletion=null)
                if (plan==intent.plan) clearPortrait(plan)
            }
            is ArchiveIntent.ChooseChapter -> if(intent.index in _state.value.chapterChoices) _state.value=_state.value.copy(targetChapter=intent.index)
            is ArchiveIntent.OpenReference -> openReference(intent.ref)
            ArchiveIntent.CloseReference -> _state.value = _state.value.copy(preview = null)
        }
    }

    private var refresh: kotlinx.coroutines.Job? = null

    private fun load(bookKey: String, id: String) {
        refresh?.cancel()
        refresh = viewModelScope.launch {
            // 编辑后刷新同一张卡时，不能清空 actor，否则仍可见的 Sheet 会丢失紧接着发出的操作。
            if (_state.value.actor?.id != id || _state.value.bookKey != bookKey) {
                _state.value = CharacterDetailUiState(bookKey = bookKey, loading = true)
            }
            val actor = characters.character(id)
            if (actor == null) {
                _state.value = CharacterDetailUiState(bookKey = bookKey, loading = false)
                return@launch
            }
            val entity = cards.card(id)
            val document = entity?.let { cards.document(it) }
            val preview = if (entity != null && document != null && document.portraitDesign.isBlank())
                io.legado.app.help.readaloud.visual.portraitAggregatePreview(entity, document) else null
            val identitiesForBook = identities.identitiesOf(bookKey)
            val book = catalog.booksWithData().firstOrNull { it.bookKey == bookKey }
            val activeIdentity = identitiesForBook.firstOrNull { it.bookUrl == book?.bookUrl }
                ?: identitiesForBook.firstOrNull()
            val sourceKey = activeIdentity?.sourceKey.orEmpty()
            val labels = catalog.chapterShortLabelsByBookKey(bookKey)
            val chapterRows = chapterCards.chapterCardsOfBook(bookKey).filter { row ->
                row.sourceKey == sourceKey && parseIds(row.cardIdsJson).contains(id)
            }
            val eligible = visual.portraitChapters(bookKey, sourceKey)
            val voice = characters.voiceProfilesOf(id).firstOrNull()
            val galleryPortrait = runCatching {
                visual.gallery(bookKey).portraits.firstOrNull { it.id == id }?.path.orEmpty()
            }.getOrDefault("")
            _state.value = CharacterDetailUiState(
                bookKey = bookKey,
                sourceKey = sourceKey,
                bookTitle = book?.name ?: "已下架书籍",
                bookUrl = book?.bookUrl ?: activeIdentity?.bookUrl.orEmpty(),
                actor = actor,
                document = document,
                portraitPreviewPrompt = preview?.text.orEmpty(),
                portraitPrefix = if (entity == null) "" else entity.subjectPrefix(isNonHuman(entity, document)),
                revision = entity?.cardRevision ?: 0L,
                aliases = characters.aliasesOf(id).map { it.surface }
                    .let { CardAliasProjection.visible(actor.displayName, it).toImmutableList() },
                lockedFields = planA.overrides(bookKey, id)
                    .filter { it.locked && !it.deleted }
                    .map { it.fieldKey }.toImmutableSet(),
                linkedCharacters = characters.linkedCharacters(bookKey, id).toImmutableList(),
                allCards = cards.archiveRows(bookKey).toImmutableList(),
                voice = voice,
                referenceSeconds = voice?.takeIf { it.voiceMode == "design_local" }?.let {
                    designs.referenceSeconds(bookKey, it.localRefPath)
                },
                mergedSources = cards.mergedSources(bookKey, id).toImmutableList(),
                changes = cards.changesOfCard(bookKey, id).toImmutableList(),
                speechChapters = chapterRows.map { it.chapterIndex }.distinct().sorted().toImmutableList(),
                chapterLabels = labels.toImmutableMap(),
                portraitPath = galleryPortrait,
                targetChapter = _state.value.targetChapter?.takeIf { it in eligible }
                    ?: catalog.bookByKey(bookKey)?.durChapterIndex?.takeIf { it in eligible },
                chapterChoices = eligible.toImmutableList(),
                loading = false,
            )
        }
    }

    private fun editBase(intent: ArchiveIntent.EditBase) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            runCatching {
                val key = intent.key
                val oldValue = when (key) {
                    "voiceDesign" -> state.document?.voiceDesign.orEmpty()
                    "portraitDesign" -> state.document?.portraitDesign.orEmpty()
                    else -> error("未知设计字段：$key")
                }
                val value = if (key == "portraitDesign" && state.portraitPrefix.isNotBlank())
                    portraitBody(intent.value, state.portraitPrefix) else intent.value
                planA.applyUserOverride(
                    state.bookKey, actor.id, key, value, deleted = false, locked = intent.locked,
                    reason = "人物档案手动编辑",
                ) {
                    when (key) {
                        "voiceDesign" -> cards.updateBase(state.bookKey, actor.id, voiceDesign = value)
                        "portraitDesign" -> cards.updateBase(state.bookKey, actor.id, portraitDesign = value)
                    }
                    cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "FIELD", "用户修改$key: $oldValue → $value")
                }
            }.onFailure { _notices.emit("保存失败：${it.localizedMessage ?: it.javaClass.simpleName}") }
            load(state.bookKey, actor.id)
        }
    }

    private fun editAlias(old: String?, replacement: String?) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            try {
                cards.editAlias(state.bookKey, actor.id, old, replacement)
                _notices.emit(when {
                    old == null -> "已添加别名：$replacement"
                    replacement == null -> "已删除别名：$old"
                    else -> "已保存别名修改"
                })
                load(state.bookKey, actor.id)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                _notices.emit("修改别名失败：${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun releaseAlias(alias: String) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            try {
                cards.releaseAliasAsCard(state.bookKey, actor.id, alias)
                _notices.emit("已将「$alias」释放为独立人物卡")
                load(state.bookKey, actor.id)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                _notices.emit("释放失败：${e.localizedMessage ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun undoMerge() {
        val actor = _state.value.actor?.takeIf { it.status == RaCharacterStatus.MERGED } ?: return
        viewModelScope.launch {
            characters.unmergeCharacter(actor.id)
            load(actor.bookKey, actor.id)
        }
    }

    private fun previewRole(type: String, locked: Boolean, word: String? = null, alias: Boolean = false, edit: BaseEdit? = null) {
        val state = _state.value
        val actor = state.actor ?: return
        val request = ++previewSequence
        fun current() = request == previewSequence && _state.value.actor?.id == actor.id &&
            _state.value.bookKey == state.bookKey
        // 不需要用户确认时，预览和提交在同一后台任务完成，不经 UI 消息队列中转。
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val plan = edits.preview(state.bookKey, actor.id, type, locked, word, alias, edit)
                if (!current()) return@launch
                val impact = plan.current
                val direct = edit != null && word == null && "roleType" !in edit.changed &&
                    impact.role == impact.card.roleType && impact.conflict == null &&
                    impact.hidden.isEmpty() && !impact.canRedraw
                if (direct) {
                    edits.apply(plan, setOf(actor.id), emptySet())
                    println("ROLE_SAVE_DIAG committed=${edit?.changed} form=${impact.document.base.bodyForm.value}")
                }
                withContext(Dispatchers.Main.immediate) {
                    if (direct) {
                        if (_state.value.actor?.id == actor.id && _state.value.bookKey == state.bookKey) {
                            _baseSaves.value++
                            load(state.bookKey, actor.id)
                        }
                    } else if (current()) _preview.value = plan
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (edit != null) println("ROLE_SAVE_DIAG failure=${e::class.simpleName}:${e.message}")
                _notices.emit("预览失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun applyRole(intent: ArchiveIntent.ApplyRole) {
        val plan = intent.preview
        if (_preview.value !== plan || _state.value.actor?.id != plan.actor || _state.value.bookKey != plan.book) return
        _preview.value = null
        previewSequence++
        viewModelScope.launch {
            try {
                val added = edits.apply(plan,intent.selected,intent.redraw)
                if (plan.edit != null) _baseSaves.value++
                _notices.emit(if (plan.word == null) "已修改本卡，词库未变" else
                    "${if (added == 0) "已收录" else "新增 $added 词"}，应用 ${intent.selected.size} 张卡")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _notices.emit("操作未确认：${e.message ?: e.javaClass.simpleName}") }
            if (_state.value.actor?.id == plan.actor && _state.value.bookKey == plan.book) load(plan.book,plan.actor)
        }
    }

    private suspend fun voiceEntry(tag: String): Pair<String, String> =
        voicePool.loadActivePoolTagEntries()[tag] ?: ("" to "")

    private fun chooseVoice(tag: String) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            runCatching {
                val (entryId, _) = voiceEntry(tag)
                designs.usePool(state.bookKey, actor.id, tag, entryId)
                _notices.emit("已设置声线：$tag")
            }.onFailure { _notices.emit("设置声线失败：${it.localizedMessage ?: it.javaClass.simpleName}") }
            load(state.bookKey, actor.id)
        }
    }

    private fun setPortrait(uri: Uri) {
        val state = _state.value
        val actor = state.actor ?: return
        viewModelScope.launch {
            runCatching {
                val base = visual.assetsOfBook(state.bookKey).firstOrNull { it.kind == "portrait_base" && it.internalCardId == actor.id }
                if (base != null) {
                    images.replaceAssetFromUri(base.id, uri)
                    val path = visual.displayImagePath(requireNotNull(visual.asset(base.id)).filePath)
                    characters.setPortraitPath(actor.id, path)
                    portraits.delete(state.bookKey, actor.id)
                } else characters.setPortraitPath(actor.id, portraits.save(state.bookKey, actor.id, uri))
                cards.recordChange(state.bookKey, actor.id, actor.lastChapter, "PORTRAIT", "更新人物寸照")
            }.onFailure { _notices.emit("寸照保存失败：${it.localizedMessage ?: it.javaClass.simpleName}") }
            load(state.bookKey, actor.id)
        }
    }

    private fun clearPortrait(plan: io.legado.app.data.repository.ImageImpact?) {
        val state=_state.value
        val actor=state.actor ?: return
        viewModelScope.launch {
            try {
                if (plan==null) {
                    val preview=images.removal.preview(state.bookKey,actor=actor.id)
                    if (_state.value.actor?.id==actor.id) _state.value=_state.value.copy(deletion=preview)
                } else if (plan.actor==actor.id && plan.book==state.bookKey) {
                    _notices.emit(images.removal.confirm(plan))
                    load(state.bookKey,actor.id)
                }
            } catch (e:kotlinx.coroutines.CancellationException) { throw e }
            catch(e:Exception) { _notices.emit(e.message ?: "清理失败") }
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

    val committed by vm.baseSaves.collectAsStateWithLifecycle()
    var baseSheet by rememberSaveable(bookKey, characterId, committed) { mutableStateOf(false) }
    var editField by rememberSaveable(bookKey, characterId) { mutableStateOf<String?>(null) }
    var editValue by rememberSaveable(bookKey, characterId) { mutableStateOf("") }
    var editLocked by rememberSaveable(bookKey, characterId) { mutableStateOf(true) }
    var addAliasSheet by rememberSaveable(bookKey, characterId) { mutableStateOf(false) }
    var aliasDraft by rememberSaveable(bookKey, characterId) { mutableStateOf("") }
    var selectedAlias by rememberSaveable(bookKey, characterId) { mutableStateOf<String?>(null) }
    var aliasEditDraft by rememberSaveable(bookKey, characterId) { mutableStateOf("") }
    var chooseChapter by rememberSaveable(bookKey,characterId) { mutableStateOf(false) }
    var portraitSheet by rememberSaveable(bookKey, characterId) { mutableStateOf(false) }
    var voiceSheet by rememberSaveable(bookKey, characterId) { mutableStateOf(false) }
    var voiceRequest by remember { mutableStateOf<VoiceTagPickRequest?>(null) }
    var evidenceRefs by remember { mutableStateOf<List<CardRef>>(emptyList()) }
    var evidenceSheet by remember { mutableStateOf(false) }
    var selectedEvidence by remember { mutableStateOf<CardRef?>(null) }
    var expandedGroups by rememberSaveable(bookKey, characterId) { mutableStateOf(listOf(0)) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.onIntent(ArchiveIntent.SetPortrait(uri))
    }
    val actor = state.actor
    val document = state.document
    val voice = state.voice
    val dedicated = voice?.voiceMode == "design_local" || voice?.voiceMode == "design_cloud"
    val voicePool = vm.voicePool

    fun openEdit(key: String, value: String) {
        editField = key
        editValue = value
        editLocked = true
    }

    fun openEvidence(refs: List<CardRef>) {
        evidenceRefs = refs.distinct()
        evidenceSheet = evidenceRefs.isNotEmpty()
    }

    AppScaffold(
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = actor?.displayName ?: "人物档案",
                subtitle = "《${state.bookTitle.ifBlank { "书籍" }}》 · ${actor?.let { "正式人物" } ?: ""}",
                navigationIcon = { TopBarNavigationButton(onClick = onBackClick) },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).adaptiveHorizontalPadding().testTag("archive-detail"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (actor == null || document == null) {
                item { AppText(if (state.loading) "正在读取人物档案…" else "角色不存在或档案损坏") }
            } else {
                if (actor.status == RaCharacterStatus.MERGED) {
                    item("merged") {
                        GlassCard(Modifier.fillMaxWidth()) {
                            TinyClickableSettingItem(
                                title = "撤销本次合并", description = "此人物已合并，点击恢复为独立人物。",
                                onClick = { vm.onIntent(ArchiveIntent.UndoMerge) },
                            )
                        }
                    }
                }
                item("base") {
                    GlassCard(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f).fillMaxHeight().padding(vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth().weight(1f).testTag("detail-photo")
                                        .clip(RoundedCornerShape(12.dp)).clickable { portraitSheet = true },
                                    shape = RoundedCornerShape(12.dp),
                                    color = LegadoTheme.colorScheme.surfaceContainerHighest,
                                ) {
                                    if (state.portraitPath.isNotBlank()) {
                                        AsyncImage(state.portraitPath, contentDescription = "人物大头照", contentScale = ContentScale.Crop)
                                    } else {
                                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                            AppText(actor.displayName.take(1).ifBlank { "人" }, style = LegadoTheme.typography.headlineLarge)
                                        }
                                    }
                                }
                                NumberPill(state.allCards.firstOrNull { it.internalId == actor.id }?.officialId.orEmpty())
                            }
                            GlassCard(Modifier.weight(2f).fillMaxWidth().testTag("detail-info")) {
                                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                    val baseFields = listOf(
                                        Triple("name", "主名", actor.displayName),
                                        Triple("roleType", "类型", actor.roleType),
                                        Triple("gender", "性别", actor.gender),
                                        Triple("age", "年龄", actor.ageBand),
                                        Triple("bodyForm", "形态", document.base.bodyForm.value.ifBlank { "人形" }),
                                    )
                                    baseFields.forEachIndexed { index, (key, label, value) ->
                                        BaseInfoRow(
                                            label = label,
                                            value = value,
                                            locked = key in state.lockedFields,
                                            modifier = Modifier.fillMaxWidth().testTag("base-$key").clickable { baseSheet = true }
                                                .padding(horizontal = 12.dp, vertical = 8.dp),
                                        )
                                        if (index < baseFields.lastIndex) DashedInsetDivider()
                                    }
                                }
                            }
                        }
                    }
                }
                item("summary") {
                    FactSection("人物综述") {
                        EvidenceText(document.summary.text.ifBlank { "暂无综述" }, document.summary.refs, ::openEvidence)
                    }
                }
                item("design") {
                    FactSection("声音与画像设计") {
                        val owner = document.voiceFrom ?: state.voice?.voiceFromCardId
                        val source = when {
                            owner!=null -> "沿用" + (state.allCards.firstOrNull { it.internalId==owner }?.displayName ?: "关联角色")
                            document.base.roleType.value!="核心" -> "不适用 · 使用音色池"
                            document.voiceSource=="模型" -> "模型原词"
                            else -> document.voiceSource.ifBlank { "未设置" }
                        }
                        AppText("声音 · $source",style=LegadoTheme.typography.bodySmall)
                        if (owner==null && document.base.roleType.value=="核心") DesignLine("voiceDesign", document.voiceDesign) { openEdit("voiceDesign", document.voiceDesign) }
                        val imageSource = when {
                            document.portraitDesign.isBlank() -> "无原词 · 使用本地聚合"
                            document.portraitSource == "手动" -> "手动"
                            else -> "模型原词"
                        }
                        AppText("画像 · $imageSource", style = LegadoTheme.typography.bodySmall)
                        val shown = document.portraitDesign.ifBlank { state.portraitPreviewPrompt }
                        DesignLine("portraitDesign", shown) { openEdit("portraitDesign", shown) }
                    }
                }
                item("voice") {
                    FactSection("默认声线") {
                        EntryCard {
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { voiceSheet = true },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    AppText(if (dedicated) "专属声线" else voice?.voiceTag?.ifBlank { "未配音" } ?: "未配音",
                                        style = LegadoTheme.typography.titleSmall)
                                    val source = when (voice?.voiceMode) {
                                        "design_cloud" -> listOfNotNull(voice.designModelId.takeIf(String::isNotBlank),
                                            "云端专属声线").joinToString(" · ")
                                        "design_local" -> listOfNotNull(voice.designModelId.takeIf { it.isNotBlank() },
                                            state.referenceSeconds?.let { "实测 $it 秒" } ?: "时长不可用", "本地参考音").joinToString(" · ")
                                        else -> "音色池声线"
                                    }
                                    AppText(source, style = LegadoTheme.typography.bodySmall, color = LegadoTheme.colorScheme.onSurfaceVariant)
                                }
                                if (dedicated || !voice?.voiceTag.isNullOrBlank()) {
                                    SmallPlainButton(
                                        onClick = { vm.onIntent(ArchiveIntent.Audition) },
                                        icon = Icons.Default.PlayArrow,
                                        contentDescription = "试听人物声线",
                                    )
                                }
                            }
                        }
                    }
                }
                item("aliases") {
                    FactSection("别名", endAction = {
                        SmallPlainButton(onClick = { aliasDraft = ""; addAliasSheet = true }, text = "＋ 添加别名")
                    }) {
                        val aliases = state.aliases
                        if (aliases.isEmpty()) AppText("暂无别名")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            aliases.forEach { alias ->
                                Surface(
                                    modifier = Modifier.clip(CircleShape).clickable {
                                        selectedAlias = alias
                                        aliasEditDraft = alias
                                    },
                                    shape = CircleShape,
                                    color = LegadoTheme.colorScheme.secondaryContainer,
                                ) {
                                    AppText(alias, Modifier.padding(horizontal = 12.dp, vertical = 7.dp))
                                }
                            }
                        }
                    }
                }
                item("details") {
                    FactSection("详细信息") {
                        val labels = listOf(
                            "identity" to "身份", "faction" to "势力", "ability" to "能力",
                            "appearance" to "外貌", "personality" to "性格", "speech" to "说话方式", "behavior" to "行为",
                        )
                        labels.forEach { (key, label) ->
                            val facts = document.details.fields()[key].orEmpty()
                            if (facts.isNotEmpty()) {
                                AppText(label, style = LegadoTheme.typography.titleSmall)
                                facts.forEach { fact -> EvidenceText("${fact.value}（${fact.reason}）", fact.refs, ::openEvidence) }
                            }
                        }
                        if (document.details.effectiveCount == 0) AppText("暂无详细信息")
                    }
                }
                item("relations") {
                    FactSection("社会关系") {
                        if (document.relations.isEmpty()) AppText("暂无社会关系")
                        document.relations.forEach { relation ->
                            val target = relation.targetId?.let { id -> state.allCards.firstOrNull { it.internalId == id } }
                            val description = "${target?.displayName ?: relation.targetName} · ${relation.relation}" +
                                relation.reason.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                            EvidenceText(description, relation.refs, ::openEvidence,
                                if (relation.targetId != null) Modifier.clickable { onOpenCharacter(relation.targetId) } else Modifier)
                        }
                    }
                }
                item("events") {
                    FactSection("事件轨迹") {
                        val events = document.events.sortedByDescending { it.chapterIndex }
                        if (events.isEmpty()) AppText("暂无事件记录")
                        events.forEach { event ->
                            EvidenceText("${chapterLabel(event.chapterIndex, state.chapterLabels)} · ${event.text}", event.refs, ::openEvidence)
                        }
                    }
                }
                item("doubts") {
                    FactSection("附属疑点") {
                        if (document.doubts.isEmpty()) AppText("暂无未决疑点")
                        document.doubts.forEach { fact -> EvidenceText("${fact.value}（${fact.reason}）", fact.refs, ::openEvidence) }
                    }
                }
                item("linked") {
                    FactSection("关联人物") {
                        if (state.linkedCharacters.isEmpty()) AppText("暂无关联人物")
                        state.linkedCharacters.forEach { linked ->
                            val row = state.allCards.firstOrNull { it.internalId == linked.id }
                            TinyClickableSettingItem(
                                title = "${linked.displayName} · ${row?.officialId.orEmpty()}",
                                description = row?.summary.orEmpty(),
                                onClick = { onOpenCharacter(linked.id) },
                            )
                        }
                    }
                }
                item("changes") {
                    FactSection("变更记录") {
                        if (state.changes.isEmpty() && state.mergedSources.isEmpty()) AppText("暂无变更记录")
                        state.mergedSources.forEach { source ->
                            EntryCard {
                                AppText("${source.displayName}（${source.officialId}） · ${chapterLabel(source.createdChapter, state.chapterLabels)}")
                                AppText(source.reason)
                                androidx.compose.material3.TextButton(onClick = {
                                    vm.onIntent(ArchiveIntent.UndoMergeSource(source.fromInternalId))
                                }) { AppText("撤销合并") }
                            }
                        }
                        state.changes.forEach { change ->
                            if (change.op!="UPDATE" || change.reason.isNotBlank()) EntryCard {
                                val op=when(change.op) { "APPEAR"->"出场";"MENTION"->"提及";"UPDATE"->"更新";"CREATE"->"建卡";"MERGE"->"合并";else -> change.op }
                                val refs=runCatching { io.legado.app.data.repository.RaJsonCodec.decode<List<CardRef>>(change.refsJson) }.getOrDefault(emptyList())
                                EvidenceText(listOf(chapterLabel(change.chapterIndex,state.chapterLabels),op,change.reason)
                                    .filter(String::isNotBlank).distinct().joinToString(" · "),refs,::openEvidence)
                            }
                        }
                    }
                }
                item("chapters") {
                    FactSection("出场章节") {
                        val chapters = state.speechChapters
                        if (chapters.isEmpty()) AppText("暂无已绑定剧本")
                        else if (chapters.size <= 50) {
                            ChapterChips(chapters, state.chapterLabels, onOpenChapter, state.bookTitle, state.bookUrl)
                        } else {
                            val groups = chapters.chunked(50)
                            groups.forEachIndexed { groupIndex, groupChapters ->
                                val expanded = groupIndex in expandedGroups
                                val firstLabel = compactChapterLabel(chapterLabel(groupChapters.first(), state.chapterLabels))
                                val lastLabel = compactChapterLabel(chapterLabel(groupChapters.last(), state.chapterLabels))
                                val range = if (groupChapters.size == 1 || firstLabel == lastLabel) firstLabel else "$firstLabel–$lastLabel"
                                GlassCard(Modifier.fillMaxWidth().testTag("chapters-$groupIndex")) {
                                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        AppText("$range · ${groupChapters.size}章", Modifier.fillMaxWidth()
                                            .testTag("chapter-header-$groupIndex").clickable {
                                                expandedGroups = if (expanded) expandedGroups - groupIndex else expandedGroups + groupIndex
                                            }.padding(vertical = 6.dp), style = LegadoTheme.typography.titleSmall)
                                        if (expanded) ChapterChips(groupChapters, state.chapterLabels, onOpenChapter, state.bookTitle, state.bookUrl)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (baseSheet) BaseEditSheet(state, {
        baseSheet = false
        vm.onIntent(ArchiveIntent.DismissRole)
    }) { edit, word ->
        // 先移除编辑层，再让 VM 异步做版本校验/保存；草稿会随 RolePreview 保留到确认完成。
        baseSheet = false
        vm.onIntent(ArchiveIntent.SaveBase(edit, word))
    }
    val rolePreview by vm.preview.collectAsStateWithLifecycle()
    rolePreview?.takeIf { it.book == bookKey && it.actor == characterId }?.let { plan ->
        RoleDecisionSheet(plan,vm::onIntent)
    }
    val field = editField
    if (field != null) {
        val title = if (field == "voiceDesign") "声音设计提示词" else "画像设计提示词"
        AppModalBottomSheet(show = true, onDismissRequest = { editField = null }, title = title) {
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                AppTextField(value = editValue, onValueChange = { editValue = it },
                    label = title, modifier = Modifier.fillMaxWidth(), singleLine = false)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = editLocked, onCheckedChange = { editLocked = it })
                    AppText("锁定此字段，AI 后续不覆盖")
                }
            }
            SheetSaveRow(tag = "design-save") {
                val value = editValue.trim()
                val aggregate = field == "portraitDesign" && document?.portraitDesign.isNullOrBlank()
                if (!aggregate || value != state.portraitPreviewPrompt) {
                    vm.onIntent(ArchiveIntent.EditBase(field, value, editLocked))
                }
                editField = null
            }
        }
    }

    AppModalBottomSheet(show = addAliasSheet, onDismissRequest = { addAliasSheet = false }, title = "添加别名") {
        AppTextField(value = aliasDraft, onValueChange = { aliasDraft = it }, modifier = Modifier.fillMaxWidth(),
            label = "别名", singleLine = true)
        SheetSaveRow(tag = "alias-add") { vm.onIntent(ArchiveIntent.AddAlias(aliasDraft)); addAliasSheet = false }
    }

    val alias = selectedAlias
    AppModalBottomSheet(
        show = alias != null,
        modifier = Modifier.testTag("alias-sheet"),
        onDismissRequest = { selectedAlias = null },
        title = alias?.let { "别名 · $it" },
    ) {
        if (alias != null) {
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                AppTextField(value = aliasEditDraft, onValueChange = { aliasEditDraft = it }, modifier = Modifier.fillMaxWidth(),
                    label = "修改别名", singleLine = true)
                SheetAction("加入裸属类词库") { vm.onIntent(ArchiveIntent.AddWord(alias, false, alias = true)); selectedAlias = null }
                SheetAction("加入特殊词库") { vm.onIntent(ArchiveIntent.AddWord(alias, true, alias = true)); selectedAlias = null }
                SheetAction("释放为独立角色") { vm.onIntent(ArchiveIntent.ReleaseAlias(alias)); selectedAlias = null }
                SheetAction("删除别名", destructive = true) { vm.onIntent(ArchiveIntent.RemoveAlias(alias)); selectedAlias = null }
            }
            SheetSaveRow("保存别名修改", "alias-save") { vm.onIntent(ArchiveIntent.SaveAlias(alias, aliasEditDraft)); selectedAlias = null }
        }
    }

    AppModalBottomSheet(show = voiceSheet, onDismissRequest = { voiceSheet = false }, title = "默认声线") {
        SheetAction(if (dedicated) "AI 重新设计专属音色" else "AI 设计专属音色") {
            voiceSheet = false
            vm.onIntent(ArchiveIntent.Redesign)
        }
        SheetAction("改用音色池声线") {
            voiceSheet = false
            if (actor != null) voiceRequest = VoiceTagPickRequest(actor.roleType, actor.gender, actor.ageBand, "选择人物声线") {
                vm.onIntent(ArchiveIntent.ChooseVoice(it))
            }
        }
    }

    state.deletion?.let { plan ->
        io.legado.app.ui.widget.components.alert.AppAlertDialog(show=true,title=plan.title,text=plan.summary,
            onDismissRequest={ vm.onIntent(ArchiveIntent.ConfirmImage(null)) },dismissText="取消",onDismiss={ vm.onIntent(ArchiveIntent.ConfirmImage(null)) },
            confirmText="确认删除",onConfirm={ vm.onIntent(ArchiveIntent.ConfirmImage(plan)) })
    }
    if (chooseChapter) {
        if (state.chapterChoices.isEmpty()) {
            AppModalBottomSheet(show = true, onDismissRequest = { chooseChapter = false }, title = "选择生图章节") {
                AppText("暂无可选章节，请先生成剧本并完成视听规划")
            }
        } else ChapterPickSheet(state.chapterChoices, { chapterLabel(it, state.chapterLabels) },
            listOfNotNull(state.targetChapter).toSet(), { chooseChapter = false }, single = true, title = "选择生图章节") {
            vm.onIntent(ArchiveIntent.ChooseChapter(it.single()))
            chooseChapter = false
            portraitSheet = true
        }
    }
    AppModalBottomSheet(show = portraitSheet, onDismissRequest = { portraitSheet = false }, title = "人物大头照") {
        SheetAction(state.targetChapter?.let { "生图章节 · ${chapterLabel(it,state.chapterLabels)}" } ?: "选择生图章节") {
            portraitSheet=false;chooseChapter=true
        }
        SheetAction(if (state.portraitPath.isBlank()) "AI 生成基准大头照" else "AI 重新生成基准大头照") {
            portraitSheet = false; if(state.targetChapter==null) chooseChapter=true else vm.onIntent(ArchiveIntent.GenerateBase)
        }
        SheetAction("补全情绪差分图") { portraitSheet = false; if(state.targetChapter==null) chooseChapter=true else vm.onIntent(ArchiveIntent.GenerateEmotions) }
        SheetAction("从相册换图") {
            portraitSheet = false
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        SheetAction("清除寸照", destructive = true) { vm.onIntent(ArchiveIntent.ClearPortrait); portraitSheet = false }
    }

    AppModalBottomSheet(show = evidenceSheet, onDismissRequest = { evidenceSheet = false }, title = "原文证据") {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            evidenceRefs.groupBy { it.chapterIndex }.toSortedMap().forEach { (chapter, refs) ->
                GlassCard(Modifier.fillMaxWidth().testTag("evidence-$chapter")) {
                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppText(chapterLabel(chapter, state.chapterLabels), style = LegadoTheme.typography.titleSmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            refs.distinctBy { it.sliceNo }.sortedBy { it.sliceNo }.forEach { ref ->
                                SmallPlainButton(
                                    onClick = {
                                        selectedEvidence = ref
                                        vm.onIntent(ArchiveIntent.OpenReference(ref))
                                        evidenceSheet = false
                                    },
                                    text = "[${ref.sliceNo}]",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val preview = state.preview
    AppModalBottomSheet(
        show = preview != null,
        onDismissRequest = { vm.onIntent(ArchiveIntent.CloseReference); selectedEvidence = null },
        title = "${selectedEvidence?.let { chapterLabel(it.chapterIndex, state.chapterLabels) } ?: "原文"} · 切片 ${selectedEvidence?.sliceNo ?: ""}",
        startAction = {
            SmallPlainButton(
                onClick = { vm.onIntent(ArchiveIntent.CloseReference); selectedEvidence = null; evidenceSheet = true },
                text = "返回章节",
            )
        },
    ) {
        if (preview == null || preview.slices.isEmpty()) {
            AppText("参考文/推断，无本章切片")
        } else {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                preview.slices.forEach { slice ->
                    val active = slice.sliceNo == preview.ref.sliceNo
                    GlassCard(
                        Modifier.fillMaxWidth().testTag(if (active) "active-slice" else "context-slice"),
                        containerColor = if (active) LegadoTheme.colorScheme.tertiaryContainer else LegadoTheme.colorScheme.surfaceContainer,
                    ) {
                        AppText(
                            "[${slice.sliceNo}] ${slice.text}",
                            Modifier.fillMaxWidth().padding(10.dp),
                            color = if (active) LegadoTheme.colorScheme.onTertiaryContainer else LegadoTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }

    VoiceTagPickerSheet(
        show = voiceRequest != null,
        request = voiceRequest,
        repo = voicePool,
        onDismiss = { voiceRequest = null },
    )
}

@Composable
private fun NumberPill(number: String) {
    Surface(Modifier.testTag("detail-number"), shape = CircleShape, color = LegadoTheme.colorScheme.secondaryContainer) {
        AppText(number.ifBlank { "未编号" }, Modifier.padding(horizontal = 9.dp, vertical = 4.dp), style = LegadoTheme.typography.labelSmall)
    }
}

@Composable
private fun BaseInfoRow(label: String, value: String, locked: Boolean, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        AppText(label, Modifier.width(36.dp), style = LegadoTheme.typography.bodySmall, color = LegadoTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(5.dp))
        AppText(value, Modifier.weight(1f), style = LegadoTheme.typography.bodyMedium)
        if (locked) AppText("已锁", style = LegadoTheme.typography.labelSmall, color = LegadoTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DashedInsetDivider() {
    val color = LegadoTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(1.dp).testTag("base-divider")) {
        drawLine(
            color = color,
            start = androidx.compose.ui.geometry.Offset(0f, size.height / 2f),
            end = androidx.compose.ui.geometry.Offset(size.width, size.height / 2f),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())),
        )
    }
}

@Composable
private fun FactSection(
    title: String,
    endAction: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    GlassCard(Modifier.fillMaxWidth().testTag("section-$title")) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AppText(title, Modifier.weight(1f), style = LegadoTheme.typography.titleMedium)
                endAction?.invoke()
            }
            content()
        }
    }
}

@Composable
private fun EvidenceText(
    text: String,
    refs: List<CardRef>,
    onEvidence: (List<CardRef>) -> Unit,
    textModifier: Modifier = Modifier,
) {
    EntryCard {
        if (refs.isEmpty()) {
            AppText(text, textModifier)
        } else {
            val count = refs.distinct().size
            val annotated = buildAnnotatedString {
                append(text.trimEnd())
                appendInlineContent("evidence", "\uFFFC")
            }
            val badge = InlineTextContent(Placeholder((1.8f + count.toString().length * .65f).em, 1.35.em,
                PlaceholderVerticalAlign.TextCenter)) {
                Row(Modifier.fillMaxSize().testTag("inline-evidence").clip(CircleShape)
                    .background(LegadoTheme.colorScheme.secondaryContainer).clickable { onEvidence(refs) },
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.BookmarkBorder, "查看原文证据", Modifier.size(14.dp))
                    AppText(count.toString(), style = LegadoTheme.typography.labelSmall)
                }
            }
            androidx.compose.material3.Text(annotated, textModifier.testTag("evidence-body"),
                inlineContent = mapOf("evidence" to badge), color = LegadoTheme.colorScheme.onSurface,
                style = LegadoTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun DesignLine(key: String, value: String, edit: () -> Unit) {
    GlassCard(Modifier.fillMaxWidth().testTag("design-$key"), cornerRadius = 12.dp,
        containerColor = LegadoTheme.colorScheme.surfaceContainerHigh, onClick = edit) {
        AppText(value.ifBlank { "未填写" }, Modifier.fillMaxWidth().padding(12.dp), style = LegadoTheme.typography.bodyMedium)
    }
}

@Composable
private fun EntryCard(content: @Composable () -> Unit) {
    Surface(Modifier.fillMaxWidth().testTag("fact-entry"), shape = RoundedCornerShape(12.dp),
        color = LegadoTheme.colorScheme.surfaceContainerHighest.copy(alpha = .55f)) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
    }
}

@Composable
private fun SheetAction(text: String, destructive: Boolean = false, action: () -> Unit) {
    val colors = LegadoTheme.colorScheme
    Surface(Modifier.fillMaxWidth().padding(vertical = 3.dp).testTag("sheet-action-$text")
        .clip(RoundedCornerShape(14.dp)).clickable(onClick = action), shape = RoundedCornerShape(14.dp),
        color = if (destructive) colors.error.copy(alpha = .10f) else colors.surfaceContainerHighest) {
        AppText(text, Modifier.padding(15.dp), color = if (destructive) colors.error else colors.onSurface,
            style = LegadoTheme.typography.titleSmall)
    }
}

@Composable
private fun ChapterChips(
    chapters: List<Int>,
    labels: Map<Int, String>,
    onOpenChapter: (Int, String, String) -> Unit,
    bookTitle: String,
    bookUrl: String,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        chapters.forEach { chapter ->
            SmallPlainButton(
                onClick = { onOpenChapter(chapter, bookTitle, bookUrl) },
                text = compactChapterLabel(chapterLabel(chapter, labels)),
            )
        }
    }
}

private fun chapterLabel(index: Int, labels: Map<Int, String>): String =
    labels[index] ?: ChapterLabels.of(null, index)

private fun compactChapterLabel(label: String): String {
    val regular = Regex("^第(.+?)[章回节篇集幕卷]$").matchEntire(label)
    return regular?.groupValues?.get(1) ?: label
}

@Composable
private fun RoleDecisionSheet(plan: RolePreview, send: (ArchiveIntent) -> Unit) {
    val protected = plan.current.conflict != null
    var selected by remember(plan) { mutableStateOf(if (protected) emptySet() else setOf(plan.actor)) }
    var redraw by remember(plan) { mutableStateOf(emptySet<String>()) }
    var expanded by remember(plan) { mutableStateOf(false) }
    val cancel = { send(ArchiveIntent.DismissRole) }
    AppModalBottomSheet(show = true, onDismissRequest = cancel,
        title = if (plan.word == null) "确认基础信息变更" else if (plan.type == "路人") "加入裸称词库" else "加入特殊词库") {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).testTag("role-impact"),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            plan.edit?.summary?.takeIf { it.isNotEmpty() }?.let { AppText(it) }
            if (plan.word == null) AppText("只改本卡，不写词库")
            else {
                AppText("${plan.word} · 规范键 ${RoleWords.key(plan.word)}${if (plan.known) " · 已收录" else ""}")
                AppText(when {
                    protected -> androidx.compose.ui.res.stringResource(io.legado.app.R.string.role_protected)
                    plan.alias -> "当前卡只停用这个别名，不改类型。新规则用于后续分析。"
                    else -> "默认应用于当前卡和后续新章，不回写旧剧本。"
                })
            }
            val others = plan.rows.filterNot { it.id == plan.actor }
            if (others.isNotEmpty()) SheetAction(if (expanded) "收起其他匹配卡" else "预览本书其他匹配卡（${others.size}）") { expanded = !expanded }
            val rows = if (expanded) listOf(plan.current) + others.sortedByDescending { it.nameMatch } else listOf(plan.current)
            rows.forEach { row ->
                val checked = row.id in selected
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (row.id != plan.actor) Checkbox(checked = checked, enabled = row.conflict == null, onCheckedChange = { yes ->
                        selected = if (yes) selected + row.id else selected - row.id
                        if (!yes) redraw = redraw - row.id
                    })
                    AppText("${if (row.nameMatch) "主名" else "别名"} · ${row.summary}")
                }
                if (checked && row.canRedraw && row.conflict == null && row.choices.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        androidx.compose.material3.FilterChip(selected = row.id !in redraw, onClick = { redraw = redraw - row.id }, label = { AppText("保留原声") })
                        androidx.compose.material3.FilterChip(selected = row.id in redraw, onClick = { redraw = redraw + row.id }, label = { AppText("按新档位重抽") })
                    }
                }
            }
            SheetAction("取消", action = cancel)
        }
        if (!protected || plan.word != null && plan.edit?.changed.isNullOrEmpty()) {
            val label = if (selected.isEmpty()) androidx.compose.ui.res.stringResource(io.legado.app.R.string.role_store_only)
                else "确认应用（${selected.size} 张卡）"
            SheetSaveRow(label, "role-save", confirm = true) { send(ArchiveIntent.ApplyRole(plan,selected,redraw)) }
        } else AppText("当前存在冲突，请返回修改。未写入任何字段或词库。")
    }
}
