package com.linkvault.app

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.linkvault.app.attachment.AttachmentOcrState
import com.linkvault.app.attachment.AttachmentStage
import com.linkvault.app.attachment.PendingAttachment
import com.linkvault.app.library.DuplicateSave
import com.linkvault.app.library.DuplicateSaveNotice
import com.linkvault.app.library.LibraryCategoryRef
import com.linkvault.app.library.LibraryItemCard
import com.linkvault.app.library.LibraryItemSummary
import com.linkvault.app.library.LibraryRootHeader
import com.linkvault.app.library.OutboxContent
import com.linkvault.app.library.queueDiscardConfirmation
import com.linkvault.app.storage.OutboxEntry
import com.linkvault.app.storage.OutboxState
import com.linkvault.app.ui.VaultTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LibraryPresentationTest {
    @get:Rule
    val compose = createComposeRule()

    private val queued = (1..2).map { n ->
        OutboxEntry(
            requestId = "request-$n",
            ownerId = "owner",
            method = "POST",
            path = "/items",
            payloadJson = """{"title":"링크 $n","url":"https://example.com/$n"}""",
            state = OutboxState.PENDING,
            attemptCount = 0,
            createdAt = 1000L * n,
            expiresAt = 3000L,
            nextAttemptAt = 1000L * n,
        )
    }

    @Composable
    private fun Queue(entries: List<OutboxEntry>, isRootList: Boolean, onDiscard: (String) -> Unit) {
        VaultTheme {
            OutboxContent(
                entries = entries,
                images = emptyList(),
                items = emptyList(),
                detail = null,
                isRootList = isRootList,
                edit = null,
                delete = null,
                onRetry = {},
                onAskDiscard = queueDiscardConfirmation("session", entries, emptyList(), null, onDiscard),
                onAskDiscardImage = {},
                onReconfirmSave = {},
                onLoadLatest = {},
                onLoadLatestDelete = {},
                onOpenItem = null,
            )
        }
    }

    @Test
    fun discardConfirmationSurvivesRotationAndClosesOnceTheRequestStarts() {
        val visible = mutableStateOf(queued)
        val discarded = mutableListOf<String>()
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Queue(visible.value, isRootList = true, onDiscard = discarded::add) }
        compose.onAllNodesWithText("변경 취소")[1].performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("이 요청을 취소할까요?").assertIsDisplayed()
        compose.onAllNodesWithText("example.com/2").assertCountEquals(2)
        compose.onAllNodesWithText("example.com/1").assertCountEquals(1)

        compose.runOnIdle { visible.value = queued.map { it.copy(state = OutboxState.RUNNING) } }
        compose.onNodeWithText("요청 취소").assertDoesNotExist()
        compose.runOnIdle { visible.value = queued }
        compose.onNodeWithText("요청 취소").assertDoesNotExist()

        compose.onAllNodesWithText("변경 취소")[1].performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("요청 취소").performClick()
        compose.runOnIdle { assertEquals(listOf("request-2"), discarded) }
    }

    @Test
    fun discardRequiresConfirmationAndNeverRetargetsAnotherRow() {
        val rows = queued
        val visible = mutableStateOf(rows)
        val discarded = mutableListOf<String>()
        compose.setContent { Queue(visible.value, isRootList = false, onDiscard = discarded::add) }
        compose.onNodeWithText("변경 취소").assertDoesNotExist()
        compose.onNodeWithText("전체 보기").performClick()
        compose.onNodeWithText("링크 1").assertExists()
        compose.onNodeWithText("example.com/2").assertExists()
        compose.onAllNodesWithText("변경 취소")[1].performClick()
        compose.onNodeWithText("유지").performClick()
        compose.runOnIdle { assertTrue(discarded.isEmpty()) }
        compose.onAllNodesWithText("변경 취소")[0].performClick()
        compose.runOnIdle { visible.value = rows.drop(1) }
        compose.onNodeWithText("요청 취소").assertDoesNotExist()
        compose.onNodeWithText("변경 취소").performClick()
        compose.onNodeWithText("요청 취소").performClick()
        compose.runOnIdle { assertEquals(listOf("request-2"), discarded) }
    }

    @Test
    fun rejectedRequestExplainsTheReasonInsteadOfTheStatusCode() {
        val rejected = queued.take(1).map {
            it.copy(
                state = OutboxState.FAILED,
                errorCode = "ITEM_LIMIT_REACHED",
                errorMessage = "요청을 처리하지 못했어요. (HTTP 409)",
            )
        }
        compose.setContent { Queue(rejected, isRootList = true, onDiscard = {}) }
        compose.onNodeWithText("보관 가능한 링크 수를 모두 사용했어요.").assertIsDisplayed()
        compose.onNodeWithText("요청을 처리하지 못했어요. (HTTP 409)").assertDoesNotExist()
    }

    @Test
    fun stoppedImageExplainsTheReasonAndLeadsToItsLink() {
        val image = PendingAttachment(
            operationId = "image-1",
            ownerId = "owner",
            itemId = "item-a",
            baseExpectedVersion = 1L,
            sessionGeneration = 1L,
            localFileName = "image.asset",
            mimeType = "image/png",
            ocrState = AttachmentOcrState.FAILED,
            ocrText = null,
            ocrTruncated = false,
            createdAt = 1000L,
            expiresAt = 3000L,
            stage = AttachmentStage.FAILED,
            reserveRequestId = "reserve-1",
            reserveBodyJson = "{}",
            completeBodyJson = "{}",
            nextRetryAt = 1000L,
            errorCode = "STORAGE_LIMIT_REACHED",
        )
        val opened = mutableListOf<String>()
        val discarded = mutableListOf<String>()
        compose.setContent {
            VaultTheme {
                OutboxContent(
                    entries = emptyList(),
                    images = listOf(image),
                    items = listOf(
                        LibraryItemSummary("item-a", url = "https://example.com/a", displayTitle = "기존 제목"),
                    ),
                    detail = null,
                    isRootList = true,
                    edit = null,
                    delete = null,
                    onRetry = {},
                    onAskDiscard = {},
                    onAskDiscardImage = { discarded += it.operationId },
                    onReconfirmSave = {},
                    onLoadLatest = {},
                    onLoadLatestDelete = {},
                    onOpenItem = opened::add,
                )
            }
        }
        compose.onNodeWithText("동기화 1건").assertIsDisplayed()
        compose.onNodeWithText("기존 제목").assertIsDisplayed()
        compose.onNodeWithText("이미지 저장 용량 한도에 도달했어요.").assertIsDisplayed()
        compose.onNodeWithText("링크 열어 확인").performClick()
        compose.onNodeWithText("변경 취소").performClick()
        compose.runOnIdle {
            assertEquals(listOf("item-a"), opened)
            assertEquals(listOf("image-1"), discarded)
        }
    }

    @Test
    fun duplicateSaveShowsUnsavedTextAndAsksBeforeRemovingIt() {
        var moved = 0
        var removed = 0
        compose.setContent {
            VaultTheme {
                DuplicateSaveNotice(
                    duplicate = DuplicateSave(
                        requestId = "request-1",
                        item = LibraryItemSummary("item-a", url = "https://example.com/a", displayTitle = "기존 제목"),
                        newTitle = null,
                        newNote = "새로 쓴 메모",
                        newSharedText = null,
                    ),
                    onMove = { moved += 1 },
                    onRemove = { removed += 1 },
                )
            }
        }
        compose.onNodeWithText("기존 제목").assertIsDisplayed()
        compose.onNodeWithText("메모: 새로 쓴 메모").assertIsDisplayed()
        compose.onNodeWithText("기존 링크에 옮기기").performClick()
        compose.onNodeWithText("새 내용 지우기").performClick()
        compose.runOnIdle { assertEquals(1 to 0, moved to removed) }
        compose.onNodeWithText("지우기").performClick()
        compose.runOnIdle { assertEquals(1 to 1, moved to removed) }
    }

    @Test
    fun editorialRowKeepsRealMetadataVisibleAndWholeRowOpensDetail() {
        val title =
            "아주 긴 한글 제목도 잘리지 않고 개인 보관함에서 충분히 읽을 수 있어야 합니다 "
                .repeat(4)
                .trim()
        var openedItemId: String? = null

        compose.setContent {
            VaultTheme {
                LibraryItemCard(
                    item = LibraryItemSummary(
                        id = "long-title-item",
                        url = "https://example.com/long-title",
                        displayTitle = title,
                        source = "example.com",
                        noteExcerpt = "나중에 다시 찾기 위한 짧은 메모",
                        categoryRefs = listOf(
                            LibraryCategoryRef(name = "여행"),
                            LibraryCategoryRef(name = "업무·학습"),
                        ),
                        hasAttachment = true,
                        createdAt = "2026-09-20T12:00:00Z",
                    ),
                    onOpenDetail = { openedItemId = it },
                )
            }
        }

        compose.onNodeWithText(title).assertExists()
        compose.onNodeWithText("example.com").assertIsDisplayed()
        compose.onNodeWithText("여행 · 업무·학습").assertIsDisplayed()
        compose.onNodeWithText("첨부 있음").assertIsDisplayed()
        compose.onNodeWithTag("detail-long-title-item")
            .assertHasClickAction()
            .performClick()
        compose.runOnIdle { assertEquals("long-title-item", openedItemId) }
        compose.onAllNodesWithText("원문 열기").assertCountEquals(0)
        compose.onAllNodesWithText("상세").assertCountEquals(0)
    }

    @Test
    fun blankDisplayTitleFallsBackToUrlWithoutAttachmentLabel() {
        val url = "https://example.com/fallback-title"

        compose.setContent {
            VaultTheme {
                LibraryItemCard(
                    item = LibraryItemSummary(
                        id = "fallback-title-item",
                        url = url,
                        displayTitle = "   ",
                        hasAttachment = false,
                    ),
                    onOpenDetail = {},
                )
            }
        }

        compose.onNodeWithText(url).assertTextEquals(url)
        compose.onNodeWithText("첨부 있음").assertDoesNotExist()
    }

    @Test
    fun populatedEditorialLibraryProducesVisualEvidence() {
        val summaries = listOf(
            LibraryItemSummary(
                id = "visual-travel",
                url = "https://blog.example.com/jeju",
                displayTitle = "비 오는 제주에서 가고 싶은 곳",
                source = "naver_blog",
                noteExcerpt = "작은 책방과 조용한 카페. 다음 여행에 다시 보기.",
                categoryRefs = listOf(LibraryCategoryRef(name = "여행")),
                hasAttachment = true,
                createdAt = "2026-09-21T01:15:00Z",
            ),
            LibraryItemSummary(
                id = "visual-design",
                url = "https://threads.example.com/design",
                displayTitle = "좋은 앱은 무엇을 덜어내는가",
                source = "threads",
                noteExcerpt = "검색 화면과 정보 밀도에 관한 디자인 메모.",
                categoryRefs = listOf(LibraryCategoryRef(name = "업무·학습")),
                createdAt = "2026-09-20T08:30:00Z",
            ),
            LibraryItemSummary(
                id = "visual-recipe",
                url = "https://instagram.example.com/pasta",
                displayTitle = "집에서 만드는 토마토 파스타",
                source = "instagram",
                noteExcerpt = "주말 저녁에 만들어 볼 간단한 레시피.",
                categoryRefs = listOf(LibraryCategoryRef(name = "음식·맛집")),
                createdAt = "2026-09-19T11:45:00Z",
            ),
        )

        compose.setContent {
            VaultTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LibraryRootHeader(
                            onRefresh = {},
                            isRefreshing = false,
                            onDiscover = {},
                        )
                        Text(
                            text = "최근 보관한 링크",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        summaries.forEach { item ->
                            LibraryItemCard(item = item, onOpenDetail = {})
                        }
                    }
                }
            }
        }

        compose.onNodeWithText("LinkFileBox").assertExists()
        compose.onNodeWithText("내 보관함").assertExists()
        summaries.forEach { item ->
            compose.onNodeWithText(item.displayTitle!!).assertExists()
        }
        compose.onNodeWithText("네이버 블로그").assertExists()
        compose.onNodeWithText("Threads").assertExists()
        compose.onNodeWithText("Instagram").assertExists()

        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val evidence = File(targetContext.cacheDir, "design-v2-populated.png")
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        evidence.outputStream().use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
    }
}
