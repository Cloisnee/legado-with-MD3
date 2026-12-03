package io.legado.app.feature.characterdetail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Person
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import io.legado.app.data.entities.readaloud.RaUserOverrideEntity
import io.legado.app.data.repository.RaPlanARepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaCharacterGateway
import io.legado.app.domain.model.readaloud.v4.RaAttributeObservation
import io.legado.app.domain.model.readaloud.v4.RaCharacter
import io.legado.app.domain.model.readaloud.v4.RaCharacterAlias
import io.legado.app.domain.model.readaloud.v4.RaEvidence
import io.legado.app.domain.model.readaloud.v4.RaIdentityDecision
import io.legado.app.domain.model.readaloud.v4.RaRelationObservation
import io.legado.app.domain.model.readaloud.v4.RaVoiceProfile
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveHorizontalPadding
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.TinyClickableSettingItem
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import org.koin.core.context.GlobalContext

data class CharacterDetailUiState(
    val bookKey: String = "",
    val bookName: String = "",
    val bookUrl: String = "",
    val characterId: String = "",
    val character: RaCharacter? = null,
    val aliases: List<RaCharacterAlias> = emptyList(),
    val attributes: List<RaAttributeObservation> = emptyList(),
    val relations: List<RaRelationObservation> = emptyList(),
    val evidence: List<RaEvidence> = emptyList(),
    val decisions: List<RaIdentityDecision> = emptyList(),
    val voices: List<RaVoiceProfile> = emptyList(),
    val events: List<RaIdentityEventEntity> = emptyList(),
    val overrides: List<RaUserOverrideEntity> = emptyList(),
    val loading: Boolean = true,
)

class CharacterDetailViewModel : ViewModel() {

    private val characters by lazy { GlobalContext.get().get<RaCharacterGateway>() }
    private val builds by lazy { GlobalContext.get().get<RaBuildGateway>() }
    private val catalog by lazy { GlobalContext.get().get<ReadAloudCatalogRepository>() }
    private val planA by lazy { GlobalContext.get().get<RaPlanARepository>() }
    private val _state = MutableStateFlow(CharacterDetailUiState())
    val state = _state.asStateFlow()
    private val _effects = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    fun load(bookKey: String, characterId: String) {
        viewModelScope.launch {
            _state.update { it.copy(bookKey = bookKey, characterId = characterId, loading = true) }
            val character = runCatching { characters.character(characterId) }.getOrNull()
            if (character == null) {
                _state.update { it.copy(loading = false) }
                _effects.tryEmit("角色不存在或已被删除")
                return@launch
            }
            val book = runCatching { catalog.booksWithData().firstOrNull { it.bookKey == bookKey } }.getOrNull()
            val data = CharacterDetailUiState(
                bookKey = bookKey,
                bookName = book?.name.orEmpty(),
                bookUrl = book?.bookUrl.orEmpty(),
                characterId = characterId,
                character = character,
                aliases = runCatching { characters.aliasesOf(characterId) }.getOrDefault(emptyList()),
                attributes = runCatching { characters.attributesOf(characterId) }.getOrDefault(emptyList()),
                relations = runCatching { characters.relationsOf(characterId) }.getOrDefault(emptyList()),
                evidence = runCatching { builds.evidenceOfCharacter(bookKey, characterId, 500) }.getOrDefault(emptyList()),
                decisions = runCatching { characters.decisionsForCharacter(characterId) }.getOrDefault(emptyList()),
                voices = runCatching { characters.voiceProfilesOf(characterId) }.getOrDefault(emptyList()),
                events = runCatching { planA.events(bookKey, 500) }
                    .getOrDefault(emptyList())
                    .filter { it.sourceId == characterId || it.targetId == characterId || it.localId == characterId },
                overrides = runCatching { planA.overrides(bookKey, characterId) }.getOrDefault(emptyList()),
                loading = false,
            )
            _state.value = data
        }
    }

    fun overrideField(fieldKey: String, value: String, locked: Boolean = true) {
        val s = _state.value
        if (s.character == null) return
        viewModelScope.launch {
            planA.applyUserOverride(s.bookKey, s.characterId, fieldKey, value, deleted = false, locked = locked)
            when (fieldKey) {
                "name" -> characters.updateDisplayName(s.characterId, value)
                "roleType" -> characters.updateAttributes(s.characterId, value, s.character.gender, s.character.ageBand)
                "gender" -> characters.updateAttributes(s.characterId, s.character.roleType, value, s.character.ageBand)
                "ageBand" -> characters.updateAttributes(s.characterId, s.character.roleType, s.character.gender, value)
            }
            _effects.tryEmit("已保存并加锁")
            load(s.bookKey, s.characterId)
        }
    }

    fun setLock(fieldKey: String, locked: Boolean, currentValue: String) {
        val s = _state.value
        viewModelScope.launch {
            if (locked) {
                planA.applyUserOverride(s.bookKey, s.characterId, fieldKey, currentValue, deleted = false, locked = true)
            } else {
                planA.deleteOverride(s.bookKey, s.characterId, fieldKey)
            }
            _effects.tryEmit(if (locked) "字段已锁定" else "字段已解锁")
            load(s.bookKey, s.characterId)
        }
    }

    fun suppressFact(key: String) {
        val s = _state.value
        viewModelScope.launch {
            planA.applyUserOverride(s.bookKey, s.characterId, "fact:$key", "", deleted = true, locked = true,
                reason = "用户抑制错误事实")
            _effects.tryEmit("已抑制该条事实，原证物保留")
            load(s.bookKey, s.characterId)
        }
    }

    fun addAlias(alias: String) {
        val s = _state.value
        val name = alias.trim()
        if (name.isEmpty() || s.character == null) return
        viewModelScope.launch {
            characters.attachAliases(s.bookKey, s.characterId, listOf(name),
                s.character.firstChapter, "user")
            _effects.tryEmit("已添加别名")
            load(s.bookKey, s.characterId)
        }
    }

    fun removeAlias(alias: RaCharacterAlias) {
        val s = _state.value
        if (s.character == null) return
        viewModelScope.launch {
            val remain = s.aliases.filterNot { it.normalized == alias.normalized }.map { it.surface }
            characters.replaceAliases(s.bookKey, s.characterId, remain, s.character.firstChapter, "user")
            planA.applyUserOverride(s.bookKey, s.characterId, "alias:${alias.normalized}", alias.surface,
                deleted = true, locked = true, reason = "用户删除错误别名")
            _effects.tryEmit("已删除别名并留抑制记录")
            load(s.bookKey, s.characterId)
        }
    }

    fun undoMerge(sourceCharacterId: String) {
        val s = _state.value
        viewModelScope.launch {
            val ok = runCatching { characters.unmergeCharacter(sourceCharacterId) }.getOrDefault(false)
            if (ok) {
                planA.appendEvent(
                    RaIdentityEventEntity(
                        id = "ev_${System.currentTimeMillis()}_${sourceCharacterId.takeLast(6)}",
                        bookKey = s.bookKey,
                        op = "REVERT",
                        sourceId = sourceCharacterId,
                        targetId = s.characterId,
                        source = "USER",
                        reason = "用户撤销误合",
                    ),
                )
                _effects.tryEmit("已撤销合并并恢复双方归属")
                load(s.bookKey, s.characterId)
            } else {
                _effects.tryEmit("撤销失败：没有可恢复的合并快照")
            }
        }
    }

    fun updateVoiceTag(voiceTag: String) {
        val s = _state.value
        viewModelScope.launch {
            val profile = s.voices.firstOrNull { it.kind.storageValue == "DEFAULT" } ?: return@launch
            characters.updateVoiceProfileVoice(profile.id, voiceTag, "", "user")
            planA.applyUserOverride(s.bookKey, s.characterId, "voice:${profile.id}", voiceTag, deleted = false, locked = true)
            _effects.tryEmit("声线已锁定")
            load(s.bookKey, s.characterId)
        }
    }

    fun displayName(): String {
        val s = _state.value
        val override = s.overrides.firstOrNull { it.fieldKey == "name" && !it.deleted }
        return override?.value?.takeIf { it.isNotBlank() } ?: s.character?.displayName ?: ""
    }

    fun gender(): String = field("gender") ?: _state.value.character?.gender.orEmpty()

    fun ageBand(): String = field("ageBand") ?: _state.value.character?.ageBand.orEmpty()

    fun roleType(): String = field("roleType") ?: _state.value.character?.roleType.orEmpty()

    private fun field(key: String): String? =
        _state.value.overrides.firstOrNull { it.fieldKey == key && !it.deleted }?.value

    fun isLocked(key: String): Boolean =
        _state.value.overrides.any { it.fieldKey == key && it.locked }

    fun isSuppressed(vararg keys: String): Boolean =
        _state.value.overrides.any { it.deleted && it.fieldKey in keys }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CharacterDetailRouteScreen(
    bookKey: String,
    characterId: String,
    onBackClick: () -> Unit,
    onOpenChapter: (Int, String, String) -> Unit,
) {
    val context = LocalContext.current
    val vm: CharacterDetailViewModel = koinViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(bookKey, characterId) { vm.load(bookKey, characterId) }
    LaunchedEffect(Unit) { vm.effects.collect { context.toastOnUi(it) } }

    CharacterDetailScreen(
        state = state,
        displayName = vm.displayName(),
        gender = vm.gender(),
        ageBand = vm.ageBand(),
        roleType = vm.roleType(),
        isLocked = vm::isLocked,
        isSuppressed = vm::isSuppressed,
        onBack = onBackClick,
        onOpenChapter = onOpenChapter,
        onOverride = vm::overrideField,
        onLock = vm::setLock,
        onSuppress = vm::suppressFact,
        onAddAlias = vm::addAlias,
        onRemoveAlias = vm::removeAlias,
        onUndoMerge = vm::undoMerge,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CharacterDetailScreen(
    state: CharacterDetailUiState,
    displayName: String,
    gender: String,
    ageBand: String,
    roleType: String,
    isLocked: (String) -> Boolean,
    isSuppressed: (Array<out String>) -> Boolean,
    onBack: () -> Unit,
    onOpenChapter: (Int, String, String) -> Unit,
    onOverride: (String, String, Boolean) -> Unit,
    onLock: (String, Boolean, String) -> Unit,
    onSuppress: (String) -> Unit,
    onAddAlias: (String) -> Unit,
    onRemoveAlias: (RaCharacterAlias) -> Unit,
    onUndoMerge: (String) -> Unit,
) {
    var editKey by remember { mutableStateOf<String?>(null) }
    var editValue by remember { mutableStateOf("") }
    var aliasInput by remember { mutableStateOf("") }
    var showAlias by remember { mutableStateOf(false) }
    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()

    AppScaffold(
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = displayName.ifBlank { "角色档案" },
                subtitle = buildString {
                    append(gender.ifBlank { "未知" })
                    append(" · ").append(ageBand.ifBlank { "未知" })
                    append(" · ").append(roleType.ifBlank { "核心" })
                    append(" · ").append(state.character?.status?.storageValue.orEmpty())
                },
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    TopBarNavigationButton(onClick = onBack)
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).adaptiveHorizontalPadding(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item { SectionCard("基本档案") {
                FieldRow("主名", displayName, "name", isLocked("name"), onEdit = {
                    editKey = "name"; editValue = displayName
                }, onLock = onLock)
                FieldRow("类型", roleType, "roleType", isLocked("roleType"), onEdit = {
                    editKey = "roleType"; editValue = roleType
                }, onLock = onLock)
                FieldRow("性别", gender, "gender", isLocked("gender"), onEdit = {
                    editKey = "gender"; editValue = gender
                }, onLock = onLock)
                FieldRow("年龄", ageBand, "ageBand", isLocked("ageBand"), onEdit = {
                    editKey = "ageBand"; editValue = ageBand
                }, onLock = onLock)
                AppText("首次/最后出现：第${(state.character?.firstChapter ?: 0) + 1}章 / 第${(state.character?.lastChapter ?: 0) + 1}章 · 出场 ${state.character?.appearanceCount ?: 0} 次",
                    style = LegadoTheme.typography.bodySmall, color = LegadoTheme.colorScheme.onSurfaceVariant)
                val voice = state.voices.firstOrNull { it.kind.storageValue == "DEFAULT" }
                AppText("声线：${voice?.voiceTag?.ifBlank { "未设置" } ?: "未设置"}${if (voice?.locked == true) "（已锁）" else ""}",
                    style = LegadoTheme.typography.bodySmall)
            } }

            item { SectionCard("别名（可逐条删除并留抑制）") {
                if (state.aliases.isEmpty()) AppText("（无）", style = LegadoTheme.typography.bodySmall)
                state.aliases.forEach { alias ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppText(alias.surface, modifier = Modifier.weight(1f), style = LegadoTheme.typography.bodyMedium)
                        AppText(alias.source, style = LegadoTheme.typography.labelSmall,
                            color = LegadoTheme.colorScheme.onSurfaceVariant)
                        SmallPlainButton(onClick = { onRemoveAlias(alias) }, icon = Icons.Default.Delete,
                            contentDescription = "删除别名")
                    }
                }
                TinyClickableSettingItem(title = "＋ 新增别名", onClick = { aliasInput = ""; showAlias = true })
            } }

            item { SectionCard("按章特征 / 关系 / 经历") {
                val attrs = state.attributes.filterNot { isSuppressed(arrayOf("fact:${it.evidenceId}", "fact:${it.id}")) }
                if (attrs.isEmpty() && state.relations.isEmpty()) AppText("（暂无）", style = LegadoTheme.typography.bodySmall)
                attrs.forEach { attr ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            AppText("第${attr.fromChapter + 1}章 · ${attr.key}：${attr.value}",
                                style = LegadoTheme.typography.bodyMedium)
                            AppText("来源 ${attr.source}${attr.evidenceId.takeIf { it.isNotBlank() }?.let { " · 证物 $it" } ?: ""}",
                                style = LegadoTheme.typography.labelSmall,
                                color = LegadoTheme.colorScheme.onSurfaceVariant)
                        }
                        SmallPlainButton(onClick = { onSuppress(attr.evidenceId.ifBlank { attr.id }) },
                            icon = Icons.Default.Delete, contentDescription = "抑制")
                    }
                }
                state.relations.forEach { relation ->
                    AppText("第${relation.fromChapter + 1}章 · ${relation.relation}：${relation.targetText}",
                        style = LegadoTheme.typography.bodyMedium)
                }
            } }

            item { SectionCard("原文证物（点按跳到章节）") {
                if (state.evidence.isEmpty()) AppText("（暂无）", style = LegadoTheme.typography.bodySmall)
                state.evidence.forEach { evidence ->
                    if (isSuppressed(arrayOf("fact:${evidence.id}"))) return@forEach
                    GlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onOpenChapter(evidence.sourceChapter - 1, state.bookName, state.bookUrl) },
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            AppText("第${evidence.sourceChapter}章 · 段${evidence.paragraphIndex + 1} · ${evidence.type.storageValue}",
                                style = LegadoTheme.typography.labelSmall, color = LegadoTheme.colorScheme.onSurfaceVariant)
                            AppText("“${evidence.excerpt}”", style = LegadoTheme.typography.bodyMedium,
                                maxLines = 4, overflow = TextOverflow.Ellipsis)
                            AppText("定位 ${evidence.locator} · 分级 ${evidence.support} · 断言 ${evidence.assertion}",
                                style = LegadoTheme.typography.labelSmall,
                                color = LegadoTheme.colorScheme.onSurfaceVariant)
                            SmallPlainButton(onClick = { onSuppress(evidence.id) }, icon = Icons.Default.Delete,
                                contentDescription = "抑制该事实")
                        }
                    }
                }
            } }

            item { SectionCard("身份裁决") {
                if (state.decisions.isEmpty()) AppText("（暂无）", style = LegadoTheme.typography.bodySmall)
                state.decisions.take(20).forEach { decision ->
                    AppText("${decision.verdict.storageValue} · 置信 ${"%.2f".format(decision.confidence)} · ${decision.reason.take(80)}",
                        style = LegadoTheme.typography.bodySmall)
                }
            } }

            item { SectionCard("合并与撤销记录") {
                if (state.events.isEmpty()) AppText("（暂无）", style = LegadoTheme.typography.bodySmall)
                state.events.take(30).forEach { event ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            AppText("${event.op} · ${event.source} · ${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(event.createdAt))}",
                                style = LegadoTheme.typography.bodySmall)
                            if (event.reason.isNotBlank()) AppText(event.reason, style = LegadoTheme.typography.labelSmall,
                                color = LegadoTheme.colorScheme.onSurfaceVariant)
                        }
                        if (event.op == "MERGE" && event.targetId == state.characterId && event.sourceId.isNotBlank()) {
                            SmallPlainButton(onClick = { onUndoMerge(event.sourceId) },
                                icon = Icons.Default.Close, contentDescription = "撤销合并")
                        }
                    }
                }
            } }
        }
    }

    if (editKey != null) {
        AppAlertDialog(
            title = "修改字段",
            show = true,
            onDismissRequest = { editKey = null },
            onConfirm = {
                onOverride(requireNotNull(editKey), editValue.trim(), true)
                editKey = null
            },
            content = {
                AppTextField(value = editValue, onValueChange = { editValue = it })
            },
        )
    }
    AppModalBottomSheet(show = showAlias, onDismissRequest = { showAlias = false }, title = "新增别名") {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            AppTextField(value = aliasInput, onValueChange = { aliasInput = it })
            TinyClickableSettingItem(title = "保存", onClick = {
                onAddAlias(aliasInput); showAlias = false
            })
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AppText(title, style = LegadoTheme.typography.titleSmall)
            content()
        }
    }
}

@Composable
private fun FieldRow(
    title: String,
    value: String,
    key: String,
    locked: Boolean,
    onEdit: () -> Unit,
    onLock: (String, Boolean, String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            AppText(title, style = LegadoTheme.typography.bodySmall, color = LegadoTheme.colorScheme.onSurfaceVariant)
            AppText(value.ifBlank { "未知" }, style = LegadoTheme.typography.bodyMedium)
        }
        SmallPlainButton(onClick = onEdit, icon = Icons.Default.Edit, contentDescription = "编辑")
        SmallPlainButton(onClick = { onLock(key, !locked, value) },
            icon = if (locked) Icons.Default.LockOpen else Icons.Default.Lock,
            contentDescription = if (locked) "解锁" else "加锁")
    }
}

