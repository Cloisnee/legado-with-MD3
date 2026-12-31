package io.legado.app.domain.model.readaloud.v4

/** A preview is a snapshot of concrete published parents, never a range to query again later. */
@ConsistentCopyVisibility
data class ChapterRerun private constructor(
    val url: String, val book: String, val source: String, val full: Boolean, val extend: Boolean,
    val selected: Set<Int>, val parents: List<RaChapterBuild>,
) {
    val added get() = parents.filterNot { it.chapterIndex in selected }
    val addedScripts get() = added.count { it.state == RaChapterState.SCRIPT_READY }
    companion object {
        fun preview(url: String, book: String, source: String, published: List<RaChapterBuild>,
            selected: Collection<Int>, full: Boolean, extend: Boolean): ChapterRerun {
            val indices = selected.toSortedSet()
            require(indices.isNotEmpty()) { "未选择章节" }
            val extra = full && extend
            val rows = published.filter { it.bookKey == book && it.sourceKey == source &&
                (it.state == RaChapterState.SCRIPT_READY || full && it.state == RaChapterState.CARDS_READY) &&
                (it.chapterIndex in indices || extra && it.chapterIndex >= indices.first()) }.sortedBy { it.chapterIndex }
            val keys = rows.map { it.chapterIndex }.toSet()
            require(keys.containsAll(indices) && rows.size == keys.size && rows.all {
                it.publicationId.isNotBlank() && it.cardBuildId.isNotBlank() && (it.state != RaChapterState.SCRIPT_READY || !it.analysisId.isNullOrBlank())
            }) { "名册或剧本不可用，请重新预览" }
            return ChapterRerun(url,book,source,full,extra,indices,rows)
        }
    }
}
