package com.seton.app.ui.media

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.dropUnlessResumed
import com.seton.app.R
import com.seton.app.ui.settings.Body
import com.seton.app.ui.settings.SecondaryButton
import com.seton.app.ui.settings.SetupCard
import com.seton.app.ui.settings.Supporting

/** Everything about media timestamps. Only in Settings, so that nothing else asks for this. */
@Composable
internal fun MediaSessionSetup(enabled: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    SetupCard(
        R.string.media_title,
        on = enabled,
        status = if (enabled) R.string.media_enabled else R.string.media_off,
        spokenStatus = R.string.media_status,
        modifier = modifier,
    ) {
        Body(if (enabled) R.string.media_enabled_body else R.string.media_off_body)
        Column(
            Modifier.padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(R.string.media_why), style = MaterialTheme.typography.labelLarge)
            Body(R.string.media_privacy)
        }
        if (enabled) {
            SecondaryButton(R.string.media_manage) { context.openNotificationAccess() }
        } else {
            Supporting(R.string.media_optional)
            Button(dropUnlessResumed { context.openNotificationAccess() }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.media_enable))
            }
            RestrictedSettingsGuide()
        }
    }
}

/** Android 13 and later keep notification access from apps installed from a file until this is done. */
@Composable
private fun RestrictedSettingsGuide() {
    // Kept while the user is away following the steps.
    var expanded by rememberSaveable { mutableStateOf(false) }
    val state = stringResource(if (expanded) R.string.media_guide_expanded else R.string.media_guide_collapsed)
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
            Text(
                stringResource(R.string.media_guide),
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
            )
            Icon(
                painterResource(R.drawable.ic_next),
                null,
                Modifier.size(20.dp).rotate(turn),
                tint = colors.onSurfaceVariant,
            )
        }
        AnimatedVisibility(expanded) {
            val context = LocalContext.current
            Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Supporting(R.string.media_guide_body)
                Step(1, R.string.media_guide_try)
                Step(2, R.string.media_guide_allow)
                Step(3, R.string.media_guide_return)
                SecondaryButton(R.string.media_app_info) { context.openAppInfo() }
                Supporting(R.string.media_guide_missing)
            }
        }
    }
}

@Composable
private fun Step(number: Int, @StringRes text: Int) {
    Row(
        Modifier.semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            stringResource(R.string.media_guide_step, number),
            Modifier.widthIn(min = 16.dp).alignByBaseline(),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Body(text, Modifier.alignByBaseline())
    }
}
