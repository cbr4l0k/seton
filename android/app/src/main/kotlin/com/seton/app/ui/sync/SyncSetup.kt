package com.seton.app.ui.sync

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.dropUnlessResumed
import com.seton.app.R
import com.seton.app.ui.settings.Body
import com.seton.app.ui.settings.SecondaryButton
import com.seton.app.ui.settings.SetupCard
import com.seton.app.ui.settings.Supporting

/** Sync in Settings: how to start it, or how it is going. */
@Composable
internal fun SyncSetup(state: SyncUiState, onPair: () -> Unit, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val paired = state as? SyncUiState.Paired
    SetupCard(
        R.string.sync_title,
        on = paired != null && paired.trouble == null,
        status = when {
            paired == null -> R.string.sync_off
            paired.trouble != null -> R.string.sync_trouble
            else -> R.string.sync_paired
        },
        spokenStatus = R.string.sync_status,
        modifier = modifier,
    ) {
        if (paired != null) {
            paired.status.serverUrl?.let { Fact(R.string.sync_server, it.displayAddress()) }
            Text(paired.headline(), style = MaterialTheme.typography.bodyMedium)
            SecondaryButton(R.string.sync_open, onClick = onOpen)
        } else {
            Body(R.string.sync_off_body)
            Supporting(R.string.sync_optional)
            Button(dropUnlessResumed { onPair() }, Modifier.fillMaxWidth(), enabled = state is SyncUiState.Unpaired) {
                Text(stringResource(R.string.sync_set_up))
            }
        }
    }
}

/** How sync is going, in a few words. */
@Composable
internal fun SyncUiState.Paired.headline(): String {
    val waiting = status.pendingOutboxCount.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    return when {
        syncing -> stringResource(R.string.sync_syncing)
        trouble != null -> stringResource(trouble.title())
        waiting > 0 -> pluralStringResource(R.plurals.sync_waiting, waiting, waiting)
        lastSynced == null -> stringResource(R.string.sync_never)
        else -> stringResource(R.string.sync_up_to_date)
    }
}

internal fun SyncTrouble.title() = when (this) {
    SyncTrouble.Unreachable -> R.string.sync_unreachable
    SyncTrouble.Refused -> R.string.sync_refused
    SyncTrouble.Broken -> R.string.sync_broken
    SyncTrouble.MustPairAgain -> R.string.sync_pair_again
}

/** Without the `https://` every server has, which leaves more room for what tells them apart. */
internal fun String.displayAddress() = removePrefix("https://").trimEnd('/')
