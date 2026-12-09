package io.legado.app.ui.ttssrv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.feature.readaloud.settings.AiAnalysisBuildUiState
import io.legado.app.feature.readaloud.settings.AiAnalysisStatusViewModel
import org.koin.androidx.compose.koinViewModel
import io.legado.app.help.readaloud.analysis.SpeechAnalysisPipelineV4
import io.legado.app.ui.book.read.sheet.ReadAloudNumberConfigSheet
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.widget.components.AppFloatingActionButton
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.SplicedColumnGroup
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenu
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenuItem
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.TinyClickableSettingItem
import io.legado.app.ui.widget.components.settingItem.TinySwitchSettingItem
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

/**
 * 「AI 分析设置」独立页（B10.4·A1-A5）——我的 → 朗读 →「AI 分析设置」：
 *  - 请求：统一超时（覆盖模型级 timeoutMs）· 等分析就绪最长等待；
 *  - 提示词：stage1 话语选号 / stage2 角色归并 / resolve 同人裁决 / 情绪 / 音频导演（留空 = 内置默认）；
 *  - 取文：前情提要 / 后续剧情字数 · 情绪等待。
 * 全部落盘 `_store/analysis_config.json`，保存即生效（下次分析）。
 */
@Composable
fun AiAnalysisSettingsRouteScreen(onBackClick: () -> Unit) {
    val viewModel: AiAnalysisStatusViewModel = koinViewModel()
    val status by viewModel.state.collectAsStateWithLifecycle()
    AiAnalysisSettingsScreen(onBack = onBackClick, buildStatus = status)
}

private enum class PromptTarget(val title: String, val key: String) {
    Stage1("stage1 逐号剧本 提示词", "stage1"),
    Stage2("stage2 归一观察 提示词", "stage2"),
    Resolve("裁决 同人判定 提示词", "resolve"),
    Archive("stage4A 档案综述 提示词", "archive"),
    ArchiveCorrection("stage4B 跨章订正 提示词", "archiveCorrection"),
    AudioDirector("音频导演 提示词", "audioDirector"),
}

private fun AnalysisConfigStore.Config.withPrompt(key: String, value: String): AnalysisConfigStore.Config =
    when (key) {
        "stage1" -> copy(stage1Prompt = value)
        "stage2" -> copy(stage2Prompt = value)
        "resolve" -> copy(resolvePrompt = value)
        "archive" -> copy(archivePrompt = value)
        "archiveCorrection" -> copy(archiveCorrectionPrompt = value)
        else -> copy(audioDirectorPrompt = value)
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiAnalysisSettingsScreen(
    onBack: () -> Unit,
    buildStatus: AiAnalysisBuildUiState = AiAnalysisBuildUiState(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { GlobalContext.get().get<AnalysisConfigStore>() }

    var cfg by remember { mutableStateOf(AnalysisConfigStore.Config()) }

    fun update(transform: (AnalysisConfigStore.Config) -> AnalysisConfigStore.Config) {
        cfg = transform(cfg)
        scope.launch { store.save(cfg) }
    }

    LaunchedEffect(Unit) {
        cfg = store.load()
    }
    var showTimeout by remember { mutableStateOf(false) }
    var showWait by remember { mutableStateOf(false) }
    var showPrev by remember { mutableStateOf(false) }
    var showNext by remember { mutableStateOf(false) }
    var showBgBudget by remember { mutableStateOf(false) }
    var showBgBatch by remember { mutableStateOf(false) }
    var promptTarget by remember { mutableStateOf<PromptTarget?>(null) }
    var promptDraft by remember { mutableStateOf("") }

    fun promptDesc(text: String): String =
        if (text.isBlank()) "内置默认（点击编辑）" else "已自定义 · ${text.length} 字（点击编辑）"

    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()

    AppScaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = "AI 分析设置",
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    TopBarNavigationButton(onClick = onBack)
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = adaptiveContentPadding(
                top = padding.calculateTopPadding(),
                bottom = 120.dp,
            ),
        ) {
            item {
                SplicedColumnGroup(title = "请求") {
                    TinyClickableSettingItem(
                        title = "统一超时",
                        description = "全局超时上限；与模型设置里的超时取更短者 · ${cfg.timeoutSec} 秒",
                        onClick = { showTimeout = true },
                    )
                    TinyClickableSettingItem(
                        title = "等分析就绪最长等待",
                        description = "预合成前等待本章分析就绪 · ${cfg.waitAnalysisSec} 秒",
                        onClick = { showWait = true },
                    )
                    TinySwitchSettingItem(
                        title = "先用默认声线出声",
                        description = "开：分析未就绪先出声（默认声线；重进本章即切换）；关：等待分析就绪再出声（上限=上方等待秒数）",
                        checked = cfg.fallbackDefaultVoice,
                        onCheckedChange = { v -> update { it.copy(fallbackDefaultVoice = v) } },
                    )
                }
            }
            item {
                SplicedColumnGroup(title = "后台建库") {
                    val status = buildStatus
                    if (status.bookUrl.isNotBlank()) {
                        TinyClickableSettingItem(
                            title = "当前会话",
                            description = "状态：${status.label} · " +
                                "已建库 ${status.builtChapters} 章 · 已缓存待建 ${status.cachedPending} 章 · " +
                                "剩余额度 ${status.budgetLeft} 章",
                            onClick = {},
                        )
                    }
                    TinyClickableSettingItem(
                        title = "会话建库章数",
                        description = "每次开始朗读的额度；后台只消费已缓存正文 · ${cfg.bgSessionBudget} 章（0=关闭）",
                        onClick = { showBgBudget = true },
                    )
                    TinyClickableSettingItem(
                        title = "单批最大章数",
                        description = "后台一次批量分析的章数上限，不要求凑满 · ${cfg.bgBatchMaxChapters} 章",
                        onClick = { showBgBatch = true },
                    )
                    TinySwitchSettingItem(
                        title = "后台整理人物档案（阶段 4）",
                        description = "开：身份提交后后台异步生成百科综述（绝不阻塞开播）；关：保留旧综述水位并照常展示原始观察",
                        checked = cfg.archiveEnabled,
                        onCheckedChange = { v ->
                            update { it.copy(archiveEnabled = v) }
                            scope.launch {
                                if (v) io.legado.app.help.readaloud.fourstage.RaArchiveService.wake()
                                else io.legado.app.help.readaloud.fourstage.RaArchiveService.cancelInFlightGlobal()
                            }
                        },
                    )
                }
            }
            item {
                SplicedColumnGroup(title = "提示词") {
                    TinyClickableSettingItem(
                        title = PromptTarget.Stage1.title,
                        description = promptDesc(cfg.stage1Prompt),
                        onClick = {
                            promptDraft = cfg.stage1Prompt.ifBlank {
                                SpeechAnalysisPipelineV4.defaultPrompt(PromptTarget.Stage1.key)
                            }
                            promptTarget = PromptTarget.Stage1
                        },
                    )
                    TinyClickableSettingItem(
                        title = PromptTarget.Stage2.title,
                        description = promptDesc(cfg.stage2Prompt),
                        onClick = {
                            promptDraft = cfg.stage2Prompt.ifBlank {
                                SpeechAnalysisPipelineV4.defaultPrompt(PromptTarget.Stage2.key)
                            }
                            promptTarget = PromptTarget.Stage2
                        },
                    )
                    TinyClickableSettingItem(
                        title = PromptTarget.Resolve.title,
                        description = promptDesc(cfg.resolvePrompt),
                        onClick = {
                            promptDraft = cfg.resolvePrompt.ifBlank {
                                SpeechAnalysisPipelineV4.defaultPrompt(PromptTarget.Resolve.key)
                            }
                            promptTarget = PromptTarget.Resolve
                        },
                    )
                    TinyClickableSettingItem(
                        title = PromptTarget.Archive.title,
                        description = promptDesc(cfg.archivePrompt),
                        onClick = {
                            promptDraft = cfg.archivePrompt.ifBlank {
                                SpeechAnalysisPipelineV4.defaultPrompt(PromptTarget.Archive.key)
                            }
                            promptTarget = PromptTarget.Archive
                        },
                    )
                    TinyClickableSettingItem(
                        title = PromptTarget.ArchiveCorrection.title,
                        description = promptDesc(cfg.archiveCorrectionPrompt),
                        onClick = {
                            promptDraft = cfg.archiveCorrectionPrompt.ifBlank {
                                SpeechAnalysisPipelineV4.defaultPrompt(PromptTarget.ArchiveCorrection.key)
                            }
                            promptTarget = PromptTarget.ArchiveCorrection
                        },
                    )
                    TinyClickableSettingItem(
                        title = PromptTarget.AudioDirector.title,
                        description = promptDesc(cfg.audioDirectorPrompt),
                        onClick = {
                            promptDraft = cfg.audioDirectorPrompt.ifBlank {
                                SpeechAnalysisPipelineV4.defaultPrompt(PromptTarget.AudioDirector.key)
                            }
                            promptTarget = PromptTarget.AudioDirector
                        },
                    )
                }
            }
            item {
                SplicedColumnGroup(title = "取文") {
                    TinyClickableSettingItem(
                        title = "前情提要字数",
                        description = "阶段 2 人物观察取上一章结尾作只读前情 · ${cfg.prevLimit} 字（0=不取）",
                        onClick = { showPrev = true },
                    )
                    TinyClickableSettingItem(
                        title = "后续剧情字数",
                        description = "阶段 2 人物观察取下一章开头作只读后续 · ${cfg.nextLimit} 字（0=不取）",
                        onClick = { showNext = true },
                    )
                }
            }
        }
    }

    // ---------------- 提示词编辑（P1.5：套 RuleEditSheet 模板——顶左 ✕ / 顶右 ⋮（恢复内置默认）/ 右下浮动保存） ----------------
    val target = promptTarget
    var promptMenu by remember(promptTarget) { mutableStateOf(false) }
    AppModalBottomSheet(
        show = target != null,
        onDismissRequest = { promptTarget = null },
        title = target?.title.orEmpty(),
        startAction = {
            MediumTonalButton(
                onClick = { promptTarget = null },
                icon = Icons.Default.Close,
                contentDescription = stringResource(R.string.close),
            )
        },
        endAction = {
            Box {
                MediumTonalButton(
                    onClick = { promptMenu = true },
                    icon = Icons.Default.MoreVert,
                    contentDescription = stringResource(R.string.more_menu),
                )
                RoundDropdownMenu(
                    expanded = promptMenu,
                    onDismissRequest = { promptMenu = false },
                ) { dismiss ->
                    RoundDropdownMenuItem(
                        text = "恢复内置默认",
                        onClick = {
                            dismiss()
                            promptTarget?.let { promptDraft = SpeechAnalysisPipelineV4.defaultPrompt(it.key) }
                        },
                    )
                }
            }
        },
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 120.dp),
            ) {
                AppText(
                    text = "可编辑判断与演绎口径（保存后下次分析生效）",
                    style = LegadoTheme.typography.labelSmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
                AppTextField(
                    value = promptDraft,
                    onValueChange = { promptDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    backgroundColor = LegadoTheme.colorScheme.surface,
                    label = "判断口径",
                    minLines = 8,
                    maxLines = 16,
                )
                AppText("只读返回样例 · 实际字段和编号由程序生成", style = LegadoTheme.typography.labelSmall)
                AppText(io.legado.app.help.readaloud.analysis.v4.V4Prompts.protocolExample(target?.key.orEmpty()),
                    style = LegadoTheme.typography.bodySmall)
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
            ) {
                AppFloatingActionButton(
                    onClick = {
                        val k = promptTarget
                        if (k != null) {
                            val def = SpeechAnalysisPipelineV4.defaultPrompt(k.key).trim()
                            // 与内置默认一致时存空串（保持「内置默认」态，便于后续随内置更新）
                            val v = if (promptDraft.trim() == def) "" else promptDraft
                            promptTarget = null
                            update { it.withPrompt(k.key, v) }
                            context.toastOnUi("已保存提示词")
                        }
                    },
                    tooltipText = stringResource(R.string.action_save),
                    icon = Icons.Default.Save,
                )
            }
        }
    }

    // ---------------- 数值配置 ----------------
    ReadAloudNumberConfigSheet(
        show = showTimeout,
        title = "统一超时",
        description = "全局超时上限；与模型设置里的超时取更短者",
        value = cfg.timeoutSec,
        defaultValue = 120,
        valueRange = 30f..600f,
        onValueChange = { v -> update { it.copy(timeoutSec = v.coerceIn(30, 600)) } },
        onDismissRequest = { showTimeout = false },
    )
    ReadAloudNumberConfigSheet(
        show = showWait,
        title = "等分析就绪最长等待",
        description = "预合成前等待本章分析就绪",
        value = cfg.waitAnalysisSec,
        defaultValue = 600,
        valueRange = 30f..600f,
        onValueChange = { v -> update { it.copy(waitAnalysisSec = v.coerceIn(30, 600)) } },
        onDismissRequest = { showWait = false },
    )
    ReadAloudNumberConfigSheet(
        show = showPrev,
        title = "前情提要字数",
        description = "1B 台词导演取上一章结尾作前情（0=不取）",
        value = cfg.prevLimit,
        defaultValue = 600,
        valueRange = 0f..3000f,
        onValueChange = { v -> update { it.copy(prevLimit = v.coerceIn(0, 3000)) } },
        onDismissRequest = { showPrev = false },
    )
    ReadAloudNumberConfigSheet(
        show = showNext,
        title = "后续剧情字数",
        description = "1B 台词导演取下一章开头作后续（0=不取）",
        value = cfg.nextLimit,
        defaultValue = 400,
        valueRange = 0f..3000f,
        onValueChange = { v -> update { it.copy(nextLimit = v.coerceIn(0, 3000)) } },
        onDismissRequest = { showNext = false },
    )
    ReadAloudNumberConfigSheet(
        show = showBgBudget,
        title = "后台建库会话章数",
        description = "每次开始朗读的额度；0=关闭后台建库",
        value = cfg.bgSessionBudget,
        defaultValue = 20,
        valueRange = 0f..200f,
        onValueChange = { v -> update { it.copy(bgSessionBudget = v.coerceIn(0, 200)) } },
        onDismissRequest = { showBgBudget = false },
    )
    ReadAloudNumberConfigSheet(
        show = showBgBatch,
        title = "后台单批最大章数",
        description = "后台一次批量分析的章数上限",
        value = cfg.bgBatchMaxChapters,
        defaultValue = 10,
        valueRange = 1f..30f,
        onValueChange = { v -> update { it.copy(bgBatchMaxChapters = v.coerceIn(1, 30)) } },
        onDismissRequest = { showBgBatch = false },
    )
}
