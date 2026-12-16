package io.legado.app.help.readaloud.audio

import android.content.Context
import io.legado.app.constant.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** 每份计划只报准备结果和必要的补缺终态，预热与当前章共用同一统计口径。 */
class AudioChapterPrelude(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val queue: () -> AudioSynthQueue?,
    private val enabled: () -> Boolean = { true },
) {

    init {
        runCatching { AudioPlanStore.remember(appContext) }
    }

    /** 待补缺条目（计划/规则同构）：label=检索名（BGM=画像·情绪·强度）；desc=生成描述 */
    private class Item(
        val lane: SynthLane,
        val label: String,
        val resolved: Boolean,
        val desc: String,
        val bgm: AudioBgmPicker.BestPick.Remote?,
    )

    private var activeJob: Job? = null
    private val quietChapters = ConcurrentHashMap<String, Long>()
    private val attemptedAhead = ConcurrentHashMap.newKeySet<String>()
    private val chapterLabels = ConcurrentHashMap<String, String>()

    fun isPreparedAhead(chapterKey: String) = quietChapters.containsKey(chapterKey)

    private fun chapterNo(chapterKey: String): String {
        chapterLabels[chapterKey]?.takeIf { it.isNotBlank() }?.let { return it }
        val idx = chapterKey.substringAfterLast('|').toIntOrNull()
        return if (idx != null && idx >= 0) "第${idx + 1}章" else chapterKey
    }

    fun startChapter(chapterKey: String, texts: List<String>, plan: AudioPlan?, label: String = "") {
        if (!enabled() || chapterKey.isBlank() || (plan == null && texts.isEmpty())) return
        finishChapter()
        if (label.isNotBlank()) chapterLabels[chapterKey] = label
        if (quietChapters[chapterKey] == (plan?.directorRevision ?: -1L)) return
        activeJob = scope.launch { prepare(chapterKey, texts, plan, false) }
    }

    suspend fun prepareAhead(chapterKey: String, texts: List<String>, book: String = "", label: String = "") {
        if (!enabled() || chapterKey.isBlank() || texts.isEmpty() || !attemptedAhead.add(chapterKey)) return
        if (label.isNotBlank()) chapterLabels[chapterKey] = label
        prepare(chapterKey, texts, loadPlan(chapterKey, book), true)
    }

    fun finishChapter() {
        activeJob?.cancel()
        activeJob = null
    }

    private suspend fun prepare(key: String, texts: List<String>, plan: AudioPlan?, ahead: Boolean) {
        val label = chapterNo(key)
        var filling = false
        try {
            val items = scanItems(texts, plan)
            if (items.isEmpty()) return
            val pending = mutableListOf<Item>()
            val missing = items.filterNot { it.resolved }
            for (item in missing) {
                currentCoroutineContext().ensureActive()
                val fetched = runCatching {
                    val asset = if (item.lane == SynthLane.BGM) item.bgm?.asset else
                        AudioNetStore.lookupForLane(item.label, item.lane)?.let { AudioNetStore.rollVariant(appContext, it) }
                    asset?.let { AudioNetStore.fetchAsset(appContext, it) }
                }.getOrNull()
                if (fetched == null) pending += item
            }
            currentCoroutineContext().ensureActive()
            if (missing.isEmpty()) {
                fun count(lane: SynthLane) = items.count { it.lane == lane }
                AppLog.putAudioVisual("【视听·素材·$label】全命中：BGM ${count(SynthLane.BGM)}/环境 ${count(SynthLane.AMB)}/音效 ${count(SynthLane.SFX)}")
            } else {
                AppLog.putAudioVisual("【视听·素材·$label】本地 ${items.size - missing.size}、云端 ${missing.size - pending.size}、待补缺 ${pending.size}")
            }
            if (pending.isNotEmpty()) {
                filling = true
                val synth = queue()
                pending.forEach { synth?.enqueueAwait(it.lane.label, it.label, key, it.desc) }
                synth?.awaitChapterTerminal(key)
                val counts = pending.groupingBy { item ->
                    when (synth?.entryStatus(item.lane, item.label)) {
                        "done" -> "完成"
                        "failed" -> "合成失败"
                        "pending", "running" -> "后台继续"
                        else -> "跳过：" + synth?.entrySkipReason(item.lane, item.label).orEmpty().ifBlank { "未配置或关闭" }
                    }
                }.eachCount()
                val detail = counts.filterKeys { it != "完成" }.entries.joinToString("") { "；${it.key} ${it.value} 条" }
                AppLog.putAudioVisual("【视听·补缺·$label】完成 ${counts["完成"] ?: 0} 条$detail")
                if (detail.isNotEmpty()) return
            }
            if (ahead) quietChapters[key] = plan?.directorRevision ?: -1L
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (filling) AppLog.putAudioVisual("【视听·补缺·$label】失败：${e.localizedMessage}")
            else AppLog.putAudioVisual("【视听·素材·$label】失败：${e.localizedMessage}")
        }
    }

    /** P1.6.2+：本地优先判定（主名/别名 → 用户挂词桥） */
    private fun localResolved(tag: String, lane: SynthLane): Boolean =
        AudioLibrary.resolveForLane(appContext, tag, lane) != null ||
            AudioNetStore.localAssetName(tag)?.let {
                AudioLibrary.resolveForLane(appContext, it, lane) != null
            } == true

    /** 条目来源：本章音频计划（Ai 导演）优先；无计划回退规则层扫描（[AudioLaneScan]） */
    private suspend fun scanItems(texts: List<String>, plan: AudioPlan?): List<Item> {
        if (plan != null) {
            return withContext(Dispatchers.IO) {
                val out = ArrayList<Item>(plan.itemCount)
                plan.ambience.forEach { item ->
                    out += Item(
                        lane = SynthLane.AMB,
                        label = item.tag,
                        // P1.5：同栏严格（异栏素材不算命中 → 进补缺链）；P1.6.2+：本地优先（含用户挂词桥）
                        resolved = localResolved(item.tag, SynthLane.AMB),
                        desc = item.desc,
                        bgm = null,
                    )
                }
                plan.bgm.forEach { item ->
                    val best = AudioBgmPicker.pickBest(appContext, AudioBgmPicker.queryOf(item))
                    out += Item(
                        lane = SynthLane.BGM,
                        label = item.displayName,
                        // 批214：BGM 只认四维（本地分层匹配）；不再字符串 resolve（防跨轨/乱命中）
                        resolved = best is AudioBgmPicker.BestPick.Local,
                        desc = item.desc,
                        bgm = best as? AudioBgmPicker.BestPick.Remote,
                    )
                }
                plan.sfx.forEach { item ->
                    out += Item(
                        lane = SynthLane.SFX,
                        label = item.tag,
                        // P1.5：同栏严格（异栏素材不算命中 → 进补缺链）；P1.6.2+：本地优先（含用户挂词桥）
                        resolved = localResolved(item.tag, SynthLane.SFX),
                        desc = item.desc,
                        bgm = null,
                    )
                }
                out.distinctBy { it.lane to it.label }
            }
        }
        return AudioLaneScan.scan(appContext, texts).map { (lane, label, resolved) ->
            Item(lane, label, resolved, "", null)
        }
    }

    private suspend fun loadPlan(chapterKey: String, book: String): AudioPlan? {
        if (book.isBlank() || chapterKey.isBlank()) return null
        val url = chapterKey.substringBeforeLast('|', "")
        val idx = chapterKey.substringAfterLast('|', "").toIntOrNull() ?: return null
        if (url.isBlank()) return null
        return runCatching { AudioPlanStore.load(book, url, idx) }.getOrNull()
    }

}