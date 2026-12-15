package io.legado.app.ui.ttssrv

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/** 影视中心 · 演员、剧本、视听规划、图集。 */
@Composable
fun RoleScriptManageRouteScreen(
    onBackClick: () -> Unit,
    onOpenCharacterDetail: (String, String) -> Unit = { _, _ -> },
    onOpenCharacterArchive: (String) -> Unit = {},
) {
    val context = LocalContext.current
    RoleScriptManageScreen(
        app = context.applicationContext as Application,
        onBack = onBackClick,
        onOpenCharacterDetail = onOpenCharacterDetail,
        onOpenCharacterArchive = onOpenCharacterArchive,
    )
}

@Composable
fun RoleScriptManageScreen(
    app: Application,
    onBack: () -> Unit,
    onOpenCharacterDetail: (String, String) -> Unit = { _, _ -> },
    onOpenCharacterArchive: (String) -> Unit = {},
) {
    var tab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(0) }
    when (tab) {
        0 -> CharacterManageScreen(
            app = app,
            onBack = onBack,
            hostTab = tab,
            onHostTabSelected = { tab = it },
            onOpenCharacterDetail = onOpenCharacterDetail,
            onOpenCharacterArchive = onOpenCharacterArchive,
        )
        else -> BookManageScreen(
            onOpenCharacterDetail = onOpenCharacterDetail,
            app = app,
            onBack = onBack,
            hostTab = tab,
            onHostTabSelected = { tab = it },
        )
    }
}
