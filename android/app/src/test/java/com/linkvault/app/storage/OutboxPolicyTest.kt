package com.linkvault.app.storage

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
}
