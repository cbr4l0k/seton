package com.seton.app.ui.tags

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.seton.app.R
import com.seton.app.core.StoredTag
import com.seton.app.ui.editor.normalizeTag

@Composable
internal fun RenameTagDialog(
    dialog: TagDialog,
    onEdit: () -> Unit,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
) {
    val current = dialog.tag.label
    var typed by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(current, TextRange(current.length)))
    }
    val label = normalizeTag(typed.text)?.takeIf { it != current }
    val rename = { if (label != null) onRename(label) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tag_rename_title)) },
        text = {
            OutlinedTextField(
                typed,
                {
                    if (it.text != typed.text) onEdit()
                    typed = it
                },
                Modifier.fillMaxWidth().focusRequester(focus),
                label = { Text(stringResource(R.string.tag_label)) },
                prefix = { Text("#") },
                supportingText = {
                    when (dialog.problem) {
                        null -> Text(dialog.tag.affected(R.plurals.tag_rename_body))
                        TagDialog.Problem.Duplicate -> Problem(R.string.tag_duplicate)
                        TagDialog.Problem.Failed -> Problem(R.string.tag_rename_failed)
                    }
                },
                isError = dialog.problem != null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { rename() }),
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(onClick = rename, enabled = label != null) { Text(stringResource(R.string.tag_rename)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
internal fun DeleteTagDialog(dialog: TagDialog, onDismiss: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tag_delete_title, dialog.tag.label)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(dialog.tag.affected(R.plurals.tag_delete_body))
                if (dialog.problem != null) Problem(R.string.tag_delete_failed)
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDelete,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(stringResource(R.string.delete)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** Read out when it appears. */
@Composable
private fun Problem(@StringRes message: Int) {
    Text(
        stringResource(message),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error,
    )
}

/** What [consequence] says about the notes with this tag, if there are any. */
@Composable
private fun StoredTag.affected(@PluralsRes consequence: Int): String =
    if (useCount == 0L) {
        stringResource(R.string.tag_unused)
    } else {
        pluralStringResource(consequence, noteCount, noteCount)
    }
