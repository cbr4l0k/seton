package com.seton.app.ui.sync

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.seton.app.R
import com.seton.app.core.SyncBackend
import com.seton.app.ui.feed.CardShape
import com.seton.app.ui.settings.Supporting

@Composable
internal fun SyncCard(
    @StringRes title: Int,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier.fillMaxWidth(), CardShape, MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(title),
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
            content()
        }
    }
}

/** A name and its value. [code] is for what is compared letter by letter. */
@Composable
internal fun Fact(@StringRes name: Int, value: String, code: Boolean = false) {
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Supporting(name)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (code) FontFamily.Monospace else null,
        )
    }
}

/** An error, read aloud when it appears. */
@Composable
internal fun Problem(@StringRes text: Int, modifier: Modifier = Modifier) = Text(
    stringResource(text),
    modifier.semantics { liveRegion = LiveRegionMode.Polite },
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.error,
)

@StringRes
internal fun SyncBackend.label() = when (this) {
    SyncBackend.Relay -> R.string.sync_backend_relay
    SyncBackend.WebDav -> R.string.sync_backend_webdav
}

/**
 * A field for an address, a key or a name. None of it is language, so the keyboard neither
 * corrects nor learns it. A [secret] is hidden until the user asks to see it.
 */
@Composable
internal fun Field(
    value: String,
    onValueChange: (String) -> Unit,
    @StringRes label: Int,
    modifier: Modifier = Modifier,
    @StringRes problem: Int? = null,
    @StringRes hint: Int? = null,
    @StringRes placeholder: Int? = null,
    secret: Boolean = false,
    code: Boolean = false,
    enabled: Boolean = true,
    keyboard: KeyboardType = KeyboardType.Password,
    imeAction: ImeAction = ImeAction.Next,
    maxLines: Int = 1,
) {
    var shown by remember { mutableStateOf(false) }
    val type = MaterialTheme.typography
    val text = type.bodyMedium.copy(fontSize = 16.sp, lineHeight = 24.sp)
    // The theme's bodyLarge is serif, for the writer's words.
    MaterialTheme(typography = type.copy(bodyLarge = text)) {
        OutlinedTextField(
            value,
            onValueChange,
            modifier.fillMaxWidth(),
            enabled = enabled,
            textStyle = if (code) text.copy(fontFamily = FontFamily.Monospace, fontSize = 14.sp) else text,
            label = { Text(stringResource(label)) },
            placeholder = placeholder?.let { { Text(stringResource(it)) } },
            trailingIcon = if (secret && value.isNotEmpty()) {
                {
                    TextButton({ shown = !shown }, Modifier.padding(end = 4.dp)) {
                        Text(stringResource(if (shown) R.string.pair_hide else R.string.pair_show))
                    }
                }
            } else {
                null
            },
            supportingText = when {
                problem != null -> ({ Problem(problem) })
                hint != null -> ({ Text(stringResource(hint)) })
                else -> null
            },
            isError = problem != null,
            visualTransformation =
                if (secret && !shown) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = keyboard,
                imeAction = imeAction,
            ),
            singleLine = maxLines == 1,
            maxLines = maxLines,
        )
    }
}
