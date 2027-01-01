package com.seton.app.ui.assistant

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.dropUnlessResumed
import com.seton.app.R
import com.seton.app.ui.settings.Body
import com.seton.app.ui.settings.SecondaryButton
import com.seton.app.ui.settings.SetupCard
import com.seton.app.ui.settings.Supporting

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
            SecondaryButton(R.string.assistant_change) { context.openAssistantSettings() }
        } else {
            Body(R.string.assistant_steps)
            EnableButton(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun AssistantSurface(active: Boolean, modifier: Modifier, content: @Composable ColumnScope.() -> Unit) =
    SetupCard(
        R.string.assistant_title,
        on = active,
        status = if (active) R.string.assistant_active else R.string.assistant_inactive,
        spokenStatus = R.string.assistant_status,
        modifier = modifier,
        content = content,
    )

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
