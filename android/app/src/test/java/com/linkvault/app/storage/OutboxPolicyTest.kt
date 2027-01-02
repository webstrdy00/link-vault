package com.linkvault.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboxPolicyTest {
    @Test
    fun onlyFailuresSharedByEveryRequestStopTheBatch() {
        listOf(null, "RATE_LIMITED", "SESSION_REFRESH_UNAVAILABLE", "SESSION_ROTATED").forEach { code ->
            assertTrue("$code", OutboxPolicy.stopsBatch(code))
        }
        listOf("DEPENDENCY_UNAVAILABLE", "INTERNAL_ERROR", "INVALID_RESPONSE").forEach { code ->
            assertFalse(code, OutboxPolicy.stopsBatch(code))
        }
    }

    @Test
    fun aChangeThatKeepsConflictingIsSentAtOnceOnlyAFewTimes() {
        assertEquals(1_000L, OutboxPolicy.conflictRetryAt(now = 1_000L, attemptCount = 1))
        assertEquals(1_000L, OutboxPolicy.conflictRetryAt(now = 1_000L, attemptCount = 5))
        assertEquals(31_000L, OutboxPolicy.conflictRetryAt(now = 1_000L, attemptCount = 6))
        assertEquals(61_000L, OutboxPolicy.conflictRetryAt(now = 1_000L, attemptCount = 7))
    }
}
