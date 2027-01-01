package com.linkvault.app.attachment

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.CancellationException

/** Only display the private copy. Never keep an old thumbnail while the next one loads. */
@Composable
internal fun SharedImagePreview(uri: Uri) = key(uri) {
    val result by produceState<Result<Bitmap>?>(null) {
        value = try {
            check(uri.scheme == "file")
            Result.success(ImagePreparation.sharedThumbnail(File(requireNotNull(uri.path))))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }
    val bitmap = result?.getOrNull()
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "가져온 사진 미리보기",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxWidth().height(104.dp),
        )
    } else {
        Text(
            text = if (result == null) "미리보기 준비 중" else "미리보기를 표시할 수 없어요.",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
