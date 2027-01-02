package com.seton.app.ui.sync

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.seton.app.R
import com.seton.app.core.SyncBackend
import com.seton.app.sync.PairingField
import com.seton.app.sync.PairingForm
import com.seton.app.sync.PairingProblem
import com.seton.app.sync.PrivateCa
import com.seton.app.sync.SignIn
import com.seton.app.ui.settings.Body
import com.seton.app.ui.settings.SecondaryButton
import com.seton.app.ui.settings.SetupGuide
import com.seton.app.ui.settings.Supporting
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** The server, to confirm after scanning or to fill in, and what it takes to connect to it. */
@Composable
internal fun Details(state: PairUiState, insets: PaddingValues, viewModel: PairViewModel) {
    val form = state.form
    FormColumn(insets) {
        when {
            form.scanned -> ConfirmServer(form)
            form.saved != null -> EnterServer(state, viewModel) { Body(R.string.pair_edit_body) }
            else -> EnterServer(state, viewModel) { EnterKeys(state, viewModel) }
        }
        if (form.backend == SyncBackend.WebDav) SignInCard(state, viewModel)
        CertificateCard(state, viewModel)
        if (state.problems.isNotEmpty()) Problem(R.string.pair_fix, Modifier.padding(horizontal = 16.dp))
        state.refused?.let { reason ->
            Column(Modifier.padding(horizontal = 16.dp)) {
                Problem(R.string.pair_refused)
                Text(reason, style = MaterialTheme.typography.bodySmall)
            }
        }
        Button(viewModel::pair, Modifier.fillMaxWidth(), enabled = !state.pairing) {
            Text(
                stringResource(
                    when {
                        state.pairing -> R.string.pair_working
                        form.saved != null -> R.string.pair_save
                        else -> R.string.pair_confirm
                    },
                ),
            )
        }
    }
}

@Composable
private fun ConfirmServer(form: PairingForm) {
    SyncCard(R.string.pair_confirm_title) {
        Text(form.server.displayAddress(), style = MaterialTheme.typography.headlineSmall)
        Fact(R.string.sync_backend, stringResource(form.backend.label()))
        Fact(R.string.sync_mailbox, form.mailboxId, code = true)
        if (form.backend == SyncBackend.Relay) Supporting(R.string.pair_relay_key)
        Body(R.string.pair_confirm_body)
    }
}

@Composable
private fun EnterServer(
    state: PairUiState,
    viewModel: PairViewModel,
    content: @Composable ColumnScope.() -> Unit,
) {
    val form = state.form
    SyncCard(R.string.sync_server) {
        Choice(
            SyncBackend.entries,
            form.backend,
            { it.label() },
        ) { backend -> viewModel.edit { it.copy(backend = backend).withServer(it.server) } }
        Field(
            form.server,
            { value -> viewModel.edit { it.withServer(value) } },
            R.string.pair_server_label,
            problem = when (state.problems[PairingField.Server]) {
                PairingProblem.Missing -> R.string.pair_server_missing
                PairingProblem.NotHttps -> R.string.pair_server_http
                PairingProblem.Invalid -> R.string.pair_server_invalid
                null -> null
            },
            placeholder = R.string.pair_server_hint,
            keyboard = KeyboardType.Uri,
        )
        if (form.backend == SyncBackend.Relay) Supporting(R.string.pair_relay_key)
        content()
    }
}

/** What a pairing code would have brought. */
@Composable
private fun EnterKeys(state: PairUiState, viewModel: PairViewModel) {
    val form = state.form
    Field(
        form.mailboxId,
        { value -> viewModel.edit { it.copy(mailboxId = value) } },
        R.string.sync_mailbox,
        problem = state.problem(PairingField.Mailbox, R.string.pair_mailbox_invalid),
        code = true,
    )
    Field(
        form.syncKey,
        { value -> viewModel.edit { it.copy(syncKey = value) } },
        R.string.pair_key_label,
        problem = state.problem(PairingField.SyncKey, R.string.pair_key_invalid),
        hint = R.string.pair_key_secret,
        secret = true,
        code = true,
    )
    Field(
        form.keyEpoch,
        { value -> viewModel.edit { it.copy(keyEpoch = value) } },
        R.string.pair_epoch_label,
        problem = state.problem(PairingField.KeyEpoch, R.string.pair_epoch_invalid),
        hint = R.string.pair_epoch_hint,
        keyboard = KeyboardType.Number,
    )
}

@Composable
private fun SignInCard(state: PairUiState, viewModel: PairViewModel) {
    val form = state.form
    SyncCard(R.string.pair_sign_in) {
        Choice(
            SignIn.entries,
            form.signIn,
            {
                when (it) {
                    SignIn.Password -> R.string.pair_sign_in_password
                    SignIn.Token -> R.string.pair_sign_in_token
                    SignIn.None -> R.string.pair_sign_in_none
                }
            },
        ) { signIn -> viewModel.edit { it.copy(signIn = signIn, secret = "") } }
        if (form.signIn == SignIn.None) return@SyncCard
        if (form.signIn == SignIn.Password) {
            Field(
                form.username,
                { value -> viewModel.edit { it.copy(username = value) } },
                R.string.pair_username,
                problem = state.problem(PairingField.Username, R.string.pair_required),
                keyboard = KeyboardType.Email,
            )
        }
        Field(
            form.secret,
            { value -> viewModel.edit { it.copy(secret = value) } },
            if (form.signIn == SignIn.Password) R.string.pair_password else R.string.pair_token,
            problem = state.problem(PairingField.Secret, R.string.pair_required),
            hint = R.string.pair_keep_secret.takeIf { form.keepsSecret },
            secret = true,
            imeAction = ImeAction.Done,
        )
        Supporting(R.string.pair_sign_in_body)
    }
}

@Composable
private fun CertificateCard(state: PairUiState, viewModel: PairViewModel) {
    val form = state.form
    val isSet = form.certificate.isNotBlank() || form.pin.isNotBlank()
    val pinned = form.scanned && form.pin.isNotBlank()
    SyncCard(R.string.pair_private) {
        // A fingerprint from the code has to be seen before pairing, so it isn't folded away.
        if (pinned) {
            Fact(R.string.pair_pin_label, form.pin, code = true)
            Supporting(R.string.pair_pin_scanned)
        }
        if (form.trustDropped) Problem(R.string.pair_private_dropped)
        SetupGuide(
            R.string.pair_private_summary,
            summary = R.string.pair_private_set.takeIf { isSet },
            openNow = state.problems.keys.any { it == PairingField.Certificate || it == PairingField.Pin },
        ) {
            Supporting(R.string.pair_private_body)
            Authority(state, viewModel)
            if (!pinned) {
                Field(
                    form.pin,
                    { value -> viewModel.edit { it.copy(pin = value) } },
                    R.string.pair_pin_label,
                    problem = state.problem(PairingField.Pin, R.string.pair_pin_invalid),
                    hint = R.string.pair_pin_hint,
                    code = true,
                    imeAction = ImeAction.Done,
                    maxLines = 3,
                )
            }
        }
    }
}

/** A field for the certificate until it has one, then whose it is. */
@Composable
private fun Authority(state: PairUiState, viewModel: PairViewModel) {
    val resolver = LocalContext.current.contentResolver
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { file ->
        file?.let { viewModel.importCertificate(resolver, it) }
    }
    val certificate = state.form.certificate
    val ca = remember(certificate) { PrivateCa.parse(certificate.toByteArray()) }
    if (ca != null) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Fact(R.string.pair_ca_label, ca.name)
            val expired = ca.expires < Instant.now()
            val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
                .format(ca.expires.atZone(ZoneId.systemDefault()))
            Text(
                stringResource(if (expired) R.string.pair_ca_expired else R.string.pair_ca_expires, date),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.run { if (expired) error else onSurfaceVariant },
            )
            TextButton({ viewModel.edit { it.copy(certificate = "") } }) {
                Text(stringResource(R.string.pair_ca_remove))
            }
        }
    } else {
        // File managers disagree on the type of a .pem or .crt file.
        SecondaryButton(R.string.pair_ca_import) { open.launch(arrayOf("*/*")) }
        Field(
            certificate,
            { value -> viewModel.edit { it.copy(certificate = value) } },
            R.string.pair_ca_label,
            problem = R.string.pair_ca_invalid.takeIf { PairingField.Certificate in state.problems },
            code = true,
            maxLines = 5,
        )
    }
}

private fun PairUiState.problem(field: PairingField, invalid: Int): Int? = when (problems[field]) {
    null -> null
    PairingProblem.Missing -> R.string.pair_required
    else -> invalid
}

@Composable
private fun <T> Choice(options: List<T>, selected: T, label: (T) -> Int, onSelect: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                option == selected,
                { onSelect(option) },
                SegmentedButtonDefaults.itemShape(index, options.size),
            ) { Text(stringResource(label(option))) }
        }
    }
}
