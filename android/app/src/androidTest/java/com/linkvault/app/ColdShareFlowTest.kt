package com.linkvault.app

import android.content.Intent
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test

class ColdShareFlowTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun coldSharedSubjectAndSingleUrlSurviveRecreationWithoutSaving() {
        val url = "https://example.com/cold-article"
        val intent = Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
            putExtra(Intent.EXTRA_SUBJECT, "공유한 기사 제목")
        }
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            compose.onNodeWithTag("capture-screen").assertIsDisplayed()
            compose.onNodeWithText("공유 텍스트 또는 원문 URL")
                .assertTextContains("공유한 기사 제목\n$url")
            compose.onNodeWithTag("capture-save").performScrollTo().assertIsEnabled()
            scenario.recreate()
            compose.onNodeWithTag("capture-screen").assertIsDisplayed()
            compose.onNodeWithText("공유 텍스트 또는 원문 URL")
                .assertTextContains("공유한 기사 제목\n$url")
            compose.onNodeWithText("URL 후보 1개").assertExists()
            compose.onNodeWithTag("capture-save").performScrollTo().assertIsEnabled()
        }
    }

    @Test
    fun coldSubjectOnlyShareStillExtractsUrl() {
        val url = "https://example.com/subject-only"
        val intent = Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, url)
        }
        ActivityScenario.launch<MainActivity>(intent).use {
            compose.onNodeWithText("공유 텍스트 또는 원문 URL").assertTextContains(url)
            compose.onNodeWithText("URL 후보 1개").assertExists()
            compose.onNodeWithText("원문 열기").performScrollTo().assertIsEnabled()
        }
    }

    @Test
    fun initialShareAndSelectedLinkSurviveRecreation() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "https://example.com/first https://example.com/second")
        }
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            compose.onNodeWithTag("capture-screen").assertIsDisplayed()
            compose.onNodeWithText("원문 열기").performScrollTo().assertIsNotEnabled()
            compose.onNodeWithText("https://example.com/second").performScrollTo().performClick()
            scenario.recreate()
            compose.onNodeWithText("URL 후보 2개").assertExists()
            compose.onNodeWithText("원문 열기").performScrollTo().assertIsEnabled()
        }
    }

    @Test
    fun coldImageShareWithoutUrlCannotOpenOriginal() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "image/jpeg"
        }
        ActivityScenario.launch<MainActivity>(intent).use {
            compose.onNodeWithTag("capture-screen").assertIsDisplayed()
            compose.onNodeWithText("공유한 이미지를 불러올 수 없어요. 원래 앱에서 다시 공유해 주세요.", substring = true).assertExists()
            compose.onNodeWithText("원문 열기").performScrollTo().assertIsNotEnabled()
        }
    }
}
