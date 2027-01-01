package io.legado.app.domain.model.readaloud.archive

/**
 * 档案与立绘共用的「章节×类型」筛选。
 *
 * 只在内存里保存已提交条件，按书键＋来源键分作用域：同一本书两个页面看到同一份条件，
 * 换书或换来源互不影响。名册由仓库给出，UI 不读 DAO、不拼查询键。
 */
data class ArchiveScope(val bookKey: String, val sourceKey: String) {
    val key: String get() = "$bookKey\u0000$sourceKey"
}

/**
 * 某一来源当前有效可展示的名册。
 *
 * [people] 保持卡号顺序，是「全部章节」的全集；[chapterIds] 是本源 build 与同批次 READY
 * 名册给出的逐章集合（已按当章有效重定向去重）；[typeOf] 是当前有效类型（人工优先）。
 */
data class ArchiveRoster(
    val scope: ArchiveScope,
    val people: List<String>,
    val typeOf: Map<String, String>,
    val chapterIds: Map<Int, List<String>>,
) {
    val chapters: List<Int> get() = chapterIds.keys.sorted()
    val types: List<String> get() = people.mapNotNull { typeOf[it]?.takeIf(String::isNotBlank) }.distinct()
    fun idsOf(chapter: Int?): Set<String> =
        if (chapter == null) people.toSet() else chapterIds[chapter].orEmpty().toSet()

    companion object {
        fun empty(scope: ArchiveScope) = ArchiveRoster(scope, emptyList(), emptyMap(), emptyMap())
    }
}

/** 空集合表示不限章节（含手工卡），非空取所选有效名册并集。 */
data class ArchiveFilterState(
    val chapters: Set<Int> = emptySet(),
    val types: Set<String> = emptySet(),
) {
    val active: Boolean get() = chapters.isNotEmpty() || types.isNotEmpty()

    fun toggleType(value: String): ArchiveFilterState =
        copy(types = if (value in types) types - value else types + value)

    fun withoutType(value: String): ArchiveFilterState = copy(types = types - value)

    fun cleared(): ArchiveFilterState = ArchiveFilterState()
}

object ArchiveFilter {
    /** 结果 = 当前可见卡 ∩ 章节集合 ∩（类型并集）；空选视为全部。顺序沿用名册卡号。 */
    fun apply(roster: ArchiveRoster, state: ArchiveFilterState, query: (String) -> Boolean = { true }): List<String> {
        // 已选章被移除时不回退到全部，页面另给换章提示，避免把 0 人画成整本。
        val ids = if (state.chapters.isEmpty()) null else state.chapters.flatMapTo(hashSetOf()) { roster.chapterIds[it].orEmpty() }
        val types = state.types
        return roster.people.filter { (ids == null || it in ids) && (types.isEmpty() || roster.typeOf[it] in types) && query(it) }
    }

    fun count(roster: ArchiveRoster, state: ArchiveFilterState, query: (String) -> Boolean = { true }): Int =
        apply(roster, state, query).size

    /** 已选章被移除或换源后不在名册里：页面要明确提示换章，不能静默显示 0 人。 */
    fun chapterLost(roster: ArchiveRoster, state: ArchiveFilterState): Boolean =
        state.chapters.any { it !in roster.chapterIds }

}

/** 进程内、按作用域保存的已提交筛选；不做全局静态变量，换书/删书可显式释放。 */
class ArchiveFilterStore {
    private val states = HashMap<String, ArchiveFilterState>()
    private val lock = Any()

    fun get(scope: ArchiveScope): ArchiveFilterState = synchronized(lock) { states[scope.key] ?: ArchiveFilterState() }

    fun put(scope: ArchiveScope, state: ArchiveFilterState) = synchronized(lock) {
        if (state.active) states[scope.key] = state else states.remove(scope.key)
    }

    fun release(scope: ArchiveScope) = synchronized(lock) { states.remove(scope.key) }

    fun releaseBook(bookKey: String) = synchronized(lock) { states.keys.removeAll { it.startsWith("$bookKey\u0000") } }
}
