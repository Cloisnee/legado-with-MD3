package io.legado.app.feature.characterdetail

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.text.input.rememberTextFieldState
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import io.legado.app.data.entities.readaloud.RaArchiveProposalEntity
import io.legado.app.domain.model.readaloud.v4.*
import io.legado.app.help.readaloud.fourstage.ObsGroup
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.button.PrimaryButton
import io.legado.app.ui.widget.components.button.series.SmallPlainButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.settingItem.TinyDropdownSettingItem
import io.legado.app.ui.widget.components.text.AppText
import org.json.JSONArray
import java.io.File

@Stable
internal data class EvidenceRefLabel(val chapter: Int, val chapterLabel: String, val lines: List<Int>) {
    val label: String get() = "[$chapterLabel·${collapseLines(lines).ifBlank { "原文" }}]"
}

internal fun evidenceReference(row: RaEvidence, labels: Map<Int, String>): EvidenceRefLabel {
    val refs = runCatching { JSONArray(row.refsJson) }.getOrNull()
    val no = row.anchorsMetadata()?.optInt("sliceNo", 0) ?: 0
    val lines = if (no > 0) listOf(no) else (0 until (refs?.length() ?: 0)).mapNotNull { refs?.opt(it) as? Number }.map { it.toInt() }
    val chapter = row.sourceChapter - 1
    return EvidenceRefLabel(chapter, labels[chapter] ?: "第${chapter + 1}章", lines.distinct().sorted())
}

internal fun collapseLines(input: List<Int>): String {
    val lines = input.distinct().sorted()
    if (lines.isEmpty()) return ""
    val pieces = ArrayList<String>()
    var from = lines.first(); var end = from
    fun flush() { pieces.add(if (from == end) "$from" else "$from-$end") }
    lines.drop(1).forEach { n -> if (n == end + 1) end = n else { flush(); from = n; end = n } }
    flush()
    return pieces.joinToString(",")
}
internal fun observationEvidenceIds(row: RaAttributeObservation): List<String> =
    runCatching { JSONArray(row.evidenceIdsJson).let { a ->
        (0 until a.length()).mapNotNull { (a.opt(it) as? String)?.takeIf(String::isNotBlank) }
    } }.getOrDefault(emptyList()).ifEmpty { listOfNotNull(row.evidenceId.takeIf(String::isNotBlank)) }

internal fun aliasStatusLabel(value: String): String = when (value.uppercase()) {
    "ACTIVE" -> "生效中"; "CONTESTED" -> "存疑"; "REVOKED", "DELETED", "INACTIVE" -> "已停用"
    "已合并", "存疑待裁", "已拒绝" -> value; else -> "待确认"
}
internal fun aliasSourceLabel(value: String): String = when (value.lowercase()) {
    "ai" -> "AI提取"; "user" -> "手动添加"; "explicit" -> "原文明示"; "inferred" -> "推断提取"
    "import" -> "导入"; else -> "其他来源"
}

internal fun archiveEvidenceIds(json: String): List<String> = runCatching { JSONArray(json).let { a ->
    (0 until a.length()).flatMap { index -> a.optJSONObject(index)?.optJSONArray("evidenceIds")?.let { ids ->
        (0 until ids.length()).map { ids.getString(it) }
    }.orEmpty() }
} }.getOrDefault(emptyList())
internal fun eventLabel(op: String) = when (op) {
    "MERGE" -> "合并"; "ATTACH" -> "来源挂接"; "SPLIT" -> "拆分"; "FIELD" -> "字段修订"
    "PROPOSAL_APPLY" -> "跨章订正"; "PROPOSAL_REVERT" -> "撤销订正"; "REVERT" -> "撤销"; else -> "档案变更"
}

@Composable
internal fun gradeColors(grade: String): Pair<Color, Color> {
    if (LegadoTheme.isDark) return when (grade) {
        "A" -> Color(0xFF13683D).copy(alpha = 0.3f) to Color(0xFF8DD7AD)
        "B" -> Color(0xFF1851B0).copy(alpha = 0.3f) to Color(0xFFA5C6FF)
        "C" -> Color(0xFF995800).copy(alpha = 0.3f) to Color(0xFFFFD48A)
        else -> Color(0xFF6B3888).copy(alpha = 0.3f) to Color(0xFFDDB8F4)
    }
    return when (grade) {
    "A" -> Color(0xFFDFF4E8) to Color(0xFF13683D)
    "B" -> Color(0xFFE3EFFF) to Color(0xFF1851B0)
    "C" -> Color(0xFFFFF2D6) to Color(0xFF995800)
    else -> Color(0xFFF2E8F7) to Color(0xFF6B3888)
    }
}
@Composable
internal fun GradeSquare(grade: String) {
    val (bg, fg) = gradeColors(grade)
    Surface(shape = RoundedCornerShape(4.dp), color = bg) {
        AppText(grade.ifBlank { "D" }, color = fg, style = LegadoTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp))
    }
}
@Composable
private fun MetaPill(text: String, mono: Boolean = false) {
    Surface(shape = RoundedCornerShape(8.dp), color = LegadoTheme.colorScheme.surfaceContainerHigh) {
        AppText(text, style = LegadoTheme.typography.bodySmall,
            fontFamily = if (mono) FontFamily.Monospace else null, modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp))
    }
}
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ArchiveBaseCard(state: CharacterDetailUiState, onEdit: (ArchiveField) -> Unit, onPortrait: () -> Unit) {
    val actor = state.actor ?: return
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(modifier = Modifier.weight(1f).fillMaxHeight(), shape = RoundedCornerShape(14.dp),
                    color = LegadoTheme.colorScheme.surfaceContainerHigh, border = BorderStroke(1.dp, LegadoTheme.colorScheme.outlineVariant)) {
                    Column {
                        state.fields.forEachIndexed { index, field ->
                            Row(Modifier.fillMaxWidth().clickable { onEdit(field) }.padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                AppText(field.label, style = LegadoTheme.typography.bodySmall,
                                    color = LegadoTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                                val (bg, fg) = gradeColors(field.grade)
                                Surface(shape = RoundedCornerShape(7.dp), color = bg) {
                                    AppText(field.value.ifBlank { if (field.key == "gender") "男" else if (field.key == "ageBand") "青年" else "待确认" },
                                        color = fg, modifier = Modifier.padding(horizontal = 9.dp, vertical = 2.dp))
                                }
                                if (field.locked) AppText("🔒", style = LegadoTheme.typography.bodySmall)
                            }
                            if (index < state.fields.lastIndex) HorizontalDivider(color = LegadoTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        }
                    }
                }
                Surface(modifier = Modifier.width(118.dp).fillMaxHeight().clickable(onClick = onPortrait)
                    .semantics { contentDescription = "人物寸照设置" }, shape = RoundedCornerShape(14.dp),
                    color = LegadoTheme.colorScheme.secondaryContainer) {
                    Box(contentAlignment = Alignment.Center) {
                        if (state.portraitPath.isNotBlank()) AsyncImage(File(state.portraitPath), contentDescription = null,
                            contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        else AppText("人物寸照", color = LegadoTheme.colorScheme.onSecondaryContainer)
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AppText("底色=最高证据等级：", style = LegadoTheme.typography.labelSmall)
                listOf("A" to "明示", "B" to "强推", "C" to "推断", "D" to "兜底/传闻").forEach { (g, text) ->
                    Row(verticalAlignment = Alignment.CenterVertically) { GradeSquare(g); AppText(text, style = LegadoTheme.typography.labelSmall) }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                MetaPill(actor.id, mono = true)
                MetaPill("首次 ${state.chapterLabels[actor.firstChapter] ?: "第${actor.firstChapter + 1}章"} / 最近 ${state.chapterLabels[actor.lastChapter] ?: "第${actor.lastChapter + 1}章"}")
                MetaPill("发话 ${state.speechChapters.size} 章 · 提及 ${state.mentionOnlyChapters.size} 章 · 总提及 ${state.totalMentions}")
            }
            Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = LegadoTheme.colorScheme.surfaceContainerHigh) {
                AppText("📝 ${state.archiveStatusText}", style = LegadoTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
            }
        }
    }
}

@Composable
internal fun ArchiveTabs(state: CharacterDetailUiState, selected: String, onSelect: (String) -> Unit) {
    val tabs = buildList {
        add("all" to "全部卷宗")
        if (state.aliases.isNotEmpty()) add("aliases" to "别名 (${state.aliases.size})")
        ObsGroup.entries.forEach { group ->
            if (state.archives.any { it.groupKey == group.storage } || state.attributes.any { groupOfAttr(it) == group && it.key !in setOf("gender", "ageBand", "name", "别名") } ||
                group == ObsGroup.RELATION && state.relations.isNotEmpty()) add(group.storage to groupLabel(group))
        }
        if (state.events.isNotEmpty()) add("events" to "归并记录")
        add("raw" to "原始证物库 (${state.evidenceRefMap.size})")
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(tabs, key = { it.first }) { (key, label) ->
            Surface(shape = RoundedCornerShape(18.dp),
                color = if (key == selected) LegadoTheme.colorScheme.primary else LegadoTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, LegadoTheme.colorScheme.outlineVariant), modifier = Modifier.clickable { onSelect(key) }) {
                AppText(label, color = if (key == selected) LegadoTheme.colorScheme.onPrimary else LegadoTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun References(ids: List<String>, refs: Map<String, EvidenceRefLabel>, onClick: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        ids.filter { it in refs }.groupBy { refs.getValue(it).chapter }.toSortedMap().values.forEach { group ->
            val rows = group.map { refs.getValue(it) }
            val label = EvidenceRefLabel(rows.first().chapter, rows.first().chapterLabel, rows.flatMap { it.lines }.distinct().sorted())
            Surface(shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, LegadoTheme.colorScheme.primary),
                color = LegadoTheme.colorScheme.primaryContainer, modifier = Modifier.clickable { onClick(group.first()) }) {
                AppText(label.label, color = LegadoTheme.colorScheme.onPrimaryContainer, modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp))
            }
        }
    }
}

@Composable
internal fun ReferenceChip(id: String, refs: Map<String, EvidenceRefLabel>, onClick: (String) -> Unit) {
    Surface(shape = RoundedCornerShape(6.dp), border = BorderStroke(1.dp, LegadoTheme.colorScheme.primary),
        color = LegadoTheme.colorScheme.primaryContainer, modifier = Modifier.clickable { onClick(id) }) {
        AppText(refs[id]?.label ?: "[原文待定位]", color = LegadoTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp))
    }
}
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ArchiveObservationCard(row: RaAttributeObservation, refs: Map<String, EvidenceRefLabel>, onEvidence: (String) -> Unit, onDelete: () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, LegadoTheme.colorScheme.outlineVariant), color = LegadoTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { GradeSquare(row.grade); AppText(row.value, modifier = Modifier.weight(1f).padding(start = 6.dp)) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val obsIds = observationEvidenceIds(row)
                if (obsIds.isNotEmpty()) References(obsIds, refs, onEvidence)
                SmallPlainButton(text = "抑制", onClick = onDelete)
            }
        }
    }
}
@Composable
internal fun ArchiveRelationCard(row: RaRelationObservation, refs: Map<String, EvidenceRefLabel>, onActor: () -> Unit, onEvidence: (String) -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), border = BorderStroke(1.dp, LegadoTheme.colorScheme.outlineVariant), color = LegadoTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GradeSquare(row.grade)
            AppText(row.targetText, color = LegadoTheme.colorScheme.primary, modifier = Modifier.weight(1f).clickable(onClick = onActor))
            MetaPill(row.relation)
            if (row.evidenceId.isNotBlank()) ReferenceChip(row.evidenceId, refs, onEvidence)
        }
    }
}
@Composable
internal fun EvidenceArchiveCard(row: RaEvidence, ref: EvidenceRefLabel?, onClick: () -> Unit) {
    GlassCard(modifier = Modifier.fillMaxWidth(), onClick = onClick) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { GradeSquare(row.grade); AppText(ref?.label ?: "[原文待定位]", modifier = Modifier.padding(start = 6.dp)) }
            AppText(row.excerpt)
        }
    }
}
@Composable
internal fun RawEvidenceFilters(state: CharacterDetailUiState, chapter: Int, grade: String, onChapter: (Int) -> Unit, onGrade: (String) -> Unit) {
    Column {
        val chapters = state.evidenceRefMap.values.map { it.chapter }.distinct().sorted()
        TinyDropdownSettingItem(title = "章节", selectedValue = chapter.toString(),
            entryValues = (listOf("-1") + chapters.map(Int::toString)).toTypedArray(),
            displayEntries = (listOf("全部章节") + chapters.map { state.chapterLabels[it] ?: "第${it + 1}章" }).toTypedArray(),
            onValueChange = { onChapter(it.toIntOrNull() ?: -1) })
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("ALL", "A", "B", "C", "D").forEach { g ->
                Surface(shape = RoundedCornerShape(14.dp), modifier = Modifier.clickable { onGrade(g) },
                    color = if (grade == g) LegadoTheme.colorScheme.primaryContainer else LegadoTheme.colorScheme.surfaceContainerHigh) {
                    AppText(if (g == "ALL") "全部" else g, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                }
            }
        }
    }
}
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProposalCard(p: RaArchiveProposalEntity, refs: Map<String, EvidenceRefLabel>, onEvidence: (String) -> Unit, onDismiss: () -> Unit, onApply: () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = Color(0xFFFFF2D6), border = BorderStroke(1.dp, Color(0xFFDCB35A))) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppText("✨ 阶段4 跨章订正提案：${when (p.kind) { "DISGUISE_MIGRATE" -> "伪装经历迁移"; "SPLIT_WRONG_MERGE" -> "拆回误合并"; else -> "长期声线变化" }}", color = Color(0xFF995800))
            AppText(p.reason, color = Color(0xFF694000))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                AppText("依据：", color = Color(0xFF694000))
                val ids = runCatching { JSONArray(p.evidenceIdsJson) }.getOrNull()
                (0 until (ids?.length() ?: 0)).forEach { i -> ids?.optString(i)?.let { ReferenceChip(it, refs, onEvidence) } }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallPlainButton(text = "暂不处理", onClick = onDismiss)
                PrimaryButton(text = "一键执行订正（可撤销）", onClick = onApply)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ArchiveFieldDialog(key: String, field: ArchiveField?, value: String, busy: Boolean,
    evidence: List<RaEvidence>, refs: Map<String, EvidenceRefLabel>, onChange: (String) -> Unit,
    onClose: () -> Unit, onSave: () -> Unit, onJoin: (String) -> Unit, onEvidence: (String) -> Unit) {
    var selectedGrade by remember(key) { mutableStateOf(listOf("A", "B", "C", "D").firstOrNull { grade -> evidence.any { it.grade == grade } } ?: "D") }
    AppAlertDialog(show = true, onDismissRequest = onClose, content = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AppText(if (key == "alias") "新增别名" else field?.label ?: "基础信息", modifier = Modifier.weight(1f), style = LegadoTheme.typography.titleMedium)
                SmallPlainButton(icon = Icons.Default.Close, contentDescription = "✕", onClick = onClose)
            }
            val choices = choicesFor(key)
            if (choices.isEmpty()) ArchiveTextField(value, onChange, modifier = Modifier.fillMaxWidth())
            else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                choices.forEach { option ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable { onChange(option) }) {
                        RadioButton(selected = value == option, onClick = { onChange(option) }); AppText(option)
                    }
                }
            }
            FieldEvidence(evidence, refs, selectedGrade, onGrade = { selectedGrade = it }, onEvidence = onEvidence)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (key == "name") {
                    SmallPlainButton(text = "加入裸属", onClick = { onJoin("裸属") })
                    SmallPlainButton(text = "加入特殊", onClick = { onJoin("特殊") })
                }
                Spacer(Modifier.weight(1f))
                PrimaryButton(text = if (key == "alias") "保存别名" else if (field?.locked == true) "解锁并保存" else "保存并锁定",
                    enabled = value.isNotBlank() && !busy, onClick = onSave)
            }
        }
    })
}
@Composable
internal fun FieldEvidence(rows: List<RaEvidence>, refs: Map<String, EvidenceRefLabel>, selected: String, onGrade: (String) -> Unit, onEvidence: (String) -> Unit) {
    val grades = listOf("A", "B", "C", "D").filter { grade -> rows.any { it.grade == grade } }
    if (grades.isEmpty()) return
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        grades.forEach { grade -> Surface(shape = RoundedCornerShape(7.dp),
            border = if (selected == grade) BorderStroke(2.dp, LegadoTheme.colorScheme.primary) else null,
            modifier = Modifier.clickable { onGrade(grade) }) { GradeSquare(grade) } }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.filter { it.grade == selected }.forEach { proof ->
            Surface(shape = RoundedCornerShape(10.dp), color = LegadoTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().clickable { onEvidence(proof.id) }) {
                Column(Modifier.padding(10.dp)) { AppText(refs[proof.id]?.label ?: "原文", color = LegadoTheme.colorScheme.primary); AppText(proof.excerpt) }
            }
        }
    }
}

@Composable
internal fun ArchiveVoiceCard(profile: RaVoiceProfile, range: String, onChoose: () -> Unit,
    onAudition: () -> Unit, onLock: () -> Unit, onRange: () -> Unit, onDelete: () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = LegadoTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, LegadoTheme.colorScheme.outlineVariant), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.weight(1f).clickable(onClick = onChoose), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    val (type, tint) = when (profile.kind) {
                        RaVoiceProfileKind.DEFAULT -> "默认声线" to Color(0xFF8051C9)
                        RaVoiceProfileKind.DISGUISE -> "伪装变声" to Color(0xFFC34591)
                        RaVoiceProfileKind.AGE_PERIOD -> if (profile.label.startsWith("回忆")) "回忆声线" to Color(0xFFAD7100) else "成长阶段" to Color(0xFF326BC1)
                        RaVoiceProfileKind.BODY -> "躯壳切换" to Color(0xFF326BC1)
                        else -> "自定义" to Color(0xFF8051C9)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Surface(shape = RoundedCornerShape(6.dp), color = tint.copy(alpha = 0.12f)) {
                            AppText(type, color = tint, style = LegadoTheme.typography.labelSmall, modifier = Modifier.padding(5.dp))
                        }
                        AppText(profile.label)
                        if (profile.locked) AppText("🔒")
                    }
                    AppText("${profile.voiceTag.ifBlank { "池空缺配" }} · 生效：${if (profile.kind == RaVoiceProfileKind.DEFAULT) "全书默认" else range}",
                        style = LegadoTheme.typography.bodySmall, color = LegadoTheme.colorScheme.onSurfaceVariant)
                }
                SmallPlainButton(text = "▶ 试听", enabled = profile.voiceTag.isNotBlank(), onClick = onAudition)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                SmallPlainButton(text = if (profile.locked) "解锁方案" else "锁定方案", onClick = onLock)
                if (profile.kind != RaVoiceProfileKind.DEFAULT) {
                    SmallPlainButton(text = "编辑生效区间", onClick = onRange)
                    SmallPlainButton(text = "删除方案", onClick = onDelete)
                }
            }
        }
    }
}

/** State-based input avoids the legacy value TextField's repeated layout requests in dialog windows. */
@Composable
internal fun ArchiveTextField(value: String, onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier, label: String? = null) {
    val input = rememberTextFieldState(value)
    val currentChange by rememberUpdatedState(onValueChange)
    LaunchedEffect(value) { if (input.text.toString() != value) input.edit { replace(0, length, value) } }
    LaunchedEffect(input) {
        snapshotFlow { input.text.toString() }.distinctUntilChanged().collect { currentChange(it) }
    }
    AppTextField(state = input, modifier = modifier, label = label)
}
