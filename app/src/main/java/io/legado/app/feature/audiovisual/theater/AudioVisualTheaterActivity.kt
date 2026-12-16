package io.legado.app.feature.audiovisual.theater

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
        fun intent(context: Context) = Intent(context, AudioVisualTheaterActivity::class.java)
    }

    override fun setupSystemBar() {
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
        val active = lifecycleState == Lifecycle.State.RESUMED
        val landscape = resolveTheaterOrientation(state.orientationLock, state.aspectPreference, state.imageAspect)
        LaunchedEffect(active, landscape, state.loading, state.stopped) {
            if (active && !state.loading && !state.stopped) {
                val target = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                if (requestedOrientation != target) requestedOrientation = target
            }
        }
        AudioVisualTheaterScreen(state, active, vm::onIntent, onBack = { finish() }, onOpenCenter = {
            setResult(RESULT_OK)
            finish()
        })
    }
}
