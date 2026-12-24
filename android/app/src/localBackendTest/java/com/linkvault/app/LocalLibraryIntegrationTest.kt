package com.linkvault.app

import android.content.Intent
import java.util.Base64
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.logging.LogLevel
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test

/** Opt-in suite: a real local GoTrue session, never a fake Google sign-in. */
class LocalLibraryIntegrationTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private fun awaitText(text: String, substring: Boolean = false, timeoutMillis: Long = 20_000) {
        compose.waitUntil(timeoutMillis = timeoutMillis) {
            compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun clickRoot(tag: String) {
        compose.waitUntil(timeoutMillis = 20_000) {
            compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(tag, useUnmergedTree = true).performClick()
    }

    private fun openSingleSavedItem() {
        val itemCard = androidx.compose.ui.test.SemanticsMatcher("library item card") { node ->
            node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("detail-") == true
        }
        compose.waitUntil(timeoutMillis = 20_000) {
            compose.onAllNodes(itemCard, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(itemCard, useUnmergedTree = true)
            .performScrollTo()
            .performClick()
    }

    @Test
    fun realAuthenticatedSessionSavesAndReloadsOriginal(): Unit = runBlocking {
        check(BuildConfig.DEBUG && BuildConfig.SUPABASE_URL in setOf(
            "http://10.0.2.2:18021",
            "http://127.0.0.1:18021",
        ))
        val arguments = InstrumentationRegistry.getArguments()
        val email = checkNotNull(arguments.getString("fixtureEmail"))
        val password = checkNotNull(arguments.getString("fixturePassword"))
        val fixtureUrl = checkNotNull(arguments.getString("fixtureUrl"))
        // The runner base64url-encodes labels so cmd.exe never sees spaces or Hangul.
        fun decoded(name: String): String? = arguments.getString(name)?.let {
            String(Base64.getUrlDecoder().decode(it), Charsets.UTF_8)
        }
        val expectedTitle = decoded("expectedTitle")
        val metadataLabel = checkNotNull(decoded("metadataLabel"))
        val classificationLabel = checkNotNull(decoded("classificationLabel"))
        val cueLabel = decoded("cueLabel")
        val sessionClient = createSupabaseClient(
            BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_PUBLISHABLE_KEY,
        ) {
            defaultLogLevel = LogLevel.NONE
            install(Auth)
        }
        try {
            ApplicationProvider.getApplicationContext<LinkVaultApplication>().accountClient.signOut()
            sessionClient.auth.awaitInitialization()
            sessionClient.auth.signInWith(Email) {
                this.email = email
                this.password = password
            }
            ApplicationProvider.getApplicationContext<LinkVaultApplication>().accountClient.restoreAccount()
            val intent = Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            ActivityScenario.launch<MainActivity>(intent).use {
                clickRoot("root-account")
                compose.waitUntil(timeoutMillis = 20_000) {
                    compose.onAllNodesWithText("로그인했어요").fetchSemanticsNodes().isNotEmpty() ||
                        compose.onAllNodesWithText("승인 상태 다시 확인").fetchSemanticsNodes().isNotEmpty()
                }
                if (compose.onAllNodesWithText("승인 상태 다시 확인").fetchSemanticsNodes().isNotEmpty()) {
                    compose.onNodeWithText("승인 상태 다시 확인").performScrollTo().performClick()
                }
                awaitText("로그인했어요")
                clickRoot("root-library")
                clickRoot("root-capture")
                compose.onNodeWithText("공유 텍스트 또는 원문 URL").performScrollTo()
                    .performTextReplacement(fixtureUrl)
                compose.onNodeWithTag("capture-save").performScrollTo().performClick()
                awaitText("저장")
                compose.onNodeWithText("제목 (선택 사항)").assertDoesNotExist()
                compose.onNodeWithText("메모 (선택 사항)").assertDoesNotExist()
                compose.onNodeWithText("저장").performScrollTo().assertIsEnabled().performClick()
                awaitText("저장했어요.")
                compose.onNodeWithTag("library-refresh").performClick()
                openSingleSavedItem()
                awaitText("처리 정보 보기")
                compose.onNodeWithText("처리 정보 보기").performScrollTo().performClick()
                awaitText("처리 정보")
                expectedTitle?.let { awaitText(it, substring = true, timeoutMillis = 180_000) }
                awaitText("링크 정보 · $metadataLabel", timeoutMillis = 180_000)
                awaitText("자동 분류 · $classificationLabel", timeoutMillis = 180_000)
                cueLabel?.let { awaitText("검색 준비 · $it", timeoutMillis = 180_000) }
            }
        } finally {
            sessionClient.auth.clearSession()
            sessionClient.close()
        }
    }
}
