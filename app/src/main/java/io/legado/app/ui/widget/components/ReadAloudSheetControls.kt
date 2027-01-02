package io.legado.app.ui.widget.components

import androidx.compose.material.icons.filled.Stop
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.text.AppText

/** Keep the action outside the scrolling content, including above the IME. */
@Composable
internal fun SheetSaveRow(hint: String = "", tag: String = "save", confirm: Boolean = false,
    enabled: Boolean = true, onSave: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        AppText(hint, Modifier.weight(1f).padding(end = 12.dp), style = LegadoTheme.typography.bodySmall,
            maxLines = 3, overflow = TextOverflow.Ellipsis)
        // FAB 没有 enabled 参数。用同形的扁平按钮，禁用时不保留可触发的保存动作。
        FilledIconButton(
            onClick = onSave, enabled = enabled, modifier = Modifier.size(56.dp).testTag(tag),
            shape = FloatingActionButtonDefaults.shape,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = LegadoTheme.colorScheme.primaryContainer,
                contentColor = LegadoTheme.colorScheme.primary,
            ),
        ) {
            Icon(if (confirm) Icons.Default.Check else Icons.Default.Save, if (confirm) "确认" else "保存")
        }
    }
}

@Composable
internal fun PickToolbar(title: String, count: Int, clear: () -> Unit, all: Boolean, toggle: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = clear) { Icon(Icons.Default.Close, if (count > 0) "清空选择" else "返回") }
        AppText(if (count > 0) "已选 $count" else title, Modifier.weight(1f).padding(horizontal = 6.dp),
            style = LegadoTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (toggle != null) TextButton(onClick = toggle) { AppText(if (all) "取消全选" else "全选") }
    }
}

@Composable
internal fun PickCard(title: String, checked: Boolean, modifier: Modifier = Modifier, detail: String = "",
    playing: Boolean = false, listen: (() -> Unit)? = null, trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit) {
    val color by androidx.compose.animation.animateColorAsState(
        if (checked) LegadoTheme.colorScheme.secondaryContainer else LegadoTheme.colorScheme.surfaceContainerLow,
        label = "pickColor")
    GlassCard(modifier.fillMaxWidth().padding(bottom = 5.dp).semantics { selected = checked },
        containerColor = color, cornerRadius = 12.dp, onClick = onClick) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 14.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 9.dp)) {
                AppText(title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (detail.isNotBlank()) AppText(detail, style = LegadoTheme.typography.bodySmall, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, color = LegadoTheme.colorScheme.onSurfaceVariant)
            }
            trailing?.invoke()
            if (listen != null) IconButton(onClick = listen) { Icon(if (playing) Icons.Default.Stop else Icons.Default.PlayArrow, if (playing) "停止试听" else "试听") }
        }
    }
}
