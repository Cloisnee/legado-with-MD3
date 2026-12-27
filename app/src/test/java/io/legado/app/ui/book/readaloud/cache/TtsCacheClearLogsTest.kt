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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun evictingEntry801AndClearingRemoveDetailsAndOnlyExpiredSelection() {
        AppLog.clear()
        AppLog.putAudio("首条", detail = "将被淘汰的完整正文")
        repeat(799) { AppLog.putAudio("结果 $it", detail = "保留的第 $it 句") }
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val vm = TtsCacheViewModel()
        val store = ViewModelStore().apply { put("logs", vm) }
        try {
            val prior = vm.uiState.value.logs
            assertEquals(800, prior.size)
            val ids = prior.take(2).map { it.id }
            ids.forEach { vm.onIntent(TtsCacheIntent.ToggleExpand(it)) }
            vm.onIntent(TtsCacheIntent.SetSelection(ids.toSet()))
            assertEquals(ids.toSet(), vm.uiState.value.expandedIds)
            assertEquals(ids.toSet(), vm.uiState.value.selectedIds)
            AppLog.putAudio("最新", detail = "新正文")
            val state = vm.uiState.value
            assertEquals(800, state.logs.size)
            assertEquals(setOf(ids.last()), state.expandedIds); assertEquals(setOf(ids.last()), state.selectedIds)
            assertFalse(state.logs.any { "将被淘汰" in it.fullContent }); assertEquals("新正文\n最新", state.logs.last().fullContent)
            vm.onIntent(TtsCacheIntent.ClearLogs)
            assertTrue(vm.uiState.value.logs.isEmpty()); assertTrue(vm.uiState.value.selectedIds.isEmpty())
            assertTrue(vm.uiState.value.expandedIds.isEmpty()); assertTrue(AppLog.logs.isEmpty())
        } finally { store.clear(); Dispatchers.resetMain(); AppLog.clear() }
    }

    @Test fun pluginRetriesAloneAndEmitsOneFinalRowWithoutExceptionEcho() = kotlinx.coroutines.test.runTest {
        AppLog.clear()
        try {
            for (max in listOf(0, 2)) {
                var sent = 0
                val attempt = io.legado.app.help.readaloud.playback.CueSynthesis()
                val failure = attempt.synthesizeWithRetry(max) {
                    sent++
                    com.github.jing332.tts.readaloud.TtsServerSynthesizer.Outcome(false, "合成异常: 回显正文 mock-private")
                }
                assertEquals(max + 1, sent)
                assertEquals("插件合成失败，请检查配置与网络", failure)
                assertTrue(AppLog.logs.isEmpty())
                attempt.log("第1章", "预合成", "林砚", "回显正文", failure, 0)
                val row = AppLog.logs.single()
                assertEquals("回显正文", row.detail); assertTrue(row.message.contains("重试 $max 次"))
                assertFalse("回显正文" in row.message || "mock-private" in row.message); assertNull(row.throwable)
                AppLog.clear()
            }
            var writes = 0
            val attempt = io.legado.app.help.readaloud.playback.CueSynthesis()
            assertEquals("音频落盘失败", attempt.synthesizeWithRetry(2) {
                writes++
                com.github.jing332.tts.readaloud.TtsServerSynthesizer.Outcome(false, "音频写入失败")
            })
            assertEquals(1, writes)
        } finally { AppLog.clear() }
    }

    @Test fun systemAndAiInvocationsDoNotConsumePluginAttemptsOrRepeatFinalLogs() = kotlinx.coroutines.test.runTest {
        AppLog.clear()
        try {
            for (ok in listOf(true, false)) {
                var calls = 0
                val system = io.legado.app.help.readaloud.playback.CueSynthesis()
                assertEquals(if (ok) null else "系统TTS合成失败", system.system { calls++; ok })
                assertEquals(1, calls)
                for (stage in listOf("实时合成", "预合成", "批量合成")) {
                    val cue = io.legado.app.help.readaloud.playback.CueSynthesis()
                    var hostCalls = 0
                    val reason = cue.ai {
                        hostCalls++
                        io.legado.app.help.readaloud.voice.AiVoiceLineSynthesizer.LineResult(
                            if (ok) null else "已拒绝", 3, if (ok) 192 else 0, "响应失败 1、校验失败 2、重试 3 次")
                    }
                    assertEquals(1, hostCalls); assertEquals(if (ok) null else "已拒绝", reason)
                    cue.log("第1章", stage, "妹妹", "别忘了带伞。", reason, if (ok) 192L else 0L)
                    val row = AppLog.logs.single()
                    assertEquals("别忘了带伞。", row.detail); assertFalse("带伞" in row.message)
                    assertTrue(stage in row.message && "响应失败 1、校验失败 2、重试 3 次" in row.message)
                    assertEquals(ok, "成功" in row.message); AppLog.clear()
                }
            }
        } finally { AppLog.clear() }
    }
}
