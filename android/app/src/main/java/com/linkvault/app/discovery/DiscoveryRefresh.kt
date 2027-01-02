package com.linkvault.app.discovery

import com.linkvault.app.library.LibraryItemSummary
import com.linkvault.app.library.LibraryListPage

/** Largest page that the server accepts. */
private const val MAX_PAGE_SIZE = 50

/** Reads again every row that was open, so a refresh never shortens the list on screen. */
internal suspend fun reloadDiscoveryRows(
    loadedRows: Int,
    fetch: suspend (offset: Int, limit: Int) -> LibraryListPage,
): LibraryListPage {
    val items = mutableListOf<LibraryItemSummary>()
    var hasMore: Boolean
    do {
        val limit = (loadedRows - items.size).coerceIn(DISCOVERY_PAGE_SIZE, MAX_PAGE_SIZE)
        val page = fetch(items.size, limit)
        items += page.items
        hasMore = page.hasMore
    } while (hasMore && items.size < loadedRows)
    return LibraryListPage(items = items, hasMore = hasMore)
}
