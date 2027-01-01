package com.seton.app.ui.capture

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.view.HapticFeedbackConstantsCompat
import androidx.core.view.ViewCompat
import com.seton.app.R
import com.seton.app.SetonApplication
import com.seton.app.core.SetonCoreException
import com.seton.app.core.TagVocabulary
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The floating capture card, shared by the assistant and the share sheet. It
 * fills its window: a scrim over the app behind, and the card above the keyboard.
 *
 * It is drawn in place because a Material bottom sheet opens a dialog, which an
 * assistant session has no activity to attach to.
 *
 * [onReadScreen] offers to read the text on the screenshot, if that is possible.
 */
@Composable
internal fun QuickCaptureSheet(
    draft: CaptureDraft,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
    onReadScreen: (() -> Unit)? = null,
) {
    // Fixed up front, so saving again after a failure can't create a second note.
    val noteId = rememberSaveable { UUID.randomUUID().toString() }
    var note by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(draft.body)) }
    val body = note.text
    var tags by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var choices by rememberSaveable { mutableStateOf(emptyMap<String, Boolean>()) }
    // The user's wording of a quote, by item, until they clear it or save.
    var edits by rememberSaveable { mutableStateOf(emptyMap<String, String>()) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    val kept = draft.items.filter { choices[it.key] ?: it.keepByDefault }
        .mapNotNull { it.withQuote(edits[it.key]) }
    // Unticking text that is still being read is how to save without waiting for it.
    val waiting = draft.importingImages || kept.any { it is CaptureItem.Reading }
    val canSave = !saving && !waiting && (body.isNotBlank() || kept.isNotEmpty())
    val noteFocus = remember { FocusRequester() }

    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    val notes = (context.applicationContext as SetonApplication).container.notes
    val vocabulary by produceState<TagVocabulary?>(null) {
        // Without it, tags can still be typed.
        value = try { notes.tagVocabulary() } catch (_: SetonCoreException) { TagVocabulary() }
    }
    val suggestions by produceState(emptyList<TagSuggestion>(), note.text, note.selection, tags, vocabulary) {
        val known = vocabulary ?: return@produceState
        value = try { notes.suggestTags(note, tags, known) } catch (_: SetonCoreException) { emptyList() }
    }
    val typing = note.activeTag()

    fun pick(suggestion: TagSuggestion) {
        // The suggestion can be a keystroke behind, so this goes by what is typed now.
        val token = note.activeTag()
        if (token != null && suggestion.inline) {
            note = note.completeTag(token, suggestion.label)
            return
        }
        if (token != null) note = note.removeTag(token)
        if (tags.none { it.equals(suggestion.label, ignoreCase = true) }) tags = tags + suggestion.label
    }

    fun save() {
        if (!canSave) return
        saving = true
        failed = false
        scope.launch {
            val saved = saveCapture(context, noteId, body, kept, tags)
            saving = false
            failed = !saved
            ViewCompat.performHapticFeedback(
                view,
                if (saved) HapticFeedbackConstantsCompat.CONFIRM else HapticFeedbackConstantsCompat.REJECT,
            )
            if (saved) onSaved()
        }
    }

    // Leaving now would delete shared images while they are being stored.
    if (LocalOnBackPressedDispatcherOwner.current != null) BackHandler(enabled = saving) {}

    // Applied while drawing only, so it never fights the keyboard or late content for layout.
    val entrance = remember { Animatable(0f) }
    LaunchedEffect(Unit) { entrance.animateTo(1f, tween(ENTRANCE_MS)) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = entrance.value }
                .background(Scrim)
                // Back and Cancel already do this for screen readers.
                .clearAndSetSemantics {}
                .clickable(remember { MutableInteractionSource() }, indication = null) {
                    // A stray tap must not throw away writing.
                    if (!saving && edits.isEmpty() && tags.isEmpty() && (body.isBlank() || body == draft.body)) onDismiss()
                }
        )
        Surface(
            Modifier
                .windowInsetsPadding(WindowInsets.displayCutout)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(8.dp)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .graphicsLayer {
                    alpha = entrance.value
                    translationY = (1f - entrance.value) * 48.dp.toPx()
                },
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shadowElevation = 12.dp,
        ) {
            Column {
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    NoteField(note, onChange = { note = it }, enabled = !saving, noteFocus)
                    if (tags.isNotEmpty()) {
                        AttachedTags(tags, enabled = !saving, onRemove = { tags = tags - it })
                    }
                    Column(
                        Modifier.padding(horizontal = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (item in draft.items) {
                            key(item.key) {
                                CaptureItemCard(
                                    item,
                                    edit = edits[item.key],
                                    kept = kept.any { it.key == item.key },
                                    editing = editing == item.key,
                                    enabled = !saving,
                                    onKeptChange = { keep ->
                                        choices = choices + (item.key to keep)
                                        // Ticking a quote that was cleared brings back the original.
                                        if (keep && edits[item.key]?.isBlank() == true) edits = edits - item.key
                                    },
                                    onEditingChange = { open ->
                                        // Closing the field would otherwise drop the keyboard.
                                        if (!open) noteFocus.requestFocus()
                                        editing = item.key.takeIf { open }
                                    },
                                    onEdit = { text ->
                                        edits = edits + (item.key to text)
                                        // Nobody corrects a quote they don't want.
                                        choices = choices + (item.key to true)
                                    },
                                    onReadScreen = onReadScreen,
                                )
                            }
                        }
                    }
                    if (draft.foundNoText) Status(stringResource(R.string.capture_no_text))
                }
                if (failed) {
                    Status(
                        stringResource(R.string.capture_save_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                // While a tag is being typed the row stays, so the card doesn't jump between matches.
                if (suggestions.isNotEmpty() || typing != null) {
                    TagStrip(suggestions, typing?.query.orEmpty(), enabled = !saving, onPick = ::pick)
                }
                Row(
                    Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onDismiss, enabled = !saving) { Text(stringResource(R.string.cancel)) }
                    Button(::save, enabled = canSave) { Text(stringResource(R.string.capture_save)) }
                }
            }
        }
    }
}

@Composable
private fun NoteField(
    note: TextFieldValue,
    onChange: (TextFieldValue) -> Unit,
    enabled: Boolean,
    focus: FocusRequester,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val window = LocalWindowInfo.current
    LaunchedEffect(Unit) {
        focus.requestFocus()
        // The keyboard ignores a window that isn't focused yet, as when an assistant session opens.
        snapshotFlow { window.isWindowFocused }.first { it }
        keyboard?.show()
    }
    TextField(
        value = note,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp).focusRequester(focus),
        // Disabling the field would drop the keyboard and make the card jump.
        readOnly = !enabled,
        textStyle = MaterialTheme.typography.bodyLarge,
        placeholder = {
            Text(stringResource(R.string.capture_hint), style = MaterialTheme.typography.bodyLarge)
        },
        minLines = 2,
        maxLines = 6,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
    )
}

@Composable
private fun Status(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(
        text,
        Modifier.padding(horizontal = 20.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        color = color,
        style = MaterialTheme.typography.bodyMedium,
    )
}

private val Scrim = Color.Black.copy(alpha = 0.4f)
private const val ENTRANCE_MS = 220
