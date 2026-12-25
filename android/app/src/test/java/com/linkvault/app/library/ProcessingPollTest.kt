package com.linkvault.app.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessingPollTest {
    @Test
    fun delaySlowsDownAtEachBoundary() {
        assertEquals(5_000L, ProcessingPoll.delayMillis(0L))
        assertEquals(5_000L, ProcessingPoll.delayMillis(59_999L))
        assertEquals(15_000L, ProcessingPoll.delayMillis(60_000L))
        assertEquals(15_000L, ProcessingPoll.delayMillis(179_999L))
        assertEquals(30_000L, ProcessingPoll.delayMillis(180_000L))
        assertEquals(30_000L, ProcessingPoll.delayMillis(ProcessingPoll.DURATION_MILLIS))
    }

    @Test
    fun windowOutlastsTheSecondMetadataRetry() {
        // Server retries a failed fetch after 60 s and again 300 s later.
        assertTrue(ProcessingPoll.DURATION_MILLIS > (60_000L + 300_000L))
    }

    @Test
    fun scheduleStaysBoundedOverTheWholeWindow() {
        var elapsed = 0L
        var requests = 0
        while (elapsed < ProcessingPoll.DURATION_MILLIS) {
            elapsed += ProcessingPoll.delayMillis(elapsed)
            requests++
        }
        assertEquals(34, requests)
    }
}
