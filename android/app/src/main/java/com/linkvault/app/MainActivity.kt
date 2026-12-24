package com.linkvault.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.linkvault.app.attachment.IncomingImageCaptureException
import com.linkvault.app.attachment.IncomingImageCaptureFailure
import com.linkvault.app.auth.AccountScreen
import com.linkvault.app.capture.CaptureInput
import com.linkvault.app.capture.InvalidUrlReason
import com.linkvault.app.capture.ParseResult
import com.linkvault.app.discovery.DiscoveryScreen
import com.linkvault.app.library.LibraryScreen
import com.linkvault.app.privacy.PrivacyScreen
import com.linkvault.app.ui.NestedTopBar
import com.linkvault.app.ui.StatusMessage
import com.linkvault.app.ui.VaultTheme
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var capture by mutableStateOf(IncomingCapture())
    private var nextSequence by mutableIntStateOf(0)
    private var imageCaptureError by mutableStateOf<String?>(null)
    private var imageCaptureJob: Job? = null
    private var imageCaptureRevision = 0L
    private var draftTouched = false
    private var recoveryError by mutableStateOf<String?>(null)
    private var handledLogoutGeneration = 0L
    private val app get() = application as LinkVaultApplication
    private val privateSessionStoreViewModel: PrivateSessionStoreViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        val currentLogout = app.logoutGeneration.value
        val staleState = savedInstanceState != null &&
            savedInstanceState.getLong("capture_logout_generation", 0L) != currentLogout
        super.onCreate(if (staleState) null else savedInstanceState)
        enableEdgeToEdge()
        handledLogoutGeneration = currentLogout
        if (staleState) setIntent(Intent(this, MainActivity::class.java))

        capture = readIncomingCapture(intent, sequence = 0)
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (fromHistory && savedInstanceState == null) capture = IncomingCapture()
        if (capture.isExternalShare && !staleState && savedInstanceState == null && !fromHistory) {
            draftTouched = true
            app.persistCapture(capture.text, null)
            receiveIncomingImages(capture)
        } else if (savedInstanceState == null || staleState) {
            lifecycleScope.launch {
                try {
                    val pending = app.outboxRepository.readDraft(LinkVaultApplication.CAPTURE_DRAFT_ID)
                    if (!draftTouched && capture.sequence == 0 && pending != null) {
                        nextSequence += 1
                        capture = IncomingCapture(
                            text = pending.text,
                            selectedUrl = pending.selectedUrl,
                            isRestoredDraft = true,
                            sequence = nextSequence,
                        )
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    recoveryError = "기기에 보관한 입력을 불러오지 못했어요."
                }
            }
        }

        setContent {
            VaultTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppShell(
                        capture = capture,
                        onOpenOriginal = ::openOriginal,
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong("capture_logout_generation", handledLogoutGeneration)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        draftTouched = true
        nextSequence += 1
        capture = readIncomingCapture(intent, sequence = nextSequence)
        app.persistCapture(capture.text, null)
        receiveIncomingImages(capture)
    }

    @Composable
    private fun AppShell(
        capture: IncomingCapture,
        onOpenOriginal: (String) -> String?,
    ) {
        var selectedRootOrdinal by rememberSaveable {
            mutableIntStateOf(RootDestination.LIBRARY.ordinal)
        }
        val selectedRoot = RootDestination.entries[selectedRootOrdinal]
        var showCapture by rememberSaveable { mutableStateOf(capture.isExternalShare) }
        var saveFlowActive by rememberSaveable { mutableStateOf(false) }
        var showPrivacy by rememberSaveable { mutableStateOf(false) }
        var discoveryItemId by rememberSaveable { mutableStateOf<String?>(null) }
        var rootLibraryEntryId by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
        var saveEntryId by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
        var discoveryEntryId by rememberSaveable { mutableStateOf(UUID.randomUUID().toString()) }
        var saveUrl by rememberSaveable { mutableStateOf<String?>(null) }
        var saveSharedText by rememberSaveable { mutableStateOf("") }
        var captureAccepted by rememberSaveable { mutableStateOf(false) }

        var input by rememberSaveable { mutableStateOf(capture.text) }
        var selectedUrl by rememberSaveable { mutableStateOf(capture.selectedUrl) }
        var inputLimitExceeded by rememberSaveable {
            mutableStateOf(capture.text.length > CaptureInput.MAX_INPUT_LENGTH)
        }
        var selectedSharedImageIndex by rememberSaveable {
            mutableStateOf(if (capture.imageUris.size == 1) 0 else null)
        }
        var openError by rememberSaveable { mutableStateOf<String?>(null) }
        var showCaptureHelp by rememberSaveable { mutableStateOf(false) }

        val logoutGeneration by app.logoutGeneration.collectAsState()
        val draftError by app.draftError.collectAsState()
        val incomingImageDraft by app.incomingImageStore.draft.collectAsState()
        val accountSessionState by app.accountClient.sessionState.collectAsState()
        val privateSessionIdentity = PrivateSessionIdentity(
            generation = accountSessionState.generation,
            ownerId = accountSessionState.ownerId,
        )
        val privateViewModelStoreOwner =
            privateSessionStoreViewModel.storeOwnerFor(privateSessionIdentity)
        var routedSessionGeneration by rememberSaveable { mutableStateOf<Long?>(null) }
        var routedSessionOwner by rememberSaveable { mutableStateOf<String?>(null) }

        /** Clears the typed capture once its save request is durable, so it is not offered again. */
        fun discardAcceptedCapture(): Boolean {
            if (!captureAccepted) return false
            captureAccepted = false
            draftTouched = true
            input = ""
            selectedUrl = null
            inputLimitExceeded = false
            openError = null
            app.persistCapture("", null)
            return true
        }

        fun openRoot(destination: RootDestination) {
            discardAcceptedCapture()
            showCapture = false
            saveFlowActive = false
            showPrivacy = false
            discoveryItemId = null
            selectedRootOrdinal = destination.ordinal
        }

        fun leaveSaveFlow() {
            saveFlowActive = false
            if (discardAcceptedCapture()) {
                selectedRootOrdinal = RootDestination.LIBRARY.ordinal
            } else {
                showCapture = true
            }
        }

        fun closePrivateRoutes() {
            val returnToCapture = saveFlowActive && !discardAcceptedCapture()
            saveFlowActive = false
            discoveryItemId = null
            saveUrl = null
            saveSharedText = ""
            rootLibraryEntryId = UUID.randomUUID().toString()
            saveEntryId = UUID.randomUUID().toString()
            discoveryEntryId = UUID.randomUUID().toString()
            if (selectedRoot == RootDestination.DISCOVERY) {
                selectedRootOrdinal = RootDestination.LIBRARY.ordinal
            }
            if (returnToCapture) showCapture = true
        }

        LaunchedEffect(privateSessionIdentity, accountSessionState.initialized) {
            if (!accountSessionState.initialized && privateSessionIdentity.ownerId == null) {
                return@LaunchedEffect
            }
            val previousIdentity = routedSessionGeneration?.let { generation ->
                PrivateSessionIdentity(generation = generation, ownerId = routedSessionOwner)
            }
            val boundaryChanged = if (previousIdentity == null) {
                accountSessionState.initialized && privateSessionIdentity.ownerId == null
            } else {
                previousIdentity.invalidatesPrivateContent(privateSessionIdentity)
            }
            routedSessionGeneration = privateSessionIdentity.generation
            routedSessionOwner = privateSessionIdentity.ownerId
            if (boundaryChanged) closePrivateRoutes()
        }

        LaunchedEffect(logoutGeneration) {
            if (logoutGeneration != handledLogoutGeneration) {
                input = ""
                selectedUrl = null
                closePrivateRoutes()
                inputLimitExceeded = false
                openError = null
                imageCaptureError = null
                imageCaptureRevision += 1
                imageCaptureJob?.cancel()
                imageCaptureJob = null
                selectedSharedImageIndex = null
                draftTouched = true
                nextSequence += 1
                this@MainActivity.capture = IncomingCapture(sequence = nextSequence)
                setIntent(Intent(this@MainActivity, MainActivity::class.java))
                handledLogoutGeneration = logoutGeneration
            }
        }

        LaunchedEffect(capture.sequence) {
            if (capture.sequence > 0) {
                input = capture.text
                selectedUrl = capture.selectedUrl
                inputLimitExceeded = capture.text.length > CaptureInput.MAX_INPUT_LENGTH
                openError = null
                selectedSharedImageIndex = if (capture.imageUris.size == 1) 0 else null
                if (capture.isExternalShare) {
                    captureAccepted = false
                    saveFlowActive = false
                    showPrivacy = false
                    discoveryItemId = null
                    showCapture = true
                }
            }
        }

        val hasCaptureDraft = input.isNotBlank() || incomingImageDraft != null ||
            (capture.isImageShare && capture.imageUris.isNotEmpty())
        val privateRoutesReady =
            !app.accountClient.isConfigured ||
                accountSessionState.initialized || accountSessionState.ownerId != null

        BackHandler(enabled = showCapture || saveFlowActive || discoveryItemId != null) {
            when {
                saveFlowActive -> leaveSaveFlow()
                discoveryItemId != null -> discoveryItemId = null
                showCapture -> showCapture = false
            }
        }

        val snackbarHostState = remember { SnackbarHostState() }
        val snackbarScope = rememberCoroutineScope()
        val openFromLibrary: (String) -> Unit = { url ->
            openError = onOpenOriginal(url)
            openError?.let { message ->
                snackbarScope.launch { snackbarHostState.showSnackbar(message) }
            }
        }
        val consumeIncomingImage: () -> Unit = {
            incomingImageDraft?.id?.let { draftId ->
                lifecycleScope.launch {
                    app.incomingImageStore.consume(draftId)
                }
            }
            // The shared image now belongs to an item; stop offering the same share again.
            this@MainActivity.capture =
                this@MainActivity.capture.copy(imageUris = emptyList(), isImageShare = false)
            setIntent(Intent(this@MainActivity, MainActivity::class.java))
        }
        val openSaveFlow: (String?, String) -> Unit = { url, sharedText ->
            saveEntryId = UUID.randomUUID().toString()
            saveUrl = url
            saveSharedText = sharedText
            captureAccepted = false
            showCapture = false
            showPrivacy = false
            discoveryItemId = null
            saveFlowActive = true
        }

        val openCapture: () -> Unit = {
            saveFlowActive = false
            showPrivacy = false
            discoveryItemId = null
            showCapture = true
        }
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                Column {
                    if (!showCapture && !saveFlowActive && !showPrivacy &&
                        discoveryItemId == null && hasCaptureDraft
                    ) {
                        DraftResumeBar(onResume = { showCapture = true })
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.background,
                        tonalElevation = 0.dp,
                    ) {
                        RootNavigationItem(
                            selected = !showCapture && !saveFlowActive &&
                                discoveryItemId == null && selectedRoot == RootDestination.LIBRARY,
                            label = "보관함",
                            image = Icons.AutoMirrored.Outlined.List,
                            testTag = "root-library",
                            onClick = { openRoot(RootDestination.LIBRARY) },
                        )
                        RootNavigationItem(
                            selected = !showCapture && !saveFlowActive &&
                                discoveryItemId == null && selectedRoot == RootDestination.DISCOVERY,
                            label = "검색",
                            image = Icons.Outlined.Search,
                            testTag = "root-discovery",
                            onClick = { openRoot(RootDestination.DISCOVERY) },
                        )
                        RootNavigationItem(
                            selected = !showCapture && !saveFlowActive &&
                                discoveryItemId == null && selectedRoot == RootDestination.ACCOUNT,
                            label = "설정",
                            image = Icons.Outlined.Settings,
                            testTag = "root-account",
                            onClick = { openRoot(RootDestination.ACCOUNT) },
                        )
                    }
                }
            },
        ) { contentPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding)
                    .consumeWindowInsets(contentPadding)
                    .centeredContentWidth(),
            ) {
                when {
                    showCapture -> CaptureContent(
                        capture = capture,
                        input = input,
                        selectedUrl = selectedUrl,
                        inputLimitExceeded = inputLimitExceeded,
                        selectedSharedImageIndex = selectedSharedImageIndex,
                        incomingImageImported = incomingImageDraft != null,
                        openError = openError,
                        persistenceError = draftError ?: recoveryError,
                        showHelp = showCaptureHelp,
                        onToggleHelp = { showCaptureHelp = !showCaptureHelp },
                        onInputChange = { newValue ->
                            draftTouched = true
                            input = newValue
                            selectedUrl = null
                            inputLimitExceeded = newValue.length > CaptureInput.MAX_INPUT_LENGTH
                            openError = null
                            app.persistCapture(newValue, null)
                        },
                        onUrlSelected = { url ->
                            selectedUrl = url
                            openError = null
                            draftTouched = true
                            app.persistCapture(input, url)
                        },
                        onImageSelected = { index ->
                            selectedSharedImageIndex = index
                            imageCaptureError = null
                        },
                        onImportImage = { index ->
                            capture.imageUris.getOrNull(index)?.let(::copyIncomingImage)
                        },
                        imageError = imageCaptureError,
                        onAttachImportedImage = { url, sharedText ->
                            openSaveFlow(url, sharedText)
                        },
                        onClear = {
                            draftTouched = true
                            input = ""
                            selectedUrl = null
                            inputLimitExceeded = false
                            openError = null
                            app.persistCapture("", null)
                        },
                        onOpenOriginal = { url -> openError = onOpenOriginal(url) },
                        onSave = openSaveFlow,
                        onClose = { showCapture = false },
                    )

                    saveFlowActive ->
                        PrivateRoute(privateRoutesReady, privateViewModelStoreOwner) {
                            LibraryScreen(
                                client = app.accountClient,
                                outbox = app.outboxRepository,
                                attachments = app.attachmentRepository,
                                entryId = saveEntryId,
                                initialUrl = saveUrl,
                                sharedText = saveSharedText,
                                incomingImageUri = incomingImageDraft?.uri,
                                onIncomingImageConsumed = consumeIncomingImage,
                                onBack = { leaveSaveFlow() },
                                onSaveAcceptedChange = { accepted -> captureAccepted = accepted },
                                onSignIn = { openRoot(RootDestination.ACCOUNT) },
                                onOpenOriginal = openFromLibrary,
                            )
                        }

                    discoveryItemId != null ->
                        PrivateRoute(privateRoutesReady, privateViewModelStoreOwner) {
                            LibraryScreen(
                                client = app.accountClient,
                                outbox = app.outboxRepository,
                                attachments = app.attachmentRepository,
                                entryId = discoveryEntryId,
                                initialUrl = null,
                                sharedText = "",
                                initialItemId = discoveryItemId,
                                incomingImageUri = incomingImageDraft?.uri,
                                onIncomingImageConsumed = consumeIncomingImage,
                                onBack = { discoveryItemId = null },
                                onSignIn = { openRoot(RootDestination.ACCOUNT) },
                                onOpenOriginal = openFromLibrary,
                            )
                        }

                    selectedRoot == RootDestination.LIBRARY ->
                        PrivateRoute(privateRoutesReady, privateViewModelStoreOwner) {
                            LibraryScreen(
                                client = app.accountClient,
                                outbox = app.outboxRepository,
                                attachments = app.attachmentRepository,
                                entryId = rootLibraryEntryId,
                                onAdd = openCapture,
                                initialUrl = null,
                                sharedText = "",
                                incomingImageUri = incomingImageDraft?.uri,
                                onIncomingImageConsumed = consumeIncomingImage,
                                onBack = {},
                                onSignIn = { openRoot(RootDestination.ACCOUNT) },
                                onDiscover = { openRoot(RootDestination.DISCOVERY) },
                                onOpenOriginal = openFromLibrary,
                            )
                        }

                    selectedRoot == RootDestination.DISCOVERY ->
                        PrivateRoute(privateRoutesReady, privateViewModelStoreOwner) {
                            DiscoveryScreen(
                                client = app.accountClient,
                                outbox = app.outboxRepository,
                                onBack = { openRoot(RootDestination.LIBRARY) },
                                onSignIn = { openRoot(RootDestination.ACCOUNT) },
                                onOpenItem = { itemId ->
                                    discoveryEntryId = UUID.randomUUID().toString()
                                    discoveryItemId = itemId
                                },
                            )
                        }

                    else -> if (showPrivacy) {
                        PrivacyScreen(
                            onBack = { showPrivacy = false },
                            onOpenExternalUrl = openFromLibrary,
                        )
                    } else {
                        AccountScreen(
                            client = app.accountClient,
                            outbox = app.outboxRepository,
                            onOpenPrivacy = { showPrivacy = true },
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun CaptureContent(
        capture: IncomingCapture,
        input: String,
        selectedUrl: String?,
        inputLimitExceeded: Boolean,
        selectedSharedImageIndex: Int?,
        incomingImageImported: Boolean,
        openError: String?,
        persistenceError: String?,
        showHelp: Boolean,
        onToggleHelp: () -> Unit,
        onInputChange: (String) -> Unit,
        onUrlSelected: (String) -> Unit,
        onImageSelected: (Int) -> Unit,
        onImportImage: (Int) -> Unit,
        imageError: String?,
        onAttachImportedImage: (String?, String) -> Unit,
        onClear: () -> Unit,
        onOpenOriginal: (String) -> Unit,
        onSave: (String?, String) -> Unit,
        onClose: () -> Unit,
    ) {
        val parsed = remember(input) { CaptureInput.parse(input) }
        val targetUrl = when {
            parsed.urls.size == 1 -> parsed.urls.single()
            selectedUrl != null && selectedUrl in parsed.urls -> selectedUrl
            else -> null
        }
        val validationMessage = when {
            inputLimitExceeded || parsed.inputTooLong ->
                "입력은 최대 ${CaptureInput.MAX_INPUT_LENGTH}자까지 확인할 수 있습니다. 내용을 줄여 주세요."
            parsed.rejected.any { it.reason == InvalidUrlReason.TOO_LONG } ->
                "URL은 최대 ${CaptureInput.MAX_URL_LENGTH}자까지 사용할 수 있습니다. 주소를 줄이거나 다른 원문 URL을 입력하세요."
            input.isBlank() -> "HTTP 또는 HTTPS 원문 URL이 포함된 텍스트를 입력하거나 붙여 넣으세요."
            parsed.urls.isEmpty() && parsed.rejected.isNotEmpty() ->
                "웹 주소 형식이 올바르지 않습니다. 사용자 정보가 없는 HTTP/HTTPS URL인지 확인하세요."
            parsed.urls.isEmpty() ->
                "HTTP 또는 HTTPS 원문 URL을 찾지 못했습니다. 원문 주소를 직접 입력해 주세요."
            parsed.rejected.isNotEmpty() ->
                "유효하지 않은 주소는 제외했습니다. 아래 후보를 확인하세요."
            else -> null
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
                .testTag("capture-screen"),
        ) {
            NestedTopBar(
                title = if (capture.isRestoredDraft && input.isNotBlank()) {
                    "링크 저장 · 이어쓰기"
                } else {
                    "링크 저장"
                },
                navigationLabel = "링크 저장 닫기",
                navigationIcon = Icons.Outlined.Close,
                navigationTag = "capture-close",
                onNavigate = onClose,
            )
            CaptureForm(
                capture = capture,
                input = input,
                parsed = parsed,
                targetUrl = targetUrl,
                validationMessage = validationMessage,
                inputLimitExceeded = inputLimitExceeded,
                selectedSharedImageIndex = selectedSharedImageIndex,
                incomingImageImported = incomingImageImported,
                openError = openError,
                persistenceError = persistenceError,
                showHelp = showHelp,
                onToggleHelp = onToggleHelp,
                onInputChange = onInputChange,
                onUrlSelected = onUrlSelected,
                onImageSelected = onImageSelected,
                onImportImage = onImportImage,
                imageError = imageError,
                onAttachImportedImage = onAttachImportedImage,
                onClear = onClear,
                onOpenOriginal = onOpenOriginal,
                onSave = onSave,
            )
        }
    }

    @Composable
    private fun CaptureForm(
        capture: IncomingCapture,
        input: String,
        parsed: ParseResult,
        targetUrl: String?,
        validationMessage: String?,
        inputLimitExceeded: Boolean,
        selectedSharedImageIndex: Int?,
        incomingImageImported: Boolean,
        openError: String?,
        persistenceError: String?,
        showHelp: Boolean,
        onToggleHelp: () -> Unit,
        onInputChange: (String) -> Unit,
        onUrlSelected: (String) -> Unit,
        onImageSelected: (Int) -> Unit,
        onImportImage: (Int) -> Unit,
        imageError: String?,
        onAttachImportedImage: (String?, String) -> Unit,
        onClear: () -> Unit,
        onOpenOriginal: (String) -> Unit,
        onSave: (String?, String) -> Unit,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "제목·메모 없이 링크부터 보관하세요. 저장 후 공개 정보를 자동으로 가져오며, 사이트에 따라 제한될 수 있어요.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onToggleHelp) {
                Text(if (showHelp) "저장 방법 닫기" else "저장 방법 보기")
            }
            if (showHelp) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Text(
                        text = "링크를 확인하고 ‘다음’을 누른 뒤, 이어지는 화면에서 저장하세요. 원문 열기는 저장하지 않고 브라우저로 이동합니다.",
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            if (capture.isImageShare) {
                if (capture.imageUris.isEmpty()) {
                    Text(
                        text = "공유한 이미지를 불러올 수 없어요. 원래 앱에서 다시 공유해 주세요.",
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text(
                        text = "이미지 ${capture.imageUris.size}개를 받았습니다.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (capture.imageUris.size > 1) {
                    Text(
                        text = "가져올 이미지 하나를 선택하세요. 선택하기 전에는 이미지를 복사하지 않습니다.",
                        fontWeight = FontWeight.SemiBold,
                    )
                    Column(
                        modifier = Modifier.selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        capture.imageUris.indices.forEach { index ->
                            ChoiceRow(
                                text = "이미지 ${index + 1}",
                                selected = selectedSharedImageIndex == index,
                                onSelect = { onImageSelected(index) },
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = { selectedSharedImageIndex?.let(onImportImage) },
                        enabled = selectedSharedImageIndex != null,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text("선택한 이미지 가져오기")
                    }
                }
            }

            imageError?.let { message ->
                StatusMessage(text = message, color = MaterialTheme.colorScheme.error)
            }

            if (incomingImageImported) {
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    shape = MaterialTheme.shapes.medium,
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "공유 이미지를 임시로 가져왔습니다.",
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text("원본은 변경하지 않았습니다. 가져온 이미지는 24시간 동안 임시로 보관됩니다.")
                        OutlinedButton(
                            onClick = { onAttachImportedImage(targetUrl, input) },
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text("공유 이미지를 첨부할 항목 선택")
                        }
                    }
                }
            }

            OutlinedTextField(
                value = input,
                onValueChange = onInputChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("공유 텍스트 또는 원문 URL") },
                minLines = 3,
                maxLines = 8,
                isError = inputLimitExceeded || parsed.inputTooLong ||
                    (input.isNotBlank() && parsed.urls.isEmpty()),
                supportingText = validationMessage?.let { message ->
                    { Text(message) }
                },
            )

            persistenceError?.let { message ->
                StatusMessage(text = message, color = MaterialTheme.colorScheme.error)
            }

            if (parsed.urls.isNotEmpty()) {
                HorizontalDivider()
                Text(
                    text = "URL 후보 ${parsed.urls.size}개",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (parsed.urls.size > 1) {
                    if (targetUrl == null) {
                        Text(
                            text = "보관하거나 열 원문 URL 하나를 선택하세요.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Column(
                        modifier = Modifier.selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        parsed.urls.forEach { url ->
                            ChoiceRow(
                                text = url,
                                selected = targetUrl == url,
                                onSelect = { onUrlSelected(url) },
                            )
                        }
                    }
                } else {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Text(
                            text = parsed.urls.single(),
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }

            openError?.let { message ->
                StatusMessage(text = message, color = MaterialTheme.colorScheme.error)
            }

            Button(
                onClick = { onSave(targetUrl, input) },
                enabled = targetUrl != null && !inputLimitExceeded && !parsed.inputTooLong,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("capture-save"),
                shape = MaterialTheme.shapes.small,
            ) {
                Text("다음")
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = onClear,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("입력 지우기")
                }
                TextButton(
                    onClick = { targetUrl?.let(onOpenOriginal) },
                    enabled = targetUrl != null && !inputLimitExceeded && !parsed.inputTooLong,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("원문 열기")
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    /** Radio row: the whole row is one selectable target, and the selection is visible without color alone. */
    @Composable
    private fun ChoiceRow(
        text: String,
        selected: Boolean,
        onSelect: () -> Unit,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .selectable(
                    selected = selected,
                    role = Role.RadioButton,
                    onClick = onSelect,
                ),
            color = if (selected) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
            border = if (selected) {
                BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
            } else {
                BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            },
            shape = MaterialTheme.shapes.medium,
        ) {
            Row(
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected, onClick = null)
                Text(
                    text = text,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 8.dp),
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }

    @Composable
    private fun RowScope.RootNavigationItem(
        selected: Boolean,
        label: String,
        image: ImageVector,
        testTag: String,
        onClick: () -> Unit,
    ) {
        NavigationBarItem(
            selected = selected,
            onClick = onClick,
            icon = { Icon(image, contentDescription = null) },
            label = {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                )
            },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                selectedTextColor = MaterialTheme.colorScheme.onSurface,
                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                indicatorColor = MaterialTheme.colorScheme.primary,
            ),
            modifier = Modifier.testTag(testTag),
        )
    }

    @Composable
    private fun DraftResumeBar(onResume: () -> Unit) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .centeredContentWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "작성 중인 링크가 있어요.",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = onResume) { Text("이어쓰기") }
            }
        }
    }

    @Composable
    private fun PrivateRoute(
        ready: Boolean,
        owner: androidx.lifecycle.ViewModelStoreOwner,
        content: @Composable () -> Unit,
    ) {
        if (!ready) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                StatusMessage("로그인 상태를 확인하고 있어요.")
            }
            return
        }
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
            content()
        }
    }

    private fun receiveIncomingImages(incoming: IncomingCapture) {
        imageCaptureRevision += 1
        imageCaptureJob?.cancel()
        imageCaptureJob = null
        imageCaptureError = null
        if (incoming.isImageShare && incoming.imageUris.size == 1) {
            copyIncomingImage(incoming.imageUris.single())
        }
    }

    private fun copyIncomingImage(uri: Uri) {
        imageCaptureRevision += 1
        val revision = imageCaptureRevision
        imageCaptureJob?.cancel()
        imageCaptureError = null
        val expectedGeneration = app.incomingImageStore.generation()
        imageCaptureJob = lifecycleScope.launch {
            try {
                app.incomingImageStore.capture(uri, expectedGeneration)
                if (revision == imageCaptureRevision) imageCaptureError = null
            } catch (error: CancellationException) {
                throw error
            } catch (error: IncomingImageCaptureException) {
                if (revision == imageCaptureRevision &&
                    error.reason != IncomingImageCaptureFailure.STALE_CAPTURE
                ) {
                    imageCaptureError = incomingImageErrorMessage(error.reason)
                }
            } catch (_: Exception) {
                if (revision == imageCaptureRevision) {
                    imageCaptureError = "공유 이미지를 앱의 임시 보관소에 저장하지 못했어요."
                }
            }
        }
    }

    private fun incomingImageErrorMessage(reason: IncomingImageCaptureFailure): String =
        when (reason) {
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
            IncomingImageCaptureFailure.STALE_CAPTURE -> ""
        }

    private fun openOriginal(url: String): String? = try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        null
    } catch (_: ActivityNotFoundException) {
        "이 링크를 열 수 있는 앱이 없어요."
    } catch (_: SecurityException) {
        "보안 설정 때문에 이 링크를 열 수 없어요."
    }

    private fun readIncomingCapture(intent: Intent?, sequence: Int): IncomingCapture {
        if (intent == null) return IncomingCapture(sequence = sequence)

        val action = intent.action
        val isExternalShare = action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE
        if (!isExternalShare) return IncomingCapture(sequence = sequence)

        val mimeType = intent.type.orEmpty()
        val isImageShare = mimeType.startsWith("image/", ignoreCase = true)
        val sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        val subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()?.trim().orEmpty()
        val whitespace = Regex("\\s+")
        val subjectAlreadyIncluded = " ${sharedText.replace(whitespace, " ")} ".contains(
            " ${subject.replace(whitespace, " ")} ",
        )
        val receivedText = when {
            subject.isBlank() || subjectAlreadyIncluded -> sharedText
            sharedText.isBlank() -> subject
            else -> "$subject\n$sharedText"
        }
        return IncomingCapture(
            text = receivedText,
            imageUris = if (isImageShare) readSharedImageUris(intent) else emptyList(),
            isImageShare = isImageShare,
            isExternalShare = true,
            sequence = sequence,
        )
    }

    @Suppress("DEPRECATION")
    private fun readSharedImageUris(intent: Intent): List<Uri> {
        val uris = buildList {
            intent.clipData?.let { clipData ->
                repeat(clipData.itemCount) { index ->
                    clipData.getItemAt(index).uri?.let { uri -> add(uri) }
                }
            }
            when (intent.action) {
                Intent.ACTION_SEND_MULTIPLE ->
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris ->
                        addAll(uris)
                    }
                Intent.ACTION_SEND ->
                    intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uri -> add(uri) }
                else -> Unit
            }
        }
        return uris.distinctBy { uri -> uri.toString() }
    }
}

/** Keeps lines readable and controls within reach on tablets; phones are narrower than this. */
private val CONTENT_MAX_WIDTH = 640.dp

private fun Modifier.centeredContentWidth(): Modifier =
    wrapContentWidth(Alignment.CenterHorizontally)
        .widthIn(max = CONTENT_MAX_WIDTH)
        .fillMaxWidth()

private enum class RootDestination {
    LIBRARY,
    DISCOVERY,
    ACCOUNT,
}

private data class IncomingCapture(
    val text: String = "",
    val selectedUrl: String? = null,
    val imageUris: List<Uri> = emptyList(),
    val isImageShare: Boolean = false,
    val isExternalShare: Boolean = false,
    val isRestoredDraft: Boolean = false,
    val sequence: Int = 0,
)

internal data class PrivateSessionIdentity(
    val generation: Long,
    val ownerId: String?,
) {
    fun invalidatesPrivateContent(next: PrivateSessionIdentity): Boolean =
        ownerId != null && (ownerId != next.ownerId || generation != next.generation)
}
