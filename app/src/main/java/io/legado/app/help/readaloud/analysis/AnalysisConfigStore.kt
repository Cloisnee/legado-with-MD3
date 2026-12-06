package io.legado.app.help.readaloud.analysis

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File

/**
 * 分析配置（提示词/上下文参数）· 暴露给用户随时修改：`_store/analysis_config.json`。
 *  - stage1Prompt/stage1bPrompt/stage2Prompt/resolvePrompt/audioDirectorPrompt：提示词（默认=内置提示词；留空 = 用内置默认）；
 *  - timeoutSec：AI 分析全局超时上限（B10.4·A3，30..600s，默认 120；与模型级 timeoutMs 取更短者）；
 *  - waitAnalysisSec：等分析就绪最长等待（B10.4·A4，30..600s，默认 600）；
 *  - fallbackDefaultVoice：分析未就绪先用默认声线出声（B10.4·S1，默认 false；false=等待分析就绪后再出声）；
 *  - prevLimit/nextLimit：前情提要/后续剧情取文上限（0..3000 字；按完整段落取，不截断段落）；
 *  - audioDirectorJoinTimeoutMs：第4阶段完成后最多再等音频导演计划多久（默认 120000；超时/失败走本地兜底）；
 *  - bgSessionBudget：后台建库每次朗读会话的额度（0..200，默认 20；0=关闭）；
 *  - bgBatchMaxChapters：后台单批最大章数（1..30，默认 10）。
 */
class AnalysisConfigStore(private val app: Application) {
    companion object {
        private val _changes = MutableStateFlow(0L)
        internal val changes = _changes.asStateFlow()
    }

    data class Config(
        val stage1Prompt: String = "",
        val stage1bPrompt: String = "",
        val stage2Prompt: String = "",
        val resolvePrompt: String = "",
        val audioDirectorPrompt: String = SpeechAnalysisPipelineV4.defaultPrompt("audioDirector"),
        /** v1.1 S4 档案综述提示词（留空=内置默认）。 */
        val archivePrompt: String = "",
        /** S4 总开关；关闭时保留旧综述并照常展示原始观察。 */
        val archiveEnabled: Boolean = true,
        /** 协议版本标识；旧配置导入时自动忽略过时 stage1bPrompt/旧 V3 stage4Prompt。 */
        val promptSchemaVersion: Int = 11,
        val prevLimit: Int = 600,
        val nextLimit: Int = 400,
        val audioDirectorJoinTimeoutMs: Long = 120_000L,
        val timeoutSec: Int = 120,
        val waitAnalysisSec: Int = 600,
        val fallbackDefaultVoice: Boolean = false,
        /** 后台建库总会话章数（一次朗读会话内的额度；0=关闭后台建库） */
        val bgSessionBudget: Int = 20,
        /** 后台单批最大章数（上限，不要求凑满） */
        val bgBatchMaxChapters: Int = 10,
    )

    private fun file(): File = File(TtsDirProvider.baseDir(app), "_store/analysis_config.json")

    suspend fun load(): Config = withContext(Dispatchers.IO) {
        runCatching {
            val f = file()
            if (!f.exists()) return@runCatching Config()
            val o = JSONObject(f.readText().removePrefix("\uFEFF"))
            Config(
                stage1Prompt = o.optString("stage1Prompt"),
                stage1bPrompt = o.optString("stage1bPrompt"),
                stage2Prompt = o.optString("stage2Prompt"),
                resolvePrompt = o.optString("resolvePrompt"),
                audioDirectorPrompt = o.optString("audioDirectorPrompt"),
                archivePrompt = o.optString("archivePrompt"),
                archiveEnabled = o.optBoolean("archiveEnabled", true),
                promptSchemaVersion = o.optInt("promptSchemaVersion", 11),
                prevLimit = o.optInt("prevLimit", 600).coerceIn(0, 3000),
                nextLimit = o.optInt("nextLimit", 400).coerceIn(0, 3000),
                audioDirectorJoinTimeoutMs = o.optLong("audioDirectorJoinTimeoutMs", 120_000L).coerceIn(5_000L, 1_800_000L),
                timeoutSec = o.optInt("timeoutSec", 120).coerceIn(30, 600),
                waitAnalysisSec = o.optInt("waitAnalysisSec", 600).coerceIn(30, 600),
                fallbackDefaultVoice = o.optBoolean("fallbackDefaultVoice", false),
                bgSessionBudget = o.optInt("bgSessionBudget", 20).coerceIn(0, 200),
                bgBatchMaxChapters = o.optInt("bgBatchMaxChapters", 10).coerceIn(1, 30),
            )
        }.getOrDefault(Config())
    }

    suspend fun save(cfg: Config): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val before = load()
            val f = file()
            f.parentFile?.mkdirs()
            f.writeText(
                JSONObject().apply {
                    put("stage1Prompt", cfg.stage1Prompt)
                    put("stage1bPrompt", cfg.stage1bPrompt)
                    put("stage2Prompt", cfg.stage2Prompt)
                    put("resolvePrompt", cfg.resolvePrompt)
                    put("audioDirectorPrompt", cfg.audioDirectorPrompt)
                    put("archivePrompt", cfg.archivePrompt)
                    put("archiveEnabled", cfg.archiveEnabled)
                    put("promptSchemaVersion", cfg.promptSchemaVersion)
                    put("prevLimit", cfg.prevLimit)
                    put("nextLimit", cfg.nextLimit)
                    put("audioDirectorJoinTimeoutMs", cfg.audioDirectorJoinTimeoutMs)
                    put("timeoutSec", cfg.timeoutSec)
                    put("waitAnalysisSec", cfg.waitAnalysisSec)
                    put("fallbackDefaultVoice", cfg.fallbackDefaultVoice)
                    put("bgSessionBudget", cfg.bgSessionBudget)
                    put("bgBatchMaxChapters", cfg.bgBatchMaxChapters)
                }.toString(),
            )
            if (cfg != before) _changes.update { it + 1 }
            true
        }.getOrDefault(false)
    }
}
