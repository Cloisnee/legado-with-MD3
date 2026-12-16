package io.legado.app.service

import android.annotation.SuppressLint
import android.app.Application
import android.app.PendingIntent
import android.content.Intent
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackCursor
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackQueue
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.ReadAloudEmotion
import io.legado.app.domain.model.readaloud.SpeechEngineRoute
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechVoiceRouter
import io.legado.app.domain.model.readaloud.SystemTtsVoiceConfig
import io.legado.app.domain.model.settings.OtherSettings
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.domain.usecase.PlanOutcome
import io.legado.app.domain.usecase.SynthesizeChapterAudioUseCase
import io.legado.app.feature.reader.core.readaloud.ReaderReadAloudChapter
import io.legado.app.feature.reader.core.source.ReaderChapterSourceParser
import io.legado.app.feature.reader.platform.AndroidReaderHtmlSemanticTextResolver
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.data.repository.ReadAloudAudioCacheRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.data.repository.sourceKeyOf
import io.legado.app.domain.gateway.RaBookIdentityGateway
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.data.repository.TtsServerCenterRepository
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.audio.AudioChapterPrelude
import io.legado.app.help.readaloud.audio.AudioLaneEngine
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.audio.AudioSynthQueue
import io.legado.app.help.readaloud.audio.SfxLoudnessNormalizer
import io.legado.app.help.readaloud.playback.LoudnessNormalizer
import io.legado.app.help.readaloud.playback.ReadAloudAudioCacheKeys
import io.legado.app.help.readaloud.playback.ReadAloudAudioStore
import io.legado.app.help.readaloud.playback.SystemTtsFileSynthesizer
import io.legado.app.help.readaloud.playback.isUsableCacheFile
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadBook
import io.legado.app.utils.ChapterLabels
import io.legado.app.utils.GSON
import io.legado.app.utils.servicePendingIntent
import io.legado.app.utils.toastOnUi
import splitties.systemservices.notificationManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.pow
import org.koin.core.context.GlobalContext
import org.koin.java.KoinJavaComponent.get
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 文件合成朗读服务：以内置引擎（TTS Server）声线为主；「在线朗读」引擎已拔除（类名历史沿革保留）。
 */
@SuppressLint("UnsafeOptInUsageError")
class HttpReadAloudService : BaseReadAloudService(),
    Player.Listener {
    override val useSpeechPlaybackQueue: Boolean = true

    /** 全局语速统一走播放端变速；源级语速由各声线条目自带（traitsJson）。 */
    protected override val currentSpeechRate: Float
        get() = globalPlaybackSpeed

    private val readAloudSettingsGateway = GlobalContext.get().get<ReadAloudSettingsGateway>()
    private val readSettingsGateway = GlobalContext.get().get<ReadSettingsGateway>()
    private val otherSettingsGateway = GlobalContext.get().get<OtherSettingsGateway>()
    private var readAloudSettings: ReadAloudSettings = readAloudSettingsGateway.currentSettings
    private var readSettings: ReadSettings = readSettingsGateway.currentSettings
    private var otherSettings: OtherSettings = otherSettingsGateway.currentSettings

    private val speechRatePlay: Int
        get() = if (readAloudSettings.ttsFollowSys) 5 else readAloudSettings.ttsSpeechRate

    /**
     * 全局语速倍率, 由设置里的朗读语速换算而来, 在播放端 (ExoPlayer) 变速,
     * 对所有来源的音频 (http/系统/服务器合成) 统一生效。
     */
    private val globalPlaybackSpeed: Float
        get() = (speechRatePlay + 5) / 10f

    private data class PreDownloadChapter(
        val book: String,
        val bookKey: String,
        val chapterIndex: Int,
        val chapterTitle: String,
        val queue: ReadAloudPlaybackQueue,
        val contentList: List<String>,
        val generation: Long,
    )

    private val exoPlayer: ExoPlayer by lazy {
        ExoPlayer.Builder(this).build()
    }

    private var speechRate: Int = speechRatePlay + 5
    private var downloadTask: Coroutine<*>? = null
    private var preDownloadJob: Job? = null
    private var playIndexJob: Job? = null
    private var downloadErrorNo: Int = 0
    private var playErrorNo = 0
    private val downloadTaskActiveLock = Mutex()
    private val systemTtsFileSynthesizer by lazy { SystemTtsFileSynthesizer(this) }

    // ---- B11 响度均衡（播放端 LoudnessEnhancer；条目增益随 MediaItem.mediaId 携带）----
    private val loudness by lazy { GlobalContext.get().get<LoudnessNormalizer>() }
    private val loudnessRepo by lazy { TtsServerCenterRepository(applicationContext as Application) }
    private var loudnessBalanceOn = false
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var lastLoudnessSummary = ""
    /** 批215：最近一次请求的声线增益（mB；会话就绪/重建后回放用；绝不落到 session=0 全局会话） */
    private var loudnessGainMb: Int = 0
    // [TTS-Server 移植] 内嵌引擎合成器（engineType = tts_server）
    private val ttsServerSynthesizer by lazy {
        com.github.jing332.tts.readaloud.TtsServerSynthesizer(this)
    }
    // [B8] 朗读音频缓存：持久化于 <数据根>/data/audio/<书名>/<章>/<条目>_<hash>.mp3（不再写索引文件）
    private val audioCache by lazy { GlobalContext.get().get<ReadAloudAudioCacheRepository>() }
    private val raBuild: RaBuildGateway by lazy { GlobalContext.get().get<RaBuildGateway>() }
    private val chapterCards: io.legado.app.data.repository.ChapterCardRepository by lazy {
        GlobalContext.get().get<io.legado.app.data.repository.ChapterCardRepository>()
    }
    private val bookIdentity: RaBookIdentityGateway by lazy {
        GlobalContext.get().get<RaBookIdentityGateway>()
    }
    private val catalog: ReadAloudCatalogRepository by lazy {
        GlobalContext.get().get<ReadAloudCatalogRepository>()
    }
    private val analysisConfig by lazy { GlobalContext.get().get<AnalysisConfigStore>() }

    // ---- B33 音效/BGM/环境·四轨（音频小闭环；全部 runCatching 静默降级，不影响原朗读链路）----
    private var laneEngine: AudioLaneEngine? = null

    // ---- B33.3c 缺失音频自动合成队列（串行补缺；随服务生命周期启停）----
    private var synthQueue: AudioSynthQueue? = null

    private fun synthQueueOrCreate(): AudioSynthQueue? = runCatching {
        synthQueue ?: AudioSynthQueue(
            appContext = applicationContext,
            scope = lifecycleScope,
            settings = { readAloudSettings },
            chapterKey = {
                runCatching {
                    val bookUrl = (bookSession.book ?: ReadBook.book)?.bookUrl.orEmpty()
                    val idx = bookSession.chapterIndex.takeIf { it >= 0 }
                        ?: readerReadAloudChapter?.chapterIndex ?: ReadBook.durChapterIndex
                    "$bookUrl|$idx"
                }.getOrDefault("default")
            },
        ).also { synthQueue = it }
    }.getOrNull()

    // ---- B33.4-前置：「音效与背景音」章节预合成闭环（统计/远程/合成/总结 + 静默章） ----
    private var audioPrelude: AudioChapterPrelude? = null

    /** B33.4b：当前音频章键（bookUrl|idx；计划异步装载的竞态守卫） */
    private var currentAudioChapterKey: String = ""

    private fun audioPreludeOrCreate(): AudioChapterPrelude? = runCatching {
        audioPrelude ?: AudioChapterPrelude(
            appContext = applicationContext,
            scope = lifecycleScope,
            queue = { synthQueueOrCreate() },
            enabled = { readAloudSettings.alEnabled },
        ).also { audioPrelude = it }
    }.getOrNull()

    private fun laneEngineOrCreate(): AudioLaneEngine? {
        if (!readAloudSettings.alEnabled) return null
        laneEngine?.let { return it }
        return runCatching {
            AudioLaneEngine(
                appContext = applicationContext,
                scope = lifecycleScope,
                serviceActive = { !pause },
                onMissing = { kind, keyword, desc -> synthQueueOrCreate()?.enqueue(kind, keyword, null, desc) },
            ).also {
                it.applySettings(readAloudSettings)
                laneEngine = it
                AppLog.putAudioVisual(
                    "【视听·引擎】四轨就绪：音效 ${readAloudSettings.alSfxVolume}% · 环境 ${readAloudSettings.alAmbVolume}%" +
                        " · BGM ${readAloudSettings.alBgmVolume}%"
                )
            }
        }.getOrNull()
    }

    private fun laneCueInfo(index: Int): AudioLaneEngine.CueInfo? {
        playbackQueue.cues.getOrNull(index)?.let {
            // B33.4b：段序号 = 队列体序号 + 1（含标题 cue 偏移；标题行 para=0 不参与计划）
            val para = index - playbackQueue.leadingTitleCueCount + 1
            return AudioLaneEngine.CueInfo(it.text, it.isChapterTitle, para.coerceAtLeast(0))
        }
        val text = contentList.getOrNull(index) ?: return null
        return AudioLaneEngine.CueInfo(text, isChapterTitleAt(index))
    }

    private fun laneCueStarted() {
        val engine = laneEngineOrCreate() ?: return
        val cue = laneCueInfo(nowSpeak)
        playingPara = cue?.para ?: 0
        runCatching { engine.onCue(nowSpeak, cue) }
        if (cue != null && !cue.isChapterTitle && cue.para > 0) {
            val chapter=readerReadAloudChapter?.chapterIndex ?: ReadBook.durChapterIndex
            val book=activeBookKey;val source=ReadBook.book?.let(::sourceKeyOf).orEmpty()
            if(book.isNotBlank()&&chapter>=0) lifecycleScope.launch {
                runCatching { GlobalContext.get().get<io.legado.app.help.readaloud.visual.StoryboardVisualService>()
                    .scheduleLive(book,source,chapter,cue.para,playbackQueue.cues.getOrNull(nowSpeak)?.characterId) }
            }
        }
    }

    /** B8.6：单次合成超时（秒→毫秒，设置 5–120 秒） */
    private val ttsSynthTimeoutMs: Long
        get() = readAloudSettings.ttsSynthTimeoutSec.coerceIn(5, 120) * 1000L

    /** B8.6：请求失败后的最大重试次数（设置 0–10；0=不重试） */
    private val ttsMaxRetryCount: Int
        get() = readAloudSettings.ttsMaxRetry.coerceIn(0, 10)

    // 合成失败时的临时静音占位（不进缓存目录，避免「失败」被当成「已合成」）
    private val silentFile by lazy {
        File(cacheDir, "readAloudSilent/silent.mp3").apply {
            parentFile?.mkdirs()
            if (!exists() || length() == 0L) {
                writeBytes(resources.openRawResource(R.raw.silent_sound).readBytes())
            }
        }
    }

    private var destroyed = false
    private var playingPara = 0

    private fun attachPlan(ev: AudioPlanStore.PlanUpdated) {
        if (destroyed || !ev.matches(activeBookKey, ReadBook.book?.bookUrl, readerReadAloudChapter?.chapterIndex,
                currentChapterScriptHash, chapterSoundscape?.directorRevision ?: 0L)) return
        chapterSoundscape = ev.plan
        val key = "${ev.bookUrl}|${ev.chapterIndex}"
        if (!readAloudSettings.alEnabled || currentAudioChapterKey != key) return
        runCatching {
            laneEngineOrCreate()?.onChapterPlan(ev.plan, currentPara = playingPara) ?: return
            audioPreludeOrCreate()?.startChapter(key, emptyList(), ev.plan, chapterTag())
            AppLog.putAudioVisual("【视听·挂载·${chapterTag()}】声效已热挂载到当前朗读（第 ${playingPara.coerceAtLeast(1)} 句起生效）")
        }.onFailure { AppLog.putAudioVisual("【视听·挂载·${chapterTag()}】声效挂载失败：${it.localizedMessage}") }
    }

    override fun onCreate() {
        super.onCreate()
        lifecycleScope.launch { AudioPlanStore.updates.collect { attachPlan(it) } }
        exoPlayer.addListener(this)
        exoPlayer.setPlaybackSpeed(globalPlaybackSpeed)
        lifecycleScope.launch {
            readAloudSettingsGateway.settings.collectLatest {
                readAloudSettings = it
                // 全局语速为播放端变速, 设置变化即时生效, 无需重新合成
                exoPlayer.setPlaybackSpeed(globalPlaybackSpeed)
                // B33 四轨：音量/开关即时生效
                runCatching { laneEngine?.applySettings(it) }
            }
        }
        lifecycleScope.launch {
            readSettingsGateway.settings.collectLatest { readSettings = it }
        }
        lifecycleScope.launch {
            otherSettingsGateway.settings.collectLatest { otherSettings = it }
        }
    }

    override fun onDestroy() {
        destroyed = true
        super.onDestroy()
        downloadTask?.cancel()
        preDownloadJob?.cancel()
        audioDownloadTask?.cancel()
        runCatching { laneEngine?.release() }
        laneEngine = null
        runCatching { synthQueue?.release() }
        synthQueue = null
        exoPlayer.release()
        loudnessEnhancer?.release()
        loudnessEnhancer = null
        val book = ReadBook.book?.name.orEmpty()
        val chapterIndex = readerReadAloudChapter?.chapterIndex ?: -1
        Coroutine.async {
            systemTtsFileSynthesizer.close()
            // 过期清理（audioCacheCleanTime<=0 表示持久保留，交由音频管理页删除）
            if (book.isNotEmpty() && chapterIndex >= 0) {
                runCatching {
                    val removed = audioCache.cleanupExpired(
                        bookKey = activeBookKey.ifBlank { runCatching { bookIdentity.bookKeyOf(ReadBook.book?.bookUrl.orEmpty()) }.getOrNull().orEmpty() },
                        keepChapterIndex = chapterIndex,
                        keepMinutes = readAloudSettings.audioCacheCleanTime,
                    )
                    // 自动清理过的章同步摘「已下载」标记（一视同仁，不豁免）
                    val bookUrl = ReadBook.book?.bookUrl
                    if (removed.isNotEmpty() && !bookUrl.isNullOrBlank()) {
                        removed.forEach { idx ->
                            runCatching { ReadAloudAudioStore.deleteChapterMarker(bookUrl, idx) }
                        }
                    }
                }
            }
        }
    }

    override fun play() {
        pageChanged = false
        refreshLoudnessFlags()
        runCatching { laneEngineOrCreate()?.onChapterStarted() }
        exoPlayer.stop()
        if (!requestFocus()) return
        if (contentList.isEmpty()) {
            AppLog.putDebug("朗读列表为空")
            ReadBook.continueReadAloud(play = true)
        } else {
            super.play()
            downloadAndPlayAudios()
        }
    }

    override fun onPlaybackStateReplaced() {
        super.onPlaybackStateReplaced()
        currentAudioChapterKey = ""
        playingPara = 0
        val chapter = readerReadAloudChapter ?: return
        // 关闭准备期读取文件与主线程发布章节之间的事件窗口。
        val key = activeBookKey
        val url = ReadBook.book?.bookUrl.orEmpty()
        lifecycleScope.launch {
            AudioPlanStore.load(key, url, chapter.chapterIndex)?.let {
                attachPlan(AudioPlanStore.PlanUpdated(key, url, chapter.chapterIndex, it))
            }
        }
        AppLog.putAudio(
            "【音频缓存·${chapterTag()}】播放队列就绪：${contentList.size}条"
        )
    }

    override fun playStop() {
        exoPlayer.stop()
        playIndexJob?.cancel()
        preDownloadJob?.cancel()
        currentAudioChapterKey = ""
        runCatching { audioPrelude?.finishChapter() }
        runCatching { laneEngine?.onStopped() }
    }

    // ---- 听书音频下载（下载区：<filesDir>/readAloudAudio/…，读写见 ReadAloudAudioStore） ----

    private var audioDownloadTask: Coroutine<*>? = null
    private val audioDownloadSentences = AtomicInteger(0)
    private val audioDownloadFailed = AtomicInteger(0)
    private val audioDownloadSystemSkipped = AtomicInteger(0)

    private val synthesizeChapterAudio by lazy {
        GlobalContext.get().get<SynthesizeChapterAudioUseCase>()
    }

    /**
     * 把 [start]..[end] 章的朗读音频合成进下载区（「只下本章」= start == end）。
     *
     * 合成复用「书籍音频」那条批量用例（同一命名契约、同一剧本来源）；每句先合成进缓存目录、
     * 再复制进下载区（缓存会被清，下载区不会）。无剧本章跳过并在进度里记数；系统声线句
     * 一期跳过（二期补合成）。与实时朗读串行（共用同一插件引擎，音色插件不耐并发）。
     */
    private fun startAudioDownload(bookUrl: String, start: Int, end: Int) {
        val book = appDb.bookDao.getBook(bookUrl) ?: return
        val downloadOnly = exoPlayer.mediaItemCount == 0 && !exoPlayer.isPlaying
        val last = end.coerceAtLeast(start)
        audioDownloadTask?.cancel()
        audioDownloadFailed.set(0)
        audioDownloadSystemSkipped.set(0)
        ReadAloudAudioStore.updateProgress(
            ReadAloudAudioStore.Progress(
                running = true,
                bookUrl = bookUrl,
                chapterTotal = last - start + 1,
            )
        )
        audioDownloadTask = execute {
            downloadTaskActiveLock.withLock {
                preDownloadJob?.cancel()
                var chapterDone = 0
                var skippedNoScript = 0
                for (index in start..last) {
                    ensureActive()
                    if (appDb.bookChapterDao.getChapter(bookUrl, index) == null) break
                    val hasScript = runCatching {
                        val sourceKey = sourceKeyOf(book)
                        val bookKey = bookIdentity.bookKeyOf(book.bookUrl) ?: return@runCatching false
                        val currentText = GlobalContext.get().get<io.legado.app.help.readaloud.analysis.ChapterTextProvider>()
                            .load(book, index, allowDownload = false) ?: return@runCatching false
                        val build = raBuild.getBuild(bookKey, sourceKey, index)
                        build?.state == io.legado.app.domain.model.readaloud.v4.RaChapterState.SCRIPT_READY &&
                            build.contentHash == currentText.contentHash &&
                            !build.analysisId.isNullOrBlank() && raBuild.segments(build.analysisId).isNotEmpty()
                    }.getOrDefault(false)
                    if (!hasScript) {
                        // 剧本门禁（执行端双保险）：无剧本章跳过并注明
                        skippedNoScript++
                        chapterDone++
                        AppLog.putAudio("【听书下载·第${index + 1}章】跳过：本章暂无剧本")
                        ReadAloudAudioStore.updateProgress(
                            ReadAloudAudioStore.progress.value.copy(
                                chapterDone = chapterDone,
                                skipped = skippedNoScript,
                            )
                        )
                        upAudioDownloadNotification(force = true)
                        continue
                    }
                    val label = runCatching {
                        catalog.chapterShortLabel(bookUrl, index)
                    }.getOrDefault("第${index + 1}章")
                    ReadAloudAudioStore.updateProgress(
                        ReadAloudAudioStore.progress.value.copy(currentChapter = label)
                    )
                    val result = synthesizeChapterAudio(
                        book = book.name,
                        chapterIndex = index,
                        speechRateOverride = speechRate,
                        onProgress = { processed, total ->
                            ReadAloudAudioStore.updateProgress(
                                ReadAloudAudioStore.progress.value.copy(
                                    sentenceTotal = total,
                                    sentenceDone = processed,
                                )
                            )
                        },
                    )
                    audioDownloadSystemSkipped.addAndGet(result.skippedOtherEngine)
                    // 音频已直接合成进「书籍音频」目录（不再复制）；这里只记“已下载”标记
                    val fileNames = result.files.map { it.nameWithoutExtension }
                    audioDownloadSentences.addAndGet(fileNames.size)
                    audioDownloadFailed.addAndGet(result.failed)
                    if (fileNames.isNotEmpty()) {
                        ReadAloudAudioStore.record(bookUrl, index, label, fileNames)
                    }
                    chapterDone++
                    ReadAloudAudioStore.updateProgress(
                        ReadAloudAudioStore.progress.value.copy(
                            chapterDone = chapterDone,
                            failed = audioDownloadFailed.get(),
                            skipped = skippedNoScript,
                        )
                    )
                    upAudioDownloadNotification(force = true)
                }
                ReadAloudAudioStore.finishProgress()
                upAudioDownloadNotification(force = true)
                toastOnUi("听书音频下载结束")
                AppLog.putAudio(
                    "【听书下载】结束：新增 ${audioDownloadSentences.get()} 句、" +
                        "失败 ${audioDownloadFailed.get()} 句、跳过 $skippedNoScript 章（无剧本）、" +
                        "系统声线跳过 ${audioDownloadSystemSkipped.get()} 句"
                )
                if (audioDownloadSystemSkipped.get() > 0) {
                    toastOnUi(getString(R.string.read_aloud_audio_download_system_voice_hint))
                }
                stopSelfIfDownloadOnly(downloadOnly)
            }
        }.onError {
            if (it !is CancellationException) {
                AppLog.put("听书音频下载失败\n${it.localizedMessage}", it)
            }
            ReadAloudAudioStore.finishProgress()
            notificationManager.cancel(NotificationId.ReadAloudAudioDownload)
            stopSelfIfDownloadOnly(downloadOnly)
        }
    }

    /**
     * 只为下载而开着的服务在下完后自己关掉（以当前播放状态为准：下载期间点了朗读就不停）。
     * 问播放状态必须回主线程——ExoPlayer 只允许在创建它的线程访问。
     */
    private fun stopSelfIfDownloadOnly(startedAsDownloadOnly: Boolean) {
        if (!startedAsDownloadOnly) return
        execute(context = Dispatchers.Main) {
            if (!exoPlayer.isPlaying && exoPlayer.mediaItemCount == 0) {
                BaseReadAloudService.requestStop()
                stopSelf()
            }
        }
    }

    private fun cancelAudioDownload() {
        audioDownloadTask?.cancel()
        audioDownloadTask = null
        ReadAloudAudioStore.finishProgress()
        notificationManager.cancel(NotificationId.ReadAloudAudioDownload)
    }

    private var lastAudioDownloadNotifyMs = 0L

    /** 下载通知：章节走进度条，句子数写在正文里（节流 500ms；force=true 时必刷）。 */
    private fun upAudioDownloadNotification(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAudioDownloadNotifyMs < 500L) return
        lastAudioDownloadNotifyMs = now
        val progress = ReadAloudAudioStore.progress.value
        if (!progress.running) {
            notificationManager.cancel(NotificationId.ReadAloudAudioDownload)
            return
        }
        val current = progress.currentChapter
        val notification = NotificationCompat.Builder(this, AppConst.channelIdDownload)
            .setSmallIcon(R.drawable.ic_download_done)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentTitle(getString(R.string.read_aloud_audio_download_entry))
            .setContentText(
                "${progress.chapterDone}/${progress.chapterTotal} · " +
                    "${progress.sentenceDone}/${progress.sentenceTotal}" +
                    if (current.isBlank()) "" else " · $current"
            )
            .setProgress(progress.chapterTotal.coerceAtLeast(1), progress.chapterDone, false)
            .build()
        notificationManager.notify(NotificationId.ReadAloudAudioDownload, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            IntentAction.downloadReadAloudAudio -> startAudioDownload(
                intent.getStringExtra("bookUrl").orEmpty(),
                intent.getIntExtra("startChapter", ReadBook.durChapterIndex),
                intent.getIntExtra("endChapter", ReadBook.durChapterIndex),
            )

            IntentAction.cancelDownloadReadAloudAudio -> cancelAudioDownload()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    // ---------------- B11 响度均衡 ----------------

    /** 刷新响度均衡开关（每次 play() 读取；运行中改设置 = 下次播放生效） */
    private fun refreshLoudnessFlags() {
        loudnessBalanceOn = runCatching { loudnessRepo.readLoudnessBalanceNow() }.getOrDefault(false)
        if (!loudnessBalanceOn) return
        // B11.1：学习进度变化时留一条可见日志（无变化不刷；P1.6.2 增记声效样本数）
        // 声效计数的存储上下文由声效引擎初始化时注入；这里先补一次，避免首章日志读到 0（仅日志时序）
        runCatching { SfxLoudnessNormalizer.remember(applicationContext) }
        val voices = loudness.learnedVoiceCount()
        val samples = loudness.learnedSampleCount()
        val sfxCount = runCatching { SfxLoudnessNormalizer.learnedCount() }.getOrDefault(0)
        val summary = "$voices|$samples|$sfxCount"
        if (summary != lastLoudnessSummary) {
            lastLoudnessSummary = summary
            AppLog.putAudio("【响度均衡】已启用：已学习 $voices 个声线 / $samples 条样本 / 声效 $sfxCount 条")
        }
    }

    /**
     * 应用当前条目的声线增益（mB）。
     * 批215 加固：负增益走播放器音量衰减（纯衰减；不再对「增强器」负向设置）；
     * 正增益走 LoudnessEnhancer 且仅在音频会话就绪（sessionId != 0）后创建——未就绪先暂存，
     * 由 [onAudioSessionIdChanged] 重建后补应用（杜绝 session=0 的全局混合会话误挂）；
     * 0dB 关闭增强器（避免压缩器空转）；开关关闭时释放并复位音量。
     */
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun applyLoudnessGain(gainMb: Int) {
        if (!loudnessBalanceOn) {
            loudnessEnhancer?.release()
            loudnessEnhancer = null
            loudnessGainMb = 0
            exoPlayer.volume = 1f
            return
        }
        loudnessGainMb = gainMb.coerceIn(-6000, 6000)
        applyLoudnessGainNow(loudnessGainMb)
    }

    /** 批215：按当前增益落器（会话未就绪时正增益暂存，等 [onAudioSessionIdChanged] 补上） */
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun applyLoudnessGainNow(gainMb: Int) {
        try {
            if (!loudnessBalanceOn) return
            if (gainMb >= 0) {
                exoPlayer.volume = 1f
                if (gainMb == 0) {
                    loudnessEnhancer?.enabled = false
                    return
                }
                val enhancer = ensureLoudnessEnhancer() ?: return // 会话未就绪：loudnessGainMb 已暂存
                enhancer.setTargetGain(gainMb)
                enhancer.enabled = true
            } else {
                loudnessEnhancer?.enabled = false
                exoPlayer.volume = 10.0.pow(gainMb / 2000.0).toFloat().coerceIn(0f, 1f)
            }
        } catch (e: Exception) {
            AppLog.putDebug("响度均衡应用失败: ${e.localizedMessage}")
        }
    }

    /** 批215：懒建增强器；会话未就绪返回 null（绝不创建到 session=0） */
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun ensureLoudnessEnhancer(): LoudnessEnhancer? {
        loudnessEnhancer?.let { return it }
        val sid = exoPlayer.audioSessionId
        if (sid == 0) return null
        return LoudnessEnhancer(sid).also { loudnessEnhancer = it }
    }

    /** 批215：音频会话就绪/变化——重建响度增强器并回放最近增益（防旧会话/全局会话残留） */
    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onAudioSessionIdChanged(audioSessionId: Int) {
        runCatching {
            loudnessEnhancer?.release()
            loudnessEnhancer = null
            if (audioSessionId == 0 || !loudnessBalanceOn) return@runCatching
            applyLoudnessGainNow(loudnessGainMb)
        }
    }

    private fun updateNextPos(naturalCompletion: Boolean = false) {
        if (!playbackQueue.isEmpty) {
            val current = playbackCursor ?: ReadAloudPlaybackCursor(nowSpeak, paragraphStartPos)
            playbackQueue.next(current)?.let(::moveToPlaybackCursor) ?: if (naturalCompletion) {
                completeCurrentChapter()
            } else {
                nextChapter()
            }
            return
        }
        readAloudNumber += contentList[nowSpeak].length + 1 - paragraphStartPos
        // 页内切段不引入换行符，累加会漂移，用段落绝对位置重算
        readAloudNumber = paragraphChapterPositionAt(nowSpeak + 1) ?: 0
        paragraphStartPos = 0
        if (nowSpeak < contentList.lastIndex) {
            nowSpeak++
        } else {
            if (naturalCompletion) completeCurrentChapter() else nextChapter()
        }
    }

    private fun downloadAndPlayAudios() {
        exoPlayer.clearMediaItems()
        downloadTask?.cancel()
        preDownloadJob?.cancel()
        downloadTask = execute {
            downloadTaskActiveLock.withLock {
                ensureActive()

                val audioBookKey = activeBookKey
                val audioChapter = readerReadAloudChapter?.chapterIndex ?: ReadBook.durChapterIndex
                val audioGeneration = raBuild.generation()


                // B8.6：本章合成检查计数（预合成失败条目的补合成情况可见化）
                var chapterNew = 0
                var chapterHit = 0
                var chapterFail = 0
                contentList.forEachIndexed { index, content ->
                    ensureActive()
                    if (index < nowSpeak) return@forEachIndexed
                    var text = content
                    if (paragraphStartPos > 0 && index == nowSpeak) {
                        text = text.substring(paragraphStartPos)
                    }
                    val routedVoice = voiceForCue(playbackQueue, index)
                    val cue = playbackQueue.cues.getOrNull(index)
                    val cueEmotion = cue?.emotion.orEmpty()
                    val cueRoleType = cue?.roleType ?: SpeechRoleType.Unknown
                    val voiceKey = ReadAloudAudioCacheKeys.voiceKey(
                        voice = routedVoice,
                        emotion = cueEmotion,
                        instruction = cue?.instruction.orEmpty(),
                        roleType = cueRoleType,
                    )
                    // 章节标题 cue 序号 = -1（leadingTitleCueCount 已把标题计入 cue 序号）
                    val segIndex = index - playbackQueue.leadingTitleCueCount
                    val cacheFile = cueCacheFile(segIndex, text, voiceKey)
                    val speakText = text.replace(AppPattern.notReadAloudRegex, "")
                    val cueLabel = cueLabel(index, routedVoice)
                    if (speakText.isEmpty()) {
                        AppLog.putAudio("【音频缓存·${chapterTag()}】空文本→静音占位 $cueLabel | ${snippet(text)}")
                    } else if (!cacheFile.isValidAudio()) {
                        val t0 = System.currentTimeMillis()
                        val failReason = runCatching {
                            io.legado.app.help.readaloud.playback.AudioCachePublisher.synthesize(
                                raBuild, audioBookKey, audioChapter, audioGeneration, cacheFile,
                            ) { partFile ->
                                when (routedVoice.engineType) {
                                    ReadAloudVoice.ENGINE_SYSTEM -> synthesizeWithRetry(cueLabel, speakText) {
                                        val config = runCatching {
                                            GSON.fromJson(
                                                routedVoice.traitsJson,
                                                SystemTtsVoiceConfig::class.java,
                                            )
                                        }.getOrNull() ?: SystemTtsVoiceConfig()
                                        // 全局语速已改为播放端变速, 系统合成只使用音色自带语速, 避免叠加
                                        if (systemTtsFileSynthesizer.synthesize(
                                                routedVoice.engineId,
                                                routedVoice.speakerId,
                                                speakText,
                                                partFile,
                                                config.speechRate ?: 1f,
                                                config.pitch ?: 1f,
                                            )
                                        ) null else "系统TTS合成失败"
                                    }

                                    ReadAloudVoice.ENGINE_TTS_SERVER -> synthesizeWithRetry(cueLabel, speakText) {
                                        // 批212d：按「精确条目」合成（traitsJson=条目配置；不回退全局查找）
                                        // 情绪按冻结计划下发（角色“平静”原样保留）；插件经 ttsrv.tts.emotion 读取
                                        val outcome = ttsServerSynthesizer.synthesize(
                                            routedVoice.traitsJson,
                                            speakText,
                                            partFile,
                                            ttsSynthTimeoutMs,
                                            emotion = ReadAloudEmotion.forPlugin(cueEmotion),
                                            instruction = cue?.instruction.orEmpty(),
                                            maxWatermarkRetry = readAloudSettings.watermarkRetry,
                                        )
                                        if (outcome.ok) null else (outcome.reason ?: "未知原因")
                                    }

                                    else -> "不支持的引擎类型: ${routedVoice.engineType}"
                                }
                            }
                        }.onFailure {
                            when (it) {
                                is CancellationException -> Unit
                                else -> {
                                    AppLog.putAudio("【音频缓存·${chapterTag()}】合成异常，已暂停朗读: ${it.localizedMessage}", it)
                                    pauseReadAloud()
                                }
                            }
                            return@execute
                        }.getOrNull()
                        if (failReason == null) {
                            raBuild.publishIfGeneration(audioBookKey, audioChapter, audioGeneration) {
                                ReadBook.book?.let { audioCache.ensureMeta(audioBookKey, it.bookUrl, it.name, it.author) }
                                true
                            }
                            chapterNew++
                            AppLog.putAudio(
                                "【音频缓存·${chapterTag()}】已缓存 $cueLabel " +
                                    "${cacheFile.length() / 1024}KB " +
                                    "${System.currentTimeMillis() - t0}ms | ${snippet(speakText)}"
                            )
                            // B11.1 响度均衡：当前章即时合成完成 → 异步测量并学习（原缺口）
                            loudness.measureAsync(routedVoice, cacheFile)
                        } else {
                            // 失败不落缓存（避免「失败」被当成「已合成」）；播放时用临时静音占位
                            AppLog.putAudio(
                                "【音频缓存·${chapterTag()}】合成失败→静音占位 $cueLabel: $failReason | ${snippet(speakText)}"
                            )
                        }
                    } else {
                        chapterHit++
                        // B11 响度均衡：缓存命中且该声线样本不足 → 异步补测（失败静默）
                        if (loudnessBalanceOn && loudness.needsSamples(routedVoice)) {
                            loudness.measureAsync(routedVoice, cacheFile)
                        }
                    }
                    // B11 响度均衡：条目增益随 MediaItem 携带（切段时应用；未启用=0）
                    val cueGainMb = if (loudnessBalanceOn) loudness.gainMbFor(routedVoice) else 0
                    val mediaItem = MediaItem.fromUri(
                        Uri.fromFile(if (cacheFile.isValidAudio()) cacheFile else silentFile)
                    ).buildUpon().setMediaId(cueGainMb.toString()).build()

                    launch(Main) {
                        if (readAloudSettings.ttsParagraphInterval > 0) {
                            if (index == nowSpeak && exoPlayer.mediaItemCount == 0) {
                                exoPlayer.setMediaItem(mediaItem)
                                if (!pause) {
                                    exoPlayer.prepare()
                                }
                            }
                        } else {
                            if (exoPlayer.mediaItemCount == 0) {
                                exoPlayer.setMediaItem(mediaItem)
                                if (!pause) {
                                    exoPlayer.prepare()
                                }
                            } else {
                                exoPlayer.addMediaItem(mediaItem)
                            }
                        }
                    }
                }
                AppLog.putAudio(
                    "【音频缓存·${chapterTag()}】缓存检查：新增合成 $chapterNew 条、命中 $chapterHit 条、失败 $chapterFail 条"
                )
                // 串行铁律：本章条目全部合成结束后，才启动后续章节预合成。
                // 两者若并行，会同时调用同一插件引擎（音色插件普遍不耐并发）→ "No data written"。
                AppLog.putAudio(
                    "【音频缓存·${chapterTag()}】条目合成结束，开始预合成后续章节"
                )
                launchPreDownload()
            }
        }.onError {
            AppLog.putAudio("朗读下载出错\n${it.localizedMessage}", it, toast = true)
        }
    }

    /**
     * 启动后续章节的预合成（在当前章**条目全部合成结束**后调用）。
     * 逐章串行：同一时刻只有一条合成在跑（含当前章合成），避免音色插件并发失败。
     */
    private fun launchPreDownload() {
        preDownloadJob?.cancel()
        preDownloadJob = lifecycleScope.launch {
            preDownloadAudios()
        }
    }

    private suspend fun getPreDownloadChapter(
        book: Book,
        chapter: BookChapter,
    ): PreDownloadChapter? {
        val audioGeneration = raBuild.generation()
        val content = BookHelp.getContent(book, chapter) ?: return null
        val contentProcessor = ContentProcessor.get(book.name, book.origin)
        val displayTitle = chapter.getDisplayTitle(
            contentProcessor.getTitleReplaceRules(),
            book.getUseReplaceRule(otherSettings.replaceEnableDefault),
            chineseConverterType = readSettings.chineseConverterType,
        )
        val processedContent = contentProcessor.getContent(
            book,
            chapter,
            content,
            includeTitle = false,
        )
        val source = ReaderChapterSourceParser.parse(
            chapterIndex = chapter.index,
            title = displayTitle,
            paragraphs = processedContent.textList,
            includeTitle = false,
            adaptSpecialStyle = readSettings.adaptSpecialStyle,
            htmlSemanticTextResolver = AndroidReaderHtmlSemanticTextResolver,
        )
        val readAloudChapter = ReaderReadAloudChapter.create(
            chapterIndex = chapter.index,
            title = displayTitle,
            semanticContent = source.semanticContent,
            pageStarts = bookSession.pagination?.takeIf {
                bookSession.owns(book.bookUrl) && it.chapterIndex == chapter.index
            }?.pageStarts.orEmpty(),
        )
        // 等该章朗读分析就绪再预合成：分析未就绪时会退化成「本地规则 + 默认声线」，
        // 白合成且污染缓存（用户实测：新章立刻用 duihuaA01 合成）
        val paragraphs = readAloudChapter.canonicalSpeechParagraphs()
        val bookKey = bookIdentity.bookKeyOf(book.bookUrl)
        if (bookKey == null || !waitForChapterAnalysis(book, bookKey, chapter.index, paragraphs)) {
            AppLog.putAudio(
                "【音频缓存·${catalog.chapterShortLabel(book.bookUrl, chapter.index)}】跳过预合成（朗读分析未就绪）"
            )
            return null
        }
        val planOutcome = buildSpeechPlan(book, chapter.index, paragraphs, bookKey)
        if (planOutcome is PlanOutcome.Blocked) {
            AppLog.putAudio(
                "【音频缓存·${catalog.chapterShortLabel(book.bookUrl, chapter.index)}】跳过预合成（${planOutcome.message}）"
            )
            return null
        }
        val items = when (planOutcome) {
            is PlanOutcome.Ready -> planOutcome.items
            is PlanOutcome.QuickFallback -> planOutcome.items
            is PlanOutcome.Blocked -> return null
        }
        if (items.isEmpty()) {
            if (readAloudSettings.useMultiSpeaker) {
                // 多角色已开启却没有计划：绝不拿单声线去污染多角色音频缓存。
                AppLog.putAudio(
                    "【音频缓存·${catalog.chapterShortLabel(book.bookUrl, chapter.index)}】跳过预合成（多角色计划为空）"
                )
                return null
            }
            // 多角色关闭：沿用旧的单声线预合成，不生成多角色队列。
            val contentList = listOf(displayTitle.trim()).filter { it.isNotEmpty() } +
                readAloudChapter.readAloudParagraphs().map { it.text.replace(Regex("[袮祢꧁\\uFFFC]"), " ") }
            return PreDownloadChapter(book.name, bookKey, chapter.index, displayTitle, ReadAloudPlaybackQueue.Empty, contentList, audioGeneration)
        }
        val queue = runCatching {
            ReadAloudPlaybackQueue.from(items)
                .withChapterTitle(displayTitle, ReadAloudPlaybackQueue.narratorVoiceOf(items))
        }.getOrDefault(ReadAloudPlaybackQueue.Empty)
        val contentList = queue.cues.map { it.text }
        return PreDownloadChapter(book.name, bookKey, chapter.index, displayTitle, queue, contentList, audioGeneration)
    }

    /** 预合成只消费所传书籍快照对应的已解析正文。 */
    private suspend fun waitForChapterAnalysis(
        book: Book,
        bookKey: String,
        chapterIndex: Int,
        paragraphs: List<CanonicalSpeechParagraph>,
    ): Boolean {
        if (book.bookUrl.isEmpty() || paragraphs.isEmpty()) return false
        val timeoutMs = runCatching { analysisConfig.load().waitAnalysisSec * 1000L }
            .getOrDefault(180_000L)
        val sourceKey = sourceKeyOf(book)
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val ready = runCatching {
                val build = chapterCards.build(bookKey, sourceKey, chapterIndex)
                build?.state == io.legado.app.domain.model.readaloud.v4.RaChapterState.SCRIPT_READY.storageValue &&
                    build.contentHash == contentHash &&
                    chapterCards.hasScriptAnalysis(
                        bookKey, sourceKey, chapterIndex, contentHash,
                        io.legado.app.help.readaloud.cardfirst.CardFirstPipeline.RESOLVER_VERSION,
                    )
            }.getOrDefault(false)
            if (ready) return true
            if (System.currentTimeMillis() >= deadline) return false
            currentCoroutineContext().ensureActive()
            delay(3_000)
        }
    }

    private suspend fun preDownloadAudios() {
        val book = bookSession.book ?: return
        val currentIdx = bookSession.chapterIndex
        val limit = readAloudSettings.audioPreDownloadNum
        val concurrency = readAloudSettings.ttsPreSynthesisConcurrency.coerceIn(1, 8)
        var consecutiveFailures = 0

        try {
            for (i in 1..limit) {
                currentCoroutineContext().ensureActive()
                if (consecutiveFailures >= 3) {
                    AppLog.putAudio("TTS预合成连续失败${consecutiveFailures}章，已停止预合成")
                    break
                }
                val targetIndex = currentIdx + i
                val chapter = appDb.bookChapterDao.getChapter(book.bookUrl, targetIndex) ?: break
                // B33.4a：计划就绪即预热——未就绪不再一次性跳过，改为限时等待（每 30s 重查，最长 5 分钟）
                var prepared = getPreDownloadChapter(book, chapter)
                var waitedMs = 0L
                while (prepared == null && waitedMs < 5 * 60_000L) {
                    delay(30_000)
                    waitedMs += 30_000
                    prepared = getPreDownloadChapter(book, chapter)
                }
                if (prepared == null) {
                    AppLog.putAudio(
                        "【音频缓存·${catalog.chapterShortLabel(book.bookUrl, targetIndex)}】跳过预合成（等待分析就绪超时）"
                    )
                    continue
                }
                val chapterLabel = catalog.chapterShortLabel(book.bookUrl, targetIndex)
                AppLog.putAudio(
                    "【音频缓存·$chapterLabel】预合成 ${prepared.contentList.size}条"
                )
                val chapterFailed = synthesizeChapterCues(prepared, concurrency, chapterLabel)
                consecutiveFailures = if (chapterFailed) consecutiveFailures + 1 else 0
                // 声效预取独立运行，下一章人声无需等待。
                lifecycleScope.launch { runCatching {
                    audioPreludeOrCreate()?.prepareAhead(
                        chapterKey = "${book.bookUrl}|$targetIndex",
                        texts = prepared.queue.cues.map { it.text },
                        book = prepared.bookKey,
                        label = chapterLabel,
                    )
                } }
            }
        } catch (e: CancellationException) {
            // P1.4：服务停止/任务取消属正常路径，静默（不再记「异常」）
        } catch (e: Exception) {
            AppLog.putAudio("听书预下载异常: ${e.localizedMessage}", e)
        }
    }

    /** 预合成单条结果（逐章汇总日志用） */
    private enum class CueSyncOutcome { Stored, Cached, Skipped, Failed }

    /** 预合成单条尝试结果（含失败原因，供重试与日志统一输出） */
    private data class CueSyncResult(val outcome: CueSyncOutcome, val reason: String? = null)

    /**
     * 并行合成一个章节的所有 cue，通过 Semaphore 控制并发。
     * 返回 true 表示该章节合成失败（超过半数 cue 失败）。
     * 无论成败都输出一条「完成」汇总（新增/命中/跳过/失败），便于确认预合成是否真的生效。
     */
    private suspend fun synthesizeChapterCues(
        prepared: PreDownloadChapter,
        concurrency: Int,
        label: String,
    ): Boolean = coroutineScope {
        val semaphore = kotlinx.coroutines.sync.Semaphore(concurrency)
        val totalCues = prepared.contentList.size

        val outcomes = prepared.contentList.mapIndexed { index, content ->
            async {
                semaphore.acquire()
                try {
                    val routedVoice = voiceForCue(prepared.queue, index)
                    if (routedVoice.engineType == ReadAloudVoice.ENGINE_SYSTEM) {
                        return@async CueSyncOutcome.Skipped
                    }
                    val cue = prepared.queue.cues.getOrNull(index)
                    val segIndex = index - prepared.queue.leadingTitleCueCount
                    synthesizeSingleCueWithRetry(
                        routedVoice, cue, content, prepared, segIndex, label,
                    )
                } finally {
                    semaphore.release()
                }
            }
        }.awaitAll()

        val stored = outcomes.count { it == CueSyncOutcome.Stored }
        val cached = outcomes.count { it == CueSyncOutcome.Cached }
        val skipped = outcomes.count { it == CueSyncOutcome.Skipped }
        val failedCount = outcomes.count { it == CueSyncOutcome.Failed }
        AppLog.putAudio(
            "【音频缓存·$label】预合成完成：" +
                "新增 $stored、命中 $cached、跳过 $skipped、失败 $failedCount（共 $totalCues 条）"
        )
        failedCount > totalCues / 2
    }

    /**
     * 单个 cue 合成 + 失败后按「最大重试次数」重试（500ms 间隔；B8.6）。
     * 每次失败与最终放弃都会写入音频缓存日志。
     */
    private suspend fun synthesizeSingleCueWithRetry(
        routedVoice: ReadAloudVoice,
        cue: io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue?,
        content: String,
        prepared: PreDownloadChapter,
        segIndex: Int,
        chapterLabel: String,
    ): CueSyncOutcome {
        val label = routedVoice.speakerId.ifBlank { routedVoice.displayName }
        var result = synthesizeSingleCue(routedVoice, cue, content, prepared, segIndex)
        if (result.outcome != CueSyncOutcome.Failed) return result.outcome
        val maxRetry = ttsMaxRetryCount
        var n = 0
        while (n < maxRetry) {
            n++
            AppLog.putAudio(
                "【音频缓存·$chapterLabel】预合成失败，第 $n/$maxRetry 次重试 $label: ${result.reason} | ${snippet(content)}"
            )
            delay(500)
            result = synthesizeSingleCue(routedVoice, cue, content, prepared, segIndex)
            if (result.outcome != CueSyncOutcome.Failed) return result.outcome
        }
        AppLog.putAudio(
            "【音频缓存·$chapterLabel】预合成失败（已重试 $n 次后放弃）$label" +
                " | ${snippet(content)} | ${result.reason}"
        )
        return result.outcome
    }

    /**
     * 单个 cue 合成核心方法（只做单次尝试与结果分类；失败日志由带重试的上层统一输出）
     */
    private suspend fun synthesizeSingleCue(
        routedVoice: ReadAloudVoice,
        cue: io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue?,
        content: String,
        prepared: PreDownloadChapter,
        segIndex: Int,
    ): CueSyncResult {
        val voiceKey = ReadAloudAudioCacheKeys.voiceKey(
            voice = routedVoice,
            emotion = cue?.emotion.orEmpty(),
            instruction = cue?.instruction.orEmpty(),
            roleType = cue?.roleType ?: SpeechRoleType.Unknown,
        )
        val cacheFile = cacheFileFor(
            bookKey = prepared.bookKey,
            chapterIndex = prepared.chapterIndex,
            segIndex = segIndex,
            text = content,
            voiceKey = voiceKey,
        )
        val speakText = content.replace(AppPattern.notReadAloudRegex, "")
        if (speakText.isEmpty()) {
            // 空文本不落缓存（播放侧用静音占位）
            return CueSyncResult(CueSyncOutcome.Skipped)
        }
        if (cacheFile.isValidAudio()) return CueSyncResult(CueSyncOutcome.Cached)
        val failReason = runCatching {
            io.legado.app.help.readaloud.playback.AudioCachePublisher.synthesize(
                raBuild, prepared.bookKey, prepared.chapterIndex, prepared.generation, cacheFile,
            ) { partFile ->
                when (routedVoice.engineType) {
                    ReadAloudVoice.ENGINE_TTS_SERVER -> {
                        // 批212d：按「精确条目」合成（traitsJson=条目配置；不回退全局查找）
                        val outcome = ttsServerSynthesizer.synthesize(
                            routedVoice.traitsJson,
                            speakText,
                            partFile,
                            ttsSynthTimeoutMs,
                            emotion = ReadAloudEmotion.forPlugin(cue?.emotion),
                            instruction = cue?.instruction.orEmpty(),
                            maxWatermarkRetry = readAloudSettings.watermarkRetry,
                        )
                        if (outcome.ok) null else (outcome.reason ?: "未知原因")
                    }

                    else -> "不支持的引擎类型: ${routedVoice.engineType}"
                }
            }
        }.getOrElse {
            when (it) {
                is CancellationException -> throw it
                else -> "合成异常: ${it.localizedMessage}"
            }
        }
        if (failReason != null) {
            return CueSyncResult(CueSyncOutcome.Failed, failReason)
        }
        raBuild.publishIfGeneration(prepared.bookKey, prepared.chapterIndex, prepared.generation) {
            val book = ReadBook.book
            audioCache.ensureMeta(prepared.bookKey, book?.bookUrl.orEmpty(), prepared.book, book?.author.orEmpty())
            true
        }
        // B11 响度均衡：合成完成 → 异步测量并学习（按声线聚合；失败静默）
        loudness.measureAsync(routedVoice, cacheFile)
        return CueSyncResult(CueSyncOutcome.Stored)
    }

    // ---------------- 音频缓存文件（B8） ----------------

    /** 计算某条目的缓存文件（父目录顺带建好，供合成器直接写入） */
    private fun cacheFileFor(
        bookKey: String,
        chapterIndex: Int,
        segIndex: Int,
        text: String,
        voiceKey: String,
    ): File {
        val hash = ReadAloudAudioCacheKeys.contentHash(voiceKey, speechRate, text)
        val key = bookKey.ifBlank { activeBookKey }
        val file = if (segIndex == ReadAloudAudioCacheKeys.TITLE_SEG_INDEX) {
            audioCache.titleFile(key, chapterIndex, hash)
        } else {
            audioCache.cueFile(key, chapterIndex, segIndex, hash)
        }
        return file
    }

    private fun cueCacheFile(segIndex: Int, text: String, voiceKey: String): File = cacheFileFor(
        bookKey = activeBookKey,
        chapterIndex = readerReadAloudChapter?.chapterIndex ?: ReadBook.durChapterIndex,
        segIndex = segIndex,
        text = text,
        voiceKey = voiceKey,
    )

    /** 缓存文件有效判定：存在、非空，且非旧版「误包 WAV 头」坏文件（白噪音自愈，见 [isUsableCacheFile]） */
    private fun File.isValidAudio(): Boolean = isUsableCacheFile()

    /** 音频日志中的 cue 标识：#序号 + 声线标签 */
    private fun cueLabel(index: Int, voice: ReadAloudVoice): String =
        "#$index " + voice.speakerId.ifBlank { voice.displayName }

    /** B33.3c-附3 · M2：音频缓存日志章节前缀（整书目录解析的短号，回退第N章）。 */
    private fun chapterTag(): String =
        preparedChapterShortLabel.ifBlank {
            readerReadAloudChapter?.let { ChapterLabels.of(null, it.chapterIndex) } ?: "第?章"
        }

    /** 音频日志中的文本摘要（单行、截断） */
    private fun snippet(text: String, max: Int = 24): String {
        val oneLine = text.replace(Regex("\\s+"), " ").trim()
        return if (oneLine.length > max) oneLine.take(max) + "…" else oneLine
    }

    /**
     * 文件型引擎合成 + 失败后按「最大重试次数」重试（500ms 间隔；B8.6）。
     * [attempt] 返回失败原因（null = 成功），失败原因会写入音频缓存日志。
     */
    private suspend fun synthesizeWithRetry(
        label: String,
        text: String,
        attempt: suspend () -> String?,
    ): String? {
        var reason = attempt()
        if (reason == null) return null
        val maxRetry = ttsMaxRetryCount
        var n = 0
        while (n < maxRetry) {
            n++
            AppLog.putAudio(
                "【音频缓存·${chapterTag()}】合成失败，第 $n/$maxRetry 次重试 $label: $reason | ${snippet(text)}"
            )
            delay(500)
            reason = attempt()
            if (reason == null) return null
        }
        return reason
    }

    /** 声线路由（两档：系统 TTS / 内置引擎）；无 cue 时回落到协调器默认路由。 */
    private fun voiceForCue(
        queue: ReadAloudPlaybackQueue,
        index: Int,
    ): ReadAloudVoice {
        val cue = queue.cues.getOrNull(index)
            ?: return ReadAloudVoice(
                id = "runtime-default",
                engineType = ReadAloud.coordinatorDefaultEngineType,
                engineId = ReadAloud.coordinatorDefaultEngineId,
                speakerId = ReadAloud.coordinatorDefaultSpeakerId,
                displayName = "",
            )
        return SpeechVoiceRouter.route(
            cue = cue,
            supportedEngineTypes = setOf(
                ReadAloudVoice.ENGINE_SYSTEM,
                ReadAloudVoice.ENGINE_TTS_SERVER,
            ),
            defaultRoute = SpeechEngineRoute(
                engineType = ReadAloud.coordinatorDefaultEngineType,
                engineId = ReadAloud.coordinatorDefaultEngineId,
                speakerId = ReadAloud.coordinatorDefaultSpeakerId,
            ),
        ).voice!!
    }

    override fun pauseReadAloud(abandonFocus: Boolean) {
        super.pauseReadAloud(abandonFocus)
        kotlin.runCatching {
            playIndexJob?.cancel()
            exoPlayer.pause()
            laneEngine?.onPaused()
        }
    }

    override fun resumeReadAloud() {
        if (tryStartPendingPreparation()) return
        super.resumeReadAloud()
        kotlin.runCatching {
            if (pageChanged) {
                play()
            } else {
                exoPlayer.play()
                upPlayPos()
                laneEngine?.onResumed()
            }
        }
    }

    private fun upPlayPos() {
        playIndexJob?.cancel()
        if (readerReadAloudChapter == null) return
        playIndexJob = lifecycleScope.launch {
            if (isChapterTitleAt(nowSpeak)) return@launch
            if (exoPlayer.duration <= 0) {
                upTtsProgress(readAloudNumber + 1)
                return@launch
            }
            val speakTextLength = contentList[nowSpeak].length
            if (speakTextLength <= 0) {
                return@launch
            }
            val sleep = exoPlayer.duration / speakTextLength
            val start = speakTextLength * exoPlayer.currentPosition / exoPlayer.duration
            upTtsProgress(readAloudNumber + start.toInt())
            for (i in start until contentList[nowSpeak].length) {
                val chapterPosition = readAloudNumber + i.toInt()
                updateReadAloudProgressSnapshot(chapterPosition)
                if (moveToReadAloudPage(chapterPosition)) {
                    upTtsProgress(chapterPosition)
                }
                delay(sleep)
            }
        }
    }

    /**
     * 更新朗读速度
     * 全局语速已改为播放端 (ExoPlayer) 变速, 对已合成音频即时生效, 无需重新下载。
     */
    override fun upSpeechRate(reset: Boolean) {
        exoPlayer.setPlaybackSpeed(globalPlaybackSpeed)
        upMediaMetadata()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        super.onPlaybackStateChanged(playbackState)
        when (playbackState) {
            Player.STATE_IDLE -> {
                // 空闲
            }

            Player.STATE_BUFFERING -> {
                // 缓冲中
            }

            Player.STATE_READY -> {
                // 准备好
                if (pause) return
                exoPlayer.play()
                // B11 响度均衡：缓冲/就绪时兜底应用当前条目增益
                applyLoudnessGain(exoPlayer.currentMediaItem?.mediaId?.toIntOrNull() ?: 0)
                upPlayPos()
                // B33 四轨：首个条目就绪 / 暂停恢复后对账
                laneCueStarted()
            }

            Player.STATE_ENDED -> {
                // 结束
                playErrorNo = 0
                val interval = readAloudSettings.ttsParagraphInterval.toLong()
                if (interval > 0) {
                    val isLastParagraph = nowSpeak >= contentList.lastIndex
                    updateNextPos(naturalCompletion = true)
                    exoPlayer.stop()
                    exoPlayer.clearMediaItems()
                    if (!pause && !isLastParagraph) {
                        AppLog.putDebug("朗读段落停顿开始: $interval 毫秒")
                        execute {
                            delay(interval)
                            if (!pause) {
                                launch(Main) {
                                    if (!pause) {
                                        play()
                                        AppLog.putDebug("朗读段落停顿结束，恢复播放")
                                    }
                                }
                            }
                        }
                    }
                } else {
                    updateNextPos(naturalCompletion = true)
                    exoPlayer.stop()
                    exoPlayer.clearMediaItems()
                }
            }
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        when (reason) {
            Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED -> {
                if (!timeline.isEmpty && exoPlayer.playbackState == Player.STATE_IDLE) {
                    exoPlayer.prepare()
                }
            }

            else -> {}
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        // B11 响度均衡：切段即应用该条目的声线增益（含首个条目的 PLAYLIST_CHANGED 转换）
        applyLoudnessGain(mediaItem?.mediaId?.toIntOrNull() ?: 0)
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
            // P1.5 · 伪转场守卫：clearMediaItems 触发的空转场 = 拆场（章末/换章清谱），不是开章——
            // 否则会用旧章重跑一遍 prelude（「剧本统计/合成总结」双打日志根因）；亮度归零保留（上方 applyLoudnessGain(0)）。
            if (mediaItem == null) return
            // B33 四轨：章首条目就绪（含换章新队列）
            // B33.4-前置：章标签/静默章设置 + 预合成闭环开章（剧本统计→远程命中→入队，不再等逐行触达）
            runCatching {
                val book = ReadBook.book
                val bookUrl = book?.bookUrl.orEmpty()
                val idx = readerReadAloudChapter?.chapterIndex ?: ReadBook.durChapterIndex
                val ck = "$bookUrl|$idx"
                currentAudioChapterKey = ck
                val prelude = audioPreludeOrCreate()
                laneEngineOrCreate()?.onChapterStarted(
                    label = chapterTag(),
                    quiet = prelude?.isPreparedAhead(ck) == true,
                )
                val frozen = chapterSoundscape
                prelude?.startChapter(ck, playbackQueue.cues.map { it.text }, frozen, chapterTag())
                laneEngineOrCreate()?.onChapterPlan(frozen)
            }
            laneCueStarted()
            return
        }
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
            playErrorNo = 0
        }
        updateNextPos(naturalCompletion = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        upPlayPos()
        upMediaMetadata(showContent = true)
        // B33 四轨：切段 → 驱动环境/BGM/音效三条轨（同一 index 幂等）
        laneCueStarted()
    }

    override fun onPlayerError(error: PlaybackException) {
        super.onPlayerError(error)
        AppLog.putAudio(
            "【音频缓存·${chapterTag()}】播放失败已跳过本条 #$nowSpeak: ${error.localizedMessage} | " +
                snippet(contentList.getOrNull(nowSpeak).orEmpty()),
            error,
        )
        deleteCurrentSpeakFile()
        playErrorNo++
        if (playErrorNo >= 5) {
            toastOnUi("朗读连续5次错误, 最后一次错误代码(${error.localizedMessage})")
            AppLog.putAudio("朗读连续5次错误, 最后一次错误代码(${error.localizedMessage})", error)
            pauseReadAloud()
        } else {
            if (exoPlayer.hasNextMediaItem()) {
                exoPlayer.seekToNextMediaItem()
                exoPlayer.prepare()
            } else {
                exoPlayer.clearMediaItems()
                updateNextPos(naturalCompletion = true)
            }
        }
    }

    private fun deleteCurrentSpeakFile() {
        val mediaItem = exoPlayer.currentMediaItem ?: return
        val filePath = mediaItem.localConfiguration?.uri?.path ?: return
        val file = File(filePath)
        // 只删音频缓存目录内的文件（静音占位不在其中）
        if (file.absolutePath.startsWith(audioCache.rootDir().absolutePath)) {
            file.delete()
        }
    }

    override fun aloudServicePendingIntent(actionStr: String): PendingIntent? {
        return servicePendingIntent<HttpReadAloudService>(actionStr)
    }

}

/** 音频仅合成定位点后的文字，其时间轴须映射到裁剪后的段落范围。 */
internal fun httpReadAloudParagraphOffset(
    paragraphLength: Int,
    startOffset: Int,
    positionMs: Long,
    durationMs: Long,
): Int {
    val offset = startOffset.coerceIn(0, paragraphLength.coerceAtLeast(0))
    if (durationMs <= 0) return offset
    val remaining = (paragraphLength - offset).coerceAtLeast(0)
    return offset + (remaining * (positionMs.coerceIn(0, durationMs).toDouble() / durationMs)).toInt()
}
