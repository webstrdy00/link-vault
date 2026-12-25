package com.linkvault.app.privacy

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.linkvault.app.R
import com.linkvault.app.ui.NestedTopBar
import com.linkvault.app.ui.SectionTitle

@Composable
fun PrivacyScreen(
    onBack: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    BackHandler(onBack = onBack)

    Column(modifier = Modifier.fillMaxSize().testTag("privacy-screen")) {
        NestedTopBar(
            title = stringResource(R.string.privacy_title),
            navigationLabel = stringResource(R.string.privacy_back),
            onNavigate = onBack,
            navigationTag = "privacy-back",
            titleTag = "privacy-title",
        )
        HorizontalDivider()
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.privacy_status),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            PrivacySection(R.string.privacy_operator_title) {
                PrivacyText(R.string.privacy_operator)
                TextButton(
                    onClick = { onOpenExternalUrl("mailto:$SUPPORT_EMAIL") },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("privacy-contact-email"),
                ) {
                    Text(stringResource(R.string.privacy_contact_email))
                }
            }
            PrivacySection(R.string.privacy_data_title) {
                PrivacyText(R.string.privacy_data)
                PrivacyText(R.string.privacy_data_warning)
            }
            PrivacySection(R.string.privacy_providers_title) {
                PrivacyText(R.string.privacy_providers)
            }
            PrivacySection(R.string.privacy_retention_title) {
                PrivacyText(R.string.privacy_deletion)
                PrivacyText(R.string.privacy_retention_targets)
                PrivacyText(R.string.privacy_retention_records)
                PrivacyText(R.string.privacy_retention_backups)
            }
            PrivacySection(R.string.privacy_requests_title) {
                PrivacyText(R.string.privacy_requests)
            }
            PrivacySection(R.string.privacy_unresolved_title) {
                PrivacyText(R.string.privacy_unresolved)
            }
            HorizontalDivider()
            TextButton(
                onClick = { onOpenExternalUrl("https://linkfilebox.com/privacy/") },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("privacy-web-link"),
            ) {
                Text(stringResource(R.string.privacy_web_link))
            }
            TextButton(
                onClick = { onOpenExternalUrl("https://linkfilebox.com/account-deletion/") },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("privacy-deletion-link"),
            ) {
                Text(stringResource(R.string.privacy_deletion_link))
            }
        }
    }
}

private const val SUPPORT_EMAIL = "support@linkfilebox.com"

@Composable
private fun PrivacySection(
    @StringRes title: Int,
    content: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle(stringResource(title))
        content()
    }
}

@Composable
private fun PrivacyText(@StringRes text: Int) {
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.bodyMedium,
    )
}
