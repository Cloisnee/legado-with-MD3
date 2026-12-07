package io.legado.app.feature.characterdetail

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaPlayer
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import coil3.compose.AsyncImage
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.entities.readaloud.RaSplitRiskEntity
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.data.repository.RaPlanARepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.data.repository.TtsServerCenterRepository
import io.legado.app.data.repository.WordLibraryRepository
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.ChapterTextProvider
import io.legado.app.help.readaloud.analysis.queueRefs
import io.legado.app.help.readaloud.fourstage.ArchiveSentence
import io.legado.app.help.readaloud.fourstage.ObsGroup
import io.legado.app.help.readaloud.fourstage.ObservationContract
import io.legado.app.ui.theme.LegadoTheme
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
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.koin.androidx.compose.koinViewModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

@Stable
internal data class CharacterDetailUiState(
    val bookKey: String = "",
    val actor: RaCharacter? = null,
    val fields: ImmutableList<ArchiveField> = persistentListOf(),
    val aliases: ImmutableList<RaCharacterAlias> = persistentListOf(),
    val attributes: ImmutableList<RaAttributeObservation> = persistentListOf(),
    val relations: ImmutableList<RaRelationObservation> = persistentListOf(),
    val evidence: ImmutableList<RaEvidence> = persistentListOf(),
    val archives: ImmutableList<RaArchiveEntry> = persistentListOf(),
    val splitRisks: ImmutableList<RaSplitRiskEntity> = persistentListOf(),
    val linkedActors: ImmutableList<LinkedActorBadge> = persistentListOf(),
    val decisions: ImmutableList<RaIdentityDecision> = persistentListOf(),
    val events: ImmutableList<RaIdentityEventEntity> = persistentListOf(),
    val voice: RaVoiceProfile? = null,
    val voiceProfiles: ImmutableList<RaVoiceProfile> = persistentListOf(),
    val hasMore: Boolean = false,
    val loading: Boolean = true,
    val busy: Boolean = false,
    val source: ArchiveSource? = null,
    val confirmation: ArchiveConfirmation? = null,
    val speechChapters: ImmutableList<Int> = persistentListOf(),
    val mentionOnlyChapters: ImmutableList<Int> = persistentListOf(),
    val totalMentions: Int = 0,
    val distinctAppearances: Int = 0,
    val chapterLabels: ImmutableMap<Int, String> = persistentMapOf(),
    val portraitPath: String = "",
    val archiveStatusText: String = "",
    val appearancePromptPreview: String = "",
    val voiceMismatch: VoiceMismatchPrompt? = null,
)

@Stable
internal data class ArchiveField(
    val key: String,
    val label: String,
    val value: String,
    val origin: String,
    val locked: Boolean,
)

@Stable
internal data class LinkedActorBadge(
    val kind: RaLinkKind,
    val otherId: String,
    val otherName: String,
)

@Stable
internal data class VoiceMismatchPrompt(
    val key: String,
    val value: String,
    val currentVoice: String,
    val expectedPrefix: String,
    val roleType: String,
    val gender: String,
    val ageBand: String,
)

@Stable
internal data class ArchiveSource(
    val label: String,
    val paragraph: Int,
    val text: String,
    val highlight: IntRange? = null,
    val bookUrl: String = "",
    val bookName: String = "",
    val chapter: Int = -1,
)

@Stable
internal data class ArchiveConfirmation(val event: RaIdentityEventEntity, val text: String)

internal sealed interface ArchiveIntent {
    data class Load(val book: String, val id: String) : ArchiveIntent
    data object More : ArchiveIntent
    data class OpenEvidence(val id: String) : ArchiveIntent
    data object CloseEvidence : ArchiveIntent
    data class Edit(val key: String, val value: String, val locked: Boolean = true, val forceMismatch: Boolean = false) : ArchiveIntent
    data object DismissVoiceMismatch : ArchiveIntent
    data class Suppress(val key: String, val value: String) : ArchiveIntent
    data class AddAlias(val value: String) : ArchiveIntent
    data class RenameAlias(val from: String, val to: String) : ArchiveIntent
    data class JoinWordLibrary(val word: String, val kind: String, val removeAlias: Boolean = false) : ArchiveIntent
    data class ReleaseAlias(val alias: String, val voiceTag: String) : ArchiveIntent
    data class ChooseVoice(val tag: String, val profileId: String? = null) : ArchiveIntent
    data class AddVoiceProfile(
        val kind: RaVoiceProfileKind,
        val label: String,
        val voiceTag: String,
        val rangeJson: String = "",
    ) : ArchiveIntent
    data class EditVoiceRange(val profileId: String, val rangeJson: String) : ArchiveIntent
    data class ToggleVoiceLock(val profileId: String, val locked: Boolean) : ArchiveIntent
    data class DeleteVoiceProfile(val profileId: String) : ArchiveIntent
    data class AuditionVoice(val tag: String, val text: String) : ArchiveIntent
    data class AddManualEntry(val group: ObsGroup, val title: String, val content: String) : ArchiveIntent
    data class EditArchiveEntry(val entry: RaArchiveEntry, val title: String, val content: String) : ArchiveIntent
    data class DeleteArchiveEntry(val entry: RaArchiveEntry) : ArchiveIntent
    data class ToggleArchiveLock(val entry: RaArchiveEntry, val locked: Boolean) : ArchiveIntent
    data class ConfirmEvent(val event: RaIdentityEventEntity) : ArchiveIntent
    data object CancelEvent : ArchiveIntent
    data class ApplyEvent(val different: Boolean) : ArchiveIntent
    data class SetPortrait(val uri: Uri) : ArchiveIntent
    data object ClearPortrait : ArchiveIntent
}

class CharacterDetailViewModel(
    private val app: android.app.Application,
    private val characters: RaCharacterGateway,
    private val builds: RaBuildGateway,
    private val catalog: ReadAloudCatalogRepository,
    private val planA: RaPlanARepository,
    private val texts: ChapterTextProvider,
    internal val voicePool: ReadAloudVoicePoolRepository,
    private val wordLibrary: WordLibraryRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(CharacterDetailUiState())
    internal val state = _state.asStateFlow()
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 16)
    internal val notices = _notices.asSharedFlow()
    private val centerRepo by lazy { TtsServerCenterRepository(app) }
    private val configStore by lazy { AnalysisConfigStore(app) }
    private val aiModels by lazy { AiModelRepository(app) }
    private val player by lazy { MediaPlayer() }
    private var loadJob: Job? = null
    private var evidenceJob: Job? = null
    private var offset = 0

    internal fun onIntent(intent: ArchiveIntent) {
        when (intent) {
            is ArchiveIntent.Load -> load(intent.book, intent.id)
            ArchiveIntent.More -> loadMore()
            is ArchiveIntent.OpenEvidence -> openEvidence(intent.id)
            ArchiveIntent.CloseEvidence -> {
                evidenceJob?.cancel()
                _state.update { it.copy(source = null) }
            }
            ArchiveIntent.DismissVoiceMismatch -> _state.update { it.copy(voiceMismatch = null) }
            is ArchiveIntent.Edit -> handleFieldEdit(intent)
            is ArchiveIntent.Suppress -> mutate { book, actor ->
                planA.applyUserOverride(
                    book, actor.id, intent.key, intent.value, deleted = true, locked = true,
                    reason = "用户抑制错误记录",
                )
                "已抑制，原证物仍保留"
            }
            is ArchiveIntent.AddAlias -> mutate { book, actor ->
                val name = intent.value.trim()
                require(name.isNotEmpty())
                planA.applyUserOverride(
                    book, actor.id, "alias:${RaNameUtils.normalize(name)}", name,
                    deleted = false, locked = true,
                ) {
                    characters.attachAliases(book, actor.id, listOf(name), actor.firstChapter, "user")
                }
                "已添加别名"
            }
            is ArchiveIntent.RenameAlias -> mutate { book, actor ->
                val to = intent.to.trim()
                require(to.isNotEmpty())
                val current = characters.aliasesOf(actor.id).map { it.surface }
                val updated = current.map { if (it == intent.from) to else it }.distinct().filter { it != actor.displayName }
                characters.replaceAliases(book, actor.id, updated, actor.lastChapter.coerceAtLeast(0), "user")
                // 旧称呼抑制 + 新称呼锁定：防止模型/旧稿把改名前的叫法再挂回来。
                planA.applyUserOverride(
                    book, actor.id, "alias:${RaNameUtils.normalize(intent.from)}", intent.from,
                    deleted = true, locked = true, reason = "别名改名",
                )
                planA.applyUserOverride(
                    book, actor.id, "alias:${RaNameUtils.normalize(to)}", to,
                    deleted = false, locked = true,
                )
                "已修改别名"
            }
            is ArchiveIntent.JoinWordLibrary -> mutate { book, actor ->
                val word = intent.word.trim()
                require(word.isNotEmpty())
                val file = if (intent.kind == "特殊") WordLibraryRepository.SPECIAL_WORDS_FILE
                else WordLibraryRepository.BARE_WORDS_FILE
                val added = wordLibrary.append(file, listOf(word))
                if (intent.removeAlias) {
                    val left = characters.aliasesOf(actor.id).map { it.surface }.filterNot { it == word }
                    characters.replaceAliases(book, actor.id, left, actor.lastChapter.coerceAtLeast(0), "user")
                } else {
                    val targetRole = if (intent.kind == "特殊") "特殊" else "路人"
                    val labels = _state.value.chapterLabels
                    val firstChapter = (_state.value.speechChapters + _state.value.mentionOnlyChapters).minOrNull()
                        ?: actor.firstChapter.coerceAtLeast(0)
                    val newName = if (targetRole == "路人" && !PASSERBY_SUFFIX.containsMatchIn(actor.displayName)) {
                        "${actor.displayName}【${labels[firstChapter] ?: "第${firstChapter + 1}章"}】"
                    } else actor.displayName
                    if (newName != actor.displayName) characters.updateDisplayName(actor.id, newName)
                    characters.updateAttributes(actor.id, targetRole, "", if (targetRole == "特殊") "系统" else "")
                }
                "已加入${intent.kind}词库（新增 $added 个）"
            }
            is ArchiveIntent.ReleaseAlias -> mutate { book, actor ->
                val alias = intent.alias.trim()
                require(alias.isNotEmpty() && intent.voiceTag.isNotBlank())
                val remaining = characters.aliasesOf(actor.id).map { it.surface }.filterNot { it == alias }
                characters.replaceAliases(book, actor.id, remaining, actor.lastChapter.coerceAtLeast(0), "user")
                val created = characters.ensureCharacter(
                    bookKey = book,
                    displayName = alias,
                    roleType = "核心",
                    gender = actor.gender.ifBlank { "未知" },
                    ageBand = actor.ageBand.ifBlank { "未知" },
                    chapterIndex = actor.lastChapter.coerceAtLeast(0),
                    aliases = emptyList(),
                    status = "ACTIVE",
                    aliasSource = "user",
                    attributeSource = "user",
                )
                val entryId = runCatching {
                    voicePool.loadActivePoolTagEntries()[intent.voiceTag]?.first.orEmpty()
                }.getOrDefault("")
                characters.setDefaultVoice(created.id, intent.voiceTag, entryId)
                // 固定分立权威：原角色抑制该称呼，新角色锁定该称呼，后续模型不得再合并回去。
                planA.applyUserOverride(
                    book, actor.id, "alias:${RaNameUtils.normalize(alias)}", alias,
                    deleted = true, locked = true, reason = "别名释放为独立角色",
                )
                planA.applyUserOverride(
                    book, created.id, "alias:${RaNameUtils.normalize(alias)}", alias,
                    deleted = false, locked = true,
                )
                "已释放并固定：$alias → ${intent.voiceTag}"
            }
            is ArchiveIntent.ChooseVoice -> mutate { book, actor ->
                val tag = intent.tag
                val entry = voicePool.loadActivePoolTagEntries()[tag]?.first.orEmpty()
                val pid = intent.profileId
                if (pid.isNullOrBlank()) {
                    planA.applyUserOverride(book, actor.id, "voice", tag, deleted = false, locked = true) {
                        characters.setDefaultVoice(actor.id, tag, entry)
                        characters.voiceProfilesOf(actor.id).firstOrNull { it.kind == RaVoiceProfileKind.DEFAULT }
                            ?.let { characters.setVoiceProfileLocked(it.id, true) }
                    }
                } else {
                    characters.updateVoiceProfileVoice(pid, tag, entry, "user")
                    characters.setVoiceProfileLocked(pid, true)
                }
                "已保存并锁定声线"
            }
            is ArchiveIntent.AddVoiceProfile -> mutate { book, actor ->
                val entry = voicePool.loadActivePoolTagEntries()[intent.voiceTag]?.first.orEmpty()
                val now = System.currentTimeMillis()
                characters.saveVoiceProfile(
                    RaVoiceProfile(
                        id = RaIds.voiceProfile(),
                        bookKey = book,
                        characterId = actor.id,
                        kind = intent.kind,
                        label = intent.label.trim().ifBlank { intent.kind.storageValue },
                        castingKey = "manual|${intent.kind.storageValue}",
                        voiceTag = intent.voiceTag,
                        voiceEntryId = entry,
                        rangeJson = intent.rangeJson.trim(),
                        locked = true,
                        source = "user",
                        createdAt = now,
                        updatedAt = now,
                    ),
                )
                "已新增发声方案"
            }
            is ArchiveIntent.EditVoiceRange -> mutate { _, _ ->
                characters.updateVoiceProfileRange(intent.profileId, intent.rangeJson.trim())
                if (intent.rangeJson.isBlank()) "已改为全书生效" else "已保存生效区间"
            }
            is ArchiveIntent.ToggleVoiceLock -> mutate { _, _ ->
                characters.setVoiceProfileLocked(intent.profileId, intent.locked)
                if (intent.locked) "已锁定发声方案" else "已解除方案锁"
            }
            is ArchiveIntent.DeleteVoiceProfile -> mutate { _, _ ->
                characters.deleteVoiceProfile(intent.profileId)
                "已删除发声方案"
            }
            is ArchiveIntent.AuditionVoice -> audition(intent.tag, intent.text)
            is ArchiveIntent.AddManualEntry -> mutate { book, actor ->
                val title = intent.title.trim()
                val body = intent.content.trim()
                require(title.isNotEmpty() && body.isNotEmpty())
                val now = System.currentTimeMillis()
                val id = "ae_user_" + RaPlanARepository.digest("$book|${actor.id}|${intent.group.storage}|$title|$now").take(24)
                characters.saveArchiveEntry(
                    book, actor.id,
                    RaArchiveEntry(
                        id = id,
                        groupKey = intent.group.storage,
                        title = title,
                        operation = "user",
                        summary = body,
                        sentencesJson = RaJsonCodec.encode(listOf(ArchiveSentence(body, emptyList(), emptyList()))),
                        periodsJson = "[]",
                        grade = "",
                        state = "用户补录",
                        locked = true,
                        stale = false,
                        watermarkChapter = actor.lastChapter,
                        updatedBy = "用户补录",
                        updatedAt = now,
                    ),
                )
                "已补录档案条目（用户补录）"
            }
            is ArchiveIntent.EditArchiveEntry -> mutate { book, actor ->
                val title = intent.title.trim()
                val body = intent.content.trim()
                require(title.isNotEmpty() && body.isNotEmpty())
                val now = System.currentTimeMillis()
                characters.saveArchiveEntry(
                    book, actor.id,
                    intent.entry.copy(
                        title = title,
                        summary = body,
                        sentencesJson = RaJsonCodec.encode(
                            listOf(ArchiveSentence(body, emptyList(), emptyList())),
                        ),
                        operation = "user",
                        state = "用户编辑",
                        locked = true,
                        updatedBy = "用户编辑",
                        updatedAt = now,
                    ),
                )
                "已保存档案条目"
            }
            is ArchiveIntent.DeleteArchiveEntry -> mutate { _, _ ->
                characters.deleteArchiveEntry(intent.entry.id)
                "已删除档案条目"
            }
            is ArchiveIntent.ToggleArchiveLock -> mutate { book, actor ->
                characters.saveArchiveEntry(book, actor.id, intent.entry.copy(locked = intent.locked))
                if (intent.locked) "已锁定档案条目" else "已解除条目锁"
            }
            is ArchiveIntent.SetPortrait -> setPortrait(intent.uri)
            ArchiveIntent.ClearPortrait -> mutate { book, actor ->
                characters.setPortraitPath(actor.id, "")
                File(portraitsDir(book), "${actor.id}.webp").delete()
                "已移除寸照"
            }
            is ArchiveIntent.ConfirmEvent -> openConfirmation(intent.event)
            ArchiveIntent.CancelEvent -> _state.update { it.copy(confirmation = null) }
            is ArchiveIntent.ApplyEvent -> {
                val event = _state.value.confirmation?.event ?: return
                _state.update { it.copy(confirmation = null) }
                mutate { book, _ ->
                    val ok = if (event.op == "MERGE") characters.unmergeCharacter(event.sourceId, intent.different, event.id)
                    else characters.splitAttachment(book, event.id, intent.different) != null
                    if (ok) "已恢复独立档案" else "这条记录已撤销或来源已不可用"
                }
            }
        }
    }

    private fun handleFieldEdit(intent: ArchiveIntent.Edit) {
        val current = _state.value
        val actor = current.actor ?: return
        if (intent.locked && !intent.forceMismatch && intent.key in setOf("roleType", "gender", "ageBand")) {
            val newRole = if (intent.key == "roleType") intent.value.trim() else actor.roleType.ifBlank { "核心" }
            val newGender = if (intent.key == "gender") intent.value.trim() else actor.gender
            val newAge = if (intent.key == "ageBand") intent.value.trim() else actor.ageBand
            val currentVoice = current.voice?.voiceTag.orEmpty()
            if (currentVoice.isNotBlank() && newGender != "未知") {
                val expected = voicePool.expectedVoicePrefix(newRole, newGender, newAge)
                val prefix = voicePool.voiceAgePrefix(currentVoice)
                if (prefix.isNotBlank() && expected.isNotBlank() && prefix != expected) {
                    _state.update {
                        it.copy(
                            voiceMismatch = VoiceMismatchPrompt(
                                key = intent.key,
                                value = intent.value.trim(),
                                currentVoice = currentVoice,
                                expectedPrefix = expected,
                                roleType = newRole,
                                gender = newGender,
                                ageBand = newAge,
                            ),
                        )
                    }
                    return
                }
            }
        }
        _state.update { it.copy(voiceMismatch = null) }
        mutate { book, liveActor ->
            if (intent.locked) {
                val value = intent.value.trim()
                require(value.isNotEmpty() && (intent.key == "name" || value in choicesFor(intent.key)))
                planA.applyUserOverride(book, liveActor.id, intent.key, value, deleted = false, locked = true) {
                    when (intent.key) {
                        "name" -> characters.updateDisplayName(liveActor.id, value)
                        "roleType" -> {
                            val labels = _state.value.chapterLabels
                            val firstCh = (_state.value.speechChapters + _state.value.mentionOnlyChapters).minOrNull()
                                ?: liveActor.firstChapter.coerceAtLeast(0)
                            if (liveActor.roleType != "路人" && value == "路人" &&
                                !PASSERBY_SUFFIX.containsMatchIn(liveActor.displayName)
                            ) {
                                characters.updateDisplayName(
                                    liveActor.id,
                                    "${liveActor.displayName}【${labels[firstCh] ?: "第${firstCh + 1}章"}】",
                                )
                            } else if (liveActor.roleType == "路人" && value != "路人") {
                                val stripped = liveActor.displayName.replace(PASSERBY_SUFFIX, "").trim()
                                if (stripped.isNotEmpty()) characters.updateDisplayName(liveActor.id, stripped)
                            }
                            characters.updateAttributes(liveActor.id, value, "", "")
                        }
                        "gender" -> characters.updateAttributes(liveActor.id, "", value, "")
                        "ageBand" -> characters.updateAttributes(liveActor.id, "", "", value)
                        "storyStatus" -> characters.updateStoryStatus(liveActor.id, value)
                    }
                }
            } else if (intent.key == "voice") {
                state.value.voice?.let { characters.setVoiceProfileLocked(it.id, false) }
            } else {
                planA.deleteOverride(book, liveActor.id, intent.key)
            }
            "已保存"
        }
    }

    private fun audition(voiceTag: String, text: String) {
        if (voiceTag.isBlank()) {
            _notices.tryEmit("该方案未设置声线")
            return
        }
        viewModelScope.launch {
            val active = runCatching { voicePool.loadActiveVoiceBanks().toSet() }.getOrDefault(emptySet())
            val groups = runCatching { centerRepo.loadGroups() }.getOrDefault(emptyList())
            val entry = groups.filter { it.name in active }.flatMap { it.entries }
                .firstOrNull { it.tag == voiceTag }
            if (entry == null) {
                _notices.tryEmit(
                    if (active.isEmpty()) "未选择声线池，请先在配置列表中选择"
                    else "当前已选声线池中没有标签「$voiceTag」",
                )
                return@launch
            }
            val out = runCatching {
                if (entry.id != 0L) centerRepo.auditionByEntry(entry.groupId, entry.id, text)
                else centerRepo.auditionDetailed(entry.tagRuleId, voiceTag, text)
            }.getOrNull()
            val path = out?.path
            if (out?.ok == true && !path.isNullOrBlank()) {
                runCatching {
                    player.reset()
                    player.setDataSource(path)
                    player.prepare()
                    player.start()
                }.onSuccess { _notices.tryEmit("播放中") }
                    .onFailure { _notices.tryEmit("播放失败：${it.localizedMessage}") }
            } else {
                _notices.tryEmit("试听失败：${out?.message?.ifBlank { "合成失败" } ?: "合成失败"}")
            }
        }
    }

    override fun onCleared() {
        runCatching { player.release() }
        super.onCleared()
    }

    private fun load(book: String, id: String) {
        loadJob?.cancel()
        evidenceJob?.cancel()
        loadJob = viewModelScope.launch {
            _state.value = CharacterDetailUiState(bookKey = book)
            try {
                val actor = characters.character(id)?.takeIf { it.bookKey == book }
                if (actor == null) {
                    _state.update { it.copy(loading = false) }
                    return@launch
                }
                val authority = planA.overrides(book, id).associateBy { it.fieldKey }
                val attrs = characters.attributesOf(id).filterNot { authority[it.overrideKey()]?.deleted == true }
                val relations = characters.relationsOf(id).filterNot { authority[it.overrideKey()]?.deleted == true }
                fun field(key: String, label: String, fallback: String, origin: String): ArchiveField {
                    val override = authority[key]?.takeUnless { it.deleted }
                    val fact = attrs.filter { it.key == key && it.source in setOf("explicit", "user") }
                        .maxByOrNull { it.fromChapter }
                    return ArchiveField(
                        key, label, override?.value ?: fact?.value ?: fallback,
                        if (override != null || fact?.source == "user") "用户"
                        else if (fact != null) "原文明示" else origin,
                        override?.locked == true,
                    )
                }
                val appearances = planA.appearances(book, id)
                val evidence = planA.evidencePage(book, id, 0, PAGE)
                val labels = catalog.resolvedChaptersByBookKey(book).mapValues { it.value.shortLabel }
                val aliases = characters.aliasesOf(id)
                val profiles = characters.voiceProfilesOf(id).sortedWith(
                    compareBy<RaVoiceProfile> { it.kind != RaVoiceProfileKind.DEFAULT }
                        .thenByDescending { it.locked }
                        .thenByDescending { RaVoiceProfileKind.priorityOf(it.kind) },
                )
                val links = characters.linksOfBook(book).filter {
                    (it.aCharacterId == id || it.bCharacterId == id) &&
                        it.kind in setOf(RaLinkKind.SHARES_BODY, RaLinkKind.IMPERSONATES)
                }.mapNotNull { link ->
                    val otherId = if (link.aCharacterId == id) link.bCharacterId else link.aCharacterId
                    val other = characters.character(otherId) ?: return@mapNotNull null
                    LinkedActorBadge(link.kind, otherId, other.displayName)
                }
                val sliceTexts = builds.publishedSliceTexts(book)
                val surfaceNames = (listOf(actor.displayName) + aliases.map { it.surface })
                    .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                val (totalMentions, distinctCount) = countMentions(sliceTexts, surfaceNames)
                val cfg = runCatching { configStore.load() }.getOrDefault(AnalysisConfigStore.Config())
                val hasArchiveModel = runCatching { aiModels.queueRefs("archive").isNotEmpty() }.getOrDefault(false)
                val seenChapters = (appearances.first + appearances.second).sorted()
                val obsLatest = seenChapters.lastOrNull()?.let { labels[it] ?: "第${it + 1}章" } ?: "无"
                val archiveStatus = when {
                    !cfg.archiveEnabled -> "原始观察已更新至 $obsLatest · 百科综述已关闭"
                    !hasArchiveModel -> "原始观察已更新至 $obsLatest · 未配置档案更新模型"
                    actor.archiveWatermarkChapter >= 0 -> {
                        val s4Label = labels[actor.archiveWatermarkChapter] ?: "第${actor.archiveWatermarkChapter + 1}章"
                        "原始观察已更新至 $obsLatest · 百科综述已整理至 $s4Label"
                    }
                    else -> "原始观察已更新至 $obsLatest · 百科综述待整理"
                }
                val archives = characters.archiveEntries(book, id)
                val appearanceSummary = buildString {
                    append("${actor.displayName}，${actor.gender}，${actor.ageBand}")
                    archives.filter { it.groupKey == ObsGroup.APPEARANCE.storage }
                        .map { it.summary }.filter { it.isNotBlank() }
                        .forEach { append("；").append(it) }
                    attrs.filter { it.key in setOf("appearance", "身高体型", "面部特征", "标志特征", "穿着配饰") }
                        .take(6).forEach { append("；").append(it.value) }
                }
                offset = evidence.size
                _state.value = CharacterDetailUiState(
                    bookKey = book,
                    actor = actor,
                    chapterLabels = labels.toImmutableMap(),
                    portraitPath = actor.portraitPath,
                    // 05 §2.1：左矩形卡严格按 5 行顺序纵排：主名 → 性别 → 年龄段 → 配音分类 → 实体状态
                    fields = listOf(
                        field("name", "主名", actor.displayName, "现场称呼"),
                        field("gender", "性别", actor.gender.takeIf { it != "未知" }.orEmpty(), "未有原文明示"),
                        field("ageBand", "年龄段", actor.ageBand.takeIf { it != "未知" }.orEmpty(), "未有原文明示"),
                        field("roleType", "配音分类", actor.roleType, "选音用途"),
                        field("storyStatus", "实体状态", actor.storyStatus.ifBlank { "存续" }, "剧情状态"),
                    ).toImmutableList(),
                    aliases = aliases.toImmutableList(),
                    attributes = attrs.toImmutableList(),
                    relations = relations.toImmutableList(),
                    evidence = evidence.toImmutableList(),
                    archives = archives.toImmutableList(),
                    splitRisks = characters.splitRisksOf(book, id).toImmutableList(),
                    linkedActors = links.toImmutableList(),
                    decisions = characters.decisionsForCharacter(id).toImmutableList(),
                    events = planA.eventsForActor(book, id).toImmutableList(),
                    voice = profiles.firstOrNull { it.kind == RaVoiceProfileKind.DEFAULT },
                    voiceProfiles = profiles.toImmutableList(),
                    speechChapters = appearances.first.sorted().toImmutableList(),
                    mentionOnlyChapters = (appearances.second - appearances.first).sorted().toImmutableList(),
                    totalMentions = totalMentions,
                    distinctAppearances = distinctCount,
                    archiveStatusText = archiveStatus,
                    appearancePromptPreview = appearanceSummary,
                    hasMore = evidence.size == PAGE,
                    loading = false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(loading = false) }
                _notices.tryEmit("档案读取失败")
            }
        }
    }

    private fun loadMore() {
        val current = _state.value
        val actor = current.actor ?: return
        if (!current.hasMore || current.busy) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                val page = planA.evidencePage(current.bookKey, actor.id, offset, PAGE)
                if (_state.value.actor?.id == actor.id) {
                    offset += page.size
                    _state.update {
                        it.copy(
                            evidence = (it.evidence + page).distinctBy(RaEvidence::id).toImmutableList(),
                            hasMore = page.size == PAGE,
                        )
                    }
                }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun portraitsDir(bookKey: String): File =
        File(File(TtsDirProvider.baseDir(app), "data/portraits"), bookKey)

    private fun setPortrait(uri: Uri) {
        val current = _state.value
        val actor = current.actor ?: return
        if (current.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("无法读取图片")
                }
                if (bytes.size > 20 * 1024 * 1024) error("图片过大")
                val orientation = runCatching {
                    ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL,
                    )
                }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("不是有效图片")
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1024) sample *= 2
                val decoded = BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample },
                ) ?: error("图片解码失败")
                val matrix = Matrix()
                when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                    ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                    ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                }
                val bitmap = if (matrix.isIdentity) decoded else
                    Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                withContext(Dispatchers.IO) {
                    val dir = portraitsDir(current.bookKey)
                    dir.mkdirs()
                    val target = File(dir, "${actor.id}.webp")
                    var quality = 88
                    var payload: ByteArray
                    do {
                        val out = ByteArrayOutputStream()
                        @Suppress("DEPRECATION")
                        bitmap.compress(Bitmap.CompressFormat.WEBP, quality, out)
                        payload = out.toByteArray()
                        quality -= 10
                    } while (payload.size > 2 * 1024 * 1024 && quality >= 40)
                    val tmp = File(dir, "${actor.id}.webp.tmp")
                    tmp.writeBytes(payload)
                    if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                    characters.setPortraitPath(actor.id, target.absolutePath)
                }
                _notices.tryEmit("寸照已更新")
                load(current.bookKey, actor.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.tryEmit(e.localizedMessage ?: "寸照更新失败")
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun mutate(change: suspend (String, RaCharacter) -> String) {
        val current = _state.value
        val actor = current.actor ?: return
        if (current.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                _notices.tryEmit(change(current.bookKey, actor))
                load(current.bookKey, actor.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _notices.tryEmit(e.localizedMessage ?: "操作未完成")
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private fun openEvidence(id: String) {
        if (id.isBlank()) return
        evidenceJob?.cancel()
        val state = _state.value
        evidenceJob = viewModelScope.launch {
            val row = planA.evidenceById(state.bookKey, id)
            if (row == null) {
                _state.update { it.copy(source = ArchiveSource("证物已失效", -1, "原版本不可定位")) }
                return@launch
            }
            val analysis = builds.analysisById(row.analysisId)?.takeIf { it.bookKey == state.bookKey }
            val origin = analysis?.let {
                val donor = runCatching { JSONObject(it.observationJson).optString("reusedFromAnalysisId") }.getOrNull().orEmpty()
                if (donor.isNotBlank()) builds.analysisById(donor) else it
            }
            val book = origin?.let { catalog.bookBySource(state.bookKey, it.sourceKey) }
            val chapter = row.sourceChapter - 1
            val label = state.chapterLabels[chapter]
                ?: if (book != null) catalog.chapterShortLabel(book.bookUrl, chapter) else ChapterLabels.of(null, chapter)
            val body = if (book != null) texts.load(book, chapter, allowDownload = false) else null
            val located = archiveSourceSlice(row, origin?.contentHash, body)
            val preview = if (located == null) {
                ArchiveSource(label, row.paragraphIndex, "${row.excerpt}\n当前版本不可定位")
            } else {
                ArchiveSource(label, row.paragraphIndex, located.first, located.second, book!!.bookUrl, book.name, chapter)
            }
            _state.update { it.copy(source = preview) }
        }
    }

    private fun openConfirmation(event: RaIdentityEventEntity) {
        if (event.revertedBy.isNotBlank()) return
        viewModelScope.launch {
            val from = characters.character(event.sourceId)?.displayName ?: "所选来源组"
            val to = characters.character(event.targetId)?.displayName.orEmpty()
            val ids = runCatching { JSONArray(event.evidenceIds) }.getOrNull()
            val proof = if (ids == null || ids.length() == 0) "无留存支持证物" else (0 until ids.length()).map {
                planA.evidenceById(event.bookKey, ids.getString(it))?.excerpt ?: "证物已失效"
            }.joinToString("\n")
            val scope = if (event.op == "MERGE") "恢复合并前两方的来源、台词归属和发声方案；保留后来的手动修改。"
            else "只拆开本次挂接的来源组，其他同名记录不动。"
            _state.update { it.copy(confirmation = ArchiveConfirmation(event, "$from → $to\n$scope\n\n支持证物：\n$proof")) }
        }
    }

    private companion object {
        const val PAGE = 32
        val PASSERBY_SUFFIX = Regex("【[^】]+】$")
    }
}

/**
 * 06 项 49/50：提及总次数与长名优先独立出现次数（如「柳掌柜」不重复计入子串「掌柜」）。
 */
internal fun countMentions(slices: List<String>, names: List<String>): Pair<Int, Int> {
    val clean = names.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    if (slices.isEmpty() || clean.isEmpty()) return 0 to 0
    val longestFirst = clean.sortedByDescending { it.length }
    var total = 0
    var distinct = 0
    for (text in slices) {
        for (name in clean) {
            var pos = 0
            while (true) {
                val found = text.indexOf(name, pos)
                if (found < 0) break
                total++
                pos = found + name.length
            }
        }
        val occupied = BooleanArray(text.length)
        for (name in longestFirst) {
            var pos = 0
            while (true) {
                val found = text.indexOf(name, pos)
                if (found < 0) break
                val end = found + name.length
                if ((found until end).none { occupied[it] }) {
                    distinct++
                    for (i in found until end) occupied[i] = true
                }
                pos = found + 1
            }
        }
    }
    return total to distinct
}

internal fun archiveSourceSlice(row: RaEvidence, originalHash: String?, body: ChapterTextProvider.Text?): Pair<String, IntRange>? {
    if (body?.contentHash != originalHash || body == null || row.locator == "UNLOCATED" ||
        row.anchorsMetadata()?.optBoolean("ambiguous") == true
    ) return null
    val paragraph = body.paragraphs.firstOrNull { it.index == row.paragraphIndex }?.text ?: return null
    if (row.start < 0 || row.end <= row.start || row.end > paragraph.length ||
        paragraph.substring(row.start, row.end) != row.excerpt
    ) return null
    return paragraph to (row.start until row.end)
}

private fun choicesFor(key: String) = when (key) {
    "roleType" -> listOf("核心", "路人", "特殊")
    "gender" -> listOf("男", "女", "未知")
    "ageBand" -> listOf("幼年", "少年", "青年", "中年", "老年", "未知")
    "storyStatus" -> listOf("存续", "已终结", "身份反转", "待确认")
    else -> emptyList()
}

private fun groupLabel(group: ObsGroup) = when (group) {
    ObsGroup.IDENTITY -> "基本身份与阵营"
    ObsGroup.APPEARANCE -> "外貌与体貌"
    ObsGroup.BEHAVIOR -> "语言与行为"
    ObsGroup.RELATION -> "社会关系"
    ObsGroup.TIMELINE -> "事件轨迹"
    ObsGroup.ABILITY -> "能力与资源"
    ObsGroup.PSYCHOLOGY -> "心理与动机"
}

private fun groupOfAttr(attr: RaAttributeObservation): ObsGroup =
    ObservationContract.normalizeSubKind(attr.key)?.first ?: ObsGroup.IDENTITY

private fun formatVoiceRange(rangeJson: String, chapterLabels: Map<Int, String>): String {
    if (rangeJson.isBlank()) return "全书生效"
    return runCatching {
        val root = JSONObject(rangeJson)
        when (root.optString("mode")) {
            "slices" -> {
                val spec = RaJsonCodec.decode<VoiceRangeSpec>(rangeJson)
                spec.items.joinToString("；") { item ->
                    val ch = chapterLabels[item.chapter] ?: "第${item.chapter + 1}章"
                    val segs = item.ranges.joinToString(",") { r ->
                        if (r.size >= 2 && r[0] != r[1]) "${r[0]}-${r[1]}" else "${r.firstOrNull() ?: 0}"
                    }
                    "$ch·$segs"
                }.ifBlank { "按切片区间" }
            }
            "chapters" -> {
                val spec = RaJsonCodec.decode<VoiceRangeSpec>(rangeJson)
                val from = chapterLabels[spec.fromChapter] ?: "第${spec.fromChapter + 1}章"
                val to = if (spec.toChapter < 0) "至今" else (chapterLabels[spec.toChapter] ?: "第${spec.toChapter + 1}章")
                "$from → $to"
            }
            else -> {
                val from = root.optJSONObject("from")?.optInt("chapter", 0) ?: 0
                val to = root.optJSONObject("to")?.optInt("chapter", -1) ?: -1
                val fromLabel = chapterLabels[from] ?: "第${from + 1}章"
                val toLabel = if (to < 0) "至今" else (chapterLabels[to] ?: "第${to + 1}章")
                "$fromLabel → $toLabel"
            }
        }
    }.getOrDefault("按区间生效")
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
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

    var editKey by rememberSaveable { mutableStateOf<String?>(null) }
    var value by rememberSaveable { mutableStateOf("") }
    var voicePickRequest by remember { mutableStateOf<VoiceTagPickRequest?>(null) }
    var showPortraitMenu by rememberSaveable { mutableStateOf(false) }
    var showPortraitPlaceholder by rememberSaveable { mutableStateOf(false) }
    var portraitPromptDraft by rememberSaveable { mutableStateOf("") }
    var auditionText by rememberSaveable { mutableStateOf("你好，这是一段试听语音。") }
    var showAuditionTextDialog by rememberSaveable { mutableStateOf(false) }
    var auditionTextDraft by rememberSaveable { mutableStateOf("") }
    var selectedAlias by remember { mutableStateOf<RaCharacterAlias?>(null) }
    var renameAliasFrom by rememberSaveable { mutableStateOf<String?>(null) }
    var renameAliasDraft by rememberSaveable { mutableStateOf("") }
    var showAddVoiceDialog by rememberSaveable { mutableStateOf(false) }
    var rangeEditTarget by remember { mutableStateOf<RaVoiceProfile?>(null) }
    var rangeEditDraft by remember { mutableStateOf("") }
    var showRangeDialog by remember { mutableStateOf(false) }
    var entryEditTarget by remember { mutableStateOf<RaArchiveEntry?>(null) }
    var entryEditTitle by remember { mutableStateOf("") }
    var entryEditBody by remember { mutableStateOf("") }
    var showEntryEditDialog by remember { mutableStateOf(false) }
    var newVoiceKind by rememberSaveable { mutableStateOf(RaVoiceProfileKind.DISGUISE.storageValue) }
    var newVoiceLabel by rememberSaveable { mutableStateOf("") }
    var newVoiceRange by rememberSaveable { mutableStateOf("") }
    var showManualDialog by rememberSaveable { mutableStateOf(false) }
    var manualGroup by rememberSaveable { mutableStateOf(ObsGroup.IDENTITY.storage) }
    var manualTitle by rememberSaveable { mutableStateOf("") }
    var manualBody by rememberSaveable { mutableStateOf("") }

    val send = vm::onIntent
    val portraitPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) send(ArchiveIntent.SetPortrait(uri))
    }
    val actor = state.actor

    AppScaffold(
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = actor?.displayName ?: "角色档案",
                navigationIcon = { TopBarNavigationButton(onClick = onBackClick) },
                actions = {
                    if (actor != null) {
                        TopBarActionButton(
                            onClick = {
                                manualTitle = ""
                                manualBody = ""
                                showManualDialog = true
                            },
                            imageVector = Icons.Default.Add,
                            contentDescription = "补录档案条目",
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).adaptiveHorizontalPadding(),
            contentPadding = PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (actor == null) {
                item { AppText(if (state.loading) "正在读取档案…" else "角色不存在或已被删除") }
            } else {
                // 1. 首屏：左矩形 5 行基础信息卡 + 右等高唯一入口寸照框（05 §2.1 & §2.2）
                item("base") {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlassCard(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                state.fields.forEach { field ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        AppText(
                                            "${field.label}：${field.value.ifBlank { "未知" }}",
                                            modifier = Modifier.weight(1f).clickable {
                                                editKey = field.key
                                                value = field.value
                                            },
                                        )
                                        if (field.locked) {
                                            SmallPlainButton(
                                                onClick = { send(ArchiveIntent.Edit(field.key, field.value, false)) },
                                                icon = Icons.Default.LockOpen,
                                                contentDescription = "解锁${field.label}",
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        GlassCard(modifier = Modifier.width(112.dp).fillMaxHeight()) {
                            Box(
                                modifier = Modifier.fillMaxSize().clickable { showPortraitMenu = true },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (state.portraitPath.isNotBlank()) {
                                    AsyncImage(
                                        model = File(state.portraitPath),
                                        contentDescription = "人物寸照设置",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    AppText("人物寸照设置", modifier = Modifier.padding(8.dp))
                                }
                            }
                        }
                    }
                }

                // 2. 元数据条（无重复「编辑主名」按钮；走 ChapterLabels + 总提及/独立出现 + S4 状态）
                item("meta") {
                    val seen = (state.speechChapters + state.mentionOnlyChapters).sorted()
                    fun labelOf(index: Int) = state.chapterLabels[index] ?: ChapterLabels.of(null, index)
                    val meta = buildString {
                        append("ID：${actor.id} · 发话 ${state.speechChapters.size} 章 · 仅提及 ${state.mentionOnlyChapters.size} 章")
                        append(" · 总提及 ${state.totalMentions} / 独立 ${state.distinctAppearances}")
                        if (seen.isNotEmpty()) append(" · 首次${labelOf(seen.first())} / 最近${labelOf(seen.last())}")
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        AppText(meta, style = LegadoTheme.typography.bodySmall)
                        if (state.archiveStatusText.isNotBlank()) {
                            AppText(state.archiveStatusText, style = LegadoTheme.typography.bodySmall)
                        }
                    }
                }

                // 3. 发声方案卡（多声线 + 试听 + 新增/锁/删 + SHARES_BODY/IMPERSONATES 快捷跳转）
                item("voices") {
                    Section("发声方案") {
                        val profiles = state.voiceProfiles
                        if (profiles.isEmpty()) {
                            TinyClickableSettingItem(
                                title = "默认本音：未设置",
                                description = "点按选择并锁定默认声线",
                                onClick = {
                                    voicePickRequest = VoiceTagPickRequest(
                                        actor.roleType, actor.gender, actor.ageBand, "选择并锁定默认声线",
                                    ) { tag -> send(ArchiveIntent.ChooseVoice(tag, null)) }
                                },
                            )
                        } else {
                            profiles.forEach { profile ->
                                val isMissing = profile.castingKey.startsWith("missing:")
                                val voiceDesc = when {
                                    profile.voiceTag.isNotBlank() -> profile.voiceTag
                                    isMissing -> "池空缺配（回退本音）"
                                    else -> "未设置"
                                }
                                val rangeDesc = if (profile.kind == RaVoiceProfileKind.DEFAULT) "默认本音"
                                else "${profile.kind.storageValue} · ${formatVoiceRange(profile.rangeJson, state.chapterLabels)}"
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f).clickable {
                                            voicePickRequest = VoiceTagPickRequest(
                                                actor.roleType, actor.gender, actor.ageBand,
                                                "选择声线（${profile.label}）",
                                            ) { tag ->
                                                send(
                                                    ArchiveIntent.ChooseVoice(
                                                        tag,
                                                        if (profile.kind == RaVoiceProfileKind.DEFAULT) null else profile.id,
                                                    ),
                                                )
                                            }
                                        },
                                    ) {
                                        AppText("${profile.label}：$voiceDesc")
                                        AppText(
                                            "$rangeDesc${if (profile.locked) " · 已锁定" else ""}",
                                            style = LegadoTheme.typography.bodySmall,
                                        )
                                    }
                                    if (profile.voiceTag.isNotBlank()) {
                                        SmallPlainButton(
                                            onClick = { send(ArchiveIntent.AuditionVoice(profile.voiceTag, auditionText)) },
                                            icon = Icons.Default.PlayArrow,
                                            contentDescription = "试听${profile.label}",
                                        )
                                    }
                                    SmallPlainButton(
                                        onClick = { send(ArchiveIntent.ToggleVoiceLock(profile.id, !profile.locked)) },
                                        icon = if (profile.locked) Icons.Default.Lock else Icons.Default.LockOpen,
                                        contentDescription = if (profile.locked) "解锁方案" else "锁定方案",
                                    )
                                    if (profile.kind != RaVoiceProfileKind.DEFAULT) {
                                        SmallPlainButton(
                                            onClick = {
                                                rangeEditTarget = profile
                                                rangeEditDraft = profile.rangeJson
                                                showRangeDialog = true
                                            },
                                            icon = Icons.Default.Edit,
                                            contentDescription = "编辑生效区间",
                                        )
                                        SmallPlainButton(
                                            onClick = { send(ArchiveIntent.DeleteVoiceProfile(profile.id)) },
                                            icon = Icons.Default.Delete,
                                            contentDescription = "删除发声方案",
                                        )
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SmallPlainButton(
                                onClick = {
                                    newVoiceLabel = ""
                                    newVoiceRange = ""
                                    showAddVoiceDialog = true
                                },
                                text = "新增方案",
                            )
                            SmallPlainButton(
                                onClick = {
                                    auditionTextDraft = auditionText
                                    showAuditionTextDialog = true
                                },
                                text = "修改试听文本",
                            )
                        }
                        state.linkedActors.forEach { link ->
                            val prefix = if (link.kind == RaLinkKind.SHARES_BODY) "一体多魂" else "冒名关联"
                            TinyClickableSettingItem(
                                title = "$prefix → ${link.otherName}",
                                description = "独立档案 · 点按直达对方档案",
                                onClick = { onOpenCharacter(link.otherId) },
                            )
                        }
                    }
                }

                // 4. 别名与称呼（芯片点击进入详情弹窗：修改 / 入词库 / 释放为独立角色 / 抑制删除）
                item("alias") {
                    Section("别名与称呼") {
                        if (state.aliases.isEmpty()) {
                            AppText("暂无别名", style = LegadoTheme.typography.bodySmall)
                        } else {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                state.aliases.forEach { alias ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = LegadoTheme.colorScheme.surfaceContainerHigh,
                                        border = BorderStroke(1.dp, LegadoTheme.colorScheme.outlineVariant),
                                        modifier = Modifier.clickable { selectedAlias = alias },
                                    ) {
                                        AppText(
                                            text = "${alias.surface}（${alias.aliasType}·${alias.grade}）",
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                        }
                        TinyClickableSettingItem(
                            title = "新增别名",
                            onClick = {
                                value = ""
                                editKey = "alias"
                            },
                        )
                    }
                }

                // 5. 全 7 主题稀疏卷宗（S4 百科综述同字号彩色文献引用 + 原始观察回退）
                if (state.archives.isNotEmpty()) {
                    item("archive-summary") {
                        Section("档案综述") {
                            val entriesByGroup = state.archives.groupBy { it.groupKey }
                            entriesByGroup.forEach { (groupKey, groupEntries) ->
                                val groupName = ObsGroup.of(groupKey)?.let(::groupLabel) ?: groupKey
                                groupEntries.forEach { entry ->
                                    ArchiveEntryCard(
                                        groupName = groupName,
                                        entry = entry,
                                        onOpenEvidence = { send(ArchiveIntent.OpenEvidence(it)) },
                                        onToggleLock = { send(ArchiveIntent.ToggleArchiveLock(entry, !entry.locked)) },
                                        onEdit = {
                                            entryEditTarget = entry
                                            entryEditTitle = entry.title
                                            entryEditBody = entry.summary
                                            showEntryEditDialog = true
                                        },
                                        onDelete = { send(ArchiveIntent.DeleteArchiveEntry(entry)) },
                                    )
                                }
                            }
                        }
                    }
                }

                // 稀疏原始特征观察（按主题分组，空组不占位）
                val attrsByGroup = state.attributes.groupBy(::groupOfAttr)
                ObsGroup.entries.forEach { group ->
                    if (group == ObsGroup.RELATION) return@forEach
                    val rows = attrsByGroup[group].orEmpty()
                    if (rows.isNotEmpty()) {
                        item("group-${group.storage}") {
                            Section(groupLabel(group)) {
                                rows.forEach { row ->
                                    val scope = if (row.fromChapter in state.mentionOnlyChapters) "仅提及" else "现场"
                                    val rowLabel = state.chapterLabels[row.fromChapter] ?: ChapterLabels.of(null, row.fromChapter)
                                    Record(
                                        text = "$rowLabel · $scope · ${row.key}：${row.value}（${row.source}）",
                                        open = row.evidenceId.takeIf(String::isNotBlank)?.let { id -> { send(ArchiveIntent.OpenEvidence(id)) } },
                                        delete = { send(ArchiveIntent.Suppress(row.overrideKey(), row.value)) },
                                    )
                                }
                            }
                        }
                    }
                }

                // 6. 社会关系
                if (state.relations.isNotEmpty()) {
                    item("relations") {
                        Section("社会关系（本人物 → 对方）") {
                            state.relations.forEach { row ->
                                val relLabel = state.chapterLabels[row.fromChapter] ?: ChapterLabels.of(null, row.fromChapter)
                                Record(
                                    text = "$relLabel · ${row.relation} → ${row.targetText.ifBlank { "未定" }}（${row.direction}·${row.grade}）",
                                    open = row.targetCharacterId?.let { id -> { onOpenCharacter(id) } },
                                    delete = { send(ArchiveIntent.Suppress(row.overrideKey(), row.targetText)) },
                                )
                                if (row.evidenceId.isNotBlank()) {
                                    TinyClickableSettingItem(
                                        title = "查看原文依据",
                                        onClick = { send(ArchiveIntent.OpenEvidence(row.evidenceId)) },
                                    )
                                }
                            }
                        }
                    }
                }

                // 7. 分裂风险 / 待核查称呼
                if (state.splitRisks.isNotEmpty()) {
                    item("split-risks") {
                        Section("待核查与分裂风险") {
                            state.splitRisks.forEach { risk ->
                                AppText("${risk.surface}（${risk.status}）：${risk.reason}")
                            }
                        }
                    }
                }

                // 8. 原文证物（分页）
                if (state.evidence.isNotEmpty()) {
                    item("evidence-title") { AppText("原文证物", style = LegadoTheme.typography.titleSmall) }
                    items(state.evidence, key = { it.id }) { row ->
                        GlassCard(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = { send(ArchiveIntent.OpenEvidence(row.id)) },
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                val evLabel = state.chapterLabels[row.sourceChapter - 1]
                                    ?: ChapterLabels.of(null, row.sourceChapter - 1)
                                AppText("$evLabel · 段${row.paragraphIndex + 1} · ${row.grade} · ${row.support}/${row.assertion}")
                                AppText(row.excerpt)
                            }
                        }
                    }
                    if (state.hasMore) {
                        item("more") {
                            TinyClickableSettingItem(title = "加载更多证物", onClick = { send(ArchiveIntent.More) })
                        }
                    }
                }

                // 9. 身份裁决与档案变更
                if (state.decisions.isNotEmpty()) {
                    item("decisions") {
                        Section("身份裁决") {
                            state.decisions.forEach { decision ->
                                AppText("${decision.verdict.storageValue} · ${decision.reason}")
                                decision.evidenceIds.forEachIndexed { index, id ->
                                    TinyClickableSettingItem(
                                        title = "依据 ${index + 1}",
                                        onClick = { send(ArchiveIntent.OpenEvidence(id)) },
                                    )
                                }
                            }
                        }
                    }
                }

                item("history") {
                    Section("归并裁决与变更记录") {
                        if (state.events.isEmpty()) AppText("暂无")
                        state.events.forEach { event ->
                            AppText("${event.op} · ${event.source} · ${event.reason}${if (event.revertedBy.isNotBlank()) "（已撤销）" else ""}")
                            if (event.revertedBy.isBlank() && event.op in setOf("MERGE", "ATTACH")) {
                                TinyClickableSettingItem(
                                    title = if (event.op == "MERGE") "撤销这次合并" else "拆开挂错来源",
                                    onClick = { send(ArchiveIntent.ConfirmEvent(event)) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- 寸照操作菜单（唯一入口；绝不在框下画按钮） ----
    if (showPortraitMenu) {
        AppAlertDialog(
            show = true,
            title = "人物寸照",
            onDismissRequest = { showPortraitMenu = false },
            confirmText = "关闭",
            onConfirm = { showPortraitMenu = false },
            content = {
                Column {
                    TinyClickableSettingItem(
                        title = "从本地图库导入",
                        onClick = {
                            showPortraitMenu = false
                            portraitPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                    )
                    TinyClickableSettingItem(
                        title = "AI 文生图（预留）",
                        onClick = {
                            showPortraitMenu = false
                            portraitPromptDraft = state.appearancePromptPreview
                            showPortraitPlaceholder = true
                        },
                    )
                    if (state.portraitPath.isNotBlank()) {
                        TinyClickableSettingItem(
                            title = "移除当前寸照",
                            onClick = {
                                showPortraitMenu = false
                                send(ArchiveIntent.ClearPortrait)
                            },
                        )
                    }
                }
            },
        )
    }

    // ---- AI 文生图预留提示词预览（绝不发网） ----
    if (showPortraitPlaceholder) {
        AppAlertDialog(
            show = true,
            title = "AI 文生图（预留）",
            text = "生图模型接口预留中；当前版本不会发网，也不会伪造生成成功。",
            onDismissRequest = { showPortraitPlaceholder = false },
            confirmText = "知道了",
            onConfirm = { showPortraitPlaceholder = false },
            content = {
                AppTextField(
                    value = portraitPromptDraft,
                    onValueChange = { portraitPromptDraft = it },
                    label = "外貌提示词草稿",
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
    }

    // ---- 基础字段编辑弹窗（含主名「加入词库」能力迁入） ----
    editKey?.let { key ->
        AppAlertDialog(
            show = true,
            title = if (key == "alias") "新增别名" else "修改并锁定字段",
            onDismissRequest = { editKey = null },
            confirmEnabled = value.isNotBlank() && !state.busy,
            onConfirm = {
                send(if (key == "alias") ArchiveIntent.AddAlias(value) else ArchiveIntent.Edit(key, value))
                editKey = null
            },
            dismissText = "取消",
            onDismiss = { editKey = null },
            content = {
                val choices = choicesFor(key)
                if (choices.isEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppTextField(value = value, onValueChange = { value = it }, modifier = Modifier.fillMaxWidth())
                        if (key == "name" && value.isNotBlank()) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SmallPlainButton(
                                    onClick = {
                                        send(ArchiveIntent.JoinWordLibrary(value, "裸属", removeAlias = false))
                                        editKey = null
                                    },
                                    text = "加入裸属词库",
                                )
                                SmallPlainButton(
                                    onClick = {
                                        send(ArchiveIntent.JoinWordLibrary(value, "特殊", removeAlias = false))
                                        editKey = null
                                    },
                                    text = "加入特殊词库",
                                )
                            }
                        }
                    }
                } else {
                    Column {
                        choices.forEach { option ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected = value == option, onClick = { value = option })
                                AppText(option)
                            }
                        }
                    }
                }
            },
        )
    }

    // ---- 音色与性别/年龄不符确认框（旧弹窗能力迁入） ----
    state.voiceMismatch?.let { mismatch ->
        AppAlertDialog(
            show = true,
            title = "音色与性别/年龄不符",
            text = "当前音色「${mismatch.currentVoice}」与新属性（期望前缀「${mismatch.expectedPrefix}」）不一致。\n\n确认：保留原音色保存\n取消：重新选择匹配音色",
            onDismissRequest = { send(ArchiveIntent.DismissVoiceMismatch) },
            confirmText = "确认保留",
            onConfirm = { send(ArchiveIntent.Edit(mismatch.key, mismatch.value, locked = true, forceMismatch = true)) },
            dismissText = "重选音色",
            onDismiss = {
                send(ArchiveIntent.Edit(mismatch.key, mismatch.value, locked = true, forceMismatch = true))
                voicePickRequest = VoiceTagPickRequest(
                    mismatch.roleType, mismatch.gender, mismatch.ageBand, "选择匹配声线",
                ) { tag -> send(ArchiveIntent.ChooseVoice(tag, null)) }
            },
        )
    }

    // ---- 别名详情弹窗（修改 / 入词库 / 释放为独立角色 / 抑制删除） ----
    selectedAlias?.let { alias ->
        AppAlertDialog(
            show = true,
            title = "别名：${alias.surface}",
            text = "类型：${alias.aliasType} · 状态：${alias.status} · 等级：${alias.grade} · 来源：${alias.source}",
            onDismissRequest = { selectedAlias = null },
            confirmText = "关闭",
            onConfirm = { selectedAlias = null },
            content = {
                Column {
                    TinyClickableSettingItem(
                        title = "修改别名",
                        onClick = {
                            selectedAlias = null
                            renameAliasFrom = alias.surface
                            renameAliasDraft = alias.surface
                        },
                    )
                    TinyClickableSettingItem(
                        title = "加入裸属词库并移除别名",
                        onClick = {
                            selectedAlias = null
                            send(ArchiveIntent.JoinWordLibrary(alias.surface, "裸属", removeAlias = true))
                        },
                    )
                    TinyClickableSettingItem(
                        title = "加入特殊词库并移除别名",
                        onClick = {
                            selectedAlias = null
                            send(ArchiveIntent.JoinWordLibrary(alias.surface, "特殊", removeAlias = true))
                        },
                    )
                    TinyClickableSettingItem(
                        title = "释放并固定为独立角色",
                        description = "独立建档并为其挑选声线",
                        onClick = {
                            val surface = alias.surface
                            val curActor = state.actor
                            selectedAlias = null
                            if (curActor != null) {
                                voicePickRequest = VoiceTagPickRequest(
                                    "核心", curActor.gender, curActor.ageBand, "释放为独立角色：选声线（$surface）",
                                ) { tag -> send(ArchiveIntent.ReleaseAlias(surface, tag)) }
                            }
                        },
                    )
                    TinyClickableSettingItem(
                        title = "抑制删除该别名",
                        onClick = {
                            selectedAlias = null
                            send(ArchiveIntent.Suppress("alias:${alias.normalized}", alias.surface))
                        },
                    )
                }
            },
        )
    }

    // ---- 修改别名输入框 ----
    renameAliasFrom?.let { from ->
        AppAlertDialog(
            show = true,
            title = "修改别名",
            onDismissRequest = { renameAliasFrom = null },
            confirmText = "保存",
            confirmEnabled = renameAliasDraft.isNotBlank() && !state.busy,
            onConfirm = {
                send(ArchiveIntent.RenameAlias(from, renameAliasDraft))
                renameAliasFrom = null
            },
            dismissText = "取消",
            onDismiss = { renameAliasFrom = null },
            content = {
                AppTextField(
                    value = renameAliasDraft,
                    onValueChange = { renameAliasDraft = it },
                    label = "新别名",
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
    }

    // ---- 编辑档案综述条目 ----
    if (showEntryEditDialog && entryEditTarget != null) {
        AppAlertDialog(
            show = true,
            title = "编辑档案条目",
            onDismissRequest = { showEntryEditDialog = false },
            confirmText = "保存",
            confirmEnabled = entryEditTitle.isNotBlank() && entryEditBody.isNotBlank(),
            onConfirm = {
                entryEditTarget?.let {
                    send(ArchiveIntent.EditArchiveEntry(it, entryEditTitle, entryEditBody))
                }
                showEntryEditDialog = false
            },
            dismissText = "取消",
            onDismiss = { showEntryEditDialog = false },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AppTextField(
                        value = entryEditTitle,
                        onValueChange = { entryEditTitle = it },
                        label = "标题",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AppTextField(
                        value = entryEditBody,
                        onValueChange = { entryEditBody = it },
                        label = "内容",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
        )
    }

    // ---- 编辑声线方案生效区间 ----
    if (showRangeDialog && rangeEditTarget != null) {
        AppAlertDialog(
            show = true,
            title = "编辑生效区间",
            onDismissRequest = { showRangeDialog = false },
            confirmText = "保存",
            onConfirm = {
                rangeEditTarget?.let { send(ArchiveIntent.EditVoiceRange(it.id, rangeEditDraft.trim())) }
                showRangeDialog = false
            },
            dismissText = "取消",
            onDismiss = { showRangeDialog = false },
            content = {
                AppTextField(
                    value = rangeEditDraft,
                    onValueChange = { rangeEditDraft = it },
                    label = "章节区间（空=全书；如 1-3,5）",
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
    }

    // ---- 新增非默认声线方案 ----
    if (showAddVoiceDialog && actor != null) {
        AppAlertDialog(
            show = true,
            title = "新增发声方案",
            onDismissRequest = { showAddVoiceDialog = false },
            confirmText = "挑选声线",
            confirmEnabled = newVoiceLabel.isNotBlank(),
            onConfirm = {
                val kind = RaVoiceProfileKind.fromStorage(newVoiceKind)
                val label = newVoiceLabel.trim()
                showAddVoiceDialog = false
                voicePickRequest = VoiceTagPickRequest(
                    actor.roleType, actor.gender, actor.ageBand, "为「$label」挑选声线",
                ) { tag -> send(ArchiveIntent.AddVoiceProfile(kind, label, tag, newVoiceRange.trim())) }
            },
            dismissText = "取消",
            onDismiss = { showAddVoiceDialog = false },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        RaVoiceProfileKind.DISGUISE to "持续伪装/变声",
                        RaVoiceProfileKind.AGE_PERIOD to "年龄成长/回忆",
                        RaVoiceProfileKind.BODY to "躯壳切换",
                        RaVoiceProfileKind.CUSTOM to "自定义方案",
                    ).forEach { (kind, desc) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = newVoiceKind == kind.storageValue, onClick = { newVoiceKind = kind.storageValue })
                            AppText(desc)
                        }
                    }
                    AppTextField(
                        value = newVoiceLabel,
                        onValueChange = { newVoiceLabel = it },
                        label = "方案名称（如：老者变声器）",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AppTextField(
                        value = newVoiceRange,
                        onValueChange = { newVoiceRange = it },
                        label = "生效区间（可空=全书；如 1-3,5）",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
        )
    }

    // ---- 修改试听文本 ----
    if (showAuditionTextDialog) {
        AppAlertDialog(
            show = true,
            title = "试听文本",
            onDismissRequest = { showAuditionTextDialog = false },
            confirmText = "保存",
            confirmEnabled = auditionTextDraft.isNotBlank(),
            onConfirm = {
                auditionText = auditionTextDraft.trim()
                showAuditionTextDialog = false
            },
            dismissText = "取消",
            onDismiss = { showAuditionTextDialog = false },
            content = {
                AppTextField(
                    value = auditionTextDraft,
                    onValueChange = { auditionTextDraft = it },
                    label = "试听文本",
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
    }

    // ---- 顶栏「＋ 补录」弹窗 ----
    if (showManualDialog) {
        AppAlertDialog(
            show = true,
            title = "手动补录档案条目",
            onDismissRequest = { showManualDialog = false },
            confirmText = "保存补录",
            confirmEnabled = manualTitle.isNotBlank() && manualBody.isNotBlank() && !state.busy,
            onConfirm = {
                val grp = ObsGroup.of(manualGroup) ?: ObsGroup.IDENTITY
                send(ArchiveIntent.AddManualEntry(grp, manualTitle, manualBody))
                showManualDialog = false
            },
            dismissText = "取消",
            onDismiss = { showManualDialog = false },
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ObsGroup.entries.forEach { grp ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = manualGroup == grp.storage, onClick = { manualGroup = grp.storage })
                            AppText(groupLabel(grp))
                        }
                    }
                    AppTextField(
                        value = manualTitle,
                        onValueChange = { manualTitle = it },
                        label = "条目标题",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    AppTextField(
                        value = manualBody,
                        onValueChange = { manualBody = it },
                        label = "补录内容（标记为用户补录，不伪造 A 级）",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
        )
    }

    // ---- 声线选择器 ----
    VoiceTagPickerSheet(
        show = voicePickRequest != null,
        request = voicePickRequest,
        repo = vm.voicePool,
        onDismiss = { voicePickRequest = null },
    )

    // ---- 原文依据预览弹窗（单层有界滚动，绝不嵌套 verticalScroll） ----
    state.source?.let { preview ->
        val accent = LegadoTheme.colorScheme.primaryContainer
        AppAlertDialog(
            show = true,
            title = preview.label + if (preview.paragraph >= 0) " · 段${preview.paragraph + 1}" else "",
            onDismissRequest = { send(ArchiveIntent.CloseEvidence) },
            confirmText = if (preview.highlight != null) "查看剧本行" else "关闭",
            onConfirm = {
                send(ArchiveIntent.CloseEvidence)
                if (preview.highlight != null) onOpenChapter(preview.chapter, preview.bookName, preview.bookUrl)
            },
            dismissText = if (preview.highlight != null) "关闭" else "",
            onDismiss = if (preview.highlight != null) { { send(ArchiveIntent.CloseEvidence) } } else null,
            content = {
                Column {
                    AppText(
                        buildAnnotatedString {
                            append(preview.text)
                            preview.highlight?.let { addStyle(SpanStyle(background = accent), it.first, it.last + 1) }
                        },
                    )
                }
            },
        )
    }

    // ---- 撤销合并 / 拆错挂确认框 ----
    state.confirmation?.let { confirmation ->
        var different by rememberSaveable(confirmation.event.id) { mutableStateOf(false) }
        AppAlertDialog(
            show = true,
            title = "确认恢复独立档案",
            text = confirmation.text,
            onDismissRequest = { send(ArchiveIntent.CancelEvent) },
            confirmEnabled = !state.busy,
            onConfirm = { send(ArchiveIntent.ApplyEvent(different)) },
            dismissText = "取消",
            onDismiss = { send(ArchiveIntent.CancelEvent) },
            content = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = different, onCheckedChange = { different = it })
                    AppText("确认是不同人，防止再次合并")
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArchiveEntryCard(
    groupName: String,
    entry: RaArchiveEntry,
    onOpenEvidence: (String) -> Unit,
    onToggleLock: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var expanded by rememberSaveable(entry.id) { mutableStateOf(true) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppText(
                text = buildString {
                    append(entry.title.ifBlank { groupName })
                    if (entry.state.isNotBlank()) append("（${entry.state}）")
                    if (entry.stale) append(" [待更新]")
                },
                style = LegadoTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            SmallPlainButton(
                onClick = onEdit,
                icon = Icons.Default.Edit,
                contentDescription = "编辑综述",
            )
            SmallPlainButton(
                onClick = onDelete,
                icon = Icons.Default.Delete,
                contentDescription = "删除综述",
            )
            SmallPlainButton(
                onClick = onToggleLock,
                icon = if (entry.locked) Icons.Default.Lock else Icons.Default.LockOpen,
                contentDescription = if (entry.locked) "解锁综述" else "锁定综述",
            )
        }
        if (expanded) {
            val sentences = runCatching { JSONArray(entry.sentencesJson) }.getOrNull()
            if (sentences != null && sentences.length() > 0) {
                for (i in 0 until sentences.length()) {
                    val row = sentences.optJSONObject(i) ?: continue
                    val text = row.optString("text").trim()
                    if (text.isEmpty()) continue
                    val ids = row.optJSONArray("evidenceIds")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AppText(text)
                        if (ids != null) {
                            for (j in 0 until ids.length()) {
                                val evidenceId = ids.optString(j).trim()
                                if (evidenceId.isEmpty()) continue
                                // 05 §3：同字号彩色圆角文献引用标签，点击不冒泡折叠父卡。
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = LegadoTheme.colorScheme.primaryContainer,
                                    border = BorderStroke(1.dp, LegadoTheme.colorScheme.primary),
                                    modifier = Modifier.clickable { onOpenEvidence(evidenceId) },
                                ) {
                                    AppText(
                                        text = "依据${j + 1}",
                                        color = LegadoTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            } else if (entry.summary.isNotBlank()) {
                AppText(entry.summary)
            }
        }
    }
}

@Composable
private fun Record(text: String, open: (() -> Unit)? = null, delete: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AppText(text, modifier = Modifier.weight(1f).then(if (open == null) Modifier else Modifier.clickable(onClick = open)))
        SmallPlainButton(onClick = delete, icon = Icons.Default.Delete, contentDescription = "抑制错误记录")
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AppText(title, style = LegadoTheme.typography.titleSmall)
            content()
        }
    }
}
