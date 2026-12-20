package io.legado.app.model

import android.content.Context
import android.content.Intent
import android.os.Bundle
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.data.repository.ReadAloudVoicePoolRepository
import io.legado.app.data.repository.sourceKeyOf
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.model.PlaybackTimer
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.VoiceBankRoleType
import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.service.BaseReadAloudService
import io.legado.app.service.HttpReadAloudService
import io.legado.app.service.TTSReadAloudService
import io.legado.app.service.readaloud.ReadAloudBookSession
import io.legado.app.utils.GSON
import io.legado.app.utils.LogUtils
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.postEvent
import io.legado.app.utils.startForegroundServiceCompat
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.context.GlobalContext
import splitties.init.appCtx

object ReadAloud {
    val bookSession = ReadAloudBookSession()
    private val requests = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var requestId = 0L
    private val aloudSettingsGateway get() = org.koin.core.context.GlobalContext.get().get<io.legado.app.domain.gateway.ReadAloudSettingsGateway>()
    private var selectedAloudClass: Class<*>? = null
    private var aloudClass: Class<*>
        get() = selectedAloudClass ?: getReadAloudClass().also { selectedAloudClass = it }
        set(value) { selectedAloudClass = value }
    val ttsEngine get() = (bookSession.book ?: ReadBook.book)?.getTtsEngine() ?: aloudSettingsGateway.currentSettings.ttsEngine
    var coordinatorDefaultEngineType: String = ReadAloudVoice.ENGINE_SYSTEM
        private set
    var coordinatorDefaultEngineId: String = ""
        private set
    var coordinatorDefaultSpeakerId: String = ""
        private set

    /**
     * 变声器的混响 / 金属感这一层现在能不能生效。
     *
     * 它们是挂在朗读播放器**自己的音频会话**上的平台 AudioEffect：只有走文件合成 +
     * ExoPlayer 的网络路径才有我们持有的播放器。系统 TTS 直读时音频是引擎自己开的
     * AudioTrack，平台不把会话号给外部应用，那一层只能整个丢掉（音高/语速照旧有效）。
     * 管理页拿它来标「当前引擎不生效」，免得用户以为预设坏了。
     */
    val supportsSessionAudioEffect: Boolean
        get() = (if (BaseReadAloudService.isRun) aloudClass else getReadAloudClass()) != TTSReadAloudService::class.java

    private fun getReadAloudClass(): Class<*> {
        val ttsEngine = ttsEngine
        GSON.fromJsonObject<ReadAloudEngineSelection>(ttsEngine).getOrNull()
            ?.takeIf { it.engineType == ReadAloudVoice.ENGINE_TTS_SERVER }
            ?.let { selection ->
                coordinatorDefaultEngineType = selection.engineType
                coordinatorDefaultEngineId = selection.engineId
                coordinatorDefaultSpeakerId = selection.speakerId
                return HttpReadAloudService::class.java
            }
        setSystemCoordinatorDefault(ttsEngine)
        return if (needsFileSynthesisUpgrade()) {
            HttpReadAloudService::class.java
        } else {
            TTSReadAloudService::class.java
        }
    }

    private fun setSystemCoordinatorDefault(serializedEngine: String?) {
        coordinatorDefaultEngineType = ReadAloudVoice.ENGINE_SYSTEM
        coordinatorDefaultEngineId = GSON.fromJsonObject<SelectItem<String>>(serializedEngine)
            .getOrNull()?.value.orEmpty()
        coordinatorDefaultSpeakerId = ""
    }

    private fun needsFileSynthesisUpgrade(): Boolean = aloudSettingsGateway.currentSettings.useMultiSpeaker

    fun upReadAloudClass() {
        stop(appCtx)
        aloudClass = getReadAloudClass()
    }

    fun play(
        context: Context,
        play: Boolean = true,
        pageIndex: Int = ReadBook.durPageIndex,
        startPos: Int = 0,
        /** Absolute position in the processed chapter; preferred by the Canvas reader. */
        chapterPosition: Int? = null,
        fromReader: Boolean = true,
        continueAnalysisSession: Boolean = false,
    ) {
        val request = if (fromReader) ReadAloudBookSession.captureReader() else bookSession.state.value
        if (request?.book == null) return
        playRequest(context, request, play, pageIndex, startPos, chapterPosition, continueAnalysisSession)
    }

    internal fun playRequest(
        context: Context,
        request: ReadAloudBookSession.Snapshot,
        play: Boolean = true,
        pageIndex: Int = 0,
        startPos: Int = 0,
        chapterPosition: Int? = null,
        continueAnalysisSession: Boolean = false,
        resumePrepared: Boolean = false,
    ) {
        val requestedBook = request.book ?: return
        val analysisGeneration = if (continueAnalysisSession) {
            val previous = bookSession.state.value
            val playingBook = previous.book ?: return
            // An automatic restart cannot adopt another book or grant a fresh analysis generation.
            if (playingBook.bookUrl != requestedBook.bookUrl || sourceKeyOf(playingBook) != sourceKeyOf(requestedBook)) return
            previous.analysisGeneration
        } else GlobalContext.get().get<RaBuildGateway>().generation()
        val id = ++requestId
        val application = context.applicationContext
        requests.launch {
            if (BaseReadAloudService.isAlive &&
                (!BaseReadAloudService.isRun || !bookSession.owns(requestedBook.bookUrl))
            ) {
                stopRunning(application)
                val stopped = withTimeoutOrNull(2_000L) {
                    while (BaseReadAloudService.isAlive) delay(20)
                    true
                }
                if (stopped == null || id != requestId) return@launch
            }
            if (id != requestId) return@launch
            bookSession.adopt(request.copy(analysisGeneration = analysisGeneration))
            if (!BaseReadAloudService.isRun) {
                val configured = getReadAloudClass()
                // 只有直读引擎需要查池；仓库在 IO 上读取已启用的非空分组。
                val localBank = configured == TTSReadAloudService::class.java &&
                    GlobalContext.get().get<ReadAloudVoicePoolRepository>().loadActiveVoiceGroups().any {
                        when (it.effectiveRoleType()) {
                            VoiceBankRoleType.NARRATOR, VoiceBankRoleType.DEFAULT_DIALOG -> true
                            else -> false
                        }
                    }
                if (id != requestId) return@launch
                aloudClass = if (localBank || needsFileSynthesisUpgrade()) HttpReadAloudService::class.java else configured
            }
            startPlayback(application, play, pageIndex, startPos, chapterPosition, resumePrepared)
        }
    }

    private fun startPlayback(context: Context, play: Boolean, pageIndex: Int, startPos: Int,
        chapterPosition: Int?, resumePrepared: Boolean) {
        // 角色音听不见的第一个分岔口就在这里：系统直读那条服务只认自己这类音色。
        run {
            val settings = aloudSettingsGateway.currentSettings
            AppLog.put(
                "多角色朗读: 走${aloudClass.simpleName} 多角色朗读=${settings.useMultiSpeaker}",
            )
        }
        val intent = Intent(context, aloudClass)
        intent.action = IntentAction.play
        intent.putExtra("play", play)
        intent.putExtra("pageIndex", pageIndex)
        intent.putExtra("startPos", startPos)
        intent.putExtra("sessionGeneration", bookSession.state.value.generation)
        if (resumePrepared) intent.putExtra("resumePrepared", true)
        chapterPosition?.let { intent.putExtra("chapterPosition", it) }
        LogUtils.d("ReadAloud", intent.toString())
        try {
            context.startForegroundServiceCompat(intent)
        } catch (e: Exception) {
            val msg = "启动朗读服务出错\n${e.localizedMessage}"
            AppLog.put(msg, e)
            context.toastOnUi(msg)
        }
    }

    fun playByEventBus(
        play: Boolean = true,
        pageIndex: Int = ReadBook.durPageIndex,
        startPos: Int = 0,
        chapterPosition: Int? = null,
    ) {
        val bundle = Bundle().apply {
            putBoolean("play", play)
            putInt("pageIndex", pageIndex)
            putInt("startPos", startPos)
            chapterPosition?.let { putInt("chapterPosition", it) }
        }
        postEvent(EventBus.READ_ALOUD_PLAY, bundle)
    }

    fun pause(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.pause
            context.startForegroundServiceCompat(intent)
        }
    }

    fun resume(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.resume
            context.startForegroundServiceCompat(intent)
        }
    }

    fun stop(context: Context) {
        ++requestId
        stopRunning(context)
    }

    private fun stopRunning(context: Context) {
        if (BaseReadAloudService.requestStop()) {
            // Stopping an already-running service must not issue a new foreground-start request.
            // If its last start is still pending, the stop action could otherwise finish the
            // service without ever calling startForeground(), crashing the process on timeout.
            context.stopService(Intent(context, aloudClass))
        }
    }

    fun prevParagraph(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.prevParagraph
            context.startForegroundServiceCompat(intent)
        }
    }

    fun nextParagraph(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.nextParagraph
            context.startForegroundServiceCompat(intent)
        }
    }

    fun upTtsSpeechRate(context: Context) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.upTtsSpeechRate
            context.startForegroundServiceCompat(intent)
        }
    }

    fun syncLayout(context: Context = appCtx) {
        if (ReadBook.isCurrentBookReadAloud) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.syncReadAloudLayout
            context.startForegroundServiceCompat(intent)
        }
    }

    fun selectChapter(context: Context, index: Int) {
        if (!BaseReadAloudService.isRun) return
        val intent = Intent(context, aloudClass).apply {
            action = IntentAction.play
            putExtra("chapterIndex", index)
            putExtra("play", !BaseReadAloudService.pause)
            putExtra("chapterPosition", 0)
        }
        context.startForegroundServiceCompat(intent)
    }

    fun previousChapter(context: Context) = selectChapter(context, bookSession.chapterIndex - 1)
    fun nextChapter(context: Context) = selectChapter(context, bookSession.chapterIndex + 1)

    /**
     * 听书音频下载：只走文件合成那条服务，因为只有它能把每句落成文件。
     *
     * 下载和朗读共用同一个服务实例时才不冲突；正在用系统直读朗读时另起一个
     * HttpReadAloudService 会和服务通知号撞车，所以那种情况直接拒绝，不做绕行。
     */
    fun downloadAudio(context: Context, bookUrl: String, startChapter: Int, endChapter: Int) {
        if (BaseReadAloudService.isRun && aloudClass != HttpReadAloudService::class.java) {
            context.toastOnUi("正在用系统直读朗读，请先停止朗读再下载音频")
            return
        }
        val intent = Intent(context, HttpReadAloudService::class.java)
        intent.action = IntentAction.downloadReadAloudAudio
        intent.putExtra("bookUrl", bookUrl)
        intent.putExtra("startChapter", startChapter)
        intent.putExtra("endChapter", endChapter)
        startServiceIntent(context, intent, "启动听书下载")
    }

    fun cancelDownloadAudio(context: Context) {
        if (!BaseReadAloudService.isRun) return
        val intent = Intent(context, HttpReadAloudService::class.java)
        intent.action = IntentAction.cancelDownloadReadAloudAudio
        startServiceIntent(context, intent, "取消听书下载")
    }

    private fun startServiceIntent(context: Context, intent: Intent, label: String) {
        try {
            context.startForegroundServiceCompat(intent)
        } catch (e: Exception) {
            val msg = "${label}出错\n${e.localizedMessage}"
            AppLog.put(msg, e)
            context.toastOnUi(msg)
        }
    }

    fun setTimer(context: Context, minute: Int) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.setTimer
            intent.putExtra("minute", PlaybackTimer.normalize(minute))
            context.startForegroundServiceCompat(intent)
        }
    }

    /** 章节定时剩余章数；0 关闭。走独立 action，避免清掉分钟倒计时。 */
    fun setTimerChapters(context: Context, chapters: Int) {
        if (BaseReadAloudService.isRun) {
            val intent = Intent(context, aloudClass)
            intent.action = IntentAction.setTimerChapters
            intent.putExtra("chapters", PlaybackTimer.normalizeChapters(chapters))
            context.startForegroundServiceCompat(intent)
        }
    }

}
