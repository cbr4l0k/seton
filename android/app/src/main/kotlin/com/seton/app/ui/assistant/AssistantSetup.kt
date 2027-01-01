package com.seton.app.ui.assistant

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.dropUnlessResumed
import com.seton.app.R
import com.seton.app.ui.feed.CardShape

/** The short version, above the notes until it is dismissed. */
@Composable
internal fun AssistantCard(active: Boolean, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    AssistantSurface(active, modifier) {
        if (active) {
            Body(R.string.assistant_active_body)
            Supporting(R.string.assistant_how_to_open)
            TextButton(onDismiss, Modifier.align(Alignment.End)) { Text(stringResource(R.string.assistant_got_it)) }
        } else {
            Body(R.string.assistant_card_body)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                EnableButton()
                TextButton(onDismiss) { Text(stringResource(R.string.assistant_not_now)) }
            }
            Supporting(R.string.assistant_card_later)
        }
    }
}

/** Everything about the assistant, for Settings. */
@Composable
internal fun AssistantSetup(active: Boolean, modifier: Modifier = Modifier) {
    AssistantSurface(active, modifier) {
        Body(if (active) R.string.assistant_active_body else R.string.assistant_setup_body)
        Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Captured(R.drawable.ic_link, R.string.assistant_links, R.string.assistant_links_body)
            Captured(R.drawable.ic_quote, R.string.assistant_text, R.string.assistant_text_body)
            Captured(R.drawable.ic_image, R.string.assistant_screenshots, R.string.assistant_screenshots_body)
        }
        Supporting(R.string.assistant_privacy)
        if (active) {
            Supporting(R.string.assistant_how_to_open)
            val context = LocalContext.current
            val colors = MaterialTheme.colorScheme
            OutlinedButton(
                dropUnlessResumed { context.openAssistantSettings() },
                Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.primary),
                border = BorderStroke(1.dp, colors.outline),
            ) {
                Text(stringResource(R.string.assistant_change))
            }
        } else {
            Body(R.string.assistant_steps)
            EnableButton(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun AssistantSurface(active: Boolean, modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), CardShape, MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.assistant_title),
                    Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
                StatusBadge(active)
            }
            content()
        }
    }
}

/** Says whether Seton is the assistant now. Read aloud when that changes. */
@Composable
private fun StatusBadge(active: Boolean) {
    val colors = MaterialTheme.colorScheme
    val label = stringResource(if (active) R.string.assistant_active else R.string.assistant_inactive)
    val description = stringResource(R.string.assistant_status, label)
    Row(
        Modifier
            .background(if (active) colors.secondaryContainer else colors.surfaceContainer, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                liveRegion = LiveRegionMode.Polite
            },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (active) {
            Icon(painterResource(R.drawable.ic_check), null, Modifier.size(16.dp), tint = colors.primary)
        } else {
            Box(Modifier.size(8.dp).border(1.5.dp, colors.outline, CircleShape))
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun EnableButton(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Button(dropUnlessResumed { context.openAssistantSettings() }, modifier) {
        Text(stringResource(R.string.assistant_enable))
    }
}

@Composable
private fun Captured(@DrawableRes icon: Int, @StringRes title: Int, @StringRes body: Int) {
    Row(
        Modifier.semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(painterResource(icon), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Column {
            Text(stringResource(title), style = MaterialTheme.typography.labelLarge)
            Supporting(body)
        }
    }
}

@Composable
private fun Body(@StringRes text: Int) =
    Text(stringResource(text), style = MaterialTheme.typography.bodyMedium)

@Composable
private fun Supporting(@StringRes text: Int) = Text(
    stringResource(text),
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)
