package com.linkvault.app.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UploadSchedulingTest {
    private lateinit var context: Context
    private lateinit var manager: WorkManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        manager = WorkManager.getInstance(context)
    }

    @After
    fun tearDown() {
        manager.cancelAllWork().result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        WorkManagerTestInitHelper.closeWorkDatabase()
    }

    @Test
    fun waitingRetryDoesNotBlockANewUpload() {
        enqueue(delayMillis = HOUR_MILLIS)
        enqueue()

        assertEquals(listOf(WorkInfo.State.ENQUEUED), states(UploadWorker.wakeWorkName(OWNER)))
        assertEquals(listOf(WorkInfo.State.ENQUEUED), states(UploadWorker.uniqueWorkName(OWNER)))
    }

    @Test
    fun cancelRemovesTheWaitingRetryAndTheReadyUpload() {
        enqueue(delayMillis = HOUR_MILLIS)
        enqueue()

        UploadWorker.cancel(context, OWNER)

        assertEquals(listOf(WorkInfo.State.CANCELLED), states(UploadWorker.wakeWorkName(OWNER)))
        assertEquals(listOf(WorkInfo.State.CANCELLED), states(UploadWorker.uniqueWorkName(OWNER)))
    }

    private fun enqueue(delayMillis: Long = 0L) {
        UploadWorker.enqueue(context, OWNER, delayMillis).result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private fun states(name: String): List<WorkInfo.State> =
        manager.getWorkInfosForUniqueWork(name).get(TIMEOUT_SECONDS, TimeUnit.SECONDS).map { it.state }

    private companion object {
        const val OWNER = "00000000-0000-0000-0000-00000000000a"
        const val HOUR_MILLIS = 60L * 60L * 1_000L
        const val TIMEOUT_SECONDS = 10L
    }
}
