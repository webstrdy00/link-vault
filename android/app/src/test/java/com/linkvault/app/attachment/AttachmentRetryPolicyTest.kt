package com.linkvault.app.attachment

import com.linkvault.app.library.LibraryActiveAsset
import com.linkvault.app.library.LibraryExtractionMeta
import com.linkvault.app.library.LibraryItemDetail
import com.linkvault.app.library.parseLibraryDetailResponse
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachmentRetryPolicyTest {
    @Test
    fun ambiguousCompletionMustReplayEvenAfterReservationTimerExpires() {
        assertFalse(AttachmentPolicy.reservationExpiredBeforeUpload(
            AttachmentStage.COMPLETE, 1_000L, 1_000L + AttachmentPolicy.RESERVATION_LIFETIME_MILLIS * 2,
        ))
    }

    @Test
    fun uncompletedUploadRotatesOnlyAtItsReservationDeadline() {
        val deadline = 1_000L + AttachmentPolicy.RESERVATION_LIFETIME_MILLIS
        assertFalse(AttachmentPolicy.reservationExpiredBeforeUpload(AttachmentStage.UPLOAD, 1_000L, deadline - 1))
        assertTrue(AttachmentPolicy.reservationExpiredBeforeUpload(AttachmentStage.UPLOAD, 1_000L, deadline))
    }

    @Test
    fun missingOrFutureReceiptTimeDoesNotInventAnExpiry() {
        assertFalse(AttachmentPolicy.reservationExpiredBeforeUpload(AttachmentStage.UPLOAD, null, Long.MAX_VALUE))
        assertFalse(AttachmentPolicy.reservationExpiredBeforeUpload(AttachmentStage.UPLOAD, 10_000L, 1_000L))
        assertFalse(AttachmentPolicy.reservationExpiredBeforeUpload(AttachmentStage.RESERVE, 1_000L, Long.MAX_VALUE))
    }

    @Test
    fun metadataProcessingRecognizesOnlyCanonicalActiveStates() {
        listOf("queued", "running").forEach { state ->
            assertTrue(state, item(metadataState = state).isMetadataProcessing)
        }
        listOf("ready", "partial", "unsupported", "failed", "pending", "unknown", null).forEach { state ->
            assertFalse(state, item(metadataState = state).isMetadataProcessing)
        }
    }

    @Test
    fun pollingContinuesFromMetadataThroughReclassificationCompletion() {
        val snapshots = listOf(
            "queued" to "unclassified",
            "running" to "unclassified",
            "ready" to "pending",
            "ready" to "automatic",
        ).map { (metadata, classification) ->
            parseLibraryDetailResponse(buildJsonObject {
                put("id", "item-a")
                put("url", "https://example.com/item")
                put("metadata_state", metadata)
                put("classification_state", classification)
            })
        }

        snapshots.dropLast(1).forEach { snapshot ->
            assertTrue(snapshot.toString(), snapshot.hasPendingEnrichment)
        }
        assertFalse(snapshots.last().hasPendingEnrichment)
        assertFalse(snapshots[2].isMetadataProcessing)
    }

    @Test
    fun stalePollResponseIsSkippedBeforeEnrichmentCompletes() {
        val current = item(metadataState = "ready").copy(
            version = 2L,
            classificationState = "pending",
        )
        val stale = item(metadataState = "running").copy(version = 1L)
        val completed = current.copy(version = 3L, classificationState = "automatic")

        assertEquals(
            AttachmentPollDecision.SKIP_STALE,
            attachmentPollDecision(true, true, current.id, stale, current),
        )
        assertTrue(current.hasPendingEnrichment)
        assertEquals(
            AttachmentPollDecision.APPLY,
            attachmentPollDecision(true, true, current.id, completed, current),
        )
        assertFalse(completed.hasPendingEnrichment)
    }

    @Test
    fun pollResponseIsRecheckedAfterCurrentVersionAdvancesDuringCacheWrite() {
        val current = item(metadataState = "queued").copy(version = 1L)
        val response = current.copy(version = 2L, metadataState = "running")
        assertEquals(
            AttachmentPollDecision.APPLY,
            attachmentPollDecision(true, true, current.id, response, current),
        )

        val advanced = current.copy(version = 3L, metadataState = "running")
        assertEquals(
            AttachmentPollDecision.SKIP_STALE,
            attachmentPollDecision(true, true, current.id, response, advanced),
        )
        assertEquals(
            AttachmentPollDecision.APPLY,
            attachmentPollDecision(true, true, current.id, advanced, advanced),
        )
    }

    @Test
    fun wrongItemPollResponseStopsEvenWhenItsVersionIsStale() {
        val current = item(metadataState = "running").copy(version = 2L)
        listOf(1L, 2L, 3L).forEach { version ->
            val wrongItem = current.copy(id = "item-b", version = version)
            assertEquals(
                AttachmentPollDecision.STOP,
                attachmentPollDecision(true, true, current.id, wrongItem, current),
            )
        }
    }

    @Test
    fun invalidIdentityOrHiddenScreenStopsPollingEvenWhenResponseIsStale() {
        val current = item(metadataState = "running").copy(version = 2L)
        listOf(1L, 2L, 3L).forEach { version ->
            val response = current.copy(version = version)
            assertEquals(
                AttachmentPollDecision.STOP,
                attachmentPollDecision(true, false, current.id, response, current),
            )
            assertEquals(
                AttachmentPollDecision.STOP,
                attachmentPollDecision(false, true, current.id, response, current),
            )
        }
    }

    @Test
    fun pollResponseWithoutVersionCannotReplaceKnownVersion() {
        val current = item(metadataState = "running").copy(version = 2L)
        val unversioned = current.copy(version = null)
        assertEquals(
            AttachmentPollDecision.SKIP_STALE,
            attachmentPollDecision(true, true, current.id, unversioned, current),
        )
        assertEquals(
            AttachmentPollDecision.APPLY,
            attachmentPollDecision(true, true, current.id, current, unversioned),
        )
    }

    @Test
    fun terminalMetadataPollsOnlyForPendingClassification() {
        listOf("ready", "partial", "unsupported", "failed").forEach { metadata ->
            val terminalItem = item(metadataState = metadata)
            assertTrue(terminalItem.copy(classificationState = "pending").hasPendingEnrichment)
            listOf("automatic", "manual", "unclassified", null).forEach { classification ->
                val settled = terminalItem.copy(classificationState = classification)
                assertFalse(settled.toString(), settled.hasPendingEnrichment)
            }
        }
        assertFalse(item(metadataState = "pending").hasPendingEnrichment)
    }

    @Test
    fun metadataProgressAndFailureMessagesReflectServerStates() {
        assertEquals(
            "링크 정보를 가져오려고 기다리고 있어요.",
            metadataStatusMessage(item(metadataState = "queued")),
        )
        assertEquals(
            "링크 정보를 가져오고 있어요.",
            metadataStatusMessage(item(metadataState = "running")),
        )
        assertEquals(
            "링크 정보를 가져오지 못했어요.",
            metadataStatusMessage(item(metadataState = "failed")),
        )
        assertEquals(
            "이 링크의 정보를 가져올 수 없어요. 나중에 다시 시도할 수 있어요.",
            metadataStatusMessage(item(metadataState = "unsupported")),
        )
    }

    @Test
    fun legacyUnsupportedMetadataOffersExplicitRetryWithKnownVersion() {
        listOf(null, "INVALID_CONTENT", "NETWORK_ERROR").forEach { errorCode ->
            val state = retryState("unsupported", errorCode)
            assertTrue(state.supportsMetadataRetry)
            assertTrue(state.canRetryMetadata)
            assertFalse(state.item.hasPendingEnrichment)

            val withoutVersion = state.copy(item = state.item.copy(version = null))
            assertFalse(withoutVersion.supportsMetadataRetry)
            assertFalse(withoutVersion.canRetryMetadata)
        }
    }

    @Test
    fun metadataRetryRemainsDisabledWhileSessionOrQueueIsBlocked() {
        val state = retryState("unsupported", null)
        listOf(
            state.copy(sessionValid = false),
            state.copy(actionRunning = true),
            state.copy(attachmentQueueLoaded = false),
            state.copy(outboxLoaded = false),
            state.copy(localStage = AttachmentLocalStage.PREPARING),
        ).forEach { blocked ->
            assertTrue(blocked.supportsMetadataRetry)
            assertFalse(blocked.canRetryMetadata)
        }
    }

    @Test
    fun processingAndCompletedMetadataDoNotOfferRetryDespiteOldErrors() {
        listOf("queued", "running", "ready", "pending", "unknown", null).forEach { metadata ->
            val state = retryState(metadata, "NETWORK_ERROR")
            assertFalse(metadata, state.supportsMetadataRetry)
            assertFalse(metadata, state.canRetryMetadata)
        }
    }

    @Test
    fun partialAndFailedMetadataKeepExistingTransientErrorRetryRules() {
        listOf("partial", "failed").forEach { metadata ->
            listOf("METADATA_TIMEOUT", "NETWORK_ERROR", "RATE_LIMITED", "INTERNAL_ERROR").forEach { errorCode ->
                val state = retryState(metadata, errorCode)
                assertTrue("$metadata: $errorCode", state.supportsMetadataRetry)
                assertTrue("$metadata: $errorCode", state.canRetryMetadata)
                assertFalse(state.copy(item = state.item.copy(version = null)).supportsMetadataRetry)
            }
            listOf(
                "ACCESS_DENIED",
                "INVALID_CONTENT",
                "RESPONSE_TOO_LARGE",
                "METADATA_BUDGET_EXHAUSTED",
                "INVALID_RESULT",
                "RETRY_AFTER_EXCEEDED",
                "unknown",
                null,
            ).forEach { errorCode ->
                val state = retryState(metadata, errorCode)
                assertFalse("$metadata: $errorCode", state.supportsMetadataRetry)
                assertFalse("$metadata: $errorCode", state.canRetryMetadata)
            }
        }
    }

    @Test
    fun disallowedMetadataRetryExplainsUnsupportedAddress() {
        assertEquals(
            "이 주소는 링크 정보를 가져올 수 없어요.",
            commandFailureMessage("METADATA_UNSUPPORTED"),
        )
    }

    @Test
    fun attachUsesTheLatestVersionUnlessTheImageItselfChanged() {
        val selectedOn = item("queued").copy(version = 1L)
        val enriched = selectedOn.copy(version = 3L, metadataState = "ready")
        val replaced = enriched.copy(
            activeAsset = LibraryActiveAsset(
                id = "asset-b",
                objectPath = "owner/item/asset-b",
                mimeType = "image/png",
                byteSize = 1L,
                width = 1,
                height = 1,
            ),
        )

        assertEquals(3L, attachmentExpectedVersion(selectedOn, enriched))
        assertEquals(1L, attachmentExpectedVersion(selectedOn, replaced))
    }

    @Test
    fun stoppedPreparationIsNotReportedAsStillAttaching() {
        val state = retryState("ready", null)
        listOf(AttachmentLocalStage.IDLE, AttachmentLocalStage.FAILED).forEach { stage ->
            assertFalse("$stage", state.copy(localStage = stage).isAttachingImage)
        }
        listOf(
            AttachmentLocalStage.PREPARING,
            AttachmentLocalStage.OCR_RUNNING,
            AttachmentLocalStage.QUEUED,
        ).forEach { stage ->
            assertTrue("$stage", state.copy(localStage = stage).isAttachingImage)
        }
    }

    private fun retryState(metadataState: String?, errorCode: String?): AttachmentUiState =
        AttachmentUiState(
            item = item(metadataState).copy(
                version = 1L,
                extractionMeta = LibraryExtractionMeta(errorCode = errorCode),
            ),
            attachmentQueueLoaded = true,
            outboxLoaded = true,
        )

    private fun item(metadataState: String?): LibraryItemDetail = LibraryItemDetail(
        id = "item-a",
        url = "https://example.com/item",
        metadataState = metadataState,
    )

    @Test
    fun previewSampleSizeAllowsForSidesRoundedUpByTheDecoder() {
        assertEquals(1, previewSampleSize(1_600, 1_200))
        assertEquals(2, previewSampleSize(3_264, 2_448))
        // Rounded down this fits at 2, but the decoder returns 1634 x 1225.
        assertEquals(4, previewSampleSize(3_267, 2_449))
    }
}
