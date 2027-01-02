package com.linkvault.app.discovery

import com.linkvault.app.library.LibraryItemSummary
import com.linkvault.app.library.LibraryListPage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class DiscoveryRefreshTest {
    private val stored = (1..100).map { LibraryItemSummary("item-$it", url = "https://example.com/$it") }

    @Test
    fun returningToTheResultsReloadsEveryRowThatWasOpen() {
        assertReload(loaded = 0, requests = listOf(0 to 20), rows = 20)
        assertReload(loaded = 20, requests = listOf(0 to 20), rows = 20)
        assertReload(loaded = 40, requests = listOf(0 to 40), rows = 40)
        assertReload(loaded = 80, requests = listOf(0 to 50, 50 to 30), rows = 80)
        assertReload(loaded = 60, requests = listOf(0 to 50, 50 to 20), rows = 70)
    }

    @Test
    fun reloadStopsWhenTheServerHasNoMoreRows() {
        assertReload(loaded = 80, requests = listOf(0 to 50), rows = 30, available = 30)
    }

    private fun assertReload(
        loaded: Int,
        requests: List<Pair<Int, Int>>,
        rows: Int,
        available: Int = stored.size,
    ) = runBlocking {
        val made = mutableListOf<Pair<Int, Int>>()
        val page = reloadDiscoveryRows(loaded) { offset, limit ->
            made += offset to limit
            val end = minOf(offset + limit, available)
            LibraryListPage(items = stored.subList(offset, end), hasMore = end < available)
        }
        assertEquals(requests, made)
        assertEquals(stored.take(rows), page.items)
        assertEquals(rows < available, page.hasMore)
    }
}
