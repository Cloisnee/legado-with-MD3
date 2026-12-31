package io.legado.app.help.readaloud.cardfirst

import kotlin.random.Random
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

/** The only part of an unselected card that affects S1. No second copy of the book or its names. */
@Serializable
internal data class HistoryRank(
    @SerialName("id") val id: String,
    @SerialName("passerby") val passerby: Boolean,
    @SerialName("last") val last: Int,
    @SerialName("hit") val hit: Boolean,
    @SerialName("doubt") val doubt: Boolean,
    @SerialName("detail") val detail: Int,
    @SerialName("number") val number: Int,
)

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
        val index = cards.associateBy { it.internalId }
        val ranked = ranks(cards, chapterBody, chapterIndex, settings)
        val selected = choose(ranked, settings, seed).map { index.getValue(it) }
        return SelectedHistory(selected.filter { it.roleType != "路人" }, selected.filter { it.roleType == "路人" })
    }

    internal fun ranks(cards: List<CardHistoryView>, body: String, chapter: Int, settings: HistoryWindowSettings): List<HistoryRank> {
        val normalized = CardTextUtils.normalize(body)
        return cards.mapNotNull { card ->
            val passerby = card.roleType == "路人"
            val span = if (passerby) settings.passerbyChapters else settings.coreChapters
            if (card.lastAppearanceChapter < 0 || card.lastAppearanceChapter !in (chapter - span) until chapter) return@mapNotNull null
            HistoryRank(card.internalId, passerby, card.lastAppearanceChapter, bodyHit(card, normalized),
                card.hasOpenDoubts, card.detailCount, card.cardId.substringAfterLast('_').toIntOrNull() ?: 0)
        }
    }

    private val ordering = compareByDescending<HistoryRank> { it.hit }.thenByDescending { it.last }
        .thenByDescending { it.doubt }.thenByDescending { it.detail }

    /** Room supplies card-number order. Replaying a changed prefix must restore that order before seeded shuffling. */
    internal fun choose(ranks: List<HistoryRank>, settings: HistoryWindowSettings, seed: Long): List<String> {
        fun draw(passerby: Boolean, limit: Int): List<String> {
            val sorted = ranks.filter { it.passerby == passerby }.sortedWith(ordering.thenBy { it.number })
            val random = Random(seed)
            val out = ArrayList<String>()
            var index = 0
            while (index < sorted.size && out.size < limit) {
                var end = index + 1
                while (end < sorted.size && ordering.compare(sorted[index], sorted[end]) == 0) end++
                val bucket = sorted.subList(index, end).mapTo(arrayListOf()) { it.id }
                if (bucket.size > 1) bucket.shuffle(random)
                out.addAll(bucket.take(limit - out.size))
                index = end
            }
            return out
        }
        return draw(false, settings.coreMaxCards) + draw(true, settings.passerbyMaxCards)
    }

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
