package io.legado.app.help.readaloud.analysis

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * 分析配置（提示词/上下文参数）· `_store/analysis_config.json`。
 *  - stage1Prompt/stage2Prompt/resolvePrompt/archivePrompt/audioDirectorPrompt：留空 = 用内置默认；
 *  - timeoutSec：AI 分析全局超时上限（30..600s，默认 120；与模型级 timeoutMs 取更短者）；
 *  - waitAnalysisSec：等分析就绪最长等待（30..600s，默认 600）；
 *  - fallbackDefaultVoice：分析未就绪先用默认声线出声（默认 false）；
 *  - prevLimit/nextLimit：前情提要/后续剧情只读字数上限（0..3000 字，默认 600/600，0=关闭）；
 *  - archiveEnabled：S4 档案综述后台总开关（默认 true）；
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
        val stage2Prompt: String = "",
        val resolvePrompt: String = "",
        val audioDirectorPrompt: String = SpeechAnalysisPipelineV4.defaultPrompt("audioDirector"),
        /** v1.1 S4 档案综述提示词（留空=内置默认）。 */
        val archivePrompt: String = "",
        val archiveCorrectionPrompt: String = "",
        /** S4 总开关；关闭时保留旧综述并照常展示原始观察。 */
        val archiveEnabled: Boolean = true,
        /** 协议版本标识；旧配置导入时自动忽略过时 stage1bPrompt / 旧 V3 stage4Prompt。 */
        val promptSchemaVersion: Int = 12,
        val prevLimit: Int = 600,
        val nextLimit: Int = 600,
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
            // 03 §1：导入旧配置时自动忽略过时 stage1bPrompt 与旧 V3 stage4Prompt。
            Config(
                stage1Prompt = o.optString("stage1Prompt"),
                stage2Prompt = o.optString("stage2Prompt"),
                resolvePrompt = o.optString("resolvePrompt"),
                audioDirectorPrompt = o.optString("audioDirectorPrompt"),
                archivePrompt = o.optString("archivePrompt"),
                archiveCorrectionPrompt = (o.opt("archiveCorrectionPrompt") as? String).orEmpty(),
                archiveEnabled = o.optBoolean("archiveEnabled", true),
                promptSchemaVersion = o.optInt("promptSchemaVersion", 12),
                prevLimit = o.optInt("prevLimit", 600).coerceIn(0, 3000),
                nextLimit = o.optInt("nextLimit", 600).coerceIn(0, 3000),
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
                    put("stage2Prompt", cfg.stage2Prompt)
                    put("resolvePrompt", cfg.resolvePrompt)
                    put("audioDirectorPrompt", cfg.audioDirectorPrompt)
                    put("archivePrompt", cfg.archivePrompt)
                    put("archiveCorrectionPrompt", cfg.archiveCorrectionPrompt)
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
