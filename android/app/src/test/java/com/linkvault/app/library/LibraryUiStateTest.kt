package com.linkvault.app.library

import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryUiStateTest {
    private val first = LibraryItemSummary("first", version = 2, url = "https://example.test/1", displayTitle = "이전")
    private val second = LibraryItemSummary("second", version = 5, url = "https://example.test/2")
    private val base = LibraryUiState(
        availability = LibraryAvailability.Ready,
        form = LibrarySaveForm(initialUrl = null, sharedText = ""),
        items = listOf(first, second),
        nextOffset = 20,
    )
    private val detail = LibraryDetailState.Loaded(LibraryItemDetail("first", url = "https://example.test/1"))

    @Test
    fun deletedRowsMoveTheNextPageBack() {
        val remaining = base.withoutListItems(setOf("first", "missing"))
        assertEquals(listOf(second), remaining.items)
        assertEquals(19, remaining.nextOffset)
        assertEquals(0, base.copy(nextOffset = 0).withoutListItems(setOf("first")).nextOffset)
    }

    @Test
    fun savedDetailUpdatesItsCardButNotANewerOne() {
        val updated = base.items.withDetail(
            LibraryItemDetail("first", version = 3, url = first.url, displayTitle = "새 제목", noteExcerpt = "메모"),
        )
        assertEquals("새 제목", updated[0].displayTitle)
        assertEquals("메모", updated[0].noteExcerpt)
        assertEquals(second, updated[1])

        val stale = LibraryItemDetail("second", version = 4, url = second.url, displayTitle = "옛 제목")
        assertEquals(base.items, base.items.withDetail(stale))
    }

    @Test
    fun backLeavesTheDetailOnceTheEditIsQueued() {
        assertEquals(LibraryBackAction.CANCEL_EDIT, editing(LibraryEditStatus.Idle).backAction())
        assertEquals(
            LibraryBackAction.CONFIRM_DISCARD_EDIT,
            editing(LibraryEditStatus.Idle, title = "변경").backAction(),
        )
        assertEquals(LibraryBackAction.WAIT, editing(LibraryEditStatus.Queuing).backAction())
        assertEquals(LibraryBackAction.CANCEL_EDIT, editing(LibraryEditStatus.Saved("저장")).backAction())
        listOf(
            LibraryEditStatus.Queued("request"),
            LibraryEditStatus.Failed("request", "실패"),
            LibraryEditStatus.Blocked("request", LibraryEditBlockReason.EXPIRED),
            LibraryEditStatus.LoadingLatest("request", LibraryEditBlockReason.EXPIRED),
        ).forEach { status ->
            assertEquals("$status", LibraryBackAction.CLOSE_DETAIL, editing(status, title = "변경").backAction())
        }
    }

    @Test
    fun backLeavesTheDetailOnceTheDeletionIsQueued() {
        assertEquals(LibraryBackAction.CANCEL_DELETE, deleting(LibraryDeleteStatus.Confirming).backAction())
        assertEquals(
            LibraryBackAction.CANCEL_DELETE,
            deleting(LibraryDeleteStatus.ReadyToConfirm("request", LibraryDeleteBlockReason.EXPIRED)).backAction(),
        )
        assertEquals(LibraryBackAction.WAIT, deleting(LibraryDeleteStatus.Queuing).backAction())
        assertEquals(LibraryBackAction.CLOSE_DETAIL, deleting(LibraryDeleteStatus.Queued("request")).backAction())
        assertEquals(
            LibraryBackAction.CLOSE_DETAIL,
            deleting(LibraryDeleteStatus.Blocked("request", LibraryDeleteBlockReason.EXPIRED)).backAction(),
        )
    }

    @Test
    fun backWithoutAPendingActionClosesTheDetailThenTheScreen() {
        assertEquals(LibraryBackAction.CLOSE_DETAIL, base.copy(detail = detail).backAction())
        assertEquals(LibraryBackAction.LEAVE, base.backAction())
    }

    private fun editing(status: LibraryEditStatus, title: String = "") = base.copy(
        detail = detail,
        edit = LibraryEditUiState(
            itemId = "first",
            expectedVersion = 1,
            originalTitle = null,
            originalNote = null,
            form = LibraryEditForm(title = title, note = ""),
            status = status,
        ),
    )

    private fun deleting(status: LibraryDeleteStatus) = base.copy(
        detail = detail,
        delete = LibraryDeleteUiState(itemId = "first", expectedVersion = 1, status = status),
    )
}
