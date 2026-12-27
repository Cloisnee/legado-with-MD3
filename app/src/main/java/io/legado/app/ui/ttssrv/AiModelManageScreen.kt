package io.legado.app.ui.ttssrv

import io.legado.app.ui.widget.components.settingItem.LocalWrapSettingText
import androidx.compose.runtime.CompositionLocalProvider

import io.legado.app.data.repository.VoiceSynthPlatforms
import io.legado.app.data.repository.FetchedModel
import io.legado.app.help.readaloud.voice.VoiceDesignRouteState
import io.legado.app.help.readaloud.voice.VoiceDesignRouteResolver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.saveable.rememberSaveable

import android.app.Application
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.runtime.Stable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.data.repository.AiModelEntry
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.AiModelsConfig
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.AiModelTestCategory
import io.legado.app.data.repository.AiModelModalityClassifier
import io.legado.app.data.repository.TestResult
import io.legado.app.data.repository.AiThinkingMode
import io.legado.app.data.repository.AudioSynthPlatforms
import io.legado.app.data.repository.ImageSynthPlatforms
import io.legado.app.data.repository.AiStageAssignments
import io.legado.app.ui.widget.components.settingItem.TinySwitchSettingItem
import org.koin.compose.koinInject
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.widget.components.ActionItem
import io.legado.app.ui.widget.components.AppFloatingActionButton
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.DraggableSelectionHandler
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.SelectionBottomBar
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.card.SelectionItemCardContent
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.icon.AppIcons
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenu
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenuItem
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.TinyClickableSettingItem
import io.legado.app.ui.widget.components.settingItem.TinyDropdownSettingItem
import io.legado.app.ui.widget.components.tabRow.AppTabRow
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AI 服务 · 模型管理（对齐真身 MD3 / 书源管理交互）：
 *  - 两标签页（可左右滑动）：模型库 / 模型分配
 *  - 长按卡片 → 底部 SelectionBottomBar（书源管理同款：全选/反选/删除/⋮）
 *  - 选择上下文：厂商 / 模型 / 阶段队列，互不越界
 *  - 测试标签与延迟数据持久化；添加模型默认关闭
 */
@Composable
fun AiModelManageRouteScreen(onBackClick: () -> Unit, onNavigateToReadAloudSettings: () -> Unit, openAllocation: Boolean) {
    val context = LocalContext.current
    AiModelManageScreen(
        app = context.applicationContext as Application,
        onBack = onBackClick,
        onNavigateToReadAloudSettings = onNavigateToReadAloudSettings, openAllocation = openAllocation,
    )
}

@Stable
internal sealed interface TestUi {
    data object Untested : TestUi
    data object Testing : TestUi
    data class Pass(val latencyMs: Long) : TestUi
    data class Warn(val label: String) : TestUi
    data class Fail(val message: String) : TestUi
}

private val providerKinds = linkedMapOf(
    "chat" to "文本分析厂商", "voice_design" to "声音设计平台", "voice_clone" to "声音克隆平台",
    "audio" to "音频合成平台", "image" to "图像合成平台",
)

private val STAGE_CARDS = listOf(
    "stage1" to "1 · 人物建卡与修订",
    "stage2" to "2 · 历史人物卡比对",
    "stage3" to "3 · 闭集话语归属",
    "audioDirector" to "4 · 视听规划（声音设计 + 分镜头）",
    "synthVoiceDesign" to "合成 · 声音设计（VoiceDesign）",
    "synthVoiceClone" to "合成 · 声音克隆（VoiceClone）",
    "synthSfx" to "合成 · 音效",
    "synthBgm" to "合成 · BGM",
    "synthAmb" to "合成 · 环境声",
    "synthPortrait" to "合成 · 人物立绘",
    "synthStoryboard" to "合成 · 分镜场景图",
)

/** 关闭思考方式 → 下拉显示文案 */
private val THINKING_MODE_LABELS = linkedMapOf(
    AiThinkingMode.AUTO to "自动检测",
    AiThinkingMode.NONE to "不发送（不干预）",
)

private fun stageTitle(key: String?): String =
    STAGE_CARDS.firstOrNull { it.first == key }?.second ?: "阶段"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiModelManageScreen(app: Application, onBack: () -> Unit,
    onNavigateToReadAloudSettings: () -> Unit = {}, openAllocation: Boolean = false,
) {
    val resolver = koinInject<VoiceDesignRouteResolver>()
    val route by resolver.states.collectAsStateWithLifecycle(VoiceDesignRouteState.Disabled)
    val context = LocalContext.current
    val repo = koinInject<AiModelRepository>()
    val scope = rememberCoroutineScope()

    var cfg by remember { mutableStateOf<AiModelsConfig?>(null) }
    var tab by rememberSaveable { mutableStateOf(if (openAllocation) 1 else 0) }

    // 模型库：选择上下文（vendor / model）
    var libCtx by remember { mutableStateOf<String?>(null) }
    var selVendors by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selModels by remember { mutableStateOf<Set<String>>(emptySet()) }
    val modelLibListState = rememberLazyListState() // B13：模型库拖选条
    var modelScopeVendor by remember { mutableStateOf<String?>(null) }
    /** 模型库选择作用域：chat / audio（长按所在分区；全选/反选不越界） */
    var libScopeKind by remember { mutableStateOf<String?>(null) }
    val expandedVendors = remember { mutableStateMapOf<String, Boolean>() }
    val vendorQueries = remember { mutableStateMapOf<String, String>() }
    val showAllModalities = remember { mutableStateMapOf<String, Boolean>() }
    var errorDetail by remember { mutableStateOf<String?>(null) }
    var batchProgress by remember { mutableStateOf("") }
    val testInflight = remember { mutableStateMapOf<String, Boolean>() }

    // 厂商编辑
    var vendorSheet by remember { mutableStateOf(false) }
    var veId by remember { mutableStateOf("") }
    var veName by remember { mutableStateOf("") }
    var veBase by remember { mutableStateOf("") }
    var veKey by remember { mutableStateOf("") }
    var veProtocol by remember { mutableStateOf("openai") }
    var veKind by remember { mutableStateOf("chat") }
    var veVoice by remember { mutableStateOf("auto") }
    var vePlatform by remember { mutableStateOf("custom") }
    var veImg2Img by remember { mutableStateOf(true) }
    var veManualModel by remember { mutableStateOf("") }
    var veMaxConcurrency by remember { mutableStateOf(1) }

    // 模型分配：阶段队列选择上下文
    var expandedStages by remember { mutableStateOf<Set<String>>(emptySet()) }
    var addStageKey by remember { mutableStateOf<String?>(null) }
    var quotaTarget by remember { mutableStateOf<AiModelEntry?>(null) }
    var qAttempts by remember { mutableStateOf("2") }
    var qValidate by remember { mutableStateOf("2") }
    var qTimeoutSec by remember { mutableStateOf("120") }
    var qThinkingMode by remember { mutableStateOf(AiThinkingMode.AUTO) }
    var showQuotaMenu by remember { mutableStateOf(false) }
    var queueCtx by remember { mutableStateOf<String?>(null) }
    var selQueue by remember { mutableStateOf<Set<String>>(emptySet()) }

    var confirmBulkDel by remember { mutableStateOf(false) }
    var showTopMenu by remember { mutableStateOf(false) }
    var confirmImport by remember { mutableStateOf(false) }

    fun reload() {
        scope.launch { cfg = repo.load() }
    }

    LaunchedEffect(Unit) { reload() }

    val libActive = selVendors.isNotEmpty() || selModels.isNotEmpty()
    val queueActive = queueCtx != null && selQueue.isNotEmpty()
    val selActive = libActive || queueActive

    fun clearSel() {
        libCtx = null
        selVendors = emptySet()
        selModels = emptySet()
        modelScopeVendor = null
        libScopeKind = null
        queueCtx = null
        selQueue = emptySet()
    }

    fun switchTab(t: Int) {
        tab = t
        clearSel()
    }

    fun stageIds(c: AiModelsConfig, key: String) = c.stages.queue(key)

    // ---------------- 选择操作（上下文隔离） ----------------

    fun selectAllCurrent() {
        val c = cfg ?: return
        when (tab) {
            0 -> when (libCtx) {
                "vendor" -> {
                    val kind = libScopeKind
                    selVendors = c.providers
                        .filter { kind == null || it.kind == kind }
                        .map { it.id }
                        .toSet()
                }
                "model" -> {
                    val pid = modelScopeVendor
                    val kind = libScopeKind
                    val scope = c.models
                        .filter { m ->
                            (pid == null || m.providerId == pid) &&
                                (kind == null ||
                                    c.providers.firstOrNull { it.id == m.providerId }?.kind == kind)
                        }
                        .map { it.id }
                        .toSet()
                    selModels = selModels + scope
                }
            }

            1 -> {
                val key = queueCtx ?: return
                selQueue = stageIds(c, key).toSet()
            }
        }
    }

    fun invertCurrent() {
        val c = cfg ?: return
        when (tab) {
            0 -> when (libCtx) {
                "vendor" -> {
                    val kind = libScopeKind
                    val scope = c.providers
                        .filter { kind == null || it.kind == kind }
                        .map { it.id }
                        .toSet()
                    selVendors = scope - selVendors
                }
                "model" -> {
                    val pid = modelScopeVendor
                    val kind = libScopeKind
                    val scope = c.models
                        .filter { m ->
                            (pid == null || m.providerId == pid) &&
                                (kind == null ||
                                    c.providers.firstOrNull { it.id == m.providerId }?.kind == kind)
                        }
                        .map { it.id }
                        .toSet()
                    selModels = (selModels - scope) + (scope - selModels)
                }
            }

            1 -> {
                val key = queueCtx ?: return
                selQueue = stageIds(c, key).toSet() - selQueue
            }
        }
    }

    fun deleteSelected() {
        val c = cfg ?: return
        when (tab) {
            0 -> confirmBulkDel = true
            1 -> {
                val key = queueCtx ?: return
                val newQ = stageIds(c, key).filterNot { it in selQueue }
                scope.launch {
                    repo.updateStage(key, newQ)
                    selQueue = emptySet()
                    queueCtx = null
                    reload()
                }
            }
        }
    }

    fun moveSelectedTopBottom(toTop: Boolean) {
        val c = cfg ?: return
        scope.launch {
            when (tab) {
                0 -> when (libCtx) {
                    "vendor" -> {
                        val vendors = c.providers.filter { it.id in selVendors }
                        (if (toTop) vendors.reversed() else vendors).forEach {
                            repo.moveProvider(it.id, toTop)
                        }
                    }

                    "model" -> {
                        val models = c.models.filter { it.id in selModels }
                        (if (toTop) models.reversed() else models).forEach {
                            repo.moveModel(it.id, toTop)
                        }
                    }
                }

                1 -> {
                    val key = queueCtx ?: return@launch
                    val queue = stageIds(c, key)
                    val sel = queue.filter { it in selQueue }
                    val rest = queue.filterNot { it in selQueue }
                    repo.updateStage(key, if (toTop) sel + rest else rest + sel)
                }
            }
            reload()
        }
    }

    fun openVendorEdit(p: AiProvider?) {
        veId = p?.id.orEmpty()
        veName = p?.name.orEmpty()
        veBase = p?.baseUrl.orEmpty()
        veKey = p?.apiKey.orEmpty()
        veProtocol = p?.protocol ?: "openai"
        veVoice = p?.voiceProtocol ?: "auto"
        veImg2Img = p?.supportsImg2Img ?: true
        veManualModel = ""
        veKind = p?.kind ?: "chat"
        vePlatform = p?.platform.orEmpty().ifBlank { "custom" }
        veMaxConcurrency = p?.maxConcurrency?.coerceIn(1, 8) ?: 1
        vendorSheet = true
    }

    fun saveVendor() {
        if (veName.isBlank() || veBase.isBlank()) {
            context.toastOnUi("名称 / BaseUrl 不能为空")
            return
        }
        val isNew = veId.isBlank()
        val manualModel = veManualModel.trim()
        val draft = AiProvider(
            id = veId,
            name = veName.trim(),
            baseUrl = veBase.trim(),
            apiKey = veKey.trim(),
            voiceProtocol = veVoice,
            protocol = veProtocol,
            kind = veKind,
            supportsImg2Img = veImg2Img,
            platform = if (veKind != "chat") vePlatform else "",
            maxConcurrency = veMaxConcurrency.coerceIn(1, 8),
        )
        vendorSheet = false
        scope.launch {
            val id = repo.upsertProvider(draft)
            if (id == null) {
                context.toastOnUi("保存失败")
                return@launch
            }
            if (VoiceSynthPlatforms.isVoice(draft.kind)) {
                val stored = repo.load().providers.firstOrNull { it.id == id } ?: return@launch
                val builtIn = VoiceSynthPlatforms.templates(stored.kind).find { it.id == VoiceSynthPlatforms.resolve(stored)?.id }?.models.orEmpty()
                val names = (builtIn + manualModel).filter { it.isNotBlank() }.distinct().map { FetchedModel(it, "audio") }
                val added = repo.addModelsFromProvider(id, names)
                reload()
                context.toastOnUi(if (added > 0) "已添加 $added 个候选 · 未验证合成" else "已保存")
                return@launch
            }
            if (draft.kind == "image" && manualModel.isNotBlank()) {
                if (!repo.confirmImageModel(id, manualModel)) context.toastOnUi("模型保存失败")
            }
            reload()
            if (isNew) {
                context.toastOnUi("已保存，正在拉取模型…")
                repo.fetchProviderModels(draft.copy(id = id))
                    .onSuccess { list ->
                        val n = repo.addModelsFromProvider(id, list)
                        context.toastOnUi(
                            if (n > 0) "拉取到 ${list.size} 个模型（未测试，请先测试通过）"
                            else "拉取成功：无新增（共 ${list.size} 个）"
                        )
                        reload()
                    }
                    .onFailure { context.toastOnUi("拉取失败：${it.localizedMessage}") }
            } else {
                context.toastOnUi("已保存")
            }
        }
    }

    /** 重新拉取厂商模型列表（协议请求，分析/音频平台一致） */
    fun refetchModels(p: AiProvider) {
        scope.launch {
            context.toastOnUi("正在重新拉取…")
            repo.fetchProviderModels(p)
                .onSuccess { list ->
                    val n = repo.addModelsFromProvider(p.id, list)
                    context.toastOnUi("拉取完成，新增 $n 个")
                    reload()
                }
                .onFailure { context.toastOnUi("拉取失败：${it.localizedMessage}") }
        }
    }

    suspend fun testOneNow(m: AiModelEntry, p: AiProvider) {
        if (testInflight[m.id] == true) return
        testInflight[m.id] = true
        try {
            val result = if (p.kind == "audio") {
                val probe = AudioSynthPlatforms.probeProvider(p)
                TestResult(probe.ok, probe.latencyMs, probe.message, probe.category)
            } else repo.testModel(m, p)
            if (p.kind == "audio" || p.kind == "image") {
                val status = AiModelTestCategory.label(result.category)
                val summary = "${p.name} · ${m.name} → $status（${result.latencyMs}ms）"
                AppLog.putAudioVisual("【视听·引擎】测试：" + if (p.apiKey.isBlank()) summary else summary.replace(p.apiKey, "***"))
            }
            repo.updateModelTest(m.id, result.ok, result.latencyMs, result.message, result.category, if (io.legado.app.data.repository.VoiceSynthPlatforms.isVoice(p.kind)) m to p else null)
            cfg = repo.load()
        } finally {
            testInflight.remove(m.id)
        }
    }

    fun testOne(m: AiModelEntry, p: AiProvider) {
        scope.launch { testOneNow(m, p) }
    }

    fun testSelected() {
        if (batchProgress.isNotBlank()) return
        val c = cfg ?: return
        val selected = c.models.filter { it.id in selModels }
        scope.launch {
            try {
                selected.forEachIndexed { index, model ->
                    batchProgress = "批量测试 ${index + 1}/${selected.size}"
                    c.providers.firstOrNull { it.id == model.providerId }?.let { testOneNow(model, it) }
                }
            } finally { batchProgress = "" }
        }
    }

    // ---------------- 界面 ----------------

    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()

    // B10.4.2·U9：模型配置导出 / 导入（SAF）
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = runCatching {
                    val json = repo.exportJson()
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(json.toByteArray())
                        } ?: error("无法写入目标文件")
                    }
                }.isSuccess
                context.toastOnUi(if (ok) "已导出模型与分配" else "导出失败")
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val text = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)
                            ?.bufferedReader()?.use { it.readText() }
                    }
                }.getOrNull()
                if (text.isNullOrBlank()) {
                    context.toastOnUi("读取文件为空或失败")
                } else {
                    val (ok, msg) = repo.importJson(text)
                    context.toastOnUi(msg)
                    if (ok) reload()
                }
            }
        }
    }

    AppScaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = when {
                    libActive -> "已选 ${if (libCtx == "vendor") selVendors.size else selModels.size} 项"
                    queueActive -> "已选 ${selQueue.size} 项"
                    else -> "模型管理"
                },
                useCharMode = selActive,
                subtitle = "模型库 / 模型分配",
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    if (selActive) {
                        TopBarNavigationButton(
                            onClick = { clearSel() },
                            imageVector = AppIcons.Close,
                            contentDescription = "取消选择",
                        )
                    } else {
                        TopBarNavigationButton(onClick = onBack)
                    }
                },
                actions = {
                    if (!selActive) {
                    Box {
                        TopBarActionButton(
                            onClick = { showTopMenu = true },
                            imageVector = AppIcons.MoreVert,
                            contentDescription = "导出 / 导入",
                        )
                        RoundDropdownMenu(
                            expanded = showTopMenu,
                            onDismissRequest = { showTopMenu = false },
                        ) {
                            RoundDropdownMenuItem(
                                text = "导出模型与分配",
                                onClick = {
                                    showTopMenu = false
                                    exportLauncher.launch("ai_models.json")
                                },
                            )
                            RoundDropdownMenuItem(
                                text = "导入模型与分配",
                                onClick = {
                                    showTopMenu = false
                                    confirmImport = true
                                },
                            )
                        }
                    }
                    }
                },
                bottomContent = {
                    AppTabRow(
                        tabTitles = listOf("模型库", "模型分配"),
                        selectedTabIndex = tab,
                        onTabSelected = { t -> switchTab(t) },
                        isScrollable = false,
                    )
                },
            )
        },
        floatingActionButton = {
            if (tab == 0 && !selActive) {
                AppFloatingActionButton(
                    onClick = { openVendorEdit(null) },
                    icon = Icons.Default.Add,
                    tooltipText = "添加服务商",
                )
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize()) {
            when (tab) {
                0 -> ModelLibraryPage(
                    config = cfg,
                    listState = modelLibListState,
                    libActive = libActive,
                    libCtx = libCtx,
                    selVendors = selVendors,
                    selModels = selModels,
                    expandedVendors = expandedVendors,
                    vendorQueries = vendorQueries,
                    showAllModalities = showAllModalities,
                    onToggleModalities = { id -> showAllModalities[id] = showAllModalities[id] != true },
                    testInflight = testInflight,
                    contentPaddingTop = padding.calculateTopPadding(),
                    contentPaddingBottom = padding.calculateBottomPadding(),
                    onVendorClick = { p ->
                        if (libActive) {
                            if (libCtx == "vendor") {
                                selVendors = if (p.id in selVendors) {
                                    selVendors - p.id
                                } else {
                                    selVendors + p.id
                                }
                            }
                        } else {
                            expandedVendors[p.id] = !(expandedVendors[p.id] ?: false)
                            if (expandedVendors[p.id] == false) vendorQueries[p.id] = ""
                        }
                    },
                    onVendorLongClick = { p ->
                        if (!libActive) {
                            libCtx = "vendor"
                            libScopeKind = p.kind
                            selVendors = setOf(p.id)
                            selModels = emptySet()
                        } else if (libCtx == "vendor") {
                            selVendors = if (p.id in selVendors) selVendors - p.id else selVendors + p.id
                        }
                    },
                    onToggleExpand = { id ->
                        expandedVendors[id] = !(expandedVendors[id] ?: false)
                        if (expandedVendors[id] == false) vendorQueries[id] = ""
                    },
                    onModelClick = { m ->
                        if (libActive) {
                            if (libCtx == "model") {
                                selModels = if (m.id in selModels) {
                                    selModels - m.id
                                } else {
                                    selModels + m.id
                                }
                            }
                        } else if (m.testOk == false && !m.testMessage.isNullOrBlank()) {
                            errorDetail = m.testMessage
                        }
                    },
                    onModelLongClick = { m ->
                        if (!libActive) {
                            libCtx = "model"
                            libScopeKind =
                                cfg?.providers?.firstOrNull { it.id == m.providerId }?.kind ?: "chat"
                            selModels = setOf(m.id)
                            selVendors = emptySet()
                            modelScopeVendor = m.providerId
                        } else if (libCtx == "model") {
                            selModels = if (m.id in selModels) selModels - m.id else selModels + m.id
                        }
                    },
                    onQueryChange = { id, q -> vendorQueries[id] = q },
                    onTestModel = { m, p -> testOne(m, p) },
                )

                1 -> AllocationPage(
                    route = route, onSettings = onNavigateToReadAloudSettings,
                    config = cfg,
                    expandedStages = expandedStages,
                    queueCtx = queueCtx,
                    selQueue = selQueue,
                    onSelQueueChange = { selQueue = it },
                    contentPaddingTop = padding.calculateTopPadding(),
                    contentPaddingBottom = padding.calculateBottomPadding(),
                    onToggleExpand = { key ->
                        expandedStages = if (key in expandedStages) {
                            expandedStages - key
                        } else {
                            expandedStages + key
                        }
                    },
                    onOpenAddSheet = { key -> addStageKey = key },
                    onQueueItemClick = { key, id ->
                        if (queueCtx == key && selQueue.isNotEmpty()) {
                            val next = if (id in selQueue) selQueue - id else selQueue + id
                            selQueue = next
                            if (next.isEmpty()) queueCtx = null
                        } else {
                            val c = cfg
                            val m = c?.models?.firstOrNull { it.id == id }
                            if (m != null) {
                                quotaTarget = m
                                qAttempts = m.requestAttempts.toString()
                                qValidate = m.validateRetries.toString()
                                qTimeoutSec = (m.timeoutMs / 1000L).toString()
                                qThinkingMode = m.effectiveThinkingMode
                            }
                        }
                    },
                    onQueueItemLongClick = { key, id ->
                        if (queueCtx != key || selQueue.isEmpty()) {
                            queueCtx = key
                            selQueue = setOf(id)
                        } else {
                            val next = if (id in selQueue) selQueue - id else selQueue + id
                            selQueue = next
                            if (next.isEmpty()) queueCtx = null
                        }
                    },
                )
            }

            // 书源管理同款底部操作条（长按后出现）
            if (selActive) {
                val primaryText = if (tab == 0) "删除" else "移除"
                val secondary = buildList {
                    if (tab == 0 && libCtx == "vendor") {
                        val target = cfg?.providers?.firstOrNull { it.id in selVendors }
                        add(ActionItem("编辑服务商", Icons.Default.Edit) {
                            if (selVendors.size == 1 && target != null) {
                                openVendorEdit(target)
                            } else {
                                context.toastOnUi("请只选择一个服务商再编辑")
                            }
                        })
                        add(ActionItem("重新拉取模型", Icons.Default.Refresh) {
                            if (selVendors.size == 1 && target != null) {
                                refetchModels(target)
                            } else {
                                context.toastOnUi("请只选择一个服务商再拉取")
                            }
                        })
                    }
                    if (tab == 0 && libCtx == "model") {
                        add(ActionItem(batchProgress.ifBlank { "批量测试" }, Icons.Default.Refresh) { testSelected() })
                    }
                    add(ActionItem("置顶", Icons.Default.VerticalAlignTop) { moveSelectedTopBottom(true) })
                    add(ActionItem("置底", Icons.Default.VerticalAlignBottom) { moveSelectedTopBottom(false) })
                }
                SelectionBottomBar(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 12.dp),
                    onSelectAll = { selectAllCurrent() },
                    onSelectInvert = { invertCurrent() },
                    primaryAction = ActionItem(primaryText, Icons.Default.Delete) { deleteSelected() },
                    secondaryActions = secondary,
                )
            }

            // B15：厂商选择模式 —— 左侧 60dp 拖选条（拖选厂商大卡片；B33：按分区作用域不越界）
            if (tab == 0 && libCtx == "vendor" && selVendors.isNotEmpty()) {
                DraggableSelectionHandler(
                    listState = modelLibListState,
                    items = cfg?.providers.orEmpty()
                        .filter { libScopeKind == null || it.kind == libScopeKind },
                    selectedIds = selVendors,
                    onSelectionChange = { selVendors = it },
                    idProvider = { it.id },
                    resolveIds = { raw ->
                        val s = raw as? String
                        if (s != null && s.startsWith("vendor_") && !s.startsWith("vendor_search_")) {
                            val id0 = s.removePrefix("vendor_")
                            val kind0 = cfg?.providers?.firstOrNull { it.id == id0 }?.kind
                            if (libScopeKind == null || kind0 == libScopeKind) setOf(id0) else emptySet()
                        } else {
                            emptySet()
                        }
                    },
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(60.dp)
                        .align(Alignment.TopStart),
                )
            } else if (tab == 0 && libCtx == "model" && selModels.isNotEmpty()) {
                // B13：模型选择模式 —— 模型行=单条、厂商行=整块（B33：按分区作用域不越界）
                fun kindOfModel(id0: String): String? {
                    val pid0 = cfg?.models?.firstOrNull { it.id == id0 }?.providerId ?: return null
                    return cfg?.providers?.firstOrNull { it.id == pid0 }?.kind
                }

                DraggableSelectionHandler(
                    listState = modelLibListState,
                    items = cfg?.models.orEmpty().filter { m ->
                        libScopeKind == null ||
                            cfg?.providers?.firstOrNull { it.id == m.providerId }?.kind == libScopeKind
                    },
                    selectedIds = selModels,
                    onSelectionChange = { selModels = it },
                    idProvider = { it.id },
                    resolveIds = { raw ->
                        val s = raw as? String
                        when {
                            s == null -> emptySet()
                            s.startsWith("model_") -> {
                                val id0 = s.removePrefix("model_")
                                val k = kindOfModel(id0)
                                if (libScopeKind == null || k == libScopeKind) setOf(id0) else emptySet()
                            }
                            s.startsWith("vendor_") && !s.startsWith("vendor_search_") -> {
                                val pid0 = s.removePrefix("vendor_")
                                val k = cfg?.providers?.firstOrNull { it.id == pid0 }?.kind
                                if (libScopeKind == null || k == libScopeKind) {
                                    cfg?.models.orEmpty()
                                        .filter { it.providerId == pid0 }
                                        .map { it.id }.toSet()
                                } else {
                                    emptySet()
                                }
                            }
                            else -> emptySet()
                        }
                    },
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(60.dp)
                        .align(Alignment.TopStart),
                )
            }
        }
    }

    ModelTestErrorDialog(
        message = errorDetail,
        onDismiss = { errorDetail = null },
        onCopy = { text ->
            context.getSystemService(android.content.ClipboardManager::class.java)
                ?.setPrimaryClip(android.content.ClipData.newPlainText("模型测试报错", text))
            context.toastOnUi("已复制报错")
        },
    )

    // ---------------- 厂商添加/编辑（P1.5：套 RuleEditSheet 模板——顶左 ✕ / 顶右 ⋮ / 右下浮动保存） ----------------
    AppModalBottomSheet(
        animateContentSize = false,
        show = vendorSheet,
        onDismissRequest = { vendorSheet = false },
        title = if (veId.isBlank()) "添加服务商" else "编辑服务商",
        startAction = {
            MediumTonalButton(
                onClick = { vendorSheet = false },
                icon = Icons.Default.Close,
                contentDescription = stringResource(R.string.close),
            )
        },
        endAction = {
            // P1.5.1：按甲方要求——右上角 ⋮ 仅占位（不做功能）；「保存并拉取模型」由右下角保存按钮承担
            MediumTonalButton(
                onClick = {},
                icon = Icons.Default.MoreVert,
                contentDescription = stringResource(R.string.more_menu),
            )
        },
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 120.dp),
            ) {
                AppTextField(
                    value = veName,
                    onValueChange = { veName = it },
                    modifier = Modifier.fillMaxWidth(),
                    backgroundColor = LegadoTheme.colorScheme.surface,
                    label = "名称",
                    singleLine = true,
                )
                Spacer(modifier = Modifier.height(8.dp))
                AppTextField(
                    value = veBase,
                    onValueChange = { veBase = it },
                    modifier = Modifier.fillMaxWidth(),
                    backgroundColor = LegadoTheme.colorScheme.surface,
                    label = "BaseUrl（如 https://api.xxx.com/v1）",
                    singleLine = true,
                )
                Spacer(modifier = Modifier.height(8.dp))
                AppTextField(
                    value = veKey,
                    onValueChange = { veKey = it },
                    modifier = Modifier.fillMaxWidth(),
                    backgroundColor = LegadoTheme.colorScheme.surface,
                    label = "API Key",
                    singleLine = true,
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (veId.isNotBlank()) {
                    val kind = providerKinds[veKind].orEmpty()
                    AppText("类型 · $kind（已锁定）", modifier = Modifier.padding(12.dp))
                } else TinyDropdownSettingItem(
                    title = "类型",
                    selectedValue = veKind,
                    displayEntries = providerKinds.values.toTypedArray(),
                    entryValues = providerKinds.keys.toTypedArray(),
                    onValueChange = { next ->
                        if (next != veKind) {
                            veVoice = "auto"; veKind = next; vePlatform = "custom"; veManualModel = ""; veProtocol = "openai"
                            veKey = ""; veBase = ""; veName = ""
                        }
                    },
                )
                if (VoiceSynthPlatforms.isVoice(veKind)) {
                    val templates = VoiceSynthPlatforms.templates(veKind)
                    TinyDropdownSettingItem(
                        title = "${providerKinds[veKind]}模板", selectedValue = vePlatform,
                        displayEntries = templates.map { it.name }.toTypedArray(), entryValues = templates.map { it.id }.toTypedArray(),
                        description = templates.find { it.id == vePlatform }?.models?.joinToString(" · "),
                        onValueChange = { id ->
                            val template = templates.first { it.id == id }
                            if (veBase != template.baseUrl) veKey = ""
                            veVoice = "auto"; vePlatform = id; veBase = template.baseUrl; veName = template.name; veManualModel = ""
                        },
                    )
                    cfg?.let { snapshot ->
                        VoiceTemplateEditor(snapshot, veKind, veBase, vePlatform, veManualModel, veVoice,
                            onChoose = { veVoice = it },
                            onRead = { repo.readVoiceTemplate(it, veKind) },
                            onCommit = { value, remove -> repo.commitTemplate(snapshot, value, remove).also { reload() } })
                    }
                }
                if (veKind == "image") {
                    val templates = ImageSynthPlatforms.templates
                    TinyDropdownSettingItem(
                        title = "图像平台模板",
                        selectedValue = vePlatform,
                        displayEntries = templates.map { it.name }.toTypedArray(),
                        entryValues = templates.map { it.id }.toTypedArray(),
                        onValueChange = { id ->
                            val template = templates.first { it.id == id }
                            vePlatform = id
                            if (template.baseUrl.isNotEmpty()) {
                                if (veBase != template.baseUrl) veKey = ""
                                veBase = template.baseUrl
                                veName = template.name
                            }
                            veProtocol = template.protocol
                            veImg2Img = template.img2Img
                        },
                    )
                    TinySwitchSettingItem(title = "支持图生图", checked = veImg2Img, onCheckedChange = { veImg2Img = it })
                }
                if (veKind == "image" || VoiceSynthPlatforms.isVoice(veKind)) {
                    AppTextField(value = veManualModel, onValueChange = { veManualModel = it },
                        modifier = Modifier.fillMaxWidth(), backgroundColor = LegadoTheme.colorScheme.surface,
                        label = "手动添加模型 ID（可选）", singleLine = true)
                }
                if (!VoiceSynthPlatforms.isVoice(veKind)) TinyDropdownSettingItem(
                    title = "协议",
                    selectedValue = veProtocol,
                    displayEntries = arrayOf("OpenAI 兼容", "Google", "Claude"),
                    entryValues = arrayOf("openai", "google", "claude"),
                    description = "决定 拉取模型 / 测试 的请求方式（兼容 OpenAI / Claude / Google）",
                    onValueChange = { veProtocol = it },
                )
                TinyDropdownSettingItem(
                    title = "最大并发数",
                    selectedValue = veMaxConcurrency.toString(),
                    displayEntries = (1..8).map { "$it 路" }.toTypedArray(),
                    entryValues = (1..8).map(Int::toString).toTypedArray(),
                    description = "同一服务商同时进行的 AI 请求数；前台分析会抢占后台批次",
                    onValueChange = { veMaxConcurrency = it.toIntOrNull()?.coerceIn(1, 8) ?: 1 },
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
            ) {
                AppFloatingActionButton(
                    onClick = { saveVendor() },
                    tooltipText = stringResource(R.string.action_save),
                    icon = Icons.Default.Save,
                )
            }
        }
    }

    // ---------------- 模型分配 · 添加模型（数字顺序 + 二次点击取消） ----------------
    val addKey = addStageKey
    AppModalBottomSheet(
        animateContentSize = false,
        show = addKey != null,
        onDismissRequest = { addStageKey = null },
        title = "添加模型 · ${stageTitle(addKey)}",
    ) {
        val c = cfg
        if (c != null && addKey != null) {
            val queue = stageIds(c, addKey)
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                AppText(
                    text = "点击顺序 = 失败后的轮换顺序；再点一次取消",
                    style = LegadoTheme.typography.labelSmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
                val kind = AiStageAssignments.kindFor(addKey)
                var any = false
                c.providers.forEach { p ->
                    if (p.kind != kind) return@forEach
                    val models = c.models.filter { it.providerId == p.id && (it.testOk == true || (io.legado.app.data.repository.VoiceSynthPlatforms.isVoice(p.kind) && it.testOk == null && it.enabled)) && AiModelModalityClassifier.matches(it, p) }
                    if (models.isNotEmpty()) {
                        any = true
                        AppText(
                            text = "— ${p.name} —",
                            style = LegadoTheme.typography.labelSmall,
                            color = LegadoTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                        models.forEach { m ->
                            val idx = queue.indexOf(m.id)
                            TinyClickableSettingItem(
                                title = m.name,
                                description = m.modelId,
                                trailingContent = {
                                    if (idx >= 0) NumberBadge(idx + 1)
                                },
                                onClick = {
                                    scope.launch {
                                        val newQ = if (idx >= 0) {
                                            queue.filterNot { it == m.id }
                                        } else {
                                            queue + m.id
                                        }
                                        repo.updateStage(addKey, newQ)
                                        reload()
                                    }
                                },
                            )
                        }
                    }
                }
                if (!any) {
                    TinyClickableSettingItem(
                        title = "暂无已通过测试的模型，请先在「模型库」点击测试通过后再分配",
                        onClick = {},
                    )
                }
            }
        }
    }

    // ---------------- 模型分配 · 次数设置（P1.6.2：套 RuleEditSheet 模板——顶左 ✕ / 顶右 ⋮（恢复默认）/ 右下浮动保存） ----------------
    AppModalBottomSheet(
        animateContentSize = false,
        show = quotaTarget != null,
        onDismissRequest = { quotaTarget = null },
        title = "模型设置：${quotaTarget?.name.orEmpty()}",
        startAction = {
            MediumTonalButton(
                onClick = { quotaTarget = null },
                icon = Icons.Default.Close,
                contentDescription = stringResource(R.string.close),
            )
        },
        endAction = {
            Box {
                MediumTonalButton(
                    onClick = { showQuotaMenu = true },
                    icon = Icons.Default.MoreVert,
                    contentDescription = stringResource(R.string.more_menu),
                )
                RoundDropdownMenu(
                    expanded = showQuotaMenu,
                    onDismissRequest = { showQuotaMenu = false },
                ) { dismiss ->
                    RoundDropdownMenuItem(
                        text = "恢复默认",
                        onClick = {
                            dismiss()
                            qAttempts = "2"
                            qValidate = "2"
                            qTimeoutSec = "120"
                            qThinkingMode = AiThinkingMode.AUTO
                        },
                    )
                }
            }
        },
    ) {
        val quotaIsAudio = quotaTarget?.let { m ->
            cfg?.providers?.firstOrNull { it.id == m.providerId }?.kind != "chat"
        } ?: false
        Box(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 120.dp),
            ) {
                AppTextField(
                    value = qAttempts,
                    onValueChange = { qAttempts = it },
                    modifier = Modifier.fillMaxWidth(),
                    backgroundColor = LegadoTheme.colorScheme.surface,
                    label = "响应尝试次数（含首次，1～5）",
                    singleLine = true,
                )
                Spacer(modifier = Modifier.height(8.dp))
                AppTextField(
                    value = qValidate,
                    onValueChange = { qValidate = it },
                    modifier = Modifier.fillMaxWidth(),
                    backgroundColor = LegadoTheme.colorScheme.surface,
                    label = "校验重试次数（首次校验失败后，0～5）",
                    singleLine = true,
                )
                Spacer(modifier = Modifier.height(8.dp))
                AppTextField(
                    value = qTimeoutSec,
                    onValueChange = { qTimeoutSec = it },
                    modifier = Modifier.fillMaxWidth(),
                    backgroundColor = LegadoTheme.colorScheme.surface,
                    label = "空闲超时（秒，0=不限时）",
                    singleLine = true,
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (quotaIsAudio) {
                    AppText(
                        text = "校验只检查媒体能否使用，不评判听感或画风。空闲超时只计算等待数据的时间。",
                        style = LegadoTheme.typography.labelSmall,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                } else {
                    TinyDropdownSettingItem(
                        title = "关闭思考方式",
                        selectedValue = qThinkingMode,
                        displayEntries = THINKING_MODE_LABELS.values.toTypedArray(),
                        entryValues = THINKING_MODE_LABELS.keys.toTypedArray(),
                        description = "自动检测会在测通时选择可用的关闭参数；不发送则由模型自行决定",
                        onValueChange = { qThinkingMode = AiThinkingMode.normalize(it) },
                    )
                }
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
            ) {
                AppFloatingActionButton(
                    onClick = {
                        val m = quotaTarget
                        if (m != null) {
                            val isAudio = quotaIsAudio
                            val attempts = (qAttempts.toIntOrNull() ?: 2).coerceIn(1, 5)
                            val validate = (qValidate.toIntOrNull() ?: 2).coerceIn(0, 5)
                            val seconds = qTimeoutSec.trim().toLongOrNull()
                            if (seconds == null || (seconds != 0L && seconds !in 5L..3600L)) {
                                context.toastOnUi("请输入 0 或 5～3600 秒")
                                return@AppFloatingActionButton
                            }
                            val timeoutMs = seconds * 1000L
                            val thinkingMode = AiThinkingMode.normalize(qThinkingMode)
                            scope.launch {
                                val newM = if (isAudio) {
                                    m.copy(requestAttempts = attempts, validateRetries = validate, timeoutMs = timeoutMs)
                                } else {
                                    m.copy(
                                        requestAttempts = attempts,
                                        validateRetries = validate,
                                        timeoutMs = timeoutMs,
                                        thinkingMode = thinkingMode,
                                    )
                                }
                                if (repo.upsertModel(newM)) {
                                    if (quotaTarget == m) quotaTarget = null
                                    context.toastOnUi("已保存")
                                    reload()
                                } else {
                                    context.toastOnUi("保存失败，请检查存储后重试")
                                }
                            }
                        }
                    },
                    tooltipText = stringResource(R.string.action_save),
                    icon = Icons.Default.Save,
                )
            }
        }
    }

    // ---------------- 导入确认 ----------------
    AppAlertDialog(
        show = confirmImport,
        onDismissRequest = { confirmImport = false },
        title = "导入模型与分配",
        text = "导入将覆盖当前的服务商 / 模型 / 阶段队列配置，确认？",
        confirmText = "选择文件",
        onConfirm = {
            confirmImport = false
            importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
        },
        dismissText = "取消",
        onDismiss = { confirmImport = false },
    )

    // ---------------- 删除确认 ----------------
    AppAlertDialog(
        show = confirmBulkDel,
        onDismissRequest = { confirmBulkDel = false },
        title = "删除所选",
        text = if (libCtx == "vendor") {
            "将删除所选服务商（含其全部模型），确认？"
        } else {
            "将删除所选模型，确认？"
        },
        confirmText = "删除",
        onConfirm = {
            confirmBulkDel = false
            scope.launch {
                if (libCtx == "vendor") {
                    selVendors.forEach { repo.deleteProvider(it) }
                } else {
                    selModels.forEach { repo.deleteModel(it) }
                }
                clearSel()
                context.toastOnUi("已删除")
                reload()
            }
        },
        dismissText = "取消",
        onDismiss = { confirmBulkDel = false },
    )
}

// ============================================================
// 模型库页
// ============================================================

@Composable
internal fun ModelLibraryPage(
    config: AiModelsConfig?,
    listState: LazyListState,
    libActive: Boolean,
    libCtx: String?,
    selVendors: Set<String>,
    selModels: Set<String>,
    expandedVendors: MutableMap<String, Boolean>,
    vendorQueries: MutableMap<String, String>,
    showAllModalities: MutableMap<String, Boolean>,
    onToggleModalities: (String) -> Unit,
    testInflight: MutableMap<String, Boolean>,
    contentPaddingTop: androidx.compose.ui.unit.Dp,
    contentPaddingBottom: androidx.compose.ui.unit.Dp,
    onVendorClick: (AiProvider) -> Unit,
    onVendorLongClick: (AiProvider) -> Unit,
    onToggleExpand: (String) -> Unit,
    onModelClick: (AiModelEntry) -> Unit,
    onModelLongClick: (AiModelEntry) -> Unit,
    onQueryChange: (String, String) -> Unit,
    onTestModel: (AiModelEntry, AiProvider) -> Unit,
) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = adaptiveContentPadding(
            top = contentPaddingTop + 8.dp,
            bottom = contentPaddingBottom + 120.dp,
        ),
    ) {
        if (config == null) {
            item { TinyClickableSettingItem(title = "加载中…", onClick = {}) }
            return@LazyColumn
        }
        if (config.providers.isEmpty()) {
            item {
                TinyClickableSettingItem(
                    title = "还没有服务商",
                    description = "点右下角 ＋ 添加（保存后自动拉取模型列表）",
                    onClick = {},
                )
            }
        }
        // 分组按分配顺序固定展示。
        // 原实现依赖「同 kind 相邻」推断分组，一旦 providers 顺序交错（新增服务商追加到末尾、
        // 或删除中间条目）就会重复产出同一个 LazyColumn key，触发 IllegalArgumentException 崩溃。
        providerKinds.forEach { (vKind, vTitle) ->
            val kindProviders = config.providers.filter {
                it.kind == vKind
            }
            item(key = "sec_$vKind") { SectionTitle(vTitle) }
            if (kindProviders.isNotEmpty()) {
                kindProviders.forEach { p ->
                    item(key = "vendor_${p.id}") {
                        val models = config.models.filter { it.providerId == p.id &&
                            (showAllModalities[p.id] == true || AiModelModalityClassifier.matches(it, p)) }
                        val passedCount = models.count { it.testOk == true }
                        val expanded = expandedVendors[p.id] == true
                        val vSelActive = libActive && libCtx == "vendor"
                        val vSelected = p.id in selVendors
                        val rotation by animateFloatAsState(
                            targetValue = if (expanded) 0f else -90f,
                            label = "vendorArrow",
                        )
                        GlassCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            cornerRadius = 12.dp,
                            containerColor = if (vSelected) {
                                LegadoTheme.colorScheme.secondaryContainer
                            } else {
                                LegadoTheme.colorScheme.surfaceContainer
                            },
                            onClick = { onVendorClick(p) },
                            onLongClick = { onVendorLongClick(p) },
                        ) {
                            SelectionItemCardContent(
                                title = p.name,
                                subtitle = "共 ${models.size} 个模型 · ${p.protocol}",
                                inSelectionMode = vSelActive,
                                isSelected = vSelected,
                                trailingAction = {
                                    CountTag(passedCount, models.size)
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowDown,
                                        contentDescription = if (expanded) "收起" else "展开",
                                        modifier = Modifier
                                            .rotate(rotation)
                                            .clickable { onToggleExpand(p.id) }
                                            .padding(4.dp),
                                    )
                                },
                            )
                        }
                    }
                    if (expandedVendors[p.id] == true) {
                        item(key = "vendor_search_${p.id}") {
                            SearchBar(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp),
                                query = vendorQueries[p.id].orEmpty(),
                                onQueryChange = { q -> onQueryChange(p.id, q) },
                                placeholder = "搜索 ${p.name} 的模型",
                                shape = RoundedCornerShape(12.dp),
                                autoFocus = false,
                            )
                        }
                        val providerModels = config.models.filter { it.providerId == p.id }
                        val hiddenCount = providerModels.count { !AiModelModalityClassifier.matches(it, p) }
                        if (hiddenCount > 0) {
                            item(key = "modality_${p.id}") {
                                TinyClickableSettingItem(
                                    title = if (showAllModalities[p.id] == true)
                                        "已显示全部模型（含 $hiddenCount 个其他类型） · 仅看当前类型"
                                    else "已隐藏 $hiddenCount 个其他类型模型 · 显示全部",
                                    onClick = { onToggleModalities(p.id) },
                                )
                            }
                        }
                        val all = providerModels.filter { showAllModalities[p.id] == true || AiModelModalityClassifier.matches(it, p) }
                        val q = vendorQueries[p.id].orEmpty()
                        val filtered = if (q.isBlank()) {
                            all
                        } else {
                            all.filter {
                                it.name.contains(q, ignoreCase = true) ||
                                    it.modelId.contains(q, ignoreCase = true)
                            }
                        }
                        items(filtered, key = { "model_${it.id}" }) { m ->
                            val testState = when {
                                testInflight[m.id] == true -> TestUi.Testing
                                m.testOk == true -> TestUi.Pass(m.testLatencyMs ?: 0L)
                                m.testOk == false && AiModelTestCategory.isWarning(m.effectiveTestCategory) ->
                                    TestUi.Warn(if (m.effectiveTestCategory == AiModelTestCategory.QUOTA) "余额不足" else "限流")
                                m.testOk == false -> TestUi.Fail(m.testMessage.orEmpty())
                                else -> TestUi.Untested
                            }
                            val mSelActive = libActive && libCtx == "model"
                            val mSelected = m.id in selModels
                            GlassCard(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp),
                                cornerRadius = 12.dp,
                                containerColor = if (mSelected) {
                                    LegadoTheme.colorScheme.secondaryContainer
                                } else {
                                    LegadoTheme.colorScheme.surfaceContainer
                                },
                                onClick = { onModelClick(m) },
                                onLongClick = { onModelLongClick(m) },
                            ) {
                                SelectionItemCardContent(
                                    title = m.name + when (val s = testState) {
                                        is TestUi.Pass -> " · ${s.latencyMs}ms"
                                        else -> ""
                                    },
                                    supportingContent = {
                                        Column {
                                            AppText(m.modelId, style = LegadoTheme.typography.bodySmall,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            val verdict = m.testMessage?.takeIf { m.testOk != null && it.isNotBlank() }
                                            verdict?.let {
                                                AppText(if (m.testOk == false) "$it · 点按查看完整原因" else it,
                                                    color = when {
                                                        m.testOk == true -> Color(0xFF2E7D32)
                                                        AiModelTestCategory.isWarning(m.effectiveTestCategory) -> Color(0xFFAD7100)
                                                        else -> LegadoTheme.colorScheme.error
                                                    },
                                                    style = LegadoTheme.typography.bodySmall,
                                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    },
                                    isEnabled = true,
                                    inSelectionMode = mSelActive,
                                    isSelected = mSelected,
                                    trailingAction = if (libActive) null else {
                                        {
                                            TestChip(testState) { onTestModel(m, p) }

                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

    }
}

@Composable
private fun CountTag(passed: Int, total: Int) {
    val active = passed > 0
    val bg = if (active) {
        LegadoTheme.colorScheme.primary.copy(alpha = 0.16f)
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
            .padding(end = 4.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        AppText(
            text = "$passed/$total 已通过",
            style = LegadoTheme.typography.labelSmall,
            color = fg,
        )
    }
}

@Composable
private fun NumberBadge(number: Int) {
    Box(
        modifier = Modifier
            .padding(end = 4.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(LegadoTheme.colorScheme.primary)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        AppText(
            text = "$number",
            style = LegadoTheme.typography.labelSmall,
            color = LegadoTheme.colorScheme.onPrimary,
        )
    }
}

@Composable
internal fun TestChip(state: TestUi, onClick: () -> Unit) {
    val (icon, tint, label) = when (state) {
        is TestUi.Untested -> Triple(
            Icons.Default.RadioButtonUnchecked,
            LegadoTheme.colorScheme.onSurfaceVariant,
            "测试",
        )

        is TestUi.Testing -> Triple(
            Icons.Default.RadioButtonUnchecked,
            LegadoTheme.colorScheme.primary,
            "测试中",
        )

        is TestUi.Pass -> Triple(
            Icons.Default.CheckCircle,
            Color(0xFF2E7D32),
            "${state.latencyMs}ms",
        )

        is TestUi.Warn -> Triple(Icons.Default.Warning, Color(0xFFAD7100), state.label)
        is TestUi.Fail -> Triple(
            Icons.Default.ErrorOutline,
            Color(0xFFC62828),
            "失败",
        )
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = state != TestUi.Testing, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = "测试",
            tint = tint,
            modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(4.dp))
        AppText(
            text = label,
            style = LegadoTheme.typography.labelSmall,
            color = tint,
        )
    }
}

// ============================================================
// 模型分配页（文本分析 / 图像生成 / 背景音乐与音效 合页）
// ============================================================

@Composable
private fun AllocationPage(
    route: VoiceDesignRouteState, onSettings: () -> Unit,
    config: AiModelsConfig?,
    expandedStages: Set<String>,
    queueCtx: String?,
    selQueue: Set<String>,
    contentPaddingTop: androidx.compose.ui.unit.Dp,
    contentPaddingBottom: androidx.compose.ui.unit.Dp,
    onToggleExpand: (String) -> Unit,
    onOpenAddSheet: (String) -> Unit,
    onQueueItemClick: (String, String) -> Unit,
    onQueueItemLongClick: (String, String) -> Unit,
    onSelQueueChange: (Set<String>) -> Unit,
) {
    val listState = rememberLazyListState()
    Box(modifier = Modifier.fillMaxSize()) {
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = adaptiveContentPadding(
            top = contentPaddingTop + 8.dp,
            bottom = contentPaddingBottom + 120.dp,
        ),
    ) {
        if (config == null) {
            item { TinyClickableSettingItem(title = "加载中…", onClick = {}) }
            return@LazyColumn
        }
        val byId = config.models.associateBy { it.id }

        STAGE_CARDS.forEach { (key, title) ->
            val section = when (key) {
                "stage1" -> "剧本生成中枢"
                "synthVoiceDesign" -> "核心角色 · 声音设计与合成（可选）"
                "synthSfx" -> "音频合成（可选）"
                "synthPortrait" -> "图像合成（可选）"
                else -> null
            }
            if (section != null) item(key = "section_$key") { SectionTitle(section) }
            if (key == "synthVoiceDesign") item(key = "voice-route") { VoiceRouteHint(route, false, onSettings) }
            val queue = config.stages.queue(key)
            val voiceStage = key == "synthVoiceDesign" || key == "synthVoiceClone"
            item(key = "stage_$key") {
                val expanded = key in expandedStages
                val rotation by animateFloatAsState(
                    targetValue = if (expanded) 0f else -90f,
                    label = "stageArrow",
                )
                GlassCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    cornerRadius = 12.dp,
                    containerColor = LegadoTheme.colorScheme.surfaceContainer,
                    onClick = { onOpenAddSheet(key) },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            AppText(
                                text = title,
                                style = LegadoTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            AppText(
                                text = when {
                                    key in config.invalidVoiceStages -> "配置已变更，请重选模型"
                                    queue.isEmpty() && voiceStage -> "未配置模型，点此选择"
                                    queue.isEmpty() -> "未配置模型（点卡片添加；失败时走兜底策略）"
                                    else -> queue.joinToString(" → ") { id ->
                                        val m = byId[id]
                                        val p = config.providers.firstOrNull { it.id == m?.providerId }
                                        if (voiceStage && m != null && p != null) {
                                            val protocol = VoiceSynthPlatforms.resolve(p, m.modelId)?.label ?: "协议失效"
                                            voiceAssignmentLabel(p.name, protocol, m.modelId) + " · " + m.quotaLabel()
                                        } else m?.let { "${it.name} · ${it.quotaLabel()}" } ?: id
                                    }
                                },
                                style = LegadoTheme.typography.bodySmall,
                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                                maxLines = if (voiceStage) Int.MAX_VALUE else 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (queue.isNotEmpty()) {
                            CountTag(queue.count { byId[it]?.testOk == true }, queue.size)
                        }
                        Icon(
                            imageVector = Icons.Default.KeyboardArrowDown,
                            contentDescription = if (expanded) "收起" else "展开",
                            modifier = Modifier
                                .rotate(rotation)
                                .clickable { onToggleExpand(key) }
                                .padding(4.dp),
                        )
                    }
                }
            }
            if (key in expandedStages) {
                items(queue, key = { "q_${key}_$it" }) { modelId ->
                    val m = byId[modelId]
                    val thisCtx = queueCtx == key
                    val selected = thisCtx && modelId in selQueue
                    val index = queue.indexOf(modelId) + 1
                    GlassCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        cornerRadius = 12.dp,
                        containerColor = if (selected) {
                            LegadoTheme.colorScheme.secondaryContainer
                        } else {
                            LegadoTheme.colorScheme.surfaceContainer
                        },
                        onClick = { onQueueItemClick(key, modelId) },
                        onLongClick = { onQueueItemLongClick(key, modelId) },
                    ) {
                        SelectionItemCardContent(
                            title = "$index. ${m?.name ?: modelId}",
                            subtitle = m?.let { "${it.modelId} · ${it.quotaLabel()}" },
                            inSelectionMode = thisCtx && selQueue.isNotEmpty(),
                            isSelected = selected,
                        )
                    }
                }
            }
        }

    }
        val ctx0 = queueCtx
        if (ctx0 != null && selQueue.isNotEmpty()) {
            val queueForCtx0 = config?.stages?.queue(ctx0).orEmpty()
            DraggableSelectionHandler(
                listState = listState,
                items = queueForCtx0,
                selectedIds = selQueue.map { "q_${ctx0}_$it" }.toSet(),
                onSelectionChange = { ids0 ->
                    onSelQueueChange(
                        ids0.mapNotNull { raw ->
                            val str0 = raw as? String ?: return@mapNotNull null
                            if (str0.startsWith("q_${ctx0}_")) str0.removePrefix("q_${ctx0}_") else null
                        }.toSet()
                    )
                },
                idProvider = { "q_${ctx0}_$it" },
                resolveIds = { raw ->
                    // 只认「本舞台」的模型行；划过舞台卡/标题等行一律跳过（空集=不参与），
                    // 否则会把非模型 key 混进选集、甚至把选集清空导致拖选条消失。
                    val str0 = raw as? String
                    if (str0 != null && str0.startsWith("q_${ctx0}_")) {
                        setOf(str0.removePrefix("q_${ctx0}_"))
                    } else {
                        emptySet()
                    }
                },
                modifier = Modifier
                    .fillMaxHeight()
                    .width(60.dp)
                    .align(Alignment.TopStart),
            )
        }
        }

}

@Composable
private fun SectionTitle(text: String) {
    AppText(
        text = text,
        style = LegadoTheme.typography.titleSmall,
        color = LegadoTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp),
    )
}
@Composable
internal fun ModelTestErrorDialog(message: String?, onDismiss: () -> Unit, onCopy: (String) -> Unit) {
    AppAlertDialog(
        show = message != null,
        onDismissRequest = onDismiss,
        title = "完整测试原因",
        text = null,
        content = { Box(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            SelectionContainer { AppText(message.orEmpty()) }
        } },
        confirmText = "复制报错",
        onConfirm = { message?.let(onCopy) },
        dismissText = "关闭",
        onDismiss = onDismiss,
    )
}

/** 两页共用运行时路由状态，不另推断用户选择或写死厂商组合。 */
@Composable
internal fun VoiceRouteHint(state: VoiceDesignRouteState, inSettings: Boolean, navigate: () -> Unit) {
    val (title, description, tint) = when (state) {
        VoiceDesignRouteState.Invalid -> Triple("模型分配已失效", "请检查协议与凭据后重新选择模型", Color(0xFFE9AC29))
        VoiceDesignRouteState.Disabled -> Triple("朗读设置中尚未开启 AI 声音设计", "当前使用核心音色池", Color.Gray)
        is VoiceDesignRouteState.CloneOnly -> Triple("${state.cloneName} · 仅克隆", "已有本地参考音的角色可继续朗读；新人需配置声音设计模型", Color(0xFFE9AC29))
        VoiceDesignRouteState.MissingDesignModel -> Triple("尚未配置声音设计模型", "初次选角使用核心音色池；已绑定专属声线不换声", Color(0xFFE9AC29))
        is VoiceDesignRouteState.MissingCloneModel -> Triple("${state.designName} 仅产出本地参考音",
            "请为「声音克隆」配一个克隆模型；已绑定专属声线不换声", Color(0xFFE9AC29))
        is VoiceDesignRouteState.LocalRefAndClone -> Triple("协议已选 · 未验证合成 · 本地参考音 + 克隆模式",
            "${state.designName} 设计参考音，${state.cloneName} 克隆出声。核心人形建卡后设计，非人形有台词时才设计。", Color(0xFF348AF7))
        is VoiceDesignRouteState.CloudIdDirect -> Triple("协议已选 · 未验证合成 · 云端 ID 直出",
            "${state.designName} 设计并合成台词，无需另配克隆模型。删书后按占用情况释放云端声线。", Color(0xFF9562E5))
    }
    val link = when {
        !inSettings -> "前往朗读设置${if (state == VoiceDesignRouteState.Disabled) "开启" else ""} →"
        state is VoiceDesignRouteState.LocalRefAndClone || state is VoiceDesignRouteState.CloudIdDirect -> "调整模型搭配 →"
        else -> "前往模型分配配置 →"
    }
    CompositionLocalProvider(LocalWrapSettingText provides true) {
        TinyClickableSettingItem(title = title, description = "$description\n$link", color = tint.copy(alpha = .18f), onClick = navigate)
    }
}


@Composable
internal fun VoiceTemplateEditor(
    snapshot: AiModelsConfig, kind: String, base: String, platform: String, model: String, selected: String,
    onChoose: (String) -> Unit,
    onRead: suspend (android.net.Uri) -> io.legado.app.data.repository.VoiceTemplate,
    onCommit: suspend (io.legado.app.data.repository.VoiceTemplate, Boolean) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    var pending by remember(kind, snapshot.configRevision) { mutableStateOf<io.legado.app.data.repository.VoiceTemplate?>(null) }
    var removing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    val user = snapshot.voiceTemplates.filter { it.kind == kind }
    val provider = AiProvider("", "", base, "", kind = kind, platform = platform, voiceProtocol = selected,
        voiceTemplate = user.find { it.id == selected })
    val detected = VoiceSynthPlatforms.resolve(provider, model.trim().ifBlank { null })
    val options = listOf("auto" to "自动识别") + VoiceSynthPlatforms.templates(kind).filterNot { it.id == "custom" }.map { it.id to it.name } +
        user.map { it.id to it.name }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) scope.launch {
            busy = true
            try {
                val t = onRead(uri)
                require(snapshot.voiceTemplates.none { it.id == t.id && it.kind != kind }) { "$.kind：同 ID 模板类型冲突" }
                issue = ""; removing = false; pending = t
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { issue = if (e is IllegalArgumentException) e.message.orEmpty() else "无法读取 JSON，请重新授权" }
            finally { busy = false }
        }
    }
    CompositionLocalProvider(LocalWrapSettingText provides true) {
        TinyDropdownSettingItem(title = "协议", selectedValue = selected,
            displayEntries = options.map { it.second }.toTypedArray(), entryValues = options.map { it.first }.toTypedArray(),
            description = detected?.let { "${it.label} · ${if (it.cloud) "支持云端复用" else "本地参考音"} · 未验证合成\n${it.base}" }
                ?: "协议未识别或模型不匹配，请选择协议或导入 JSON", onValueChange = onChoose)
        TinyClickableSettingItem(title = "协议模板 · 导入 JSON", description = issue.ifBlank { "仅预览，不连接平台。合成可能收费，列模型不代表已验证合成。" },
            onClick = { if (!busy) picker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) })
        user.forEach { t -> TinyClickableSettingItem(title = "移除「${t.name}」", description = "${t.id} · ${t.method} ${t.path}",
            onClick = { if (!busy) { removing = true; pending = t } }) }
    }
    pending?.let { t ->
        val overwrite = snapshot.voiceTemplates.any { it.id == t.id && it != t }
        val affected = snapshot.providers.filter { it.voiceProtocol == t.id }.joinToString("、") { it.name }.ifBlank { "无" }
        val action = if (removing) "移除" else if (overwrite) "覆盖" else "保存"
        val cancel = { if (!busy) pending = null }
        AppAlertDialog(show = true, onDismissRequest = cancel, title = "${action}协议模板？",
            text = "${t.name} · ${t.kind}\n${t.id}\n${t.method} ${t.path} · ${t.auth} → ${t.mode}\n探测：${t.probe ?: "无"}\n由绑定平台决定实际目标。" +
                if (removing || overwrite) "相关分配将失效，请重新选择。影响平台：$affected" else "",
            confirmText = action, dismissText = "取消", onDismiss = cancel, onConfirm = {
                if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            issue = if (onCommit(t, removing)) {
                                if (!removing) onChoose(t.id)
                                ""
                            } else "配置已变更或写入失败，请重试"
                        } finally { busy = false; pending = null }
                    }
                }
            })
    }
}

internal fun voiceAssignmentLabel(platform: String, protocol: String, model: String): String {
    val candidates = listOf(platform.trim(), protocol.trim()).filter(String::isNotBlank).distinctBy { it.lowercase() }
    val labels = candidates.filter { part -> candidates.none { other -> other != part && other.contains(part, true) } }
    return (labels + model).joinToString(" · ")
}

internal fun io.legado.app.data.repository.AiModelEntry.quotaLabel() =
    "尝试$requestAttempts/校验$validateRetries · 空闲$timeoutLabel"
