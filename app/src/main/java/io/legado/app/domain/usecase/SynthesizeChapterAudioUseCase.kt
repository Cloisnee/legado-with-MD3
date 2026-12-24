package io.legado.app.domain.usecase

import io.legado.app.help.readaloud.voice.AiVoiceLineSynthesizer

import io.legado.app.constant.AppLog
import io.legado.app.data.repository.ReadAloudAudioCacheRepository
import io.legado.app.data.repository.ReadAloudCatalogRepository
import io.legado.app.help.readaloud.analysis.ChapterTextProvider
import io.legado.app.domain.gateway.RaBuildGateway
import io.legado.app.domain.gateway.RaDirectionGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.readaloud.ReadAloudEmotion
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.help.readaloud.playback.LoudnessNormalizer
import io.legado.app.help.readaloud.playback.ReadAloudAudioCacheKeys
import io.legado.app.help.readaloud.playback.isUsableCacheFile
import com.github.jing332.tts.readaloud.TtsServerSynthesizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 批量合成一章的朗读音频（音频管理页「缓存缺失条目」/「整本缓存」）。
 *
 * 与播放侧共用同一 V4 播放计划（characterId → voiceProfile → voiceId）、同一缓存命名契约。
 * 合成插件与专属声线；系统声线句先跳过。
 */
class SynthesizeChapterAudioUseCase(
    private val audioCache: ReadAloudAudioCacheRepository,
    private val catalog: ReadAloudCatalogRepository,
    private val textProvider: ChapterTextProvider,
    private val raBuild: RaBuildGateway,
    private val raDirection: RaDirectionGateway,
    private val buildSpeechPlan: BuildSpeechPlanUseCase,
    private val settingsGateway: ReadAloudSettingsGateway,
    private val loudness: LoudnessNormalizer,
    private val aiVoice: AiVoiceLineSynthesizer,
) {

    data class Result(
        val done: Int,
        val failed: Int,
        val skipped: Int,
        val files: List<File> = emptyList(),
        val skippedOtherEngine: Int = 0,
    )

    suspend operator fun invoke(
        book: String,
        chapterIndex: Int,
        onProgress: suspend (processed: Int, total: Int) -> Unit = { _, _ -> },
        speechRateOverride: Int? = null,
    ): Result = withContext(Dispatchers.IO) {
        val generation = raBuild.generation()
        val summary = catalog.booksWithData().firstOrNull { it.name == book || it.bookKey == book }
        if (summary == null) {
            AppLog.putAudio("【音频缓存】批量合成跳过：未找到书籍 $book")
            return@withContext Result(0, 0, 0)
        }
        val chLabel = catalog.chapterShortLabel(summary.bookUrl, chapterIndex)
        val build = raBuild.getBuild(summary.bookKey, summary.sourceKey, chapterIndex)
        val bookSnapshot = catalog.bookBySource(summary.bookKey, summary.sourceKey)
        val currentText = bookSnapshot?.let { textProvider.load(it, chapterIndex, allowDownload = false) }
        if (build?.state != io.legado.app.domain.model.readaloud.v4.RaChapterState.SCRIPT_READY ||
            build.contentHash.isBlank() || build.analysisId.isNullOrBlank() ||
            currentText == null || currentText.contentHash != build.contentHash
        ) {
            AppLog.putAudio("【音频缓存·$chLabel】批量合成跳过：本章剧本未就绪或正文已变化")
            return@withContext Result(0, 0, 0)
        }
        val analysisId = build.analysisId
        val segments = raBuild.segments(analysisId)
        if (segments.isEmpty()) {
            AppLog.putAudio("【音频缓存·$chLabel】批量合成跳过：本章无台词")
            return@withContext Result(0, 0, 0)
        }
        val directionPlan = raDirection.plan(analysisId, PrepareChapterSpeechPlanUseCase.LINE_MODULE)
        val lines = directionPlan?.let { raDirection.lines(it.id) }.orEmpty()
        val speechPlan = buildSpeechPlan(
            bookKey = summary.bookKey,
            segments = segments,
            cachedScriptGeneration = generation,
            useMultiSpeaker = true,
            emotionBySegment = lines.mapNotNull {
                it.emotionTag.takeIf(String::isNotBlank)?.let { tag -> it.segmentId to tag }
            }.toMap(),
            instructionBySegment = lines.mapNotNull {
                it.instruction.takeIf(String::isNotBlank)?.let { text -> it.segmentId to text }
            }.toMap(),
        )
        val settings = settingsGateway.currentSettings
        val speechRate = speechRateOverride ?: ReadAloudAudioCacheKeys.speechRateScale(
            followSys = settings.ttsFollowSys,
            ttsSpeechRate = settings.ttsSpeechRate,
        )
        if (!raBuild.publishIfGeneration(summary.bookKey, chapterIndex, generation) {
                audioCache.ensureMeta(summary.bookKey, summary.bookUrl, summary.name, summary.author)
                true
            }) return@withContext Result(0, 0, 0)
        // 在途 owner：删书/清整本缓存时主动取消，避免迟到发布。
        val owner = currentCoroutineContext()[kotlinx.coroutines.Job]
        if (owner != null) {
            io.legado.app.help.readaloud.playback.AudioSynthRegistry.register(summary.bookKey, owner)
            owner.invokeOnCompletion {
                io.legado.app.help.readaloud.playback.AudioSynthRegistry.unregister(summary.bookKey, owner)
            }
        }
        val synthesizer = TtsServerSynthesizer(audioCache.appContext())
        var done = 0
        var failed = 0
        var skipped = 0
        var skippedNoVoice = 0
        var skippedOtherEngine = 0
        val total = speechPlan.size
        val files = ArrayList<File>()
        speechPlan.forEachIndexed { index, item ->
            currentCoroutineContext().ensureActive()
            val text = item.segment.text
            if (text.isBlank()) {
                skipped++
                onProgress(done + failed + skipped, total)
                return@forEachIndexed
            }
            val voice = item.voice
            if (voice == null) {
                skipped++
                skippedNoVoice++
                onProgress(done + failed + skipped, total)
                return@forEachIndexed
            }
            if (voice.engineType !in setOf(ReadAloudVoice.ENGINE_TTS_SERVER, ReadAloudVoice.ENGINE_AI_VOICE)) {
                skipped++
                skippedOtherEngine++
                onProgress(done + failed + skipped, total)
                return@forEachIndexed
            }
            val voiceKey = ReadAloudAudioCacheKeys.voiceKey(
                voice = voice,
                emotion = item.emotionTag,
                instruction = item.instruction,
                roleType = item.segment.roleType,
            )
            val hash = ReadAloudAudioCacheKeys.contentHash(voiceKey, speechRate, text)
            val file = audioCache.cueFile(summary.bookKey, chapterIndex, index, hash)
            if (file.isUsableCacheFile() && aiVoice.current(voice)) {
                if (!raBuild.canUseGeneration(summary.bookKey, chapterIndex, generation)) {
                    // A stale reader does not own a newer cache file.
                    return@withContext Result(done, failed, skipped, files, skippedOtherEngine)
                }
                done++
                files.add(file)
                onProgress(done + failed + skipped, total)
                return@forEachIndexed
            }
            // 先写临时文件，发布前重验代次；删书/换版后的迟到写入绝不落成正式缓存。
            val temp = File(file.parentFile, "${file.name}.part_${System.nanoTime()}")
            val t0 = System.currentTimeMillis()
            val timeoutMs = settings.ttsSynthTimeoutSec.coerceIn(5, 120) * 1000L
            val emotion = if (item.segment.roleType == SpeechRoleType.Narrator) {
                ""
            } else {
                ReadAloudEmotion.forPlugin(item.emotionTag)
            }
            suspend fun synthesizeLine(): TtsServerSynthesizer.Outcome {
                val directive = if (item.segment.roleType == SpeechRoleType.Narrator) "" else item.instruction
                return if (voice.engineType == ReadAloudVoice.ENGINE_AI_VOICE) {
                    aiVoice.synthesize(voice, text, emotion, directive, temp, settings.ttsMaxRetry)
                } else synthesizer.synthesize(voice.traitsJson, text, temp, timeoutMs, emotion, directive, settings.watermarkRetry)
            }
            try {
                var outcome = synthesizeLine()
                val maxRetry = if (voice.engineType == ReadAloudVoice.ENGINE_AI_VOICE) 0 else settings.ttsMaxRetry.coerceIn(0, 10)
                var retried = 0
                while (!outcome.ok && retried < maxRetry) {
                    retried++
                    AppLog.putAudio("【音频缓存·$chLabel】批量合成失败，第 $retried/$maxRetry 次重试 #$index")
                    delay(500)
                    outcome = synthesizeLine()
                }
                if (outcome.ok) {
                    if (!raBuild.canUseGeneration(summary.bookKey, chapterIndex, generation)) {
                        return@withContext Result(done, failed, skipped, files, skippedOtherEngine)
                    }
                    val current = aiVoice.current(voice)
                    currentCoroutineContext().ensureActive()
                    val published = current && raBuild.publishIfGeneration(summary.bookKey, chapterIndex, generation) {
                        file.parentFile?.mkdirs()
                        temp.renameTo(file)
                    }
                    if (!published) {
                        failed++
                        AppLog.putAudio("【音频缓存·$chLabel】批量合成发布失败 #$index（声线已变更或缓存未落位）")
                        return@forEachIndexed
                    }
                    done++
                    files.add(file)
                    AppLog.putAudio(
                        "【音频缓存·$chLabel】批量合成 #$index ${voice.displayName} ${file.length() / 1024}KB" +
                            " ${System.currentTimeMillis() - t0}ms | ${text.codePointCount(0, text.length)} 字",
                    )
                    loudness.measureAsync(voice, file)
                } else {
                    failed++
                    AppLog.putAudio(
                        "【音频缓存·$chLabel】批量合成失败 #$index ${voice.displayName}:" +
                            " ${outcome.reason}",
                    )
                }
            } finally {
                temp.delete()
            }
            onProgress(done + failed + skipped, total)
        }
        AppLog.putAudio(
            "【音频缓存·$chLabel】批量合成完成：新增/命中 $done，失败 $failed，" +
                "跳过 $skipped（无声线 $skippedNoVoice / 非内置引擎 $skippedOtherEngine）",
        )
        Result(done, failed, skipped, files, skippedOtherEngine)
    }
}
