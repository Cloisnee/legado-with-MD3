package io.legado.app.feature.characterdetail

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.RadioButton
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.repository.RaPlanARepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.help.readaloud.analysis.ChapterTextProvider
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
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.toastOnUi
import coil3.compose.AsyncImage
import com.github.jing332.compat.fs.TtsDirProvider
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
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
    val decisions: ImmutableList<RaIdentityDecision> = persistentListOf(),
    val events: ImmutableList<RaIdentityEventEntity> = persistentListOf(),
    val voice: RaVoiceProfile? = null,
    val hasMore: Boolean = false,
    val loading: Boolean = true,
    val busy: Boolean = false,
    val source: ArchiveSource? = null,
    val confirmation: ArchiveConfirmation? = null,
    val speechChapters: ImmutableList<Int> = persistentListOf(),
    val mentionOnlyChapters: ImmutableList<Int> = persistentListOf(),
    val chapterLabels: ImmutableMap<Int, String> = persistentMapOf(),
    val portraitPath: String = "",
)

@Stable
internal data class ArchiveField(val key: String, val label: String, val value: String, val origin: String, val locked: Boolean)
@Stable
internal data class ArchiveSource(
    val label: String, val paragraph: Int, val text: String, val highlight: IntRange? = null,
    val bookUrl: String = "", val bookName: String = "", val chapter: Int = -1,
)
@Stable
internal data class ArchiveConfirmation(val event: RaIdentityEventEntity, val text: String)

internal sealed interface ArchiveIntent {
    data class Load(val book: String, val id: String) : ArchiveIntent
    data object More : ArchiveIntent
    data class OpenEvidence(val id: String) : ArchiveIntent
    data object CloseEvidence : ArchiveIntent
    data class Edit(val key: String, val value: String, val locked: Boolean = true) : ArchiveIntent
    data class Suppress(val key: String, val value: String) : ArchiveIntent
    data class AddAlias(val value: String) : ArchiveIntent
    data class ChooseVoice(val tag: String) : ArchiveIntent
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
) : ViewModel() {
    private val _state = MutableStateFlow(CharacterDetailUiState())
    internal val state = _state.asStateFlow()
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 16)
    internal val notices = _notices.asSharedFlow()
    private var loadJob: Job? = null
    private var evidenceJob: Job? = null
    private var offset = 0

    internal fun onIntent(intent: ArchiveIntent) {
        when (intent) {
            is ArchiveIntent.Load -> load(intent.book, intent.id)
            ArchiveIntent.More -> loadMore()
            is ArchiveIntent.OpenEvidence -> openEvidence(intent.id)
            ArchiveIntent.CloseEvidence -> { evidenceJob?.cancel(); _state.update { it.copy(source = null) } }
            is ArchiveIntent.Edit -> mutate { book, actor ->
                if (intent.locked) {
                    val value = intent.value.trim()
                    require(value.isNotEmpty() && (intent.key == "name" || value in choicesFor(intent.key)))
                    planA.applyUserOverride(book, actor.id, intent.key, value, deleted = false, locked = true) {
                        when (intent.key) {
                            "name" -> characters.updateDisplayName(actor.id, value)
                            "roleType" -> characters.updateAttributes(actor.id, value, "", "")
                            "gender" -> characters.updateAttributes(actor.id, "", value, "")
                            "ageBand" -> characters.updateAttributes(actor.id, "", "", value)
                        }
                    }
                } else if (intent.key == "voice") {
                    state.value.voice?.let { characters.setVoiceProfileLocked(it.id, false) }
                } else planA.deleteOverride(book, actor.id, intent.key)
                "已保存"
            }
            is ArchiveIntent.Suppress -> mutate { book, actor ->
                planA.applyUserOverride(book, actor.id, intent.key, intent.value, deleted = true, locked = true,
                    reason = "用户抑制错误记录")
                "已抑制，原证物仍保留"
            }
            is ArchiveIntent.AddAlias -> mutate { book, actor ->
                val name = intent.value.trim()
                require(name.isNotEmpty())
                planA.applyUserOverride(book, actor.id, "alias:${RaNameUtils.normalize(name)}", name,
                    deleted = false, locked = true) {
                    characters.attachAliases(book, actor.id, listOf(name), actor.firstChapter, "user")
                }
                "已添加别名"
            }
            is ArchiveIntent.ChooseVoice -> mutate { book, actor ->
                val tag = intent.tag
                val entry = voicePool.loadActivePoolTagEntries()[tag]?.first.orEmpty()
                planA.applyUserOverride(book, actor.id, "voice", tag, deleted = false, locked = true) {
                    characters.setDefaultVoice(actor.id, tag, entry)
                    characters.voiceProfilesOf(actor.id).firstOrNull { it.kind == RaVoiceProfileKind.DEFAULT }
                        ?.let { characters.setVoiceProfileLocked(it.id, true) }
                }
                "已保存并锁定声线"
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
                    val fact = attrs.filter { it.key == key && it.source in setOf("explicit", "user") }.maxByOrNull { it.fromChapter }
                    return ArchiveField(key, label, override?.value ?: fact?.value ?: fallback,
                        if (override != null || fact?.source == "user") "用户" else if (fact != null) "原文明示" else origin,
                        override?.locked == true)
                }
                val appearances = planA.appearances(book, id)
                val evidence = planA.evidencePage(book, id, 0, PAGE)
                val labels = catalog.resolvedChaptersByBookKey(book).mapValues { it.value.shortLabel }
                offset = evidence.size
                _state.value = CharacterDetailUiState(bookKey = book, actor = actor,
                    chapterLabels = labels.toImmutableMap(),
                    portraitPath = actor.portraitPath,
                    fields = listOf(field("name", "主名", actor.displayName, "现场称呼"),
                        field("roleType", "配音分类", actor.roleType, "选音用途"),
                        field("gender", "性别", actor.gender.takeIf { it != "未知" }.orEmpty(), "未有原文明示"),
                        field("ageBand", "年龄段", actor.ageBand.takeIf { it != "未知" }.orEmpty(), "未有原文明示")).toImmutableList(),
                    aliases = characters.aliasesOf(id).toImmutableList(), attributes = attrs.toImmutableList(),
                    relations = relations.toImmutableList(), evidence = evidence.toImmutableList(),
                    archives = characters.archiveEntries(book, id).toImmutableList(),
                    decisions = characters.decisionsForCharacter(id).toImmutableList(), events = planA.eventsForActor(book, id).toImmutableList(),
                    voice = characters.voiceProfilesOf(id).firstOrNull { it.kind == RaVoiceProfileKind.DEFAULT },
                    speechChapters = appearances.first.sorted().toImmutableList(),
                    mentionOnlyChapters = (appearances.second - appearances.first).sorted().toImmutableList(),
                    hasMore = evidence.size == PAGE, loading = false)
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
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
                    _state.update { it.copy(evidence = (it.evidence + page).distinctBy(RaEvidence::id).toImmutableList(),
                        hasMore = page.size == PAGE) }
                }
            } finally { _state.update { it.copy(busy = false) } }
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
                val bytes = withContext(kotlinx.coroutines.Dispatchers.IO) {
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
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val dir = portraitsDir(current.bookKey)
                    dir.mkdirs()
                    val target = File(dir, "${actor.id}.webp")
                    var quality = 88
                    var payload: ByteArray?
                    do {
                        val out = ByteArrayOutputStream()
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
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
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
            val label = if (book != null) catalog.chapterShortLabel(book.bookUrl, chapter) else "章号 ${row.sourceChapter}"
            val body = if (book != null) texts.load(book, chapter, allowDownload = false) else null
            val located = archiveSourceSlice(row, origin?.contentHash, body)
            val preview = if (located == null) ArchiveSource(label, row.paragraphIndex, "${row.excerpt}\n原版本不可定位")
                else ArchiveSource(label, row.paragraphIndex, located.first, located.second, book!!.bookUrl, book.name, chapter)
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

    private companion object { const val PAGE = 32 }
}

internal fun archiveSourceSlice(row: RaEvidence, originalHash: String?, body: ChapterTextProvider.Text?): Pair<String, IntRange>? {
    if (body?.contentHash != originalHash || body == null || row.locator == "UNLOCATED" ||
        row.anchorsMetadata()?.optBoolean("ambiguous") == true) return null
    val paragraph = body.paragraphs.firstOrNull { it.index == row.paragraphIndex }?.text ?: return null
    if (row.start < 0 || row.end <= row.start || row.end > paragraph.length || paragraph.substring(row.start, row.end) != row.excerpt) return null
    return paragraph to (row.start until row.end)
}

private fun choicesFor(key: String) = when (key) {
    "roleType" -> listOf("核心", "路人", "特殊")
    "gender" -> listOf("男", "女", "未知")
    "ageBand" -> listOf("幼年", "少年", "青年", "中年", "老年", "未知")
    else -> emptyList()
}

@OptIn(ExperimentalMaterial3Api::class)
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
    var showVoice by rememberSaveable { mutableStateOf(false) }
    val send = vm::onIntent
    var showPortraitMenu by rememberSaveable { mutableStateOf(false) }
    var showPortraitPlaceholder by rememberSaveable { mutableStateOf(false) }
    val portraitPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) send(ArchiveIntent.SetPortrait(uri))
    }
    val actor = state.actor
    AppScaffold(topBar = {
        GlassMediumFlexibleTopAppBar(title = actor?.displayName ?: "角色档案",
            navigationIcon = { TopBarNavigationButton(onClick = onBackClick) })
    }) { padding ->
        LazyColumn(modifier = Modifier.fillMaxSize().padding(padding).adaptiveHorizontalPadding(),
            contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (actor == null) item { AppText(if (state.loading) "正在读取档案…" else "角色不存在或已被删除") }
            else {
                item("base") {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlassCard(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                state.fields.forEach { field ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        AppText("${field.label}：${field.value.ifBlank { "未知" }}",
                                            modifier = Modifier.weight(1f).clickable {
                                                editKey = field.key; value = field.value
                                            })
                                        if (field.locked) SmallPlainButton(
                                            onClick = { send(ArchiveIntent.Edit(field.key, field.value, false)) },
                                            icon = Icons.Default.LockOpen,
                                            contentDescription = "解锁${field.label}",
                                        )
                                    }
                                }
                            }
                        }
                        GlassCard(modifier = Modifier.width(112.dp).fillMaxHeight()) {
                            Box(Modifier.fillMaxSize().clickable { showPortraitMenu = true }) {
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
                    val seen = (state.speechChapters + state.mentionOnlyChapters).sorted()
                    fun labelOf(index: Int) = state.chapterLabels[index] ?: "第${index + 1}章"
                    val meta = buildString {
                        append("${actor.storyStatus} · 发话 ${state.speechChapters.size} 章 · 仅提及 ${state.mentionOnlyChapters.size} 章")
                        if (seen.isNotEmpty()) append(" · 首次${labelOf(seen.first())} / 最近${labelOf(seen.last())}")
                        append(" · 更新由 ${actor.archiveUpdatedBy.ifBlank { "未整理" }}")
                    }
                    AppText(meta)
                    TinyClickableSettingItem(
                        title = "声线：${state.voice?.voiceTag?.ifBlank { null } ?: "未设置"}",
                        description = if (state.voice?.locked == true) "已锁定" else "",
                        onClick = { showVoice = true },
                    )
                    if (state.voice?.locked == true) TinyClickableSettingItem(
                        title = "解除声线锁",
                        onClick = { send(ArchiveIntent.Edit("voice", "", false)) },
                    )
                }
                if (state.archives.isNotEmpty()) item("archive-summary") { Section("档案综述") {
                    state.archives.forEach { entry ->
                        AppText(entry.title.ifBlank { entry.groupKey }, style = LegadoTheme.typography.titleSmall)
                        val sentences = runCatching { JSONArray(entry.sentencesJson) }.getOrNull()
                        if (sentences != null) {
                            for (i in 0 until sentences.length()) {
                                val row = sentences.optJSONObject(i) ?: continue
                                val text = row.optString("text").trim()
                                if (text.isEmpty()) continue
                                val ids = row.optJSONArray("evidenceIds")
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    AppText(text, modifier = Modifier.weight(1f))
                                    if (ids != null) {
                                        for (j in 0 until ids.length()) {
                                            val evidenceId = ids.optString(j).trim()
                                            if (evidenceId.isEmpty()) continue
                                            SmallPlainButton(
                                                onClick = { send(ArchiveIntent.OpenEvidence(evidenceId)) },
                                                text = "依据${j + 1}",
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } }
                item("alias") { Section("别名") {
                    state.aliases.forEach { alias ->
                        Record("${alias.surface} · ${alias.source}", delete = { send(ArchiveIntent.Suppress("alias:${alias.normalized}", alias.surface)) })
                    }
                    TinyClickableSettingItem(title = "新增别名", onClick = { value = ""; editKey = "alias" })
                } }
                item("timeline") { Section("特征与经历") {
                    if (state.attributes.isEmpty()) AppText("暂无")
                    state.attributes.forEach { row ->
                        val scope = if (row.fromChapter in state.mentionOnlyChapters) "仅提及" else "现场"
                        val rowLabel = state.chapterLabels[row.fromChapter] ?: "第${row.fromChapter + 1}章"
                        Record("$rowLabel · $scope · ${row.key}：${row.value}（${row.source}）",
                            open = row.evidenceId.takeIf(String::isNotBlank)?.let { id -> { send(ArchiveIntent.OpenEvidence(id)) } },
                            delete = { send(ArchiveIntent.Suppress(row.overrideKey(), row.value)) })
                    }
                } }
                item("relations") { Section("关系（本人物 → 对方）") {
                    if (state.relations.isEmpty()) AppText("暂无")
                    state.relations.forEach { row ->
                        val relLabel = state.chapterLabels[row.fromChapter] ?: "第${row.fromChapter + 1}章"
                        Record("$relLabel · ${row.relation} → ${row.targetText.ifBlank { "未定" }}",
                            open = row.targetCharacterId?.let { id -> { onOpenCharacter(id) } },
                            delete = { send(ArchiveIntent.Suppress(row.overrideKey(), row.targetText)) })
                        if (row.evidenceId.isNotBlank()) TinyClickableSettingItem(title = "查看原文依据", onClick = { send(ArchiveIntent.OpenEvidence(row.evidenceId)) })
                    }
                } }
                item("evidence-title") { AppText("原文证物", style = LegadoTheme.typography.titleSmall) }
                items(state.evidence, key = { it.id }) { row ->
                    GlassCard(modifier = Modifier.fillMaxWidth(), onClick = { send(ArchiveIntent.OpenEvidence(row.id)) }) {
                        Column(Modifier.padding(12.dp)) {
                            val evLabel = state.chapterLabels[row.sourceChapter - 1] ?: "第${row.sourceChapter}章"
                            AppText("$evLabel · 段${row.paragraphIndex + 1} · ${row.support}/${row.assertion}")
                            AppText(row.excerpt)
                        }
                    }
                }
                if (state.hasMore) item("more") { TinyClickableSettingItem(title = "加载更多证物", onClick = { send(ArchiveIntent.More) }) }
                item("decisions") { Section("身份裁决") {
                    if (state.decisions.isEmpty()) AppText("暂无")
                    state.decisions.forEach { decision ->
                        AppText("${decision.verdict.storageValue} · ${decision.reason}")
                        decision.evidenceIds.forEachIndexed { index, id ->
                            TinyClickableSettingItem(title = "依据 ${index + 1}", onClick = { send(ArchiveIntent.OpenEvidence(id)) })
                        }
                    }
                } }
                item("history") { Section("档案变更") {
                    if (state.events.isEmpty()) AppText("暂无")
                    state.events.forEach { event ->
                        AppText("${event.op} · ${event.source} · ${event.reason}${if (event.revertedBy.isNotBlank()) "（已撤销）" else ""}")
                        if (event.revertedBy.isBlank() && event.op in setOf("MERGE", "ATTACH")) {
                            TinyClickableSettingItem(title = if (event.op == "MERGE") "撤销这次合并" else "拆开挂错来源",
                                onClick = { send(ArchiveIntent.ConfirmEvent(event)) })
                        }
                    }
                } }
            }
        }
    }
    if (showPortraitMenu) {
        AppAlertDialog(show = true, title = "人物寸照", onDismissRequest = { showPortraitMenu = false },
            confirmText = "关闭", onConfirm = { showPortraitMenu = false }, content = {
                Column {
                    TinyClickableSettingItem(title = "从本地图库导入", onClick = {
                        showPortraitMenu = false
                        portraitPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    })
                    TinyClickableSettingItem(title = "AI 文生图（预留）", onClick = {
                        showPortraitMenu = false
                        showPortraitPlaceholder = true
                    })
                    if (state.portraitPath.isNotBlank()) TinyClickableSettingItem(
                        title = "移除当前寸照",
                        onClick = { showPortraitMenu = false; send(ArchiveIntent.ClearPortrait) },
                    )
                }
            })
    }
    if (showPortraitPlaceholder) {
        AppAlertDialog(show = true, title = "AI 文生图（预留）",
            text = "生图模型接口预留中；当前版本不会发网，也不会伪造生成成功。",
            onDismissRequest = { showPortraitPlaceholder = false },
            confirmText = "知道了", onConfirm = { showPortraitPlaceholder = false }, content = {})
    }
    editKey?.let { key ->
        AppAlertDialog(show = true, title = if (key == "alias") "新增别名" else "修改并锁定字段",
            onDismissRequest = { editKey = null }, confirmEnabled = value.isNotBlank() && !state.busy,
            onConfirm = {
                send(if (key == "alias") ArchiveIntent.AddAlias(value) else ArchiveIntent.Edit(key, value))
                editKey = null
            }, dismissText = "取消", onDismiss = { editKey = null }, content = {
                val choices = choicesFor(key)
                if (choices.isEmpty()) AppTextField(value = value, onValueChange = { value = it })
                else Column {
                    choices.forEach { option -> Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = value == option, onClick = { value = option }); AppText(option)
                    } }
                }
            })
    }
    if (actor != null) {
        val request = remember(actor) { VoiceTagPickRequest(actor.roleType, actor.gender, actor.ageBand, "选择并锁定声线") {
            send(ArchiveIntent.ChooseVoice(it)); showVoice = false
        } }
        VoiceTagPickerSheet(showVoice, request, vm.voicePool) { showVoice = false }
    }
    state.source?.let { preview ->
        val accent = LegadoTheme.colorScheme.primaryContainer
        AppAlertDialog(show = true, title = preview.label + if (preview.paragraph >= 0) " · 段${preview.paragraph + 1}" else "",
            onDismissRequest = { send(ArchiveIntent.CloseEvidence) },
            confirmText = if (preview.highlight != null) "查看剧本" else "关闭",
            onConfirm = {
                send(ArchiveIntent.CloseEvidence)
                if (preview.highlight != null) onOpenChapter(preview.chapter, preview.bookName, preview.bookUrl)
            }, content = {
                Column {
                    AppText(buildAnnotatedString {
                        append(preview.text)
                        preview.highlight?.let { addStyle(SpanStyle(background = accent), it.first, it.last + 1) }
                    })
                }
            })
    }
    state.confirmation?.let { confirmation ->
        var different by rememberSaveable(confirmation.event.id) { mutableStateOf(false) }
        AppAlertDialog(show = true, title = "确认恢复独立档案", text = confirmation.text,
            onDismissRequest = { send(ArchiveIntent.CancelEvent) }, confirmEnabled = !state.busy,
            onConfirm = { send(ArchiveIntent.ApplyEvent(different)) }, content = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = different, onCheckedChange = { different = it }); AppText("确认是不同人，防止再次合并")
                }
            })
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
