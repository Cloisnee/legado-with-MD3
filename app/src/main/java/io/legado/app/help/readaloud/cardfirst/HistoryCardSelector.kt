package io.legado.app.help.readaloud.cardfirst

import kotlin.random.Random

/**
 * 双窗排序（02 §2）：
 * 1. 当前章正文精确命主名/有效别名；
 * 2. 窗口内最近出现章越近；
 * 3. 当前有未决附属疑点；
 * 4. 七项有效细节数更多；
 * 5. 前四键完全相同的平分桶用注入 seed 抽签（同名重试/恢复名单固定）。
 *
 * 这些键只排序、不做入选硬过滤：没疑点/没细节/正文没命中也可入选。
 */
object HistoryCardSelector {

    fun select(
        cards: List<CardHistoryView>,
        chapterBody: String,
        chapterIndex: Int,
        settings: HistoryWindowSettings,
        seed: Long,
    ): SelectedHistory {
        val normalizedBody = CardTextUtils.normalize(chapterBody)
        val coreWindow = settings.coreChapters
        val passerbyWindow = settings.passerbyChapters
        val core = cards.asSequence()
            .filter { it.roleType != "路人" }
            .filter { inWindow(it, chapterIndex, coreWindow) }
            .toList()
            .let { rank(it, normalizedBody, seed) }
            .take(settings.coreMaxCards)
        val passerby = cards.asSequence()
            .filter { it.roleType == "路人" }
            .filter { inWindow(it, chapterIndex, passerbyWindow) }
            .toList()
            .let { rank(it, normalizedBody, seed) }
            .take(settings.passerbyMaxCards)
        return SelectedHistory(core, passerby)
    }

    private fun inWindow(card: CardHistoryView, chapterIndex: Int, chapters: Int): Boolean {
        if (chapters <= 0 || card.lastAppearanceChapter < 0) return false
        return card.lastAppearanceChapter in (chapterIndex - chapters) until chapterIndex
    }

    private fun rank(
        cards: List<CardHistoryView>,
        normalizedBody: String,
        seed: Long,
    ): List<CardHistoryView> {
        val sorted = cards.sortedWith(
            compareByDescending<CardHistoryView> { bodyHit(it, normalizedBody) }
                .thenByDescending { it.lastAppearanceChapter }
                .thenByDescending { it.hasOpenDoubts }
                .thenByDescending { it.detailCount },
        )
        if (sorted.size < 2) return sorted
        val random = Random(seed)
        val out = ArrayList<CardHistoryView>(sorted.size)
        var index = 0
        while (index < sorted.size) {
            var end = index + 1
            while (end < sorted.size &&
                sameRankBucket(sorted[index], sorted[end], normalizedBody)
            ) end++
            val bucket = sorted.subList(index, end).toMutableList()
            if (bucket.size > 1) bucket.shuffle(random)
            out.addAll(bucket)
            index = end
        }
        return out
    }

    private fun sameRankBucket(
        left: CardHistoryView,
        right: CardHistoryView,
        normalizedBody: String,
    ): Boolean =
        bodyHit(left, normalizedBody) == bodyHit(right, normalizedBody) &&
            left.lastAppearanceChapter == right.lastAppearanceChapter &&
            left.hasOpenDoubts == right.hasOpenDoubts &&
            left.detailCount == right.detailCount

    private fun bodyHit(card: CardHistoryView, normalizedBody: String): Boolean {
        if (normalizedBody.isEmpty()) return false
        val names = buildList {
            add(CardTextUtils.baseName(card.displayName))
            card.aliases.forEach { add(CardTextUtils.baseName(it)) }
        }.filter { it.isNotEmpty() }
        return names.any { name ->
            // 精确规范命中：中文名称直接 contains；不做模糊音近。
            normalizedBody.contains(name)
        }
    }
}
