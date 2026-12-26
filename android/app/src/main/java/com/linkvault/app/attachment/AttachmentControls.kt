package com.linkvault.app.attachment

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.linkvault.app.auth.AccountClient
import com.linkvault.app.library.LibraryActiveAsset
import com.linkvault.app.library.LibraryItemDetail
import com.linkvault.app.storage.OutboxEntry
import com.linkvault.app.storage.OutboxRepository
import com.linkvault.app.storage.OutboxState
import com.linkvault.app.ui.SectionTitle
import com.linkvault.app.ui.StatusMessage
import com.linkvault.app.ui.formatBytes

@Composable
fun AttachmentControls(
    item: LibraryItemDetail,
    client: AccountClient,
    outbox: OutboxRepository,
    attachments: AttachmentRepository,
    onRefreshItem: () -> Unit,
    incomingImageUri: Uri? = null,
    onIncomingImageConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val currentOnIncomingImageConsumed by rememberUpdatedState(onIncomingImageConsumed)
    val accountSession by client.sessionState.collectAsState()
    val ownerId = accountSession.ownerId
    val viewModelKey = remember(
        client,
        accountSession.generation,
        ownerId,
        item.id,
    ) {
        "attachment:${System.identityHashCode(client)}:${accountSession.generation}:" +
            "${ownerId ?: "signed-out"}:${item.id}"
    }
    val factory = remember(
        client,
        outbox,
        attachments,
        accountSession.generation,
        ownerId,
        item.id,
    ) {
        AttachmentViewModel.factory(
            client = client,
            outbox = outbox,
            attachments = attachments,
            ownerId = ownerId,
            sessionGeneration = accountSession.generation,
            initialItem = item,
        )
    }
    val attachmentViewModel: AttachmentViewModel = viewModel(
        key = viewModelKey,
        factory = factory,
    )
    val state by attachmentViewModel.uiState.collectAsState()
    // After a recreation the picker answers before the device queue has been read again.
    var pickedImage by rememberSaveable(item.id) { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) pickedImage = uri
    }
    val queueLoaded = state.attachmentQueueLoaded && state.outboxLoaded
    LaunchedEffect(attachmentViewModel, pickedImage, queueLoaded) {
        val uri = pickedImage ?: return@LaunchedEffect
        if (!queueLoaded) return@LaunchedEffect
        pickedImage = null
        attachmentViewModel.selectImage(context.applicationContext, uri)
    }

    LaunchedEffect(attachmentViewModel, item) {
        attachmentViewModel.updateItem(item)
    }
    LaunchedEffect(
        state.queuedIncomingOperationId,
        state.queuedIncomingUri,
        incomingImageUri,
    ) {
        if (state.queuedIncomingOperationId != null &&
            state.queuedIncomingUri == incomingImageUri?.toString()
        ) {
            currentOnIncomingImageConsumed()
        }
    }
    LaunchedEffect(attachmentViewModel, state.refreshGeneration) {
        if (attachmentViewModel.takeRefreshCallback(state.refreshGeneration)) onRefreshItem()
    }
    DisposableEffect(attachmentViewModel) {
        attachmentViewModel.setVisible(true)
        onDispose { attachmentViewModel.setVisible(false) }
    }

    HorizontalDivider()
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SectionTitle("이미지 첨부")
        if (!state.sessionValid) {
            Text(
                text = "로그인이 바뀌어 첨부 자료를 화면에서 지웠어요.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
            return@Column
        }

        AttachmentStatusContent(state)
        ActivePreview(state)
        AttachmentButtons(
            state = state,
            incomingImageUri = incomingImageUri,
            onImportShared = { incoming ->
                attachmentViewModel.selectImage(
                    context = context.applicationContext,
                    uri = incoming,
                    isIncomingImage = true,
                )
            },
            onPick = {
                picker.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                )
            },
            onDelete = attachmentViewModel::requestDelete,
            onRetryOcr = { attachmentViewModel.retryOcr(context.applicationContext) },
            onRetryMetadata = attachmentViewModel::retryMetadata,
        )

        state.deleteConfirmation?.let {
            DeleteConfirmation(
                enabled = !state.actionRunning,
                onConfirm = attachmentViewModel::confirmDelete,
                onCancel = attachmentViewModel::cancelDelete,
            )
        }

        state.pendingAttachments.forEach { pending ->
            PendingAttachmentContent(
                pending = pending,
                review = state.queueReview?.takeIf { it.operationId == pending.operationId },
                enabled = !state.actionRunning,
                onRetry = { attachmentViewModel.retryAttachment(pending.operationId) },
                onReview = { attachmentViewModel.reviewAttachmentConflict(pending.operationId) },
                onConfirmAgain = attachmentViewModel::confirmAttachmentAgain,
                onDiscard = { attachmentViewModel.discardAttachment(pending.operationId) },
            )
        }

        state.commandEntries.forEach { entry ->
            PendingCommandContent(
                entry = entry,
                review = state.commandReview?.takeIf { it.requestId == entry.requestId },
                enabled = !state.actionRunning,
                onRetry = { attachmentViewModel.retryCommand(entry.requestId) },
                onReview = { attachmentViewModel.reviewCommandConflict(entry.requestId) },
                onConfirmAgain = attachmentViewModel::confirmCommandAgain,
                onDiscard = { attachmentViewModel.discardCommand(entry.requestId) },
            )
        }

        state.message?.let {
            StatusMessage(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        state.actionError?.let {
            StatusMessage(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun AttachmentStatusContent(state: AttachmentUiState) {
    var detailsExpanded by rememberSaveable(state.item.id) { mutableStateOf(false) }
    val metadataNeedsAttention = when (state.item.metadataState) {
        "ready", "unsupported" -> false
        else -> true
    }
    val hasDetails = state.item.activeAsset != null ||
        !metadataNeedsAttention ||
        state.item.extractionMeta.hasTruncatedText

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        AttachmentInfoSection(
            title = "이미지 상태",
            modifier = Modifier
                .fillMaxWidth()
                .testTag("attachment-queue-status"),
        ) {
            when {
                state.item.activeAsset != null ->
                    Text("서버에 저장된 이미지가 있어요.")
                state.isAttachingImage ->
                    Text("새 이미지를 준비하거나 전송하고 있어요.")
                state.attachmentQueueLoaded && state.outboxLoaded ->
                    Text("첨부 이미지가 없어요.")
            }
            if (!state.attachmentQueueLoaded || !state.outboxLoaded) {
                StatusLine("이 기기의 대기 작업을 확인하고 있어요.", busy = true)
            }
            when (state.localStage) {
                AttachmentLocalStage.PREPARING -> StatusLine(
                    message = "이미지를 보낼 준비를 하고 있어요. 원본은 바뀌지 않아요.",
                    busy = true,
                )
                AttachmentLocalStage.OCR_RUNNING ->
                    Text("이미지를 보낼 준비를 마쳤어요.")
                AttachmentLocalStage.QUEUED -> Text("기기에 보관됨 · 전송 대기 중")
                AttachmentLocalStage.FAILED -> Text(
                    "기기에서 이미지를 준비하지 못했어요.",
                    color = MaterialTheme.colorScheme.error,
                )
                AttachmentLocalStage.IDLE -> Unit
            }
            if (state.pendingAttachments.any { it.stage in ATTACHMENT_UPLOADING_STAGES }) {
                StatusLine("서버로 이미지를 전송하고 있어요.", busy = true)
            }
            if (state.pendingAttachments.any { it.stage in STOPPED_ATTACHMENT_STAGES }) {
                Text(
                    "완료하지 못한 이미지 작업이 있어요. 아래에서 검토하거나 다시 시도해 주세요.",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        AttachmentInfoSection(title = "이미지 속 글자") {
            when {
                state.localStage == AttachmentLocalStage.OCR_RUNNING ->
                    StatusLine("이미지 속 글자를 읽고 있어요.", busy = true)
                state.item.activeAsset != null -> Text(
                    ocrStatusMessage(state.item),
                    style = if (state.item.ocrState == "failed") {
                        MaterialTheme.typography.bodyMedium
                    } else {
                        MaterialTheme.typography.bodySmall
                    },
                    color = if (state.item.ocrState == "failed") {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                state.localOcrFailed -> Text(
                    "글자를 읽지 못했어요. 이미지 첨부에는 영향이 없어요.",
                    color = MaterialTheme.colorScheme.error,
                )
                else -> Text(
                    "이미지를 첨부하면 이미지 속 글자로도 검색할 수 있어요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.localOcrFailed && state.item.activeAsset != null) {
                Text(
                    "글자를 읽지 못했어요. 이미지 첨부에는 영향이 없어요.",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        if (metadataNeedsAttention) {
            AttachmentInfoSection(title = "링크 정보") {
                if (state.item.isMetadataProcessing) {
                    StatusLine(metadataStatusMessage(state.item), busy = true)
                } else {
                    Text(
                        metadataStatusMessage(state.item),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        if (hasDetails) {
            TextButton(
                onClick = { detailsExpanded = !detailsExpanded },
                shape = EditorialShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text(if (detailsExpanded) "세부 정보 숨기기" else "세부 정보 보기")
            }
        }

        if (detailsExpanded && hasDetails) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
                shape = EditorialShape,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "세부 정보",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                        state.item.activeAsset?.let { asset ->
                            Text(activeAssetDescription(asset))
                        }
                        if (!metadataNeedsAttention) {
                            Text(metadataStatusMessage(state.item))
                        }
                        if (state.item.extractionMeta.hasTruncatedText) {
                            Text(
                                "링크 정보가 길어 일부만 저장했어요.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentInfoSection(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Column(
            modifier = Modifier.padding(top = 8.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                content()
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun StatusLine(message: String, busy: Boolean) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
            )
        }
        StatusMessage(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun ActivePreview(state: AttachmentUiState) {
    state.item.activeAsset ?: return
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("attachment-preview"),
        shape = EditorialShape,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "미리보기",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            when {
                state.preview != null -> Image(
                    bitmap = state.preview.asImageBitmap(),
                    contentDescription = "첨부 이미지 미리보기",
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .clip(MaterialTheme.shapes.medium),
                    contentScale = ContentScale.Fit,
                )
                state.previewLoading ->
                    StatusLine("미리보기를 안전하게 여는 중이에요.", busy = true)
                state.previewError != null -> Text(
                    state.previewError,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun AttachmentButtons(
    state: AttachmentUiState,
    incomingImageUri: Uri?,
    onImportShared: (Uri) -> Unit,
    onPick: () -> Unit,
    onDelete: () -> Unit,
    onRetryOcr: () -> Unit,
    onRetryMetadata: () -> Unit,
) {
    val hasActiveAsset = state.item.activeAsset != null
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (incomingImageUri != null) {
            FilledTonalButton(
                onClick = { onImportShared(incomingImageUri) },
                enabled = state.canChooseImage &&
                    state.queuedIncomingUri != incomingImageUri.toString(),
                shape = EditorialShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("attachment-import-shared"),
            ) {
                Text("공유 이미지 첨부")
            }
        }
        FilledTonalButton(
            onClick = onPick,
            enabled = state.canChooseImage,
            shape = EditorialShape,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag(if (hasActiveAsset) "attachment-replace" else "attachment-pick"),
        ) {
            Text(if (hasActiveAsset) "이미지 교체" else "이미지 첨부")
        }
        if (hasActiveAsset) {
            OutlinedButton(
                onClick = onDelete,
                enabled = state.canMutateActiveAsset,
                shape = EditorialShape,
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("attachment-delete"),
            ) {
                Text("이미지 삭제")
            }
        }
        if (state.item.activeAsset != null && state.item.ocrState == "failed") {
            OutlinedButton(
                onClick = onRetryOcr,
                enabled = state.canRetryOcr,
                shape = EditorialShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("attachment-ocr-retry"),
            ) {
                Text("이미지 글자 다시 읽기")
            }
        }
        if (state.supportsMetadataRetry) {
            OutlinedButton(
                onClick = onRetryMetadata,
                enabled = state.canRetryMetadata,
                shape = EditorialShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("metadata-retry"),
            ) {
                Text("링크 정보 다시 가져오기")
            }
        }
        if (state.item.version == null) {
            Text(
                text = "최신 정보를 불러온 뒤 이미지를 바꿀 수 있어요.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun DeleteConfirmation(
    enabled: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    Card(
        shape = EditorialShape,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "이 이미지를 삭제할까요? 삭제가 끝날 때까지는 이미지가 보일 수 있어요.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Button(
                onClick = onConfirm,
                enabled = enabled,
                shape = EditorialShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("attachment-confirm-delete"),
            ) {
                Text("삭제 확인")
            }
            TextButton(
                onClick = onCancel,
                enabled = enabled,
                shape = EditorialShape,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            ) {
                Text("취소")
            }
        }
    }
}

@Composable
private fun PendingAttachmentContent(
    pending: PendingAttachment,
    review: AttachmentQueueReview?,
    enabled: Boolean,
    onRetry: () -> Unit,
    onReview: () -> Unit,
    onConfirmAgain: () -> Unit,
    onDiscard: () -> Unit,
) {
    val needsAttention = pending.stage in STOPPED_ATTACHMENT_STAGES
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = EditorialShape,
        colors = CardDefaults.cardColors(
            containerColor = if (needsAttention) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ProvideTextStyle(
                MaterialTheme.typography.bodyMedium.copy(
                    color = if (needsAttention) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                ),
            ) {
                Text(
                    "이미지 첨부 · ${pending.stage.queueMessage()}",
                    fontWeight = FontWeight.SemiBold,
                )
                if (pending.ocrState == AttachmentOcrState.FAILED) {
                    Text(
                        "글자를 읽지 못했지만 이미지는 계속 보낼 수 있어요.",
                        color = if (needsAttention) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
                pending.errorCode?.let { errorCode ->
                    Text(
                        attachmentFailureMessage(errorCode),
                        style = if (needsAttention) {
                            MaterialTheme.typography.bodyMedium
                        } else {
                            MaterialTheme.typography.bodySmall
                        },
                        color = if (needsAttention) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                when (pending.stage) {
                    AttachmentStage.FAILED -> {
                        OutlinedButton(
                            onClick = onRetry,
                            enabled = enabled,
                            shape = EditorialShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text("전송 다시 시도")
                        }
                        TextButton(
                            onClick = onDiscard,
                            enabled = enabled,
                            shape = EditorialShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text("첨부 취소하고 버리기")
                        }
                    }
                    AttachmentStage.CONFLICT -> {
                        if (review == null) {
                            OutlinedButton(
                                onClick = onReview,
                                enabled = enabled,
                                shape = EditorialShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text("최신 내용 확인")
                            }
                        } else {
                            Text("준비한 이미지는 기기에 그대로 있어요. 최신 내용을 확인했다면 다시 첨부해 주세요.")
                            Button(
                                onClick = onConfirmAgain,
                                enabled = enabled,
                                shape = EditorialShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text("다시 첨부")
                            }
                        }
                        TextButton(
                            onClick = onDiscard,
                            enabled = enabled,
                            shape = EditorialShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text("첨부 취소하고 버리기")
                        }
                    }
                    AttachmentStage.EXPIRED -> {
                        Text("보낼 수 있는 시간이 지났어요. 버린 뒤 이미지를 새로 선택해 주세요.")
                        TextButton(
                            onClick = onDiscard,
                            enabled = enabled,
                            shape = EditorialShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text("버리기")
                        }
                    }
                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun PendingCommandContent(
    entry: OutboxEntry,
    review: AttachmentCommandReview?,
    enabled: Boolean,
    onRetry: () -> Unit,
    onReview: () -> Unit,
    onConfirmAgain: () -> Unit,
    onDiscard: () -> Unit,
) {
    val needsAttention = when (entry.state) {
        OutboxState.FAILED,
        OutboxState.CONFLICT,
        OutboxState.EXPIRED,
        -> true
        else -> false
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = EditorialShape,
        colors = CardDefaults.cardColors(
            containerColor = if (needsAttention) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ProvideTextStyle(
                MaterialTheme.typography.bodyMedium.copy(
                    color = if (needsAttention) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                ),
            ) {
                Text(
                    "${entry.attachmentCommandLabel()} · ${entry.state.commandQueueMessage()}",
                    fontWeight = FontWeight.SemiBold,
                )
                entry.errorCode?.let { errorCode ->
                    Text(
                        commandFailureMessage(errorCode),
                        style = if (needsAttention) {
                            MaterialTheme.typography.bodyMedium
                        } else {
                            MaterialTheme.typography.bodySmall
                        },
                        color = if (needsAttention) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                when (entry.state) {
                    OutboxState.FAILED -> {
                        if (entry.errorCode?.let(RETRYABLE_COMMAND_ERRORS::contains) == true) {
                            OutlinedButton(
                                onClick = onRetry,
                                enabled = enabled,
                                shape = EditorialShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text("요청 다시 시도")
                            }
                        }
                        TextButton(
                            onClick = onDiscard,
                            enabled = enabled,
                            shape = EditorialShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text("요청 버리기")
                        }
                    }
                    OutboxState.CONFLICT,
                    OutboxState.EXPIRED,
                    -> {
                        if (review == null) {
                            OutlinedButton(
                                onClick = onReview,
                                enabled = enabled,
                                shape = EditorialShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text("최신 내용 확인")
                            }
                        } else if (review.targetStillCurrent) {
                            Text("최신 내용을 확인했다면 다시 요청해 주세요.")
                            Button(
                                onClick = onConfirmAgain,
                                enabled = enabled,
                                shape = EditorialShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                            ) {
                                Text("다시 요청")
                            }
                        } else {
                            Text(
                                "대상 이미지가 이미 바뀌어 이 요청을 현재 이미지에 적용할 수 없어요.",
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                        TextButton(
                            onClick = onDiscard,
                            enabled = enabled,
                            shape = EditorialShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text("요청 버리기")
                        }
                    }
                    else -> Unit
                }
            }
        }
    }
}

private fun activeAssetDescription(asset: LibraryActiveAsset): String =
    "${asset.mimeType.removePrefix("image/").uppercase()} · ${asset.width}×${asset.height} · " +
        formatBytes(asset.byteSize)

private fun ocrStatusMessage(item: LibraryItemDetail): String = when (item.ocrState) {
    "ready" -> if (item.activeAsset?.ocrTruncated == true) {
        "이미지 속 글자가 많아 일부만 저장했어요."
    } else {
        "이미지 속 글자를 저장했어요. 검색에 사용돼요."
    }
    "failed" -> "글자를 읽지 못했어요. 이미지는 그대로 저장돼 있어요."
    "not_requested" -> "저장된 이미지 속 글자가 없어요."
    "pending" -> "이미지 속 글자를 확인하고 있어요."
    else -> "이미지 속 글자 상태를 확인할 수 없어요."
}

internal fun metadataStatusMessage(item: LibraryItemDetail): String = when (item.metadataState) {
    "ready" -> "링크 정보를 가져왔어요. 페이지 전체가 저장되지는 않아요."
    "partial" -> "링크 정보를 일부만 가져왔어요."
    "unsupported" -> "이 링크의 정보를 가져올 수 없어요. 나중에 다시 시도할 수 있어요."
    "failed" -> "링크 정보를 가져오지 못했어요."
    "queued" -> "링크 정보를 가져오려고 기다리고 있어요."
    "running" -> "링크 정보를 가져오고 있어요."
    else -> "링크 정보 상태를 확인할 수 없어요."
}

private fun AttachmentStage.queueMessage(): String = when (this) {
    AttachmentStage.RESERVE -> "전송 준비 중"
    AttachmentStage.UPLOAD -> "이미지 전송 중"
    AttachmentStage.COMPLETE -> "전송 확인 중"
    AttachmentStage.SAVED -> "저장 마무리 중"
    AttachmentStage.RETRY -> "연결되면 다시 전송"
    AttachmentStage.WAITING_LOGIN -> "로그인 후 전송"
    AttachmentStage.CONFLICT -> "다른 변경과 겹침 · 확인 필요"
    AttachmentStage.EXPIRED -> "시간 초과 · 확인 필요"
    AttachmentStage.FAILED -> "이미지 전송 실패"
}

private fun OutboxEntry.attachmentCommandLabel(): String = when {
    method == "DELETE" -> "이미지 삭제"
    method == "PATCH" -> "이미지 속 글자 저장"
    else -> "링크 정보 다시 가져오기"
}

private fun OutboxState.commandQueueMessage(): String = when (this) {
    OutboxState.PENDING -> "전송 대기 중"
    OutboxState.RUNNING -> "서버에 전송 중"
    OutboxState.RETRY -> "연결되면 다시 전송"
    OutboxState.WAITING_LOGIN -> "로그인 후 전송"
    OutboxState.FAILED -> "서버 요청 실패"
    OutboxState.CONFLICT -> "다른 변경과 겹침 · 확인 필요"
    OutboxState.EXPIRED -> "시간 초과 · 확인 필요"
    OutboxState.SAVED -> "저장 마무리 중"
}

private fun attachmentFailureMessage(code: String): String = when (code) {
    "VERSION_CONFLICT" -> "다른 변경이 먼저 저장되어 최신 내용 확인이 필요해요."
    "ASSET_RESERVATION_EXISTS" -> "이미 다른 이미지 첨부가 진행 중이에요."
    "STORAGE_LIMIT_REACHED" -> "이미지 저장 용량 한도에 도달했어요."
    "RESERVATION_EXPIRED" -> "이미지를 보낼 수 있는 시간이 지났어요."
    "RATE_LIMITED" -> "요청이 많아 잠시 뒤 다시 시도해야 해요."
    else -> "이미지 작업을 완료하지 못했어요."
}

internal fun commandFailureMessage(code: String): String = when (code) {
    "VERSION_CONFLICT" -> "다른 변경이 먼저 저장되어 최신 내용 확인이 필요해요."
    "ASSET_NOT_ACTIVE" -> "대상 이미지가 더 이상 현재 이미지가 아니에요."
    "METADATA_UNSUPPORTED" -> "이 주소는 링크 정보를 가져올 수 없어요."
    "RATE_LIMITED" -> "요청이 많아 잠시 뒤 다시 시도해야 해요."
    else -> "서버 요청을 완료하지 못했어요."
}

private val ATTACHMENT_UPLOADING_STAGES = setOf(
    AttachmentStage.UPLOAD,
    AttachmentStage.COMPLETE,
)

private val EditorialShape = RoundedCornerShape(8.dp)
