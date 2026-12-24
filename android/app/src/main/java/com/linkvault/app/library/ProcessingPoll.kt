package com.linkvault.app.library

/**
 * Schedule for re-reading an open detail while the server is still processing it.
 *
 * Metadata retries run one and five minutes after a failed fetch, and classification
 * follows the completed metadata. A short fixed window let the screen keep showing
 * an in-progress state after the server had already finished, so polling continues
 * for ten minutes and slows down as the wait grows.
 */
internal object ProcessingPoll {
    const val DURATION_MILLIS = 600_000L

    fun delayMillis(elapsedMillis: Long): Long = when {
        elapsedMillis < 60_000L -> 5_000L
        elapsedMillis < 180_000L -> 15_000L
        else -> 30_000L
    }
}
