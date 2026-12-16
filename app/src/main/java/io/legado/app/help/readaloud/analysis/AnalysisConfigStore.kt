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
 * - v17 只替换视听规划提示词。v15 之前的三阶段旧协议也必须清空。
 * - prevLimit/nextLimit：S1/S3 前情/后续参考码点上限（0..3000，默认 600/600，0=关闭）；
 * - timeoutSec/waitAnalysisSec/fallbackDefaultVoice/audioDirectorPrompt：原语义保留；
 * - coreHistoryChapters/coreHistoryMaxCards/passerbyHistoryChapters/passerbyHistoryMaxCards：
 *   核心/特殊与路人双窗独立上限；
 * - compareCandidateCount：每张新卡 S2 候选数（按关联家族计槽）；
 * - backgroundAheadChapters：前台窗口之后的滑动预建卡距离（0=关闭）。
 */
class AnalysisConfigStore(private val app: Application) {
    companion object {
        const val PROMPT_SCHEMA_VERSION = 17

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
        val audioDirectorJoinTimeoutMs: Long = 120_000L,
        val timeoutSec: Int = 120,
        val waitAnalysisSec: Int = 600,
        val fallbackDefaultVoice: Boolean = false,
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
        runCatching {
            val f = file()
            if (!f.exists()) return@runCatching Config()
            val o = JSONObject(f.readText().removePrefix("\uFEFF"))
            val schema = o.optInt("promptSchemaVersion", 12)
            val cleaned = schema < PROMPT_SCHEMA_VERSION
            val cfg = Config(
                // 旧协议（<15）提示词全部作废：手机里的旧 S1 逐号剧本提示词不能污染新人物建卡。
                stage1Prompt = if (schema < 15) "" else o.optString("stage1Prompt"),
                stage2Prompt = if (schema < 15) "" else o.optString("stage2Prompt"),
                stage3Prompt = if (schema < 15) "" else (o.opt("stage3Prompt") as? String).orEmpty(),
                audioDirectorPrompt = if (cleaned) "" else o.optString("audioDirectorPrompt"),
                promptSchemaVersion = PROMPT_SCHEMA_VERSION,
                prevLimit = o.optInt("prevLimit", 600).coerceIn(0, 3000),
                nextLimit = o.optInt("nextLimit", 600).coerceIn(0, 3000),
                audioDirectorJoinTimeoutMs = o.optLong("audioDirectorJoinTimeoutMs", 120_000L)
                    .coerceIn(5_000L, 1_800_000L),
                timeoutSec = o.optInt("timeoutSec", 120).coerceIn(30, 600),
                waitAnalysisSec = o.optInt("waitAnalysisSec", 600).coerceIn(30, 600),
                fallbackDefaultVoice = o.optBoolean("fallbackDefaultVoice", false),
                coreHistoryChapters = o.optInt("coreHistoryChapters", 3).coerceIn(0, 30),
                coreHistoryMaxCards = o.optInt("coreHistoryMaxCards", 15).coerceIn(0, 100),
                passerbyHistoryChapters = o.optInt("passerbyHistoryChapters", 1).coerceIn(0, 30),
                passerbyHistoryMaxCards = o.optInt("passerbyHistoryMaxCards", 5).coerceIn(0, 100),
                compareCandidateCount = o.optInt("compareCandidateCount", 5).coerceIn(1, 10),
                backgroundAheadChapters = o.optInt("backgroundAheadChapters", 10).coerceIn(0, 200),
            )
            // 首次读到旧协议配置时立即回写，保证任何后续读取都不再看到旧提示词。
            if (cleaned) {
                o.put("promptSchemaVersion", PROMPT_SCHEMA_VERSION).put("audioDirectorPrompt", "")
                if (schema < 15) for (stage in 1..3) o.put("stage${stage}Prompt", "")
                f.writeText(o.toString())
            }
            cfg
        }.getOrDefault(Config())
    }

    suspend fun save(cfg: Config): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val before = load()
            write(cfg.copy(promptSchemaVersion = PROMPT_SCHEMA_VERSION))
            if (cfg != before) _changes.update { it + 1 }
            true
        }.getOrDefault(false)
    }

    private fun write(cfg: Config) {
        val f = file()
        f.parentFile?.mkdirs()
        f.writeText(
            JSONObject().apply {
                put("stage1Prompt", cfg.stage1Prompt)
                put("stage2Prompt", cfg.stage2Prompt)
                put("stage3Prompt", cfg.stage3Prompt)
                put("audioDirectorPrompt", cfg.audioDirectorPrompt)
                put("promptSchemaVersion", PROMPT_SCHEMA_VERSION)
                put("prevLimit", cfg.prevLimit)
                put("nextLimit", cfg.nextLimit)
                put("audioDirectorJoinTimeoutMs", cfg.audioDirectorJoinTimeoutMs)
                put("timeoutSec", cfg.timeoutSec)
                put("waitAnalysisSec", cfg.waitAnalysisSec)
                put("fallbackDefaultVoice", cfg.fallbackDefaultVoice)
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
