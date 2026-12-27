package io.legado.app.help.readaloud.playback

import com.github.jing332.tts.readaloud.TtsServerSynthesizer
import io.legado.app.constant.AppLog
import io.legado.app.help.readaloud.voice.AiVoiceLineSynthesizer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** One per cache miss. Only a plugin can be replayed here, never a publication or an AI request. */
internal class CueSynthesis {
    private val started = System.nanoTime()
    private var retries = 0

    private var modelSummary: String? = null

    suspend fun system(attempt: suspend () -> Boolean): String? {
        currentCoroutineContext().ensureActive()
        return if (attempt()) null else "系统TTS合成失败"
    }

    suspend fun ai(attempt: suspend () -> AiVoiceLineSynthesizer.LineResult): String? {
        currentCoroutineContext().ensureActive()
        val result = attempt()
        modelSummary = result.summary
        retries = result.retries
        return result.reason
    }

    suspend fun synthesizeWithRetry(maxRetry: Int, attempt: suspend () -> TtsServerSynthesizer.Outcome): String? {
        while (true) {
            currentCoroutineContext().ensureActive()
            val result = attempt()
            if (result.ok) return null
            if (result.reason == "音频写入失败") return "音频落盘失败"
            if (retries >= maxRetry.coerceIn(0, 10)) {
                // Arbitrary plugin exception strings can include the request itself.
                return when {
                    result.reason?.contains("超时") == true -> "插件合成超时"
                    result.reason?.startsWith("声线缺少条目配置") == true -> "声线缺少条目配置"
                    result.reason == "合成失败（空音频）" -> "插件未返回音频"
                    else -> "插件合成失败，请检查配置与网络"
                }
            }
            delay(500)
            retries++
        }
    }

    fun log(chapter: String, stage: String, role: String, text: String, failure: String?, bytes: Long) {
        val status = if (failure == null) "成功 ${bytes}B" else "失败：$failure"
        val elapsed = (System.nanoTime() - started) / 1_000_000
        val retrySummary = when {
            failure?.contains("重试 $retries 次") == true -> ""
            modelSummary != null -> " · $modelSummary"
            else -> " · 重试 $retries 次"
        }
        AppLog.putAudio("【音频缓存·$chapter】$stage $role $status · ${elapsed}ms$retrySummary", detail = text)
    }
}
