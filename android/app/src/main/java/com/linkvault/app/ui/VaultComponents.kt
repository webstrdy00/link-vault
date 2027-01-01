package com.linkvault.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

/** Decimal units, matching the byte limits the server reports. */
internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000L -> "%.1f MB".format(bytes / 1_000_000.0)
    bytes >= 1_000L -> "%.1f KB".format(bytes / 1_000.0)
    else -> "$bytes B"
}

/** True on a phone in landscape, where fixed controls and dialogs leave little room for content. */
@Composable
@ReadOnlyComposable
internal fun isCompactHeight(): Boolean = LocalConfiguration.current.screenHeightDp < 480

@Composable
fun CaptureFab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FloatingActionButton(
        onClick = onClick,
        modifier = modifier.testTag("root-capture"),
        shape = MaterialTheme.shapes.medium,
    ) {
        Icon(Icons.Outlined.Add, contentDescription = "링크 저장")
    }
}

internal fun formatCachedAt(timestamp: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(timestamp))

/** Root screen title. Every top-level screen uses the same size and announces itself as a heading. */
@Composable
fun ScreenTitle(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        modifier = modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineMedium,
    )
}

/** Section title inside a screen, exposed to accessibility services as a heading. */
@Composable
fun SectionTitle(
    text: String,
    color: Color = Color.Unspecified,
) {
    Text(
        text = text,
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
        color = color,
    )
}

/**
 * Result or progress message that screen readers announce when it appears or changes,
 * so users learn about a save, queue, or failure without moving focus.
 */
@Composable
fun StatusMessage(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    fontWeight: FontWeight? = null,
) {
    Text(
        text = text,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = color,
        style = style,
        fontWeight = fontWeight,
    )
}

/** Tinted box that groups a notice with its actions. */
@Composable
fun NoticeBox(
    color: Color,
    spacing: Dp = 8.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(color = color, shape = MaterialTheme.shapes.medium) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(spacing),
            content = content,
        )
    }
}

/** Full-width action with a 48dp touch target. */
@Composable
fun LoadingMessage(message: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CircularProgressIndicator(modifier = Modifier.size(24.dp))
        StatusMessage(message)
    }
}

@Composable
fun WideButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
) {
    Button(
        onClick = onClick,
        modifier = modifier.wideAction(),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        colors = colors,
    ) {
        Text(text)
    }
}

@Composable
fun WideTonalButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    FilledTonalButton(
        onClick = onClick,
        modifier = modifier.wideAction(),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(text)
    }
}

@Composable
fun WideOutlinedButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(),
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.wideAction(),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        colors = colors,
    ) {
        Text(text)
    }
}

@Composable
fun WideTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.textButtonColors(),
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.wideAction(),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        colors = colors,
    ) {
        Text(text)
    }
}

private fun Modifier.wideAction(): Modifier = fillMaxWidth().heightIn(min = 48.dp)

/**
 * Single top bar for nested screens. The navigation icon is the only way back,
 * so its label must describe where it goes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NestedTopBar(
    title: String,
    navigationLabel: String,
    onNavigate: () -> Unit,
    navigationIcon: ImageVector = Icons.AutoMirrored.Outlined.ArrowBack,
    navigationTag: String? = null,
    titleTag: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    TopAppBar(
        title = {
            Text(
                text = title,
                modifier = Modifier
                    .semantics { heading() }
                    .then(if (titleTag != null) Modifier.testTag(titleTag) else Modifier),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        navigationIcon = {
            IconButton(
                onClick = onNavigate,
                modifier = if (navigationTag != null) Modifier.testTag(navigationTag) else Modifier,
            ) {
                Icon(navigationIcon, contentDescription = navigationLabel)
            }
        },
        actions = actions,
        windowInsets = WindowInsets(0),
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    )
}
