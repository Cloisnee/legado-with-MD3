package io.legado.app.ui.widget.components.log

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.text.AppText

/** 正文由 AppAlertDialog 的内容槽滚动；不再嵌套滚动容器，也不拉伸短路径。 */
@Composable
fun LogDetailSheet(
    show: Boolean,
    title: String = "Log",
    content: String,
    onDismissRequest: () -> Unit,
    onCopy: (() -> Unit)? = null,
) {
    if (!show) return
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    AppAlertDialog(
        show = true,
        centered = true,
        modifier = Modifier.heightIn(max = windowHeight * 0.62f).testTag("log-dialog"),
        title = title,
        content = {
            SelectionContainer {
                AppText(content, style = LegadoTheme.typography.bodySmall)
            }
        },
        onDismissRequest = onDismissRequest,
        onConfirm = onDismissRequest,
        dismissText = "复制",
        onDismiss = onCopy,
    )
}
