package com.linkvault.app.library

import com.linkvault.app.storage.OutboxEntry
import com.linkvault.app.storage.OutboxState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateSaveTest {
    private val entry = OutboxEntry(
        requestId = "request-1",
        ownerId = "owner",
        method = "POST",
        path = "/items",
        payloadJson = """{"url":"https://example.com/a","title":"새 제목","note":"새 메모"}""",
        state = OutboxState.SAVED,
        attemptCount = 1,
        createdAt = 1000,
        expiresAt = 2000,
        nextAttemptAt = 1000,
        resultJson = result(duplicate = true),
    )

    @Test
    fun textTypedForAnAlreadySavedLinkIsKept() {
        val kept = entry.duplicateSaveOrNull()
        assertEquals("request-1", kept?.requestId)
        assertEquals("item-a", kept?.item?.id)
        assertEquals("새 제목", kept?.newTitle)
        assertEquals("새 메모", kept?.newNote)
    }

    @Test
    fun onlyTextTheExistingLinkLacksIsKept() {
        val sameTitle = entry.copy(
            payloadJson = """{"url":"https://example.com/a","title":"기존 제목","note":"새 메모"}""",
        ).duplicateSaveOrNull()
        assertNull(sameTitle?.newTitle)
        assertEquals("새 메모", sameTitle?.newNote)

        listOf(
            """{"url":"https://example.com/a"}""",
            """{"url":"https://example.com/a","shared_text":"https://example.com/a"}""",
            """{"url":"https://example.com/a","shared_text":"기존  공유 글\nhttps://example.com/a"}""",
            """{"url":"https://example.com/a","title":"기존 제목","note":"기존 메모"}""",
            """{"url":"https://example.com/a","note":"  "}""",
        ).forEach { payload -> assertNull(payload, entry.copy(payloadJson = payload).duplicateSaveOrNull()) }
    }

    @Test
    fun sharedTextTheExistingLinkLacksIsKept() {
        val kept = entry.copy(
            payloadJson = """{"url":"https://example.com/a","shared_text":"새로 공유한 글 https://example.com/a"}""",
        ).duplicateSaveOrNull()
        assertEquals("새로 공유한 글 https://example.com/a", kept?.newSharedText)
        assertEquals(
            LibraryEditForm(title = "기존 제목", note = "기존 메모\n\n새로 공유한 글 https://example.com/a"),
            kept?.editForm(detail(title = "기존 제목", note = "기존 메모")),
        )
    }

    @Test
    fun aPendingRequestIsReusedOnlyForTheSameText() {
        val form = LibrarySaveForm("https://example.com/a", "공유 글", title = "제목")
        val pending = entry.copy(
            state = OutboxState.PENDING,
            resultJson = null,
            payloadJson = """{"url":"https://example.com/a","title":"제목","shared_text":"공유 글"}""",
        )
        assertTrue(pending.isSaveOf(form))
        assertFalse(pending.isSaveOf(form.copy(sharedText = "다른 글")))
        assertFalse(pending.isSaveOf(form.copy(title = "다른 제목")))
        assertFalse(pending.isSaveOf(form.copy(note = "새 메모")))
        assertFalse(pending.isSaveOf(form.copy(initialUrl = "https://example.com/b")))
        assertFalse(pending.isSaveOf(form.copy(initialUrl = null)))
        assertFalse(pending.copy(method = "PATCH", path = "/items/a").isSaveOf(form))
    }

    @Test
    fun otherRequestsAreNotDuplicates() {
        listOf(
            entry.copy(resultJson = result(duplicate = false)),
            entry.copy(state = OutboxState.PENDING, resultJson = null),
            entry.copy(method = "PATCH", path = "/items/item-a"),
            entry.copy(resultJson = "invalid"),
            entry.copy(payloadJson = "invalid"),
        ).forEach { other -> assertNull(other.toString(), other.duplicateSaveOrNull()) }
    }

    @Test
    fun movingTextKeepsTheExistingNote() {
        val kept = requireNotNull(entry.duplicateSaveOrNull())
        assertEquals(
            LibraryEditForm(title = "새 제목", note = "기존 메모\n\n새 메모"),
            kept.editForm(detail(title = "기존 제목", note = "기존 메모")),
        )
        assertEquals(
            LibraryEditForm(title = "새 제목", note = "새 메모"),
            kept.editForm(detail(title = null, note = null)),
        )
        assertEquals(
            LibraryEditForm(title = "기존 제목", note = "기존 메모, 새 메모"),
            kept.copy(newTitle = null).editForm(detail(title = "기존 제목", note = "기존 메모, 새 메모")),
        )
    }

    @Test
    fun savedLinkMovesToTheTopOnlyWhenItIsNew() {
        val first = LibraryItemSummary("first", url = "https://example.com/1")
        val second = LibraryItemSummary("second", url = "https://example.com/2")
        val updated = second.copy(displayTitle = "최신 제목")
        val added = LibraryItemSummary("added", url = "https://example.com/3")
        val rows = listOf(first, second)
        assertEquals(listOf(added, first, second), rows.withSaved(LibrarySaveResult(false, added)))
        assertEquals(listOf(first, updated), rows.withSaved(LibrarySaveResult(true, updated)))
        assertEquals(rows, rows.withSaved(LibrarySaveResult(true, added)))
    }

    private fun detail(title: String?, note: String?) =
        LibraryItemDetail("item-a", url = "https://example.com/a", userTitle = title, note = note)

    private fun result(duplicate: Boolean) =
        """{"duplicate":$duplicate,"item":{"id":"item-a","url":"https://example.com/a",""" +
            """"display_title":"기존 제목","user_title":"기존 제목","note":"기존 메모","shared_text":"기존 공유 글"}}"""
}
