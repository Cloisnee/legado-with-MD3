package io.legado.app.feature.characterdetail

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Settings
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
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.settingItem.TinyDropdownSettingItem
import io.legado.app.ui.widget.components.settingItem.TinySettingItemBottomPadding

private val EditActionSize = 48.dp

private val choices = listOf(
    Triple("roleType", "类型", arrayOf("核心", "路人", "特殊")),
    Triple("gender", "性别", arrayOf("男", "女")),
    Triple("age", "年龄", arrayOf("幼年", "少年", "青年", "中年", "老年")),
    Triple("bodyForm", "形态", arrayOf("人形", "非人形")),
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
    @Composable fun LockButton(key: String, label: String, modifier: Modifier = Modifier) {
        val locked = key in locks
        IconButton(onClick = { locks = if (locked) locks - key else locks + key },
            modifier = modifier.size(EditActionSize).testTag("lock-$key").semantics { selected = locked }) {
            Icon(if (locked) Icons.Default.Lock else Icons.Default.LockOpen,
                if (locked) "解锁$label" else "锁定$label",
                tint = if (locked) LegadoTheme.colorScheme.primary else LegadoTheme.colorScheme.onSurfaceVariant)
        }
    }
    AppModalBottomSheet(show = true, modifier = Modifier.testTag("base-sheet"), title = "编辑基础信息",
        onDismissRequest = close, animateContentSize = false) {
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            NameWordField(
                value = values.getValue("name"), onValueChange = { values = values + ("name" to it) },
                wordType = wordType, onWordType = { wordType = it },
                lock = { LockButton("name", "主名") },
            )
            for ((key, label, options) in choices) {
                Row(Modifier.fillMaxWidth().testTag("field-$key"), verticalAlignment = Alignment.CenterVertically) {
                    // TinyDropdownSettingItem 的菜单锚点占满可用宽度，单独为锁保留末列。
                    Box(Modifier.weight(1f)) {
                        TinyDropdownSettingItem(
                            title = label, selectedValue = values.getValue(key),
                            displayEntries = options, entryValues = options,
                            modifier = Modifier.testTag("dropdown-$key"),
                            onValueChange = { values = values + (key to it) },
                        )
                    }
                    LockButton(key, label, Modifier.padding(bottom = TinySettingItemBottomPadding))
                }
            }
        }
        val name = RoleWords.clean(values.getValue("name"))
        val hint = if (name.isBlank()) "请输入主名" else wordSaveHint(wordType, "锁定的字段不会被 AI 覆盖")
        SheetSaveRow(hint, "base-save", enabled = name.isNotBlank()) {
            val edit = BaseEdit(revision, original, initialLocks, values + ("name" to name), locks.toSet())
            if (edit.changed.isEmpty() && wordType == null) close() else save(edit, wordType)
        }
    }
}

internal fun wordSaveHint(type: String?, fallback: String) = when (type) {
    "路人" -> "保存前预览加入裸属类词库的影响"
    "特殊" -> "保存前预览加入特殊类词库的影响"
    else -> fallback
}

/** 两个编辑窗共用同一条输入行。二级窗的选择只在点勾时交回外层草稿。 */
@Composable
internal fun NameWordField(
    value: String, onValueChange: (String) -> Unit, wordType: String?, onWordType: (String?) -> Unit,
    lock: (@Composable () -> Unit)? = null,
) {
    val main = lock != null
    val prefix = if (main) "base" else "alias"
    val title = if (main) "主名词库设置" else "别名词库设置"
    var settings by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().testTag("$prefix-name-row"), verticalAlignment = Alignment.CenterVertically) {
        AppTextField(
            value = value, onValueChange = onValueChange, label = if (main) "主名" else "修改别名",
            modifier = Modifier.weight(1f).testTag("$prefix-name-input"), singleLine = true, trailingIcon = lock,
        )
        IconButton(onClick = { settings = true }, modifier = Modifier.size(EditActionSize).testTag("word-settings")
            .semantics { selected = wordType != null }) {
            Icon(Icons.Default.Settings, title, tint = if (wordType != null) LegadoTheme.colorScheme.primary
                else LegadoTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (settings) {
        var draft by rememberSaveable { mutableStateOf(wordType) }
        AppModalBottomSheet(show = true, title = title, onDismissRequest = { settings = false }) {
            for ((type, label) in listOf("路人" to "加入裸属类词库", "特殊" to "加入特殊类词库")) {
                PickCard(label, draft == type, Modifier.testTag("word-$type")) { draft = if (draft == type) null else type }
            }
            val hint = if (main) "只修改草稿，保存基础信息后再预览" else "只修改草稿，保存别名修改后再预览"
            SheetSaveRow(hint, "word-confirm", confirm = true) {
                onWordType(draft)
                settings = false
            }
        }
    }
}
