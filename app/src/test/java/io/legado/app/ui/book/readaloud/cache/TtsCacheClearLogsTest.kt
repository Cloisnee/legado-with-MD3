package io.legado.app.ui.book.readaloud.cache

import android.app.Application
import androidx.lifecycle.ViewModelStore
import io.legado.app.constant.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class TtsCacheClearLogsTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun completeAudioTextIsVisibleAndExpandableWithoutExposingThrowable() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val vm = TtsCacheViewModel()
        val store = ViewModelStore().apply { put("logs", vm) }
        try {
            val body = "完整正文：" + "长句内容。".repeat(30)
            AppLog.putAudio("缓存完成", RuntimeException("private-stack-sentinel"), detail = body)
            val row = vm.uiState.value.logs.single { it.category == AppLog.Category.AUDIO }
            assertTrue(row.message.startsWith(body + "\n缓存完成"))
            assertTrue(row.fullContent.startsWith(body + "\n缓存完成"))
            assertFalse(row.fullContent.contains("private-stack-sentinel"))
            assertEquals(2, row.message.lines().size)
            vm.onIntent(TtsCacheIntent.ToggleExpand(row.id))
            assertTrue(row.id in vm.uiState.value.expandedIds)
            assertTrue(row.fullContent.contains("长句内容。".repeat(30)))
            assertTrue(row.fullContent.contains("缓存完成"))
            vm.onIntent(TtsCacheIntent.SetSelection(setOf(row.id)))
            vm.onIntent(TtsCacheIntent.ToggleExpand(row.id))
            assertTrue(row.id in vm.uiState.value.expandedIds)
        } finally {
            store.clear()
            Dispatchers.resetMain()
            AppLog.clear()
        }
    }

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
