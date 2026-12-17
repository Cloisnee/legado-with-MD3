package io.legado.app.feature.audiovisual.theater

import android.os.Build
import android.view.WindowManager.LayoutParams
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalWindowInfo
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import io.legado.app.base.BaseComposeActivity
import org.koin.androidx.compose.koinViewModel

class AudioVisualTheaterActivity : BaseComposeActivity(imageBg = false) {
    companion object {
        fun intent(context: Context, bookUrl: String, chapterIndex: Int) = Intent(context, AudioVisualTheaterActivity::class.java)
            .putExtra("bookUrl", bookUrl).putExtra("chapterIndex", chapterIndex)
    }

    override fun setupSystemBar() {
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onResume() {
        super.onResume()
        setupSystemBar()
    }

    @Composable
    override fun Content() {
        val vm = koinViewModel<AudioVisualTheaterViewModel>()
        val state by vm.uiState.collectAsStateWithLifecycle()
        val lifecycleState by lifecycle.currentStateAsState()
        val active = lifecycleState == Lifecycle.State.RESUMED && LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(vm) { vm.open(intent.getStringExtra("bookUrl").orEmpty(), intent.getIntExtra("chapterIndex", -1)) }
        DisposableEffect(active, state.isPaused, state.stopped) {
            if (shouldKeepTheaterScreenOn(active, state.isPaused, state.stopped)) window.addFlags(LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose { window.clearFlags(LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        val landscape = resolveTheaterOrientation(state.manualLandscape, state.aspectPreference, state.imageAspect)
        LaunchedEffect(active, landscape, state.orientationLocked, state.loading, state.stopped) {
            if (active && !state.loading && !state.stopped) {
                val target = if (state.orientationLocked) ActivityInfo.SCREEN_ORIENTATION_LOCKED
                    else if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                if (requestedOrientation != target) requestedOrientation = target
            }
        }
        AudioVisualTheaterScreen(state, active, vm::onIntent, onBack = { finish() })
    }
}
