package com.linkvault.app.library

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.linkvault.app.R
import com.linkvault.app.attachment.AttachmentControls
import com.linkvault.app.attachment.AttachmentRepository
import com.linkvault.app.attachment.AttachmentStage
import com.linkvault.app.attachment.PendingAttachment
import com.linkvault.app.attachment.attachmentFailureMessage
import com.linkvault.app.attachment.queueMessage
import com.linkvault.app.auth.AccountClient
import com.linkvault.app.discovery.DiscoverySource
import com.linkvault.app.storage.OutboxEntry
import com.linkvault.app.storage.OutboxRepository
import com.linkvault.app.storage.OutboxState
import com.linkvault.app.ui.CaptureFab
import com.linkvault.app.ui.LoadingMessage
import com.linkvault.app.ui.NestedTopBar
import com.linkvault.app.ui.NoticeBox
import com.linkvault.app.ui.ScreenTitle
import com.linkvault.app.ui.SectionTitle
import com.linkvault.app.ui.StatusMessage
import com.linkvault.app.ui.WideButton
import com.linkvault.app.ui.WideOutlinedButton
import com.linkvault.app.ui.WideTextButton
import com.linkvault.app.ui.formatCachedAt
import com.linkvault.app.ui.isCompactHeight
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
fun LibraryScreen(
    client: AccountClient,
    outbox: OutboxRepository,
    attachments: AttachmentRepository,
    entryId: String,
    initialUrl: String?,
    sharedText: String,
    onBack: () -> Unit,
    onSignIn: () -> Unit,
    onOpenOriginal: (String) -> Unit,
    initialItemId: String? = null,
    onDiscover: () -> Unit = {},
    incomingImageUri: Uri? = null,
    onIncomingImageConsumed: () -> Unit = {},
    onAdd: (() -> Unit)? = null,
    initialTitle: String = "",
    initialNote: String = "",
    onSaveTextChange: (title: String, note: String) -> Unit = { _, _ -> },
    onSaveAcceptedChange: (Boolean) -> Unit = {},
    onUnsavedEditChange: (Boolean) -> Unit = {},
) {
    val sessionState by client.sessionState.collectAsState()
    val ownerId = sessionState.ownerId
    val viewModelKey = remember(client, ownerId, sessionState.generation, entryId) {
        "library:${System.identityHashCode(client)}:${ownerId ?: "signed-out"}:" +
            "${sessionState.generation}:$entryId"
    }
    val factory = remember(
        client, outbox, attachments, ownerId, sessionState.generation,
        initialUrl, sharedText, initialItemId,
    ) {
        LibraryViewModel.factory(
            client = client,
            outbox = outbox,
            attachments = attachments,
            ownerId = ownerId,
            sessionGeneration = sessionState.generation,
            initialUrl = initialUrl,
            sharedText = sharedText,
            initialTitle = initialTitle,
            initialNote = initialNote,
            initialItemId = initialItemId,
        )
    }
    val libraryViewModel: LibraryViewModel = viewModel(
        key = viewModelKey,
        factory = factory,
    )
    // A plain value: a list that reads newer state before recomposition would lay out the detail
    // with the scroll position of the library and lose that position.
    val state = libraryViewModel.uiState.collectAsState().value
    LibraryRecoveryEffect(
        libraryViewModel = libraryViewModel,
        authenticated = state.availability is LibraryAvailability.Ready,
    )
    val onBackFromDetail =
        if (initialItemId != null) onBack else libraryViewModel::closeDetail
    var confirmDiscardEdit by rememberSaveable { mutableStateOf(false) }
    val backAction = state.backAction()
    val navigateBack: () -> Unit = {
        when (backAction) {
            LibraryBackAction.CONFIRM_DISCARD_EDIT -> confirmDiscardEdit = true
            LibraryBackAction.CANCEL_EDIT -> libraryViewModel.cancelEdit()
            LibraryBackAction.CANCEL_DELETE -> libraryViewModel.cancelDeleteConfirmation()
            LibraryBackAction.CLOSE_DETAIL -> onBackFromDetail()
            LibraryBackAction.LEAVE -> onBack()
            LibraryBackAction.WAIT -> Unit
        }
    }
    BackHandler(
        enabled = state.availability is LibraryAvailability.Ready &&
            state.detail !is LibraryDetailState.None,
        onBack = navigateBack,
    )

    LaunchedEffect(libraryViewModel, state.receiptsAwaitingAcknowledgement) {
        libraryViewModel.acknowledgeSavedReceipts(state.receiptsAwaitingAcknowledgement)
    }

    val saveAccepted = state.saveStatus is LibrarySaveStatus.Queued ||
        state.saveStatus is LibrarySaveStatus.Saved
    LaunchedEffect(saveAccepted) {
        onSaveAcceptedChange(saveAccepted)
    }
    LaunchedEffect(state.form.title, state.form.note) {
        onSaveTextChange(state.form.title, state.form.note)
    }
    val hasUnsavedEdit = state.edit?.hasUnsavedChanges == true
    LaunchedEffect(hasUnsavedEdit) {
        onUnsavedEditChange(hasUnsavedEdit)
    }
    if (confirmDiscardEdit && hasUnsavedEdit) {
        DiscardEditDialog(
            onDiscard = {
                confirmDiscardEdit = false
                libraryViewModel.cancelEdit()
            },
            onKeepEditing = { confirmDiscardEdit = false },
        )
    }

    val askDiscard = queueDiscardConfirmation(
        sessionKey = viewModelKey,
        entries = state.outboxEntries,
        items = state.items,
        detail = (state.detail as? LibraryDetailState.Loaded)?.item,
        onDiscard = libraryViewModel::discardOperation,
    )
    val askDiscardImage = discardConfirmation(
        sessionKey = viewModelKey,
        requests = state.stoppedImages,
        key = { "${it.operationId}:${it.stage}" },
        target = { it.queueTarget(state.items, (state.detail as? LibraryDetailState.Loaded)?.item) },
        onDiscard = { libraryViewModel.discardStoppedImage(it.operationId) },
    )

    val rootAdd = onAdd.takeIf { state.detail is LibraryDetailState.None }
    val isRootList = rootAdd != null
    // In landscape the add button would float over row actions, so it gets a column of its own.
    val fabBesideList = isRootList && isCompactHeight()
    val isReady = state.availability is LibraryAvailability.Ready
    val listState = rememberLazyListState()
    val detailItemId = state.detail.itemIdOrNull()
    val detailState = rememberSaveable(detailItemId, saver = LazyListState.Saver) { LazyListState() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (!isRootList) {
                NestedTopBar(
                    title = when {
                        state.edit != null -> "제목·메모 수정"
                        state.detail !is LibraryDetailState.None -> "링크 상세"
                        initialItemId != null -> "보관함"
                        else -> "링크 저장"
                    },
                    navigationLabel = when {
                        backAction != LibraryBackAction.CLOSE_DETAIL &&
                            backAction != LibraryBackAction.LEAVE -> "상세로 돌아가기"
                        initialItemId != null -> "검색 결과로 돌아가기"
                        state.detail !is LibraryDetailState.None -> "보관함 목록으로 돌아가기"
                        saveAccepted -> "보관함으로 돌아가기"
                        else -> "링크 입력으로 돌아가기"
                    },
                    onNavigate = navigateBack,
                    navigationTag = "library-nav-back",
                    actions = {
                        if (isReady && state.detail is LibraryDetailState.None) {
                            IconButton(
                                onClick = libraryViewModel::refresh,
                                enabled = !state.isListLoading,
                                modifier = Modifier.testTag("library-refresh"),
                            ) {
                                Icon(Icons.Outlined.Refresh, contentDescription = "보관함 새로고침")
                            }
                        }
                        val loaded = state.detail as? LibraryDetailState.Loaded
                        if (isReady && loaded != null && state.edit == null) {
                            DetailMoreMenu(
                                item = loaded.item,
                                enabled = state.delete == null,
                                onBeginEdit = libraryViewModel::beginEdit,
                                onBeginDelete = libraryViewModel::beginDelete,
                            )
                        }
                    },
                )
                HorizontalDivider()
            }
            // Outside the list, because deleting a link keeps the list at the place of that link.
            state.deletionNotice?.let { message ->
                DeletionNotice(message, onClose = libraryViewModel::closeDeletionNotice)
            }
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .testTag("library-content"),
                // The detail scrolls on its own, so closing it returns to the same place in the list.
                state = if (detailItemId == null) listState else detailState,
                contentPadding = PaddingValues(
                    start = 20.dp,
                    top = 20.dp,
                    end = if (fabBesideList) CAPTURE_FAB_COLUMN else 20.dp,
                    bottom = if (isRootList && !fabBesideList) CAPTURE_FAB_CLEARANCE else 20.dp,
                ),
            ) {
                if (isRootList) {
                    section("root-header") {
                        LibraryRootHeader(
                            onRefresh = if (isReady) libraryViewModel::refresh else null,
                            isRefreshing = state.isListLoading,
                            onDiscover = if (isReady) onDiscover else null,
                        )
                    }
                }

                when (val availability = state.availability) {
                    LibraryAvailability.Checking -> section("checking") {
                        LoadingMessage("로그인 계정을 확인하고 있어요.")
                    }

                    is LibraryAvailability.SignInRequired -> section("sign-in") {
                        SignInRequiredContent(
                            title = "로그인 후 보관함을 사용할 수 있어요.",
                            message = availability.message,
                            onSignIn = onSignIn.takeIf { client.isConfigured },
                        )
                    }

                    LibraryAvailability.Ready -> {
                        state.queueError?.let { message ->
                            section("queue-error") {
                                StatusMessage(message, color = MaterialTheme.colorScheme.error)
                            }
                        }
                        if (isRootList) {
                            state.duplicateSaves.forEach { duplicate ->
                                section("duplicate-${duplicate.requestId}") {
                                    DuplicateSaveNotice(
                                        duplicate = duplicate,
                                        onMove = { libraryViewModel.moveDuplicateSave(duplicate) },
                                        onRemove = {
                                            libraryViewModel.acknowledgeSavedReceipts(setOf(duplicate.requestId))
                                        },
                                    )
                                }
                            }
                        }
                        // The open link's own page already shows its image.
                        val stoppedImages = state.stoppedImages.filter { it.itemId != detailItemId }
                        if (state.outboxEntries.isNotEmpty() || stoppedImages.isNotEmpty()) {
                            section("outbox") {
                                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                    OutboxContent(
                                        entries = state.outboxEntries,
                                        images = stoppedImages,
                                        items = state.items,
                                        detail = (state.detail as? LibraryDetailState.Loaded)?.item,
                                        isRootList = isRootList,
                                        edit = state.edit,
                                        delete = state.delete,
                                        onRetry = libraryViewModel::retryOperation,
                                        onAskDiscard = askDiscard,
                                        onAskDiscardImage = askDiscardImage,
                                        onReconfirmSave = libraryViewModel::reconfirmExpiredSave,
                                        onLoadLatest = libraryViewModel::loadLatestForEdit,
                                        onLoadLatestDelete = libraryViewModel::loadLatestForDelete,
                                        onOpenItem = (libraryViewModel::openDetail)
                                            .takeIf { state.detail is LibraryDetailState.None },
                                    )
                                    HorizontalDivider()
                                }
                            }
                        }

                        when (val detail = state.detail) {
                            LibraryDetailState.None -> {
                                if (initialUrl != null) {
                                    section("save-form") {
                                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                            SaveFormContent(
                                                state = state,
                                                onTitleChange = libraryViewModel::updateTitle,
                                                onNoteChange = libraryViewModel::updateNote,
                                                onSave = libraryViewModel::save,
                                                onRetrySave = libraryViewModel::retrySave,
                                                onEditAfterFailure = libraryViewModel::editAfterSaveFailure,
                                                onReconfirmSave = libraryViewModel::reconfirmExpiredSave,
                                                onOpenSaved = libraryViewModel::openDetail,
                                                onMoveDuplicate = libraryViewModel::moveDuplicateSave,
                                                onRemoveDuplicate = { requestId ->
                                                    libraryViewModel.acknowledgeSavedReceipts(setOf(requestId))
                                                },
                                            )
                                            HorizontalDivider()
                                        }
                                    }
                                }
                                libraryListItems(
                                    state = state,
                                    onOpenDetail = libraryViewModel::openDetail,
                                    onRetry = libraryViewModel::retryList,
                                    onLoadMore = libraryViewModel::loadMore,
                                    onAdd = onAdd,
                                )
                            }

                            is LibraryDetailState.Loading -> section("detail-loading") {
                                LoadingMessage("상세 정보를 불러오고 있어요.")
                            }

                            is LibraryDetailState.Failed -> section("detail-failed") {
                                DetailFailureContent(
                                    message = detail.message,
                                    onRetry = libraryViewModel::retryDetail,
                                )
                            }

                            // One item keeps the whole detail composed so its controls stay reachable.
                            is LibraryDetailState.Loaded -> section("detail-${detail.item.id}") {
                                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                    DetailContent(
                                        detail = detail,
                                        edit = state.edit,
                                        delete = state.delete,
                                        onOpenOriginal = onOpenOriginal,
                                        onEditTitleChange = libraryViewModel::updateEditTitle,
                                        onEditNoteChange = libraryViewModel::updateEditNote,
                                        onSaveEdit = libraryViewModel::saveEdit,
                                        onCancelEdit = navigateBack,
                                        onLoadLatest = libraryViewModel::loadLatestForEdit,
                                        onConfirmAgain = libraryViewModel::confirmEditAgain,
                                        onCancelDelete = libraryViewModel::cancelDeleteConfirmation,
                                        onConfirmDelete = libraryViewModel::confirmDelete,
                                        onLoadLatestDelete = libraryViewModel::loadLatestForDelete,
                                    )
                                    if (state.edit == null && state.delete == null) {
                                        AttachmentControls(
                                            item = detail.item,
                                            client = client,
                                            outbox = outbox,
                                            attachments = attachments,
                                            onRefreshItem = { libraryViewModel.refreshDetail(detail.item.id) },
                                            incomingImageUri = incomingImageUri,
                                            onIncomingImageConsumed = onIncomingImageConsumed,
                                        )
                                        ClassificationControls(
                                            client = client,
                                            outbox = outbox,
                                            entryId = entryId,
                                            item = detail.item,
                                            onRefresh = {
                                                libraryViewModel.refreshDetail(detail.item.id)
                                            },
                                            onEditNote = libraryViewModel::beginEdit,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (rootAdd != null) {
            CaptureFab(
                onClick = rootAdd,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
            )
        }
    }
}

/** Space kept under the last row so the floating add button never covers it. */
private val CAPTURE_FAB_CLEARANCE = 96.dp

/** Width of the 56dp add button with its 16dp margins. */
private val CAPTURE_FAB_COLUMN = 88.dp

private fun LazyListScope.section(
    key: String,
    content: @Composable () -> Unit,
) {
    item(key = key) {
        Box(modifier = Modifier.padding(bottom = 16.dp)) { content() }
    }
}

@Composable
private fun LibraryRecoveryEffect(
    libraryViewModel: LibraryViewModel,
    authenticated: Boolean,
) {
    val context = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val connectivity = remember(context) {
        checkNotNull(context.getSystemService(ConnectivityManager::class.java))
    }
    DisposableEffect(libraryViewModel, authenticated, lifecycleOwner, connectivity) {
        val lifecycle = lifecycleOwner.lifecycle
        val handler = Handler(Looper.getMainLooper())
        var registeredCallback: ConnectivityManager.NetworkCallback? = null

        fun stopMonitoring() {
            val callback = registeredCallback
            registeredCallback = null
            libraryViewModel.setRecoveryEnvironment(false, false)
            if (callback != null) connectivity.unregisterNetworkCallback(callback)
        }

        fun syncVisibility() {
            if (!authenticated || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                stopMonitoring()
                return
            }
            if (registeredCallback != null) return
            var defaultNetwork = connectivity.activeNetwork
            val initialCapabilities = defaultNetwork?.let(connectivity::getNetworkCapabilities)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (registeredCallback !== this || network == defaultNetwork) return
                    defaultNetwork = network
                    libraryViewModel.setRecoveryEnvironment(true, false)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    if (registeredCallback !== this || network != defaultNetwork) return
                    libraryViewModel.setRecoveryEnvironment(
                        true,
                        capabilities.isValidatedInternet(),
                    )
                }

                override fun onLost(network: Network) {
                    if (registeredCallback !== this || network != defaultNetwork) return
                    defaultNetwork = null
                    libraryViewModel.setRecoveryEnvironment(true, false)
                }
            }
            registeredCallback = callback
            connectivity.registerDefaultNetworkCallback(callback, handler)
            libraryViewModel.setRecoveryEnvironment(
                true,
                initialCapabilities?.isValidatedInternet() == true,
            )
        }

        val observer = LifecycleEventObserver { _, _ -> syncVisibility() }
        lifecycle.addObserver(observer)
        syncVisibility()
        onDispose {
            lifecycle.removeObserver(observer)
            stopMonitoring()
        }
    }
}

private fun NetworkCapabilities.isValidatedInternet(): Boolean =
    hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

@Composable
internal fun LibraryRootHeader(
    onRefresh: (() -> Unit)?,
    isRefreshing: Boolean,
    onDiscover: (() -> Unit)?,
) {
    Column {
        Row(
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_brand_mark),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = Color.Unspecified,
            )
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ScreenTitle(
                text = "내 보관함",
                modifier = Modifier.weight(1f),
            )
            // Refreshing needs a signed-in account; hide the control instead of greying it out.
            if (onRefresh != null) {
                IconButton(
                    onClick = onRefresh,
                    enabled = !isRefreshing,
                    modifier = Modifier.testTag("library-refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "보관함 새로고침",
                    )
                }
            }
        }
        // Search needs a signed-in account too; signed-out users get the sign-in prompt instead.
        if (onDiscover != null) {
            Surface(
                onClick = onDiscover,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 18.dp)
                    .heightIn(min = 48.dp)
                    .testTag("library-search"),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "제목, 메모로 찾기",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

/**
 * Shown wherever a signed-out user reaches a screen that needs an account.
 * [onSignIn] is null when this build cannot sign in at all, so no dead-end button is offered.
 */
@Composable
internal fun SignInRequiredContent(
    title: String,
    message: String,
    onSignIn: (() -> Unit)?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionTitle(title)
        Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (onSignIn != null) {
            Button(
                onClick = onSignIn,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("sign-in-required-action"),
                shape = MaterialTheme.shapes.small,
            ) {
                Text("로그인")
            }
        }
    }
}

@Composable
internal fun SaveFormContent(
    state: LibraryUiState,
    onTitleChange: (String) -> Unit,
    onNoteChange: (String) -> Unit,
    onSave: () -> Unit,
    onRetrySave: () -> Unit,
    onEditAfterFailure: () -> Unit,
    onReconfirmSave: (String) -> Unit,
    onOpenSaved: (String) -> Unit,
    onMoveDuplicate: (DuplicateSave) -> Unit,
    onRemoveDuplicate: (String) -> Unit,
) {
    val form = state.form
    val validationIssues = remember(form) { validateLibrarySaveForm(form) }
    var showOptionalDetails by rememberSaveable(form.initialUrl, form.sharedText) {
        mutableStateOf(form.title.isNotEmpty() || form.note.isNotEmpty())
    }
    val hasOptionalDetailsError = validationIssues.any {
        it.field == LibraryFormField.TITLE || it.field == LibraryFormField.NOTE
    }
    LaunchedEffect(form.initialUrl, form.sharedText, hasOptionalDetailsError) {
        if (hasOptionalDetailsError) showOptionalDetails = true
    }
    val optionalDetailsExpanded = showOptionalDetails || hasOptionalDetailsError
    val saveStatus = state.saveStatus
    val fieldsEnabled = when (saveStatus) {
        LibrarySaveStatus.Idle,
        is LibrarySaveStatus.Invalid,
        -> true

        is LibrarySaveStatus.Failed -> saveStatus.requestId == null
        LibrarySaveStatus.Saving,
        is LibrarySaveStatus.Queued,
        is LibrarySaveStatus.Saved,
        -> false
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SelectionContainer {
            Text(
                text = form.initialUrl.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Text(
            text = "저장 후 공개 페이지의 제목·설명 등을 자동으로 가져와요. 정보를 가져오지 못해도 링크는 보관돼요.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(
            onClick = { showOptionalDetails = !optionalDetailsExpanded },
            enabled = !hasOptionalDetailsError,
            modifier = Modifier.testTag("capture-optional-details"),
        ) {
            Text(if (optionalDetailsExpanded) "제목·메모 접기" else "제목·메모 직접 입력 (선택)")
        }
        if (optionalDetailsExpanded) {
            OutlinedTextField(
                value = form.title,
                onValueChange = onTitleChange,
                modifier = Modifier.fillMaxWidth(),
                enabled = fieldsEnabled,
                label = { Text("제목 (선택 사항)") },
                isError = validationIssues.any { it.field == LibraryFormField.TITLE },
                supportingText = {
                    Text("${form.title.codePointLength()} / $LIBRARY_TITLE_MAX_CODE_POINTS")
                },
                singleLine = true,
            )
            OutlinedTextField(
                value = form.note,
                onValueChange = onNoteChange,
                modifier = Modifier.fillMaxWidth(),
                enabled = fieldsEnabled,
                label = { Text("메모 (선택 사항)") },
                isError = validationIssues.any { it.field == LibraryFormField.NOTE },
                supportingText = {
                    Text("${form.note.codePointLength()} / $LIBRARY_NOTE_MAX_CODE_POINTS")
                },
                minLines = 3,
                maxLines = 7,
            )
        }

        if (form.sharedText.isNotBlank()) {
            val sharedCount = form.sharedText.codePointLength()
            Text(
                text = "공유된 글 ${sharedCount}자 포함",
                style = MaterialTheme.typography.bodySmall,
                color = if (sharedCount > LIBRARY_SHARED_TEXT_MAX_CODE_POINTS) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }

        validationIssues.forEach { issue ->
            Text(
                text = issue.message,
                color = MaterialTheme.colorScheme.error,
            )
        }

        when (saveStatus) {
            LibrarySaveStatus.Idle -> Unit
            LibrarySaveStatus.Saving -> LoadingMessage("저장하고 있어요.")
            is LibrarySaveStatus.Queued -> StatusMessage(
                text = "오프라인에서도 안전하게 저장했어요. 연결되면 동기화합니다.",
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )

            is LibrarySaveStatus.Invalid -> Unit
            is LibrarySaveStatus.Failed -> {
                StatusMessage(saveStatus.message, color = MaterialTheme.colorScheme.error)
                when {
                    saveStatus.needsReconfirmation && saveStatus.requestId != null -> {
                        Button(
                            onClick = { onReconfirmSave(saveStatus.requestId) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text("다시 확인하고 저장")
                        }
                    }

                    saveStatus.canRetrySameRequest -> {
                        Button(
                            onClick = onRetrySave,
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text("다시 시도")
                        }
                    }
                }
                TextButton(
                    onClick = onEditAfterFailure,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("입력 수정")
                }
            }

            is LibrarySaveStatus.Saved -> {
                val result = saveStatus.result
                val unsavedText = state.duplicateSaves.lastOrNull { it.item.id == result.item.id }
                if (unsavedText != null) {
                    DuplicateSaveNotice(
                        duplicate = unsavedText,
                        onMove = { onMoveDuplicate(unsavedText) },
                        onRemove = { onRemoveDuplicate(unsavedText.requestId) },
                    )
                } else {
                    StatusMessage(
                        text = if (result.duplicate) "이미 저장된 링크예요." else "저장했어요.",
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (result.duplicate) {
                        WideOutlinedButton("기존 링크 열기", onClick = { onOpenSaved(result.item.id) })
                    }
                }
            }
        }

        if (fieldsEnabled) {
            Button(
                onClick = onSave,
                enabled = validationIssues.isEmpty(),
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.small,
            ) {
                Text("저장")
            }
        }
    }
}

@Composable
private fun DeletionNotice(message: String, onClose: () -> Unit) {
    Surface(
        modifier = Modifier.padding(start = 20.dp, top = 12.dp, end = 20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusMessage(
                text = message,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 16.dp, top = 12.dp, bottom = 12.dp),
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
            )
            IconButton(onClick = onClose, modifier = Modifier.testTag("deletion-notice-close")) {
                Icon(Icons.Outlined.Close, contentDescription = "삭제 안내 닫기")
            }
        }
    }
}

/** Shows text that a duplicate save could not add, until the user moves it or removes it. */
@Composable
internal fun DuplicateSaveNotice(
    duplicate: DuplicateSave,
    onMove: () -> Unit,
    onRemove: () -> Unit,
) {
    var confirmRemoval by rememberSaveable(duplicate.requestId) { mutableStateOf(false) }
    NoticeBox(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        StatusMessage(
            text = "이미 저장된 링크예요. 새로 쓴 내용은 아직 추가되지 않았어요.",
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = duplicate.item.displayTitle?.takeUnless(String::isBlank) ?: duplicate.item.url,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        listOfNotNull(
            duplicate.newTitle?.let { "제목: $it" },
            duplicate.newNote?.let { "메모: $it" },
            duplicate.newSharedText?.let { "공유 글: $it" },
        ).forEach { text ->
            Text(
                text = text,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        WideButton("기존 링크에 옮기기", onClick = onMove)
        WideTextButton("새 내용 지우기", onClick = { confirmRemoval = true })
    }
    if (confirmRemoval) {
        AlertDialog(
            onDismissRequest = { confirmRemoval = false },
            title = { Text("새로 쓴 내용을 지울까요?") },
            text = { Text("기존 링크는 그대로 남아요. 지운 내용은 되돌릴 수 없어요.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRemoval = false
                        onRemove()
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text("지우기")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemoval = false }) { Text("유지") }
            },
        )
    }
}

@Composable
internal fun OutboxContent(
    entries: List<OutboxEntry>,
    images: List<PendingAttachment>,
    items: List<LibraryItemSummary>,
    detail: LibraryItemDetail?,
    isRootList: Boolean,
    edit: LibraryEditUiState?,
    delete: LibraryDeleteUiState?,
    onRetry: (String) -> Unit,
    onAskDiscard: (OutboxEntry) -> Unit,
    onAskDiscardImage: (PendingAttachment) -> Unit,
    onReconfirmSave: (String) -> Unit,
    onLoadLatest: () -> Unit,
    onLoadLatestDelete: () -> Unit,
    onOpenItem: ((String) -> Unit)?,
) {
    var expanded by remember(isRootList, detail?.id) { mutableStateOf(isRootList) }
    val related = if (detail == null) emptyList() else entries.filter { it.path == "/items/${detail.id}" }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "동기화 ${entries.size + images.size}건",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            if (related.size < entries.size + images.size) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "접기" else "전체 보기")
                }
            }
        }
        (if (expanded) entries else related).forEach { entry ->
            val target = remember(entry, items, detail) { entry.queueTarget(items, detail) }
            QueueCard(
                target = target,
                status = entry.queueMessage(),
                onDiscard = { onAskDiscard(entry) }.takeIf {
                    entry.state != OutboxState.RUNNING && entry.state != OutboxState.SAVED
                },
            ) {
                if (entry.method == "DELETE" && entry.state != OutboxState.SAVED) {
                    Text(
                        text = "삭제가 동기화될 때까지 이 링크가 보일 수 있어요.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (entry.state == OutboxState.FAILED) {
                    Text(entry.failureMessage(), color = MaterialTheme.colorScheme.error)
                }
                if (onOpenItem != null && entry.method != "POST" &&
                    (entry.state == OutboxState.CONFLICT || entry.state == OutboxState.EXPIRED)
                ) {
                    OpenItemButton(onClick = { onOpenItem(entry.path.removePrefix("/items/")) })
                }
                if (entry.state == OutboxState.FAILED) {
                    WideButton("다시 시도", onClick = { onRetry(entry.requestId) })
                }
                if (entry.state == OutboxState.CONFLICT || entry.state == OutboxState.EXPIRED) {
                    if (entry.method == "POST") {
                        if (entry.state == OutboxState.EXPIRED) {
                            WideButton(
                                "다시 확인하고 저장",
                                onClick = { onReconfirmSave(entry.requestId) },
                            )
                        }
                    } else if (delete?.status?.requestIdOrNull() == entry.requestId) {
                        WideButton(
                            "최신 내용 확인",
                            onClick = onLoadLatestDelete,
                            enabled = delete.status is LibraryDeleteStatus.Blocked,
                        )
                    } else if (edit?.status?.requestIdOrNull() == entry.requestId) {
                        WideButton(
                            "최신 내용 확인",
                            onClick = onLoadLatest,
                            enabled = edit.status is LibraryEditStatus.Blocked,
                        )
                    }
                }
            }
        }
        if (expanded) images.forEach { image ->
            QueueCard(
                target = remember(image, items, detail) { image.queueTarget(items, detail) },
                status = image.stage.queueMessage(),
                onDiscard = { onAskDiscardImage(image) },
            ) {
                image.errorCode?.takeIf { image.stage == AttachmentStage.FAILED }?.let { code ->
                    Text(attachmentFailureMessage(code), color = MaterialTheme.colorScheme.error)
                }
                if (onOpenItem != null) OpenItemButton(onClick = { onOpenItem(image.itemId) })
            }
        }
    }
}

@Composable
private fun QueueCard(
    target: QueueTarget,
    status: String,
    onDiscard: (() -> Unit)?,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            QueueTargetLabel(target, compact = true)
            Text(
                text = "${target.action} · ${target.time}",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            content()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = status,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (onDiscard != null) {
                    TextButton(onClick = onDiscard) { Text("변경 취소") }
                }
            }
        }
    }
}

@Composable
private fun OpenItemButton(onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
    ) {
        Text("링크 열어 확인")
    }
}

@Composable
private fun QueueTargetLabel(target: QueueTarget, compact: Boolean) {
    Text(
        text = target.title,
        fontWeight = FontWeight.SemiBold,
        maxLines = if (compact) 2 else Int.MAX_VALUE,
        overflow = TextOverflow.Ellipsis,
    )
    target.address?.let { address ->
        Text(
            text = address,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (compact) 1 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun queueDiscardConfirmation(
    sessionKey: String,
    entries: List<OutboxEntry>,
    items: List<LibraryItemSummary>,
    detail: LibraryItemDetail?,
    onDiscard: (String) -> Unit,
): (OutboxEntry) -> Unit = discardConfirmation(
    sessionKey = sessionKey,
    requests = entries,
    key = { "${it.requestId}:${it.state}" },
    target = { it.queueTarget(items, detail) },
    onDiscard = { onDiscard(it.requestId) },
)

/**
 * Asks before cancelling a queued request and returns the callback that opens the question.
 * The choice is saved outside the scrolling list, so rotation cannot close it. It closes by itself
 * when the request leaves the queue or changes state.
 */
@Composable
private fun <T> discardConfirmation(
    sessionKey: String,
    requests: List<T>,
    key: (T) -> String,
    target: (T) -> QueueTarget,
    onDiscard: (T) -> Unit,
): (T) -> Unit {
    var selected by rememberSaveable(sessionKey) { mutableStateOf<String?>(null) }
    val request = requests.firstOrNull { key(it) == selected }
    if (request == null) {
        LaunchedEffect(Unit) { selected = null }
    } else {
        QueueDiscardDialog(
            target = target(request),
            onKeep = { selected = null },
            onDiscard = {
                selected = null
                onDiscard(request)
            },
        )
    }
    return { selected = key(it) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QueueDiscardDialog(
    target: QueueTarget,
    onKeep: () -> Unit,
    onDiscard: () -> Unit,
) {
    // A landscape phone shows only a few lines: use its width and put the warning before the details.
    val compact = isCompactHeight()
    val request = "${target.action} · ${target.time}"
    AlertDialog(
        onDismissRequest = onKeep,
        modifier = if (compact) Modifier.padding(horizontal = 24.dp).width(640.dp) else Modifier,
        properties = DialogProperties(usePlatformDefaultWidth = !compact),
        title = { Text("이 요청을 취소할까요?") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    maxItemsInEachRow = if (compact) 2 else 1,
                ) {
                    QueueTargetLabel(target, compact = false)
                }
                if (!compact) Text(request)
                Text("이 기기의 전송 대기열에서 요청을 지워요. 이미 서버에 반영된 내용은 되돌릴 수 없어요.")
                if (compact) Text(request)
            }
        },
        dismissButton = {
            TextButton(onClick = onKeep) { Text("유지") }
        },
        confirmButton = {
            TextButton(
                onClick = onDiscard,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("요청 취소") }
        },
    )
}

private fun LazyListScope.libraryListItems(
    state: LibraryUiState,
    onOpenDetail: (String) -> Unit,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onAdd: (() -> Unit)?,
) {
    if (state.isShowingCache) {
        item(key = "cache-notice") {
            val timestamp = state.cacheFetchedAt?.let(::formatCachedAt) ?: "동기화 시각 확인 불가"
            Text(
                text = "마지막 동기화 · $timestamp",
                modifier = Modifier.padding(bottom = 12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (state.isListLoading && state.items.isEmpty()) {
        item(key = "list-loading") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LoadingMessage("보관함을 불러오고 있어요.")
                state.listError?.let { message ->
                    ListFailure(message = message, onRetry = onRetry, canRetry = false)
                }
            }
        }
        return
    }
    if (state.listError != null && state.items.isEmpty()) {
        item(key = "list-failure") {
            ListFailure(message = state.listError, onRetry = onRetry, canRetry = true)
        }
        return
    }
    if (state.items.isEmpty()) {
        item(key = "list-empty") {
            EmptyLibraryContent(
                isShowingCache = state.isShowingCache,
                onAdd = onAdd,
            )
        }
    } else {
        item(key = "list-heading") {
            Text(
                text = "최근 보관한 링크",
                modifier = Modifier.padding(vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(items = state.items, key = { item -> "item-${item.id}" }) { item ->
            LibraryItemCard(
                item = item,
                onOpenDetail = onOpenDetail,
            )
        }
    }

    state.listError?.let { message ->
        item(key = "list-error") {
            Box(modifier = Modifier.padding(top = 12.dp)) {
                ListFailure(
                    message = message,
                    onRetry = onRetry,
                    canRetry = !state.isListLoading,
                )
            }
        }
    }

    if (state.isListLoading) {
        item(key = "list-more-loading") {
            Box(modifier = Modifier.padding(top = 12.dp)) {
                LoadingMessage(
                    if (state.isShowingCache) {
                        "최신 보관함을 확인하고 있어요."
                    } else {
                        "다음 링크를 불러오고 있어요."
                    },
                )
            }
        }
    } else if (!state.isShowingCache && state.hasMore && state.listError == null) {
        item(key = "list-load-more") {
            OutlinedButton(
                onClick = onLoadMore,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
                shape = MaterialTheme.shapes.small,
            ) {
                Text("더 불러오기")
            }
        }
    }
}

@Composable
internal fun LibraryItemCard(
    item: LibraryItemSummary,
    onOpenDetail: (String) -> Unit,
) {
    val source = sourceDisplayName(item.source)
    // The list is ordered by saved time, so the visible date must be the same one.
    val date = formatLibraryDate(item.createdAt)
    val categoryNames = item.categoryRefs.mapNotNull { it.name?.takeUnless(String::isBlank) }
    Column {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onOpenDetail(item.id) }
                .testTag("detail-${item.id}")
                .padding(vertical = 18.dp),
        ) {
            if (source != null || date != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        source?.let { value ->
                            // Decorative: the source name next to it carries the meaning.
                            Surface(
                                modifier = Modifier
                                    .sizeIn(minWidth = 22.dp, minHeight = 22.dp)
                                    .clearAndSetSemantics {},
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                border = BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.outlineVariant,
                                ),
                            ) {
                                Box(
                                    modifier = Modifier.padding(horizontal = 3.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = sourceMonogram(value),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                            Text(
                                text = value,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    date?.let { value ->
                        Text(
                            text = value,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
            Text(
                text = item.displayTitle?.takeUnless(String::isBlank) ?: item.url,
                modifier = Modifier.padding(top = if (source != null || date != null) 8.dp else 0.dp),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            item.noteExcerpt?.takeUnless(String::isBlank)?.let { note ->
                Text(
                    text = note,
                    modifier = Modifier.padding(top = 4.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (categoryNames.isNotEmpty() || item.hasAttachment == true) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = categoryNames.joinToString(" · "),
                        modifier = Modifier.weight(1f),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (item.hasAttachment == true) {
                        Text(
                            text = "첨부 있음",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
            val problems = processingProblems(item.metadataState, item.ocrState)
            if (problems.isNotEmpty()) {
                Text(
                    text = problems.joinToString(" "),
                    modifier = Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun EmptyLibraryContent(
    isShowingCache: Boolean,
    onAdd: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            modifier = Modifier.size(width = 60.dp, height = 72.dp),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    painter = painterResource(R.drawable.ic_brand_mark),
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = Color.Unspecified,
                )
            }
        }
        Text(
            text = "다시 만나고 싶은 링크부터.",
            modifier = Modifier.padding(top = 12.dp),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Text(
            text = if (isShowingCache) {
                "마지막 동기화에는 보관한 링크가 없어요."
            } else {
                "링크를 붙여넣거나 다른 앱에서 공유해 보세요."
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        if (onAdd != null) {
            Button(
                onClick = onAdd,
                modifier = Modifier.padding(top = 12.dp),
                shape = MaterialTheme.shapes.small,
            ) {
                Text("첫 링크 보관하기")
            }
        }
    }
}

private fun sourceDisplayName(source: String?): String? = source
    ?.takeUnless(String::isBlank)
    ?.let { value ->
        DiscoverySource.entries.firstOrNull { it.apiValue == value }?.displayName ?: value
    }

private fun sourceMonogram(source: String): String {
    when (source) {
        "네이버 블로그" -> return "N"
        "Threads" -> return "Th"
        "Instagram" -> return "Ig"
    }
    return String(Character.toChars(source.trim().codePointAt(0))).uppercase()
}

@Composable
private fun ListFailure(
    message: String,
    onRetry: () -> Unit,
    canRetry: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(message, color = MaterialTheme.colorScheme.error)
        Button(
            onClick = onRetry,
            enabled = canRetry,
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
        ) {
            Text("목록 다시 시도")
        }
    }
}

@Composable
private fun DetailFailureContent(
    message: String,
    onRetry: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StatusMessage(message, color = MaterialTheme.colorScheme.error)
        Button(
            onClick = onRetry,
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
        ) {
            Text("상세 다시 시도")
        }
    }
}

@Composable
internal fun DiscardEditDialog(
    onDiscard: () -> Unit,
    onKeepEditing: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onKeepEditing,
        title = { Text("변경 내용을 버릴까요?") },
        text = { Text("저장하지 않은 제목과 메모는 되돌릴 수 없어요.") },
        confirmButton = {
            TextButton(
                onClick = onDiscard,
                modifier = Modifier.testTag("edit-discard"),
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text("버리기")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onKeepEditing,
                modifier = Modifier.testTag("edit-keep"),
            ) {
                Text("계속 수정")
            }
        },
    )
}

@Composable
private fun DetailMoreMenu(
    item: LibraryItemDetail,
    enabled: Boolean,
    onBeginEdit: () -> Unit,
    onBeginDelete: () -> Unit,
) {
    var expanded by rememberSaveable(item.id) { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { expanded = true },
            enabled = enabled,
            modifier = Modifier.testTag("detail-more"),
        ) {
            Icon(Icons.Outlined.MoreVert, contentDescription = "더보기")
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            DropdownMenuItem(
                text = { Text("제목·메모 수정") },
                onClick = {
                    expanded = false
                    onBeginEdit()
                },
                enabled = item.version != null,
            )
            DropdownMenuItem(
                text = {
                    Text(
                        text = "링크 삭제",
                        color = MaterialTheme.colorScheme.error,
                    )
                },
                onClick = {
                    expanded = false
                    onBeginDelete()
                },
                enabled = item.version != null,
                modifier = Modifier.testTag("delete-item"),
            )
        }
    }
}

@Composable
private fun DetailContent(
    detail: LibraryDetailState.Loaded,
    edit: LibraryEditUiState?,
    delete: LibraryDeleteUiState?,
    onOpenOriginal: (String) -> Unit,
    onEditTitleChange: (String) -> Unit,
    onEditNoteChange: (String) -> Unit,
    onSaveEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onLoadLatest: () -> Unit,
    onConfirmAgain: () -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    onLoadLatestDelete: () -> Unit,
) {
    val item = detail.item
    var showSavedContent by rememberSaveable(item.id) { mutableStateOf(false) }
    var showProcessingDetails by rememberSaveable(item.id) { mutableStateOf(false) }
    val deleteStatus = delete?.status
    if (
        deleteStatus is LibraryDeleteStatus.Confirming ||
        deleteStatus is LibraryDeleteStatus.ReadyToConfirm
    ) {
        val reviewingConflict = deleteStatus is LibraryDeleteStatus.ReadyToConfirm
        AlertDialog(
            onDismissRequest = onCancelDelete,
            title = {
                Text(if (reviewingConflict) "최신 내용 삭제 확인" else "링크를 삭제할까요?")
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (reviewingConflict) {
                        Text("다른 변경이 있어 최신 내용을 확인했어요. 삭제하려면 다시 확인해 주세요.")
                    }
                    Text("저장된 링크와 앱에 올린 첨부 파일이 삭제되며 되돌릴 수 없어요.")
                    Text("휴대전화에 있는 원본 파일은 삭제하지 않아요.")
                    Text("오프라인에서는 연결된 뒤 삭제되며, 그전까지 링크가 보일 수 있어요.")
                }
            },
            confirmButton = {
                Button(
                    onClick = onConfirmDelete,
                    modifier = Modifier.testTag("confirm-item-delete"),
                    shape = MaterialTheme.shapes.small,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("삭제")
                }
            },
            dismissButton = {
                TextButton(onClick = onCancelDelete) {
                    Text("취소")
                }
            },
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (edit != null) {
            EditContent(
                edit = edit,
                onTitleChange = onEditTitleChange,
                onNoteChange = onEditNoteChange,
                onSave = onSaveEdit,
                onCancel = onCancelEdit,
                onLoadLatest = onLoadLatest,
                onConfirmAgain = onConfirmAgain,
            )
            return@Column
        }

        if (detail.isCached) {
            Text(
                text = "마지막 동기화 · ${detail.fetchedAt?.let(::formatCachedAt) ?: "시각 확인 불가"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val sourceAndDate = listOfNotNull(
            sourceDisplayName(item.source),
            formatLibraryDate(item.createdAt)?.let { "$it 저장" },
        )
        if (sourceAndDate.isNotEmpty()) {
            Text(
                text = sourceAndDate.joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SelectionContainer {
            Text(
                text = item.displayTitle?.takeUnless(String::isBlank) ?: item.url,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
        }
        DetailValueIfPresent("메모", item.note)
        CategorySummary(
            names = item.categoryRefs.mapNotNull { it.name?.takeUnless(String::isBlank) },
        )
        SelectionContainer {
            Text(
                text = item.url,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            onClick = { onOpenOriginal(item.url) },
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
        ) {
            Text("원문 열기")
        }

        if (item.version == null) {
            Text(
                text = "최신 정보를 불러온 뒤 수정하거나 삭제할 수 있어요.",
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (delete != null) {
            DeleteStatusContent(
                delete = delete,
                onLoadLatest = onLoadLatestDelete,
            )
        }

        val hasSavedContent = listOf(
            item.userTitle,
            item.fetchedTitle,
            item.description,
            item.sharedText,
            item.bodyText,
        ).any { !it.isNullOrBlank() }
        if (hasSavedContent) {
            TextButton(onClick = { showSavedContent = !showSavedContent }) {
                Text(if (showSavedContent) "저장된 내용 접기" else "저장된 내용 보기")
            }
            if (showSavedContent) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    DetailValueIfPresent("내가 정한 제목", item.userTitle)
                    DetailValueIfPresent("가져온 제목", item.fetchedTitle)
                    DetailValueIfPresent("설명", item.description)
                    DetailValueIfPresent("공유된 글", item.sharedText)
                    DetailValueIfPresent("본문", item.bodyText)
                }
            }
        }

        processingProblems(item.metadataState, item.ocrState).forEach { problem ->
            Text(
                text = problem,
                color = MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.SemiBold,
            )
        }
        TextButton(onClick = { showProcessingDetails = !showProcessingDetails }) {
            Text(if (showProcessingDetails) "처리 정보 접기" else "처리 정보 보기")
        }
        if (showProcessingDetails) {
            NoticeBox(MaterialTheme.colorScheme.surfaceContainerLow) {
                Text(
                    text = "처리 정보",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text("링크 정보 · ${metadataStateLabel(item.metadataState)}")
                Text("이미지 글자 · ${ocrStateLabel(item.ocrState)}")
                Text("자동 분류 · ${classificationStateLabel(item.classificationState)}")
                Text("검색 준비 · ${cueStateLabel(item.cueState)}")
            }
        }
    }
}

@Composable
private fun DeleteStatusContent(
    delete: LibraryDeleteUiState,
    onLoadLatest: () -> Unit,
) {
    NoticeBox(MaterialTheme.colorScheme.errorContainer) {
        Text(
            text = "링크 삭제",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onErrorContainer,
        )
        when (val status = delete.status) {
            LibraryDeleteStatus.Confirming -> Unit
            LibraryDeleteStatus.Queuing -> LoadingMessage("삭제를 준비하고 있어요.")
            is LibraryDeleteStatus.Queued -> Text(
                "삭제를 준비했어요. 연결되면 동기화합니다.",
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            is LibraryDeleteStatus.Failed -> Text(
                status.message,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            is LibraryDeleteStatus.Blocked -> {
                Text(
                    if (status.reason == LibraryBlockReason.VERSION_CONFLICT) {
                        "다른 변경이 먼저 저장됐어요. 최신 내용을 확인한 뒤 다시 삭제해 주세요."
                    } else {
                        "삭제 대기 시간이 지나 최신 내용을 다시 확인해야 해요."
                    },
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Button(
                    onClick = onLoadLatest,
                    modifier = Modifier.fillMaxWidth().testTag("review-item-delete"),
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text("최신 내용 확인")
                }
            }
            is LibraryDeleteStatus.LoadingLatest -> LoadingMessage(
                "최신 내용을 확인하고 있어요.",
            )
            is LibraryDeleteStatus.ReadyToConfirm -> Unit
        }
        delete.error?.let { message ->
            Text(message, color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}

@Composable
private fun EditContent(
    edit: LibraryEditUiState,
    onTitleChange: (String) -> Unit,
    onNoteChange: (String) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onLoadLatest: () -> Unit,
    onConfirmAgain: () -> Unit,
) {
    val issues = remember(edit.form) { validateLibraryEditForm(edit.form) }
    val canEdit = edit.status.allowsEditing()

    NoticeBox(MaterialTheme.colorScheme.surfaceContainerLow, spacing = 12.dp) {
        OutlinedTextField(
            value = edit.form.title,
            onValueChange = onTitleChange,
            enabled = canEdit,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("edit-title"),
            label = { Text("제목 (선택 사항)") },
            supportingText = {
                Text("${edit.form.title.codePointLength()} / $LIBRARY_TITLE_MAX_CODE_POINTS")
            },
            isError = issues.any { it.field == LibraryFormField.TITLE },
            singleLine = true,
        )
        OutlinedTextField(
            value = edit.form.note,
            onValueChange = onNoteChange,
            enabled = canEdit,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("edit-note"),
            label = { Text("메모 (선택 사항)") },
            supportingText = {
                Text("${edit.form.note.codePointLength()} / $LIBRARY_NOTE_MAX_CODE_POINTS")
            },
            isError = issues.any { it.field == LibraryFormField.NOTE },
            minLines = 3,
            maxLines = 7,
        )
        issues.forEach { issue ->
            Text(issue.message, color = MaterialTheme.colorScheme.error)
        }

        when (val status = edit.status) {
            LibraryEditStatus.Idle -> Unit
            LibraryEditStatus.Queuing -> LoadingMessage("변경 사항을 저장하고 있어요.")
            is LibraryEditStatus.Invalid -> status.issues.forEach { issue ->
                if (issue !in issues) Text(issue.message, color = MaterialTheme.colorScheme.error)
            }

            is LibraryEditStatus.Queued -> StatusMessage(
                text = "변경 사항을 저장했어요. 연결되면 동기화합니다.",
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )

            is LibraryEditStatus.Failed -> StatusMessage(
                text = status.message,
                color = MaterialTheme.colorScheme.error,
            )

            is LibraryEditStatus.Blocked -> {
                Text(
                    text = if (status.reason == LibraryBlockReason.VERSION_CONFLICT) {
                        "변경 충돌"
                    } else {
                        "수정 요청 만료"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    if (status.reason == LibraryBlockReason.VERSION_CONFLICT) {
                        "다른 변경이 먼저 저장됐어요. 자동으로 덮어쓰지 않습니다."
                    } else {
                        "저장 대기 시간이 지나 최신 내용을 먼저 확인해야 해요."
                    },
                )
                DraftComparison(edit.form, latest = null)
                Button(
                    onClick = onLoadLatest,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text("최신 내용 확인")
                }
            }

            is LibraryEditStatus.LoadingLatest -> {
                DraftComparison(edit.form, latest = null)
                LoadingMessage("최신 내용을 불러오고 있어요.")
            }

            is LibraryEditStatus.ReadyToConfirm -> {
                Text(
                    text = if (status.reason == LibraryBlockReason.VERSION_CONFLICT) {
                        "변경 충돌 비교"
                    } else {
                        "변경 사항 다시 확인"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.error,
                )
                DraftComparison(edit.form, status.latest)
                Text("최신 내용과 비교한 뒤 변경 사항을 다시 저장해 주세요.")
                Button(
                    onClick = onConfirmAgain,
                    enabled = issues.isEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text("다시 저장")
                }
            }

            is LibraryEditStatus.Saved -> {
                StatusMessage(
                    text = status.message,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        edit.latestError?.let { message ->
            StatusMessage(message, color = MaterialTheme.colorScheme.error)
        }

        if (canEdit) {
            Button(
                onClick = onSave,
                enabled = issues.isEmpty(),
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.small,
            ) {
                Text("변경 사항 저장")
            }
            TextButton(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("수정 취소")
            }
        }
    }
}

@Composable
private fun DraftComparison(form: LibraryEditForm, latest: LibraryItemDetail?) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("내가 저장하려던 제목", fontWeight = FontWeight.SemiBold)
        SelectionContainer { Text(form.title.ifEmpty { "삭제" }) }
        Text("내가 저장하려던 메모", fontWeight = FontWeight.SemiBold)
        SelectionContainer { Text(form.note.ifEmpty { "삭제" }) }
        if (latest != null) {
            HorizontalDivider()
            Text("최신 제목", fontWeight = FontWeight.SemiBold)
            SelectionContainer { Text(latest.userTitle?.takeUnless(String::isEmpty) ?: "없음") }
            Text("최신 메모", fontWeight = FontWeight.SemiBold)
            SelectionContainer { Text(latest.note?.takeUnless(String::isEmpty) ?: "없음") }
        }
    }
}

@Composable
private fun DetailValue(label: String, value: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, fontWeight = FontWeight.SemiBold)
        SelectionContainer {
            Text(value?.takeUnless(String::isBlank) ?: "없음")
        }
    }
}

@Composable
private fun DetailValueIfPresent(label: String, value: String?) {
    value?.takeUnless(String::isBlank)?.let {
        DetailValue(label, it)
    }
}

@Composable
private fun CategorySummary(names: List<String>) {
    if (names.isEmpty()) return
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text = names.joinToString(" · "),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun processingProblems(metadataState: String?, ocrState: String?): List<String> = buildList {
    if (metadataState == "failed") add("링크 정보를 가져오지 못했어요.")
    if (ocrState == "failed") add("이미지에서 글자를 읽지 못했어요.")
}

private fun metadataStateLabel(state: String?): String = when (state) {
    "queued", "running" -> "가져오는 중"
    "ready" -> "완료"
    "partial" -> "일부만 가져옴"
    "unsupported" -> "가져올 수 없음"
    "failed" -> "실패"
    else -> "확인 중"
}

private fun ocrStateLabel(state: String?): String = when (state) {
    "ready" -> "완료"
    "not_requested" -> "해당 없음"
    "failed" -> "실패"
    else -> "확인 중"
}

private fun classificationStateLabel(state: String?): String = when (state) {
    "pending" -> "정리 중"
    "automatic" -> "자동 정리됨"
    "manual" -> "직접 정리됨"
    "unclassified" -> "분류 없음"
    else -> "확인 중"
}

private fun cueStateLabel(state: String?): String = when (state) {
    "pending" -> "준비 중"
    "missing", "limited" -> "메모 보완 가능"
    "available" -> "완료"
    else -> "확인 중"
}

private fun OutboxState.queueMessage(): String = when (this) {
    OutboxState.PENDING -> "동기화 대기 중"
    OutboxState.RUNNING -> "동기화 중"
    OutboxState.RETRY -> "연결되면 다시 동기화"
    OutboxState.WAITING_LOGIN -> "로그인 후 동기화"
    OutboxState.FAILED -> "동기화 실패"
    OutboxState.CONFLICT -> "변경 충돌"
    OutboxState.EXPIRED -> "다시 확인 필요"
    OutboxState.SAVED -> "동기화 완료"
}

private fun OutboxEntry.queueMessage(): String {
    if (method != "DELETE") return state.queueMessage()
    return when (state) {
        OutboxState.PENDING -> "삭제 동기화 대기 중"
        OutboxState.RUNNING -> "삭제 동기화 중"
        OutboxState.RETRY -> "연결되면 다시 동기화"
        OutboxState.WAITING_LOGIN -> "로그인 후 동기화"
        OutboxState.FAILED -> "삭제하지 못했어요"
        OutboxState.CONFLICT -> "최신 내용 확인 필요"
        OutboxState.EXPIRED -> "다시 확인 필요"
        OutboxState.SAVED -> "삭제 완료"
    }
}

private fun formatLibraryDate(timestamp: String?): String? = timestamp
    ?.takeUnless(String::isBlank)
    ?.let { value ->
        runCatching {
            val instant = Instant.from(DateTimeFormatter.ISO_DATE_TIME.parse(value))
            DateTimeFormatter.ofPattern("yyyy.MM.dd")
                .withZone(ZoneId.systemDefault())
                .format(instant)
        }.getOrNull()
    }
