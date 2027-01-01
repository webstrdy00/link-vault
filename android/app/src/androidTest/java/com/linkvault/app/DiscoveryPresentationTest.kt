package com.linkvault.app

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import com.linkvault.app.discovery.DiscoveryAvailability
import com.linkvault.app.discovery.DiscoveryCategory
import com.linkvault.app.discovery.DiscoveryFilterInput
import com.linkvault.app.discovery.DiscoveryQueryPreparation
import com.linkvault.app.discovery.DiscoverySource
import com.linkvault.app.discovery.DiscoveryUiState
import com.linkvault.app.discovery.SearchFilterSheet
import com.linkvault.app.discovery.prepareDiscoveryQuery
import com.linkvault.app.ui.VaultTheme
import java.io.File
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DiscoveryPresentationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun filterFooterStaysVisibleAndOnlyValidApplyDismisses() {
        var applyCount = 0
        var dismissCount = 0

        compose.setContent {
            var state by remember { mutableStateOf(filterTestState()) }
            VaultTheme {
                SearchFilterSheet(
                    state = state,
                    onDismiss = { dismissCount += 1 },
                    onSubmit = {
                        applyCount += 1
                        val issues = when (
                            val preparation = prepareDiscoveryQuery(
                                state.filters,
                                ZoneId.of(state.displayZoneId),
                            )
                        ) {
                            is DiscoveryQueryPreparation.Invalid -> preparation.issues
                            is DiscoveryQueryPreparation.Valid -> emptyList()
                        }
                        state = state.copy(filterIssues = issues)
                    },
                    onCategorySelected = { id ->
                        state = state.copy(filters = state.filters.copy(categoryId = id))
                    },
                    recentCategoryIds = listOf("removed", "test-category-11"),
                    onUnclassifiedChange = {},
                    onSourceSelected = {},
                    onDateFromChange = { value ->
                        state = state.copy(
                            filters = state.filters.copy(dateFrom = value),
                            filterIssues = emptyList(),
                        )
                    },
                    onDateToChange = {},
                    onAliasesChange = {},
                    onNeedsCuesChange = {},
                    onClearFilters = {},
                )
            }
        }

        compose.onNodeWithTag("search-filter-apply", useUnmergedTree = true)
            .assertIsDisplayed()
        captureFilterSheet()

        compose.onNodeWithText("테스트 분류 11 (11)").assertIsDisplayed()
        compose.onNodeWithText("테스트 분류 18 (18)").assertDoesNotExist()
        compose.onNodeWithText("분류 전체 보기 (18)").performClick()
        compose.onNodeWithText("테스트 분류 18 (18)").performScrollTo().performClick()
        compose.onNodeWithText("분류 접기").performScrollTo().performClick()
        compose.onNodeWithText("테스트 분류 18 (18)").assertIsSelected().assertIsDisplayed()
        compose.onNodeWithText("테스트 분류 11 (11)").assertIsDisplayed()
        compose.onNodeWithText("테스트 분류 10 (10)").assertDoesNotExist()
        compose.onNodeWithText("출처").assertIsDisplayed()
        compose.onNodeWithTag("search-filter-apply", useUnmergedTree = true).assertIsDisplayed()

        compose.onNodeWithTag("search-date-from", useUnmergedTree = true)
            .performScrollTo()
            .performTextReplacement("invalid-date")
        compose.onNodeWithTag("search-filter-apply", useUnmergedTree = true)
            .assertIsDisplayed()
            .performClick()
        compose.onNodeWithText("날짜는 YYYY-MM-DD 형식으로 입력해 주세요.")
            .performScrollTo()
            .assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(1, applyCount)
            assertEquals(0, dismissCount)
        }

        compose.onNodeWithTag("search-date-from", useUnmergedTree = true)
            .performScrollTo()
            .performTextReplacement("2026-09-01")
        compose.onNodeWithTag("search-filter-apply", useUnmergedTree = true)
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle {
            assertEquals(2, applyCount)
            assertEquals(1, dismissCount)
        }
    }

    private fun captureFilterSheet() {
        val bitmap = compose.onNodeWithTag("search-filter-sheet", useUnmergedTree = true)
            .captureToImage()
            .asAndroidBitmap()
        val output = File(
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "design-v2-filters.png",
        )
        output.outputStream().use { stream ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
        }
    }

    private fun filterTestState(): DiscoveryUiState = DiscoveryUiState(
        availability = DiscoveryAvailability.Ready,
        displayZoneId = "Asia/Seoul",
        filters = DiscoveryFilterInput(source = DiscoverySource.ALL),
        categories = (1..18).map { index ->
            DiscoveryCategory(
                id = "test-category-$index",
                name = "테스트 분류 $index",
                kind = "custom",
                itemCount = index,
            )
        },
        categoryCount = 18,
        unclassifiedCount = 7,
        isSearchLoading = false,
        isCategoriesLoading = false,
    )
}
