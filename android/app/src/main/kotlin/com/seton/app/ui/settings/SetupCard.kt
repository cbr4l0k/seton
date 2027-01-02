package com.seton.app.ui.settings

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.dropUnlessResumed
import com.seton.app.R
import com.seton.app.ui.feed.CardShape

/**
 * A card for something that is turned on in Android's settings. [status] is the badge's
 * text, and [spokenStatus] puts it in a sentence for screen readers.
 */
@Composable
internal fun SetupCard(
    @StringRes title: Int,
    on: Boolean,
    @StringRes status: Int,
    @StringRes spokenStatus: Int,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier.fillMaxWidth(), CardShape, MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(title),
                    Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
                val label = stringResource(status)
                StatusBadge(on, label, stringResource(spokenStatus, label))
            }
            content()
        }
    }
}

/** Read aloud when the status changes. */
@Composable
private fun StatusBadge(on: Boolean, label: String, description: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .background(if (on) colors.secondaryContainer else colors.surfaceContainer, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                liveRegion = LiveRegionMode.Polite
            },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (on) {
            Icon(painterResource(R.drawable.ic_check), null, Modifier.size(16.dp), tint = colors.primary)
        } else {
            Box(Modifier.size(8.dp).border(1.5.dp, colors.outline, CircleShape))
        }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (on) colors.onSecondaryContainer else colors.onSurfaceVariant,
        )
    }
}

/**
 * Steps for when something in a card doesn't work, closed until asked for. [summary] is
 * where things stand, shown either way. It also opens when [openNow] becomes true.
 */
@Composable
internal fun SetupGuide(
    @StringRes title: Int,
    @StringRes summary: Int? = null,
    openNow: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Kept while the user is away following the steps.
    var expanded by rememberSaveable { mutableStateOf(openNow) }
    LaunchedEffect(openNow) { if (openNow) expanded = true }
    val state = stringResource(if (expanded) R.string.guide_expanded else R.string.guide_collapsed)
    val turn by animateFloatAsState(if (expanded) -90f else 90f, label = "chevron")
    val colors = MaterialTheme.colorScheme
    Column {
        HorizontalDivider(color = colors.outlineVariant)
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = state }
                .heightIn(min = 48.dp)
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(title), style = MaterialTheme.typography.labelLarge)
                summary?.let { Supporting(it) }
            }
            Icon(
                painterResource(R.drawable.ic_next),
                null,
                Modifier.size(20.dp).rotate(turn),
                tint = colors.onSurfaceVariant,
            )
        }
        AnimatedVisibility(expanded) {
            Column(
                Modifier.padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

/** A step in a [SetupGuide]. A check replaces the number once it is [done]. */
@Composable
internal fun Step(number: Int, @StringRes text: Int, done: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (done) {
            Icon(
                painterResource(R.drawable.ic_check),
                stringResource(R.string.guide_done),
                Modifier.padding(top = 2.dp).size(16.dp),
                tint = colors.primary,
            )
        } else {
            Text(
                stringResource(R.string.guide_step, number),
                Modifier.widthIn(min = 16.dp).alignByBaseline(),
                style = MaterialTheme.typography.labelLarge,
                color = colors.primary,
            )
        }
        Body(text, Modifier.alignByBaseline())
    }
}

/** The quieter button, for a card whose main action is already done or is another button. */
@Composable
internal fun SecondaryButton(@StringRes text: Int, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    OutlinedButton(
        dropUnlessResumed { onClick() },
        modifier.fillMaxWidth(),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.primary),
        border = BorderStroke(1.dp, colors.outline),
    ) {
        Text(stringResource(text))
    }
}

@Composable
internal fun Body(@StringRes text: Int, modifier: Modifier = Modifier) =
    Text(stringResource(text), modifier, style = MaterialTheme.typography.bodyMedium)

@Composable
internal fun Supporting(@StringRes text: Int, modifier: Modifier = Modifier) = Text(
    stringResource(text),
    modifier,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)
