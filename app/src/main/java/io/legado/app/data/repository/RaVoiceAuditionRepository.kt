package io.legado.app.data.repository

import kotlinx.coroutines.ensureActive
import io.legado.app.help.readaloud.voice.AiVoiceLineSynthesizer

import android.app.Application
import android.media.MediaPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 声线试听：从当前已选声线池解析标签 → 调合成中心 → 播放落地文件。
 * 播放器与合成中心都由本仓库持有并释放，ViewModel 只收结果，不直接创建 MediaPlayer。
 */
class RaVoiceAuditionRepository(
    private val app: Application,
    private val voicePool: ReadAloudVoicePoolRepository,
    private val cards: CharacterCardRepository,
    private val ai: AiVoiceLineSynthesizer,
) {

    sealed interface Outcome {
        data class Playing(val source: String) : Outcome
        data class Failed(val message: String) : Outcome
    }

    private val centerRepo by lazy { TtsServerCenterRepository(app) }
    private val playerLock = Any()
    private var player: MediaPlayer? = null

    suspend fun auditionCard(bookKey: String, internalCardId: String,
        defaultText: String = "你好，这是一段角色试听语音。",
    ): Outcome = withContext(Dispatchers.IO) {
        val row = cards.voice(internalCardId)?.takeIf { it.bookKey == bookKey }
            ?: return@withContext Outcome.Failed("未配音")
        if (row.voiceMode != "pool") {
            ai.preview(row)?.let { return@withContext play(it.absolutePath, "本地参考音") }
            if (row.voiceMode == "design_cloud") {
                val voice = ai.route()?.let { ai.voice(row, it) } ?: return@withContext Outcome.Failed("请先配置原声音设计平台")
                val target = java.io.File.createTempFile("voice_audition_", ".mp3", app.cacheDir)
                try {
                    val out = ai.synthesize(voice, defaultText, "", "", target)
                    return@withContext if (out.ok) play(target.absolutePath, "云端专属声线") else Outcome.Failed(out.reason ?: "合成失败")
                } finally { target.delete() }
            }
            return@withContext Outcome.Failed("参考音或逐字稿不可用，请重新设计")
        }
        audition(row.voiceTag, defaultText)
    }

    suspend fun audition(voiceTag: String, text: String): Outcome {
        if (voiceTag.isBlank()) return Outcome.Failed("该方案未设置声线")
        val active = runCatching { voicePool.loadActiveVoiceBanks().toSet() }.getOrDefault(emptySet())
        if (active.isEmpty()) return Outcome.Failed("未选择声线池，请先在配置列表中选择")
        val groups = runCatching { centerRepo.loadGroups() }.getOrDefault(emptyList())
        val entry = groups.filter { it.name in active }.flatMap { it.entries }
            .firstOrNull { it.tag == voiceTag }
            ?: return Outcome.Failed("当前已选声线池中没有标签「$voiceTag」")
        val out = runCatching {
            if (entry.id != 0L) centerRepo.auditionByEntry(entry.groupId, entry.id, text)
            else centerRepo.auditionDetailed(entry.tagRuleId, voiceTag, text)
        }.getOrNull()
        val path = out?.path
        if (out?.ok != true || path.isNullOrBlank()) {
            return Outcome.Failed("试听失败：${out?.message?.ifBlank { "合成失败" } ?: "合成失败"}")
        }
        return play(path, "音色池声线")
    }

    private suspend fun play(path: String, source: String): Outcome {
        return try {
            withContext(Dispatchers.IO) {
                val caller = kotlinx.coroutines.currentCoroutineContext()
                synchronized(playerLock) {
                    caller.ensureActive()
                    val current = player ?: MediaPlayer().also { player = it }
                    current.reset()
                    current.setDataSource(path)
                    current.prepare()
                    current.start()
                }
            }
            Outcome.Playing(source)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) {
            Outcome.Failed("播放失败，请检查音频格式与存储权限")
        }
    }

    fun release() {
        synchronized(playerLock) {
            val current = player
            player = null
            runCatching { current?.release() }
        }
    }
}
