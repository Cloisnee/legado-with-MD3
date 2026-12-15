package io.legado.app.help.readaloud.audio

import android.content.Context
import io.legado.app.help.readaloud.analysis.AudioDirectorContract

/** 本地和词网使用同一个四维排序，优先精确匹配，只有平分时偏向本地。 */
object AudioBgmPicker {

    data class Query(
        val theme: String = "",
        val scene: String = "",
        val mood: String = "",
        val speed: String = "",
        val tag: String = "",
    ) {
        val isBlank: Boolean
            get() = theme.isBlank() && scene.isBlank() && mood.isBlank() && speed.isBlank()

        val displayName: String
            get() = listOf(theme, scene, mood, speed).filter { it.isNotBlank() }
                .joinToString("·").ifBlank { tag }
    }

    fun queryOf(item: AudioPlanItem): Query =
        Query(item.theme, item.scene, item.mood, item.speed, item.tag)

    // ---------------- 匹配（纯函数，可单测） ----------------

    /**
     * 单曲匹配结果（批214 分层）：
     * - [level]：命中层级（1=四维全中，2=放宽速度，3=放宽速度+情绪；null=未命中）
     * - [strict]：无任何宽松维（每维都有标注且精确命中；L1 内的最高质量）
     * - [softDims]：宽松维数量（L1 内排序用）
     */
    data class MatchInfo(val level: Int?, val strict: Boolean, val softDims: Int) : Comparable<MatchInfo> {
        override fun compareTo(other: MatchInfo) = compareValuesBy(this, other, { it.level ?: Int.MAX_VALUE }, { it.softDims })
        val matched: Boolean get() = level != null
    }

    private val DIM_VOCABS: List<List<String>>
        get() = listOf(
            AudioDirectorContract.THEMES,
            AudioDirectorContract.SCENES,
            AudioDirectorContract.MOODS,
            AudioDirectorContract.SPEEDS,
        )

    /**
     * 批214 · 分层降级匹配：返回命中的最高层级（1 最严 → 3 最松），null=未命中。
     * 每维规则：曲目该维无任何标注（全名/别名找不到该维词汇）→ 宽松不拦；有标注 → 必须命中。
     */
    internal fun matchOf(haystack: String, q: Query): MatchInfo {
        if (q.isBlank || haystack.isBlank()) return MatchInfo(null, false, Int.MAX_VALUE)
        val values = listOf(q.theme, q.scene, q.mood, q.speed)
        // 四段须全给
        if (values.any { it.isBlank() }) return MatchInfo(null, false, Int.MAX_VALUE)
        // 逐维判定（0..3 = 题材/场景/情绪/速度）：true=过（含宽松）
        val dimPass = BooleanArray(4)
        var soft = 0
        DIM_VOCABS.forEachIndexed { i, vocab ->
            val value = values[i]
            // 批214：查询值="通用" → 该维宽松（通用=万能适配，不锁题材/场景）
            if (value == "通用") {
                soft++
                dimPass[i] = true
                return@forEachIndexed
            }
            // 批214：素材侧"通用"= 宽松维（通用素材万能适配；排序时 softDims 让它让位于精确素材）
            val annotated = vocab.any { it != "通用" && it in haystack }
            if (!annotated) {
                soft++          // 该维无标注（或仅"通用"）→ 宽松
                dimPass[i] = true
            } else {
                dimPass[i] = value in haystack
            }
        }
        // L1 四维全中
        if (dimPass.all { it }) return MatchInfo(1, soft == 0, soft)
        // L2 放宽速度（题材/场景/情绪 全过）
        if (dimPass[0] && dimPass[1] && dimPass[2]) return MatchInfo(2, false, soft)
        // L3 放宽速度+情绪（只锁 题材+场景）
        if (dimPass[0] && dimPass[1]) return MatchInfo(3, false, soft)
        return MatchInfo(null, false, Int.MAX_VALUE)
    }

    /** 从任意名字/文本解析四维词（委托 [AudioDirectorContract.dimsOf]；顺序 题材/场景/情绪/速度） */
    fun dimsOf(text: String): List<String> = AudioDirectorContract.dimsOf(text)

    /**
     * 批214 · 从"四维显示名"（如 现代·室内·紧张·慢速）还原为 [Query]。
     * 解析出完整四维（顺序 题材/场景/情绪/速度）时返回 Query；否则 null（说明它不是四维名）。
     * 用于播放链与缺失链：把 fallback 的四维名重新变成可分层匹配的查询。
     */
    fun parseQuery(text: String): Query? {
        val dims = dimsOf(text)
        if (dims.size < 4) return null
        return Query(theme = dims[0], scene = dims[1], mood = dims[2], speed = dims[3])
    }

    // ---------------- 曲目池 ----------------

    private fun haystackOf(a: AudioLibrary.AudioAsset): String =
        buildString {
            append(a.relPath.substringAfterLast('/').substringBeforeLast('.'))
            append(' ').append(a.name)
            a.aliases.forEach { append(' ').append(it) }
            // 批214b：匹配规则（词林/四维写入）参与匹配——BGM 下载条目靠它被四维命中
            if (!a.isRegex && a.pattern.isNotBlank()) {
                splitWordList(a.pattern).forEach { append(' ').append(it) }
            }
        }

    private fun haystackOf(a: AudioNetStore.NetAsset): String =
        buildString {
            append(a.file.substringAfterLast('/').substringBeforeLast('.'))
            append(' ').append(a.name)
            a.aliases.forEach { append(' ').append(it) }
        }

    sealed interface BestPick {
        val info: MatchInfo
        data class Local(val resolved: AudioLibrary.ResolvedAsset, override val info: MatchInfo) : BestPick
        data class Remote(val asset: AudioNetStore.NetAsset, override val info: MatchInfo) : BestPick
    }

    private val pickMemo = HashMap<String, String>()

    fun pickBest(context: Context, q: Query): BestPick? =
        pickBest(q, AudioLibrary.snapshot(), AudioNetStore.snapshot()) { AudioLibrary.fileOf(context, it) }

    internal fun preview(context: Context, q: Query): BestPick? =
        pickBest(q, AudioLibrary.snapshot(), AudioNetStore.snapshot(), record = false) { AudioLibrary.fileOf(context, it) }

    internal fun pickBest(
        q: Query,
        local: List<AudioLibrary.AudioAsset>,
        remote: List<AudioNetStore.NetAsset>,
        record: Boolean = true,
        file: (AudioLibrary.AudioAsset) -> java.io.File,
    ): BestPick? {
        if (q.isBlank) return null
        val library = local.filter { it.category == "BGM" && it.enabled && it.zipRel.isBlank() }
        val candidates = library.mapNotNull { asset ->
            val info = matchOf(haystackOf(asset), q)
            if (!info.matched) return@mapNotNull null
            val path = file(asset)
            if (path.isFile) BestPick.Local(AudioLibrary.ResolvedAsset(asset, path), info) else null
        }
        val cloud = remote.mapNotNull { asset ->
            if (asset.lane != "bgm") return@mapNotNull null
            val info = matchOf(haystackOf(asset), q)
            if (info.matched) BestPick.Remote(asset, info) else null
        }
        val score = listOfNotNull(candidates.minOfOrNull { it.info }, cloud.minOfOrNull { it.info }).minOrNull()
            ?: return null
        val bestLocal = candidates.filter { it.info == score }
        if (bestLocal.isNotEmpty()) {
            val recentIds = recentSet()
            return bestLocal.filterNot { it.resolved.asset.id in recentIds }.ifEmpty { bestLocal }.random()
                .also { if (record) remember(it.resolved.asset.id) }
        }
        val pool = cloud.filter { it.info == score }
        val chosen = synchronized(pickMemo) {
            val key = q.displayName
            pool.firstOrNull { it.asset.id == pickMemo[key] } ?: pool.random().also { if (record) pickMemo[key] = it.asset.id }
        }
        val downloaded = library.firstOrNull { it.name == chosen.asset.name && file(it).isFile }
            ?: return chosen
        if (record) remember(downloaded.id)
        return BestPick.Local(AudioLibrary.ResolvedAsset(downloaded, file(downloaded)), score)
    }

    fun pickLocal(context: Context, q: Query): AudioLibrary.ResolvedAsset? =
        (pickBest(q, AudioLibrary.snapshot(), emptyList()) { AudioLibrary.fileOf(context, it) } as? BestPick.Local)?.resolved

    fun pickNet(q: Query): AudioNetStore.NetAsset? =
        (pickBest(q, emptyList(), AudioNetStore.snapshot()) { error("No local pool") } as? BestPick.Remote)?.asset

    // ---------------- 轮换（进程内小窗） ----------------

    private const val RECENT_CAP = 30
    private val recent = ArrayDeque<String>()

    private fun recentSet(): Set<String> = synchronized(recent) { recent.toSet() }

    private fun remember(id: String) {
        if (id.isBlank()) return
        synchronized(recent) {
            recent.addLast(id)
            while (recent.size > RECENT_CAP) recent.removeFirst()
        }
    }
}
