package io.legado.app.ui.book.readaloud.cache

import android.app.Application
import androidx.lifecycle.ViewModelStore
import io.legado.app.constant.AppLog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class TtsCacheClearLogsTest {
    @Test fun clearLogsConfirmDismissesDialogAndClearsBuffer() {
        val vm = TtsCacheViewModel()
        val store = ViewModelStore().apply { put("logs", vm) }
        try {
            AppLog.putAudioVisual("清空测试")
            assertTrue(AppLog.logsFlow.value.isNotEmpty())
            vm.onIntent(TtsCacheIntent.ShowClearLogsDialog)
            assertEquals(TtsCacheDialog.ClearLogs, vm.uiState.value.activeDialog)
            vm.onIntent(TtsCacheIntent.ClearLogs)
            assertNull(vm.uiState.value.activeDialog)
            assertTrue(AppLog.logsFlow.value.isEmpty())
        } finally { store.clear() }
    }
}
