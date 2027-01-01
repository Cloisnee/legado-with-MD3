package io.legado.app.domain.model.readaloud.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveFilterTest {
    private val people = (1..34).map { "c$it" }
    private val types = people.associateWith { id ->
        when (id) {
            "c1", "c2", "c9", "c32" -> "核心"
            "c31", "c34" -> "特殊"
            else -> "路人"
        }
    }
    private val chapters = buildMap {
        put(0, listOf("c1", "c2"))
        for (chapter in 1..8) put(chapter, (3..20).map { "c$it" } + listOf("c${chapter + 20}"))
        put(9, listOf("c9", "c10", "c11", "c12"))
    }
    private val roster = ArchiveRoster(ArchiveScope("book", "source"), people, types, chapters)

    @Test fun combinedChaptersDeduplicateInCardOrderAndMissingNeverBroadens() {
        val state = ArchiveFilterState(setOf(9, 1, 0), setOf("核心"))
        assertEquals(listOf("c1", "c2", "c9"), ArchiveFilter.apply(roster, state))
        val partial = state.copy(chapters = setOf(9, 999))
        assertTrue(ArchiveFilter.chapterLost(roster, partial))
        assertEquals(listOf("c9"), ArchiveFilter.apply(roster, partial))
        assertTrue(ArchiveFilter.apply(roster, partial.copy(chapters = setOf(999))).isEmpty())
    }

    @Test fun allChaptersKeepsEveryVisibleCardInNumberOrder() {
        assertEquals(34, ArchiveFilter.apply(roster, ArchiveFilterState()).size)
        assertEquals(people, ArchiveFilter.apply(roster, ArchiveFilterState()))
    }

    @Test fun firstChapterCoreKeepsOnlyTwoAndQueryAppliesOnArchivedText() {
        val state = ArchiveFilterState(setOf(0), types = setOf("核心"))
        assertEquals(listOf("c1", "c2"), ArchiveFilter.apply(roster, state))
        assertEquals(listOf("c1"), ArchiveFilter.apply(roster, state) { it == "c1" })
    }

    @Test fun emptyTypesMeansEveryTypeAndSingleTypeFilters() {
        val all = ArchiveFilter.apply(roster, ArchiveFilterState(setOf(9)))
        assertEquals(listOf("c9", "c10", "c11", "c12"), all)
        assertEquals(listOf("c9"), ArchiveFilter.apply(roster, ArchiveFilterState(setOf(9), types = setOf("核心"))))
        assertTrue(ArchiveFilter.apply(roster, ArchiveFilterState(types = setOf("特殊")))
            .all { types[it] == "特殊" })
    }

    @Test fun removedChapterDoesNotFallBackToWholeBook() {
        val gone = ArchiveFilterState(setOf(15), types = emptySet())
        assertFalse(15 in roster.chapterIds)
        assertTrue(ArchiveFilter.chapterLost(roster, gone))
        assertTrue(ArchiveFilter.apply(roster, gone).isEmpty())
        assertFalse(ArchiveFilter.chapterLost(roster, ArchiveFilterState(chapters = emptySet())))
    }

    @Test fun everyChapterTypeCombinationStaysInsideTheRoster() {
        var combos = 0
        val chapterScan: List<Int?> = ArrayList<Int?>().apply { add(null); addAll(roster.chapters) }
        val typeSets = roster.types.fold(listOf<Set<String>>(emptySet())) { acc, type -> acc + acc.map { it + type } }
        assertEquals(88, chapterScan.size * typeSets.size)
        for (chapter in chapterScan) for (type in typeSets) {
            val result = ArchiveFilter.apply(roster, ArchiveFilterState(listOfNotNull(chapter).toSet(), type))
            combos++
            assertTrue(result.all { it in people })
            assertTrue(result.all { type.isEmpty() || types[it] in type })
            assertEquals(result.size, result.distinct().size)
            assertEquals(result, ArchiveFilter.apply(roster, ArchiveFilterState(listOfNotNull(chapter).toSet(), type)))
        }
        assertTrue(combos >= 88)
    }

    @Test fun storeKeepsCommittedStatePerBookAndSource() {
        val store = ArchiveFilterStore()
        val a = ArchiveScope("book-a", "source-1")
        val b = ArchiveScope("book-a", "source-2")
        assertEquals(ArchiveFilterState(), store.get(a))
        store.put(a, ArchiveFilterState(setOf(0), types = setOf("核心")))
        assertEquals(ArchiveFilterState(setOf(0), types = setOf("核心")), store.get(a))
        assertEquals(ArchiveFilterState(), store.get(b))
        store.put(a, ArchiveFilterState())
        assertEquals(ArchiveFilterState(), store.get(a))
        store.put(b, ArchiveFilterState(types = setOf("特殊")))
        store.releaseBook("book-a")
        assertEquals(ArchiveFilterState(), store.get(b))
    }

    @Test fun suppliedRosterMatchesAll88IntersectionsAndArchiveSearch() {
        val rows = requireNotNull(javaClass.getResourceAsStream("/task25/roster.tsv")).bufferedReader().useLines { lines ->
            lines.map { it.split('\t') }.toList()
        }
        assertEquals(34,rows.size)
        val byChapter = (0..9).associateWith { ch -> rows.filter { (ch+1).toString() in it[3].split(',') }.map { it[0] } }
        val actual = ArchiveRoster(ArchiveScope("b","s"),rows.map { it[0] },rows.associate { it[0] to it[2] },byChapter)
        val types = listOf("核心","路人","特殊")
        var total = 0
        for (chapter in listOf<Int?>(null)+(0..9)) for (mask in 0..7) {
            val selected = types.filterIndexed { n,_ -> mask and (1 shl n) != 0 }.toSet()
            val expected = rows.filter { row -> (chapter == null || row[3].split(',').map { it.toInt()-1 }.contains(chapter)) &&
                (mask == 0 || row[2] in selected) }.map { it.first() }
            assertEquals(expected,ArchiveFilter.apply(actual,ArchiveFilterState(listOfNotNull(chapter).toSet(),selected)))
            total++
        }
        assertEquals(88,total)
        val selected = ArchiveFilterState(setOf(0),setOf("核心"))
        val names = rows.associate { it[0] to it[1] }
        assertEquals(setOf("赵宴月","赵董事长"), ArchiveFilter.apply(actual,selected).map(names::getValue).toSet())
        assertEquals(1, ArchiveFilter.count(actual,selected) { "董事" in names.getValue(it) })
        assertTrue(ArchiveFilter.apply(actual,ArchiveFilterState(setOf(8))).any { "校长" in names.getValue(it) })
    }
}
