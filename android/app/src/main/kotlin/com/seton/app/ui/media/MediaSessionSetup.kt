package com.seton.app.ui.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.dropUnlessResumed
import com.seton.app.R
import com.seton.app.ui.settings.Body
import com.seton.app.ui.settings.SecondaryButton
import com.seton.app.ui.settings.SetupCard
import com.seton.app.ui.settings.SetupGuide
import com.seton.app.ui.settings.Step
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
    val context = LocalContext.current
    SetupGuide(R.string.media_guide) {
        Supporting(R.string.media_guide_body)
        Step(1, R.string.media_guide_try)
        Step(2, R.string.media_guide_allow)
        Step(3, R.string.media_guide_return)
        SecondaryButton(R.string.app_info_open) { context.openAppInfo() }
        Supporting(R.string.media_guide_missing)
    }
}
