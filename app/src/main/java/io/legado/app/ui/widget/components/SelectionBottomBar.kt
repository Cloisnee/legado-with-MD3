package io.legado.app.ui.widget.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.ProvideAppDensity
import io.legado.app.ui.theme.ThemeResolver
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.icon.AppIcons
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenu
import io.legado.app.ui.widget.components.menuItem.RoundDropdownMenuItem
import io.legado.app.ui.widget.components.text.AppText
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.basic.FloatingToolbar as MiuixFloatingToolbar
import top.yukonga.miuix.kmp.basic.Icon as MiuixIcon
import top.yukonga.miuix.kmp.basic.IconButton as MiuixIconButton

data class SelectionActions(
    val primaryAction: ActionItem,
    val secondaryActions: List<ActionItem> = emptyList(),
    val onClearSelection: (() -> Unit)? = null,
    val onSelectAll: () -> Unit,
    val onSelectInvert: () -> Unit,
)

data class ActionItem(
    val text: String,
    val icon: ImageVector = Icons.Default.ExpandMore,
    val onClick: () -> Unit
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SelectionBottomBar(
    modifier: Modifier = Modifier,
    onSelectAll: () -> Unit,
    onSelectInvert: () -> Unit,
    primaryAction: ActionItem,
    secondaryActions: List<ActionItem>,
    confirmAction: ActionItem? = null,
    /** 直达图标槽：默认空，旧调用方 0 改动；角色单选/双选、剧本复制使用。 */
    directSecondaryActions: List<ActionItem> = emptyList(),
) {
    var showMenu by remember { mutableStateOf(false) }
    var pendingSecondaryAction by remember { mutableStateOf<ActionItem?>(null) }
    var secondaryActionReady by remember { mutableStateOf(false) }
    // First composition: unmount the Popup. Second composition: only then mount the action's Dialog/Sheet.
    if (!showMenu) {
        pendingSecondaryAction?.let { action ->
            SideEffect {
                if (!secondaryActionReady) {
                    secondaryActionReady = true
                } else {
                    pendingSecondaryAction = null
                    secondaryActionReady = false
                    action.onClick()
                }
            }
        }
    }
    fun deferSecondaryAction(action: ActionItem) {
        showMenu = false
        secondaryActionReady = false
        pendingSecondaryAction = action
    }
    val isMiuix = ThemeResolver.isMiuixEngine(LegadoTheme.composeEngine)
    val selectAllDescription = stringResource(R.string.select_all)
    val invertSelectionDescription = stringResource(R.string.invert_selection)
    val moreActionsDescription = stringResource(R.string.more_menu)
    val safeModifier = modifier.windowInsetsPadding(
        WindowInsets.navigationBars
            .union(WindowInsets.tappableElement)
            .union(WindowInsets.ime)
    )

    if (isMiuix) {
        MiuixFloatingToolbar(
            modifier = safeModifier
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(8.dp)
            ) {
                MiuixIconButton(onClick = onSelectAll) {
                    MiuixIcon(
                        imageVector = Icons.Default.SelectAll,
                        contentDescription = selectAllDescription
                    )
                }
                MiuixIconButton(onClick = onSelectInvert) {
                    MiuixIcon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = invertSelectionDescription
                    )
                }

                MiuixIconButton(
                    onClick = primaryAction.onClick,
                    backgroundColor = MiuixTheme.colorScheme.secondaryContainer,
                    minWidth = 64.dp
                ) {
                    MiuixIcon(
                        imageVector = primaryAction.icon,
                        contentDescription = primaryAction.text,
                        tint = MiuixTheme.colorScheme.onSecondaryContainer
                    )
                }

                if (confirmAction != null) {
                    MiuixIconButton(
                        onClick = confirmAction.onClick,
                        backgroundColor = MiuixTheme.colorScheme.primary,
                        minWidth = 64.dp
                    ) {
                        MiuixIcon(
                            imageVector = confirmAction.icon,
                            contentDescription = confirmAction.text,
                            tint = MiuixTheme.colorScheme.onPrimary
                        )
                    }
                }

                directSecondaryActions.forEach { action ->
                    MiuixIconButton(onClick = action.onClick, minWidth = 56.dp) {
                        MiuixIcon(
                            imageVector = action.icon,
                            contentDescription = action.text,
                            tint = MiuixTheme.colorScheme.onSurface
                        )
                    }
                }

                if (secondaryActions.isNotEmpty()) {
                    Box {
                        MiuixIconButton(onClick = { showMenu = true }) {
                            MiuixIcon(
                                imageVector = AppIcons.MoreVert,
                                contentDescription = moreActionsDescription
                            )
                        }
                        if (showMenu) RoundDropdownMenu(
                            expanded = true,
                            onDismissRequest = { showMenu = false }
                        ) {
                            secondaryActions.forEach { action ->
                                RoundDropdownMenuItem(
                                    text = action.text,
                                    onClick = { deferSecondaryAction(action) }
                                )
                            }
                        }
                    }
                }
            }
        }
    } else {
        HorizontalFloatingToolbar(
            modifier = safeModifier,
            expanded = true,
            leadingContent = {
                IconButton(onClick = onSelectAll) {
                    AppIcon(
                        imageVector = Icons.Default.SelectAll,
                        contentDescription = selectAllDescription
                    )
                }
                IconButton(onClick = onSelectInvert) {
                    AppIcon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = invertSelectionDescription
                    )
                }
            },
            trailingContent = {
                if (confirmAction != null) {
                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
                            TooltipAnchorPosition.Above
                        ),
                        tooltip = { ProvideAppDensity { PlainTooltip { AppText(confirmAction.text) } } },
                        state = rememberTooltipState(),
                    ) {
                        FilledIconButton(
                            modifier = Modifier.width(64.dp),
                            onClick = confirmAction.onClick,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = LegadoTheme.colorScheme.primary,
                                contentColor = LegadoTheme.colorScheme.onPrimary,
                            ),
                        ) {
                            AppIcon(
                                imageVector = confirmAction.icon,
                                contentDescription = confirmAction.text
                            )
                        }
                    }
                }
                directSecondaryActions.forEach { action ->
                    TooltipBox(
                        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
                            TooltipAnchorPosition.Above
                        ),
                        tooltip = { ProvideAppDensity { PlainTooltip { AppText(action.text) } } },
                        state = rememberTooltipState(),
                    ) {
                        IconButton(onClick = action.onClick) {
                            AppIcon(
                                imageVector = action.icon,
                                contentDescription = action.text
                            )
                        }
                    }
                }
                if (secondaryActions.isNotEmpty()) {
                    Box {
                        IconButton(onClick = { showMenu = true }) {
                            AppIcon(
                                imageVector = AppIcons.MoreVert,
                                contentDescription = moreActionsDescription
                            )
                        }
                        if (showMenu) RoundDropdownMenu(
                            expanded = true,
                            onDismissRequest = { showMenu = false }
                        ) {
                            secondaryActions.forEach { action ->
                                RoundDropdownMenuItem(
                                    text = action.text,
                                    onClick = { deferSecondaryAction(action) }
                                )
                            }
                        }
                    }
                }
            },
            content = {
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
                        TooltipAnchorPosition.Above
                    ),
                    tooltip = { ProvideAppDensity { PlainTooltip { AppText(primaryAction.text) } } },
                    state = rememberTooltipState(),
                ) {
                    FilledIconButton(
                        modifier = Modifier.width(64.dp),
                        onClick = primaryAction.onClick,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = LegadoTheme.colorScheme.secondaryContainer,
                            contentColor = LegadoTheme.colorScheme.onSecondaryContainer,
                        ),
                    ) {
                        AppIcon(
                            imageVector = primaryAction.icon,
                            contentDescription = primaryAction.text
                        )
                    }
                }
            }
        )
    }
}
