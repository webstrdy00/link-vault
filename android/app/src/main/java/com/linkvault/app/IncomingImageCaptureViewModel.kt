package com.linkvault.app

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.linkvault.app.attachment.IncomingImageCaptureException
import com.linkvault.app.attachment.IncomingImageCaptureFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Copies a shared image outside the activity, so a recreation neither stops nor hides the result. */
internal class IncomingImageCaptureViewModel(application: Application) : AndroidViewModel(application) {
    private val store = (application as LinkVaultApplication).incomingImageStore
    private var job: Job? = null

    var error by mutableStateOf<String?>(null)
        private set

    fun capture(uri: Uri) {
        reset()
        val expectedGeneration = store.generation()
        job = viewModelScope.launch {
            val message = try {
                store.capture(uri, expectedGeneration)
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IncomingImageCaptureException) {
                failure.reason.userMessage()
            } catch (_: Exception) {
                IncomingImageCaptureFailure.STORAGE_UNAVAILABLE.userMessage()
            }
            ensureActive()
            error = message
        }
    }

    fun reset() {
        job?.cancel()
        job = null
        error = null
    }

    fun clearError() {
        error = null
    }

    private fun IncomingImageCaptureFailure.userMessage(): String? = when (this) {
        IncomingImageCaptureFailure.INVALID_URI ->
            "공유한 이미지를 불러올 수 없어요. 원래 앱에서 다시 공유해 주세요."
        IncomingImageCaptureFailure.UNSUPPORTED_MIME_TYPE ->
            "PNG, JPEG 또는 WebP 이미지만 가져올 수 있어요."
        IncomingImageCaptureFailure.SOURCE_UNAVAILABLE ->
            "공유 이미지를 읽을 수 없어요. 원본 앱에서 다시 공유해 주세요."
        IncomingImageCaptureFailure.SOURCE_TOO_LARGE ->
            "공유 이미지는 10MB 이하만 가져올 수 있어요."
        IncomingImageCaptureFailure.STORAGE_UNAVAILABLE ->
            "공유 이미지를 앱의 임시 보관소에 저장하지 못했어요."
        IncomingImageCaptureFailure.STALE_CAPTURE -> null
    }
}
