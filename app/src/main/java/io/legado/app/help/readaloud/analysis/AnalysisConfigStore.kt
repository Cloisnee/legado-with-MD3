package io.legado.app.help.readaloud.analysis

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.help.readaloud.audio.AudioDirectorPrompt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * 分析配置（提示词/上下文/窗口参数）· `_store/analysis_config.json`。
 *
 * - stage1Prompt/stage2Prompt/stage3Prompt：留空 = 三阶段内置提示词正典；
 * - v21 替换 S1/S2 人物卡提示词；v15 之前的三阶段旧协议也必须清空。
 * - prevLimit/nextLimit：S1/S3 前情/后续参考码点上限（0..3000，默认 600/600，0=关闭）；
 * - coreHistoryChapters/coreHistoryMaxCards/passerbyHistoryChapters/passerbyHistoryMaxCards：
 *   核心/特殊与路人双窗独立上限；
 * - compareCandidateCount：每张新卡 S2 候选数（按关联家族计槽）；
 * - backgroundAheadChapters：前台窗口之后的滑动预建卡距离（0=关闭）。
 */
class AnalysisConfigStore(private val app: Application) {
    companion object {
        const val PROMPT_SCHEMA_VERSION = 26
        private val lock = Any()

        private val _changes = MutableStateFlow(0L)
        internal val changes = _changes.asStateFlow()
    }

    data class Config(
        val stage1Prompt: String = "",
        val stage2Prompt: String = "",
        val stage3Prompt: String = "",
        val audioDirectorPrompt: String = AudioDirectorPrompt.DEFAULT,
        /** 协议版本标识；<15 的旧提示词在首启时清空。 */
        val promptSchemaVersion: Int = PROMPT_SCHEMA_VERSION,
        val prevLimit: Int = 600,
        val nextLimit: Int = 600,
        // ---------------- 02 历史窗口与候选（新） ----------------
        val coreHistoryChapters: Int = 3,
        val coreHistoryMaxCards: Int = 15,
        val passerbyHistoryChapters: Int = 1,
        val passerbyHistoryMaxCards: Int = 5,
        val compareCandidateCount: Int = 5,
        val backgroundAheadChapters: Int = 10,
    )

    private fun file(): File = File(TtsDirProvider.baseDir(app), "_store/analysis_config.json")

    internal fun diagnosticFile(): File = File(TtsDirProvider.baseDir(app), "_audition/character_pipeline_v1.jsonl")

    suspend fun load(): Config = withContext(Dispatchers.IO) {
        synchronized(lock) { read() }
    }

    private fun read(): Config = runCatching {
            val f = file()
            if (!f.exists()) return@runCatching Config()
            val o = JSONObject(f.readText().removePrefix("\uFEFF"))
            val schema = o.optInt("promptSchemaVersion", 12)
            val resetS1 = schema < 25
            val resetS2 = schema < 21
            val resetS3 = schema < 25
            val resetDirector = schema < 20
            val cleaned = resetS1 || resetS2 || resetS3 || resetDirector
            val cfg = Config(
                stage1Prompt = if (resetS1) "" else o.optString("stage1Prompt"),
                stage2Prompt = if (resetS2) "" else o.optString("stage2Prompt"),
                stage3Prompt = if (resetS3) "" else (o.opt("stage3Prompt") as? String).orEmpty(),
                audioDirectorPrompt = if (resetDirector) "" else o.optString("audioDirectorPrompt"),
                promptSchemaVersion = PROMPT_SCHEMA_VERSION,
                prevLimit = o.optInt("prevLimit", 600).coerceIn(0, 3000),
                nextLimit = o.optInt("nextLimit", 600).coerceIn(0, 3000),
                coreHistoryChapters = o.optInt("coreHistoryChapters", 3).coerceIn(0, 30),
                coreHistoryMaxCards = o.optInt("coreHistoryMaxCards", 15).coerceIn(0, 100),
                passerbyHistoryChapters = o.optInt("passerbyHistoryChapters", 1).coerceIn(0, 30),
                passerbyHistoryMaxCards = o.optInt("passerbyHistoryMaxCards", 5).coerceIn(0, 100),
                compareCandidateCount = o.optInt("compareCandidateCount", 5).coerceIn(1, 10),
                backgroundAheadChapters = o.optInt("backgroundAheadChapters", 10).coerceIn(0, 200),
            )
            // 首次读到旧协议配置时立即回写，保证任何后续读取都不再看到旧提示词。
            if (cleaned || schema < PROMPT_SCHEMA_VERSION) {
                o.put("promptSchemaVersion", PROMPT_SCHEMA_VERSION)
                if (resetS1) o.put("stage1Prompt", "")
                if (resetS2) o.put("stage2Prompt", "")
                if (resetS3) o.put("stage3Prompt", "")
                if (resetDirector) o.put("audioDirectorPrompt", "")
                // Preserve unrelated extension keys when upgrading the prompt schema.
                if (cleaned) listOf("timeoutSec", "waitAnalysisSec", "fallbackDefaultVoice", "audioDirectorJoinTimeoutMs").forEach(o::remove)
                replace(f, o.toString())
            }
            cfg
        }.getOrDefault(Config())

    suspend fun save(cfg: Config): Boolean = withContext(Dispatchers.IO) {
        synchronized(lock) { runCatching {
            val before = read()
            write(cfg.copy(promptSchemaVersion = PROMPT_SCHEMA_VERSION))
            if (cfg != before) _changes.update { it + 1 }
            true
        }.getOrDefault(false) }
    }

    private fun replace(file: File, value: String) {
        val temp = File.createTempFile("analysis-", ".tmp", requireNotNull(file.parentFile))
        try {
            temp.outputStream().use { it.write(value.encodeToByteArray()); it.fd.sync() }
            check(temp.readText() == value && temp.renameTo(file)) { "分析设置写入失败" }
        } finally { temp.delete() }
    }

    private fun write(cfg: Config) {
        val f = file()
        f.parentFile?.mkdirs()
        val old = if (f.exists()) JSONObject(f.readText().removePrefix("\uFEFF")) else JSONObject()
        replace(f, old.apply {
                put("stage1Prompt", cfg.stage1Prompt)
                put("stage2Prompt", cfg.stage2Prompt)
                put("stage3Prompt", cfg.stage3Prompt)
                put("audioDirectorPrompt", cfg.audioDirectorPrompt)
                put("promptSchemaVersion", PROMPT_SCHEMA_VERSION)
                put("prevLimit", cfg.prevLimit)
                put("nextLimit", cfg.nextLimit)
                put("coreHistoryChapters", cfg.coreHistoryChapters)
                put("coreHistoryMaxCards", cfg.coreHistoryMaxCards)
                put("passerbyHistoryChapters", cfg.passerbyHistoryChapters)
                put("passerbyHistoryMaxCards", cfg.passerbyHistoryMaxCards)
                put("compareCandidateCount", cfg.compareCandidateCount)
                put("backgroundAheadChapters", cfg.backgroundAheadChapters)
            }.toString(),
        )
    }
}
