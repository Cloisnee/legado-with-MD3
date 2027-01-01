package io.legado.app.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProviderQueueTest {
    private val vendors = listOf("甲", "乙", "丙").map { AiProvider(it, it, "", "fixture") }

    @Test fun orderedDedupWithPartialFailure() = runBlocking {
        val visits = mutableListOf<String>()
        val progress = mutableListOf<Pair<Int, Int>>()
        val result = refreshCatalogsInOrder(vendors + vendors, { n, total -> progress += n to total }) {
            visits += it.name
            if (it.id == "乙") error("fixture 无效")
            2
        }
        assertEquals(listOf("甲", "乙", "丙"), visits)
        assertEquals(listOf(1 to 3, 2 to 3, 3 to 3), progress)
        assertEquals(CatalogResult(4, listOf("乙：*** 无效")), result)
    }

    @Test fun cancellationStopsBeforeNextProvider() = runBlocking {
        val visits = mutableListOf<String>()
        val error = runCatching { refreshCatalogsInOrder(vendors, { _, _ -> }) {
            visits += it.name
            throw CancellationException()
        } }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(listOf("甲"), visits)
    }
}
