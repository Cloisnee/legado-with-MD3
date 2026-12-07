package io.legado.app.data.repository

import android.app.Application
import io.legado.app.help.readaloud.analysis.AnalysisConfigStore
import io.legado.app.help.readaloud.analysis.queueRefs

/**
 * 档案综述状态文案：开关、档案更新模型与水位三者合成一句话。
 * 归属数据层，避免 ViewModel 直接读模型配置并自行拼状态。
 */
class RaArchiveStatusRepository(private val app: Application) {

    private val configStore by lazy { AnalysisConfigStore(app) }
    private val aiModels by lazy { AiModelRepository(app) }

    suspend fun describe(
        archiveWatermarkChapter: Int,
        latestSeenChapter: Int?,
        chapterLabels: Map<Int, String>,
    ): String {
        fun labelOf(index: Int) = chapterLabels[index] ?: "第${index + 1}章"
        val observed = latestSeenChapter?.let(::labelOf) ?: "无"
        val config = runCatching { configStore.load() }.getOrDefault(AnalysisConfigStore.Config())
        if (!config.archiveEnabled) return "原始观察已更新至 $observed · 百科综述已关闭"
        val hasArchiveModel = runCatching { aiModels.queueRefs("archive").isNotEmpty() }
            .getOrDefault(false)
        if (!hasArchiveModel) return "原始观察已更新至 $observed · 未配置档案更新模型"
        if (archiveWatermarkChapter >= 0) {
            return "原始观察已更新至 $observed · 百科综述已整理至 ${labelOf(archiveWatermarkChapter)}"
        }
        return "原始观察已更新至 $observed · 百科综述待整理"
    }
}
