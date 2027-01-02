package com.linkvault.app.library

import com.linkvault.app.attachment.AttachmentOcrState
import com.linkvault.app.attachment.AttachmentStage
import com.linkvault.app.attachment.PendingAttachment
import com.linkvault.app.storage.OutboxEntry
import com.linkvault.app.storage.OutboxState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueTargetTest {
    private val entry = OutboxEntry(
        requestId = "aa012345-1234-4321-9123-123456789012",
        ownerId = "owner",
        method = "POST",
        path = "/items",
        payloadJson = """{"url":"https://example.com/one?code=private#hash","title":"첫 링크"}""",
        state = OutboxState.PENDING,
        attemptCount = 0,
        createdAt = 1000,
        expiresAt = 2000,
        nextAttemptAt = 1000,
    )

    @Test
    fun newLinkUsesItsOwnTitleAndRedactedAddress() {
        val target = entry.queueTarget(emptyList(), null)
        assertEquals("첫 링크", target.title)
        assertEquals("example.com/one", target.address)
        val other = entry.copy(payloadJson = """{"url":"https://user:pass@example.com/two?q=1"}""")
            .queueTarget(emptyList(), null)
        assertEquals("example.com/two", other.title)
        assertNull(other.address)
    }

    @Test
    fun editAndDeleteOnlyUseMatchingItems() {
        val item = LibraryItemSummary(id = "a", url = "https://example.com/a", displayTitle = "기존 제목")
        val unrelated = LibraryItemDetail(id = "b", url = "https://example.com/b", displayTitle = "다른 제목")
        val edit = entry.copy(method = "PATCH", path = "/items/a", payloadJson = """{"title":"수정 제목"}""")
        val deletion = edit.copy(method = "DELETE", payloadJson = "{}")
        assertEquals("수정 제목", edit.queueTarget(listOf(item), unrelated).title)
        assertEquals("기존 제목", deletion.queueTarget(listOf(item), unrelated).title)
        assertEquals("example.com/a", deletion.queueTarget(listOf(item), unrelated).address)
        assertEquals("링크 요청 · aa012345", deletion.queueTarget(emptyList(), unrelated).title)
    }

    @Test
    fun imageIsNamedAfterTheLinkItBelongsTo() {
        val image = PendingAttachment(
            operationId = "bb012345-1234-4321-9123-123456789012",
            ownerId = "owner",
            itemId = "a",
            baseExpectedVersion = 1L,
            sessionGeneration = 1L,
            localFileName = "image.asset",
            mimeType = "image/png",
            ocrState = AttachmentOcrState.FAILED,
            ocrText = null,
            ocrTruncated = false,
            createdAt = 1000,
            expiresAt = 2000,
            stage = AttachmentStage.FAILED,
            reserveRequestId = "cc012345-1234-4321-9123-123456789012",
            reserveBodyJson = "{}",
            completeBodyJson = "{}",
            nextRetryAt = 1000,
        )
        val item = LibraryItemSummary(id = "a", url = "https://example.com/a?q=1", displayTitle = "기존 제목")
        val target = image.queueTarget(listOf(item), null)
        assertEquals("이미지 첨부", target.action)
        assertEquals("기존 제목", target.title)
        assertEquals("example.com/a", target.address)
        assertEquals("링크 요청 · bb012345", image.queueTarget(emptyList(), null).title)
    }

    @Test
    fun invalidDataDoesNotLeakRawPayload() {
        val target = entry.copy(payloadJson = "invalid").queueTarget(emptyList(), null)
        assertEquals("링크 요청 · aa012345", target.title)
        assertNull(target.address)
    }
}
