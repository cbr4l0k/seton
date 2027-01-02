package com.seton.app.ui.sync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.text.format.DateUtils
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.lifecycle.viewmodel.compose.viewModel
import com.seton.app.R
import com.seton.app.core.SyncBackend
import com.seton.app.ui.feed.CardShape
import com.seton.app.ui.settings.Body
import com.seton.app.ui.settings.SecondaryButton
import com.seton.app.ui.settings.SetupGuide
import com.seton.app.ui.settings.Supporting

@Composable
fun SyncScreen(
    onClose: () -> Unit,
    onPair: () -> Unit,
    onEditServer: () -> Unit,
    viewModel: SyncViewModel = viewModel(factory = SyncViewModel.Factory),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.syncFirstTime() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }
    // Unlinked: there is nothing left to show here, and Settings has the way back.
    LaunchedEffect(state) { if (state is SyncUiState.Unpaired) onClose() }
    SyncContent(state, onClose, onPair, onEditServer, viewModel::syncNow, viewModel::unlink)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SyncContent(
    state: SyncUiState,
    onClose: () -> Unit,
    onPair: () -> Unit,
    onEditServer: () -> Unit,
    onSync: () -> Unit,
    onUnlink: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.sync_title)) },
                navigationIcon = {
                    IconButton(onClose) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back)) }
                },
            )
        },
    ) { insets ->
        if (state !is SyncUiState.Paired) return@Scaffold
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(insets)
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.trouble != null && !state.syncing) Trouble(state, state.trouble, onPair, onEditServer)
            if (state.trouble != SyncTrouble.MustPairAgain) {
                Progress(state, onSync)
                Server(state, onPair, onEditServer)
                ThisPhone(state)
            }
            Unlink(state, onUnlink)
        }
    }
}

@Composable
private fun Progress(state: SyncUiState.Paired, onSync: () -> Unit) {
    Surface(Modifier.fillMaxWidth(), CardShape, MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                // The trouble is named above this. What matters here is what is still to send.
                val headline = if (state.syncing) state else state.copy(trouble = null)
                Text(headline.headline(), style = MaterialTheme.typography.titleLarge)
                state.lastSynced?.let {
                    Text(
                        stringResource(R.string.sync_last, it.toEpochMilli().asTime()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (state.syncing) LinearProgressIndicator(Modifier.fillMaxWidth())
            val conflicts = state.status.unresolvedConflictCount.toInt()
            if (conflicts > 0) {
                Text(
                    pluralStringResource(R.plurals.sync_conflicts, conflicts, conflicts),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Button(onSync, Modifier.fillMaxWidth(), enabled = !state.syncing && !state.unlinking) {
                Text(stringResource(R.string.sync_now))
            }
            Supporting(R.string.sync_background)
        }
    }
}

@Composable
private fun Trouble(
    state: SyncUiState.Paired,
    trouble: SyncTrouble,
    onPair: () -> Unit,
    onEditServer: () -> Unit,
) {
    val context = LocalContext.current
    val webDav = state.status.backend == SyncBackend.WebDav
    Surface(Modifier.fillMaxWidth(), CardShape, MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(trouble.title()),
                Modifier.semantics {
                    heading()
                    liveRegion = LiveRegionMode.Polite
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Body(
                when (trouble) {
                    SyncTrouble.Unreachable -> R.string.sync_unreachable_body
                    SyncTrouble.Refused ->
                        if (webDav) R.string.sync_refused_webdav_body else R.string.sync_refused_relay_body
                    SyncTrouble.Broken -> R.string.sync_broken_body
                    SyncTrouble.MustPairAgain -> R.string.sync_pair_again_body
                },
            )
            when (trouble) {
                SyncTrouble.Refused ->
                    if (webDav) {
                        SecondaryButton(R.string.sync_change_server, onClick = onEditServer)
                    } else {
                        SecondaryButton(R.string.sync_new_code, onClick = onPair)
                    }
                SyncTrouble.MustPairAgain -> Button(dropUnlessResumed { onPair() }, Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.sync_set_up))
                }
                else -> Unit
            }
            if (!state.detail.isNullOrBlank()) {
                SetupGuide(R.string.sync_details) {
                    SelectionContainer {
                        Text(
                            state.detail,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    SecondaryButton(R.string.sync_copy_details) { context.copy(state.detail) }
                }
            }
        }
    }
}

@Composable
private fun Server(state: SyncUiState.Paired, onPair: () -> Unit, onEditServer: () -> Unit) {
    SyncCard(R.string.sync_server) {
        Fact(R.string.sync_address, state.status.serverUrl.orEmpty().trimEnd('/'))
        state.status.backend?.let { Fact(R.string.sync_backend, stringResource(it.label())) }
        state.username?.let { Fact(R.string.sync_signed_in, it) }
        Fact(
            R.string.sync_certificate,
            when {
                state.privateCa != null && state.pinned ->
                    stringResource(R.string.sync_certificate_both, state.privateCa)
                state.privateCa != null -> stringResource(R.string.sync_certificate_private, state.privateCa)
                state.pinned -> stringResource(R.string.sync_certificate_pinned)
                else -> stringResource(R.string.sync_certificate_public)
            },
        )
        Column {
            SecondaryButton(R.string.sync_change_server, onClick = onEditServer)
            TextButton(dropUnlessResumed { onPair() }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.sync_new_code))
            }
        }
    }
}

@Composable
private fun ThisPhone(state: SyncUiState.Paired) {
    SyncCard(R.string.sync_this_phone) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Fact(R.string.sync_device_id, state.status.deviceId, code = true)
                state.status.mailboxId?.let { Fact(R.string.sync_mailbox, it, code = true) }
            }
        }
    }
}

@Composable
private fun Unlink(state: SyncUiState.Paired, onUnlink: () -> Unit) {
    var asking by rememberSaveable { mutableStateOf(false) }
    val danger = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
    TextButton({ asking = true }, Modifier.fillMaxWidth(), enabled = !state.unlinking, colors = danger) {
        Text(stringResource(if (state.unlinking) R.string.sync_unlinking else R.string.sync_unlink))
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(R.string.sync_unlink_question)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Body(R.string.sync_unlink_body)
                    if (state.status.pendingOutboxCount > 0) Body(R.string.sync_unlink_waiting)
                }
            },
            confirmButton = {
                TextButton(
                    {
                        asking = false
                        onUnlink()
                    },
                    colors = danger,
                ) { Text(stringResource(R.string.sync_unlink_confirm)) }
            },
            dismissButton = { TextButton({ asking = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** "5 minutes ago" on the day itself, then the date and time. */
@Composable
private fun Long.asTime(): String {
    val now = System.currentTimeMillis()
    if (now - this < DateUtils.MINUTE_IN_MILLIS) return stringResource(R.string.sync_just_now)
    return DateUtils.getRelativeDateTimeString(
        LocalContext.current,
        this,
        DateUtils.MINUTE_IN_MILLIS,
        DateUtils.WEEK_IN_MILLIS,
        DateUtils.FORMAT_ABBREV_RELATIVE,
    ).toString()
}

private fun Context.copy(text: String) {
    getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(ClipData.newPlainText(getString(R.string.sync_details), text))
    // Android 13 and later show what was copied themselves.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(this, R.string.sync_copied, Toast.LENGTH_SHORT).show()
    }
}
