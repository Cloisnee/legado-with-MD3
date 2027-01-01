package io.legado.app.feature.characterdetail

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.legado.app.data.repository.BaseEdit
import io.legado.app.domain.gateway.RoleWords
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.PickCard
import io.legado.app.ui.widget.components.SheetSaveRow
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.text.AppText

private val choices = listOf(
    Triple("roleType", "类型", listOf("核心", "路人", "特殊")),
    Triple("gender", "性别", listOf("男", "女")),
    Triple("age", "年龄", listOf("幼年", "少年", "青年", "中年", "老年")),
    Triple("bodyForm", "形态", listOf("人形", "非人形")),
)

@Composable
internal fun BaseEditSheet(state: CharacterDetailUiState, close: () -> Unit, save: (BaseEdit, String?) -> Unit) {
    val base = state.document?.base ?: return
    val original = remember { base }
    val revision = rememberSaveable { state.revision }
    val initialLocks = remember { state.lockedFields.intersect(BaseEdit.keys.toSet()) }
    var values by rememberSaveable { mutableStateOf(BaseEdit.valuesOf(original)) }
    var locks by rememberSaveable { mutableStateOf(initialLocks.toList()) }
    var wordType by rememberSaveable { mutableStateOf<String?>(null) }
    var settings by rememberSaveable { mutableStateOf(false) }
    @Composable fun LockButton(key: String, label: String) {
        val locked = key in locks
        IconButton(onClick = { locks = if (locked) locks - key else locks + key },
            modifier = Modifier.testTag("lock-$key").semantics { selected = locked }) {
            Icon(if (locked) Icons.Default.Lock else Icons.Default.LockOpen,
                if (locked) "解锁$label" else "锁定$label",
                tint = if (locked) LegadoTheme.colorScheme.primary else LegadoTheme.colorScheme.onSurfaceVariant)
        }
    }
    AppModalBottomSheet(show = true, modifier = Modifier.testTag("base-sheet"), title = "编辑基础信息",
        onDismissRequest = close, animateContentSize = false) {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().testTag("base-name-row"), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).testTag("base-name-input")) {
                    AppTextField(value = values.getValue("name"), onValueChange = { values = values + ("name" to it) },
                        modifier = Modifier.fillMaxWidth(), label = "主名", singleLine = true,
                        trailingIcon = { LockButton("name", "主名") })
                }
                Box(Modifier.size(48.dp).testTag("word-settings")) {
                    IconButton(onClick = { settings = true }, modifier = Modifier.fillMaxSize()) {
                        Icon(Icons.Default.Settings, "主名词库设置", tint = if (wordType != null) LegadoTheme.colorScheme.primary
                            else LegadoTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            for ((key, label, options) in choices) {
                GlassCard(Modifier.fillMaxWidth().testTag("field-$key"), cornerRadius = 12.dp,
                    containerColor = LegadoTheme.colorScheme.surfaceContainerLow) {
                    Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        AppText(label, style = LegadoTheme.typography.bodyMedium)
                        LockButton(key, label)
                        FlowRow(Modifier.weight(1f).padding(end = 8.dp).testTag(if (key == "roleType") "choice-chips" else "chips-$key"),
                            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.End)) {
                            options.forEach { option ->
                                FilterChip(selected = values[key] == option,
                                    onClick = { values = values + (key to option) }, label = { AppText(option) },
                                    shape = CircleShape, modifier = Modifier.testTag("choice-$option"))
                            }
                        }
                    }
                }
            }
        }
        val name = RoleWords.clean(values.getValue("name"))
        SheetSaveRow(when {
            name.isBlank() -> "请输入主名"
            wordType == "路人" -> "保存前预览加入裸属类词库的影响"
            wordType == "特殊" -> "保存前预览加入特殊类词库的影响"
            else -> "锁定的字段不会被 AI 覆盖"
        }, "base-save") {
            if (name.isNotBlank()) {
                val edit = BaseEdit(revision, original, initialLocks, values + ("name" to name), locks.toSet())
                if (edit.changed.isEmpty() && wordType == null) close() else save(edit, wordType)
            }
        }
    }
    if (settings) {
        var draft by rememberSaveable { mutableStateOf(wordType) }
        AppModalBottomSheet(show = true, title = "主名词库设置", onDismissRequest = { settings = false }) {
            for ((type, title) in listOf("路人" to "加入裸属类词库", "特殊" to "加入特殊类词库")) {
                PickCard(title, draft == type, Modifier.testTag("word-$type")) { draft = if (draft == type) null else type }
            }
            SheetSaveRow("只修改草稿，保存基础信息后再预览", "word-confirm", confirm = true) {
                wordType = draft
                settings = false
            }
        }
    }
}
