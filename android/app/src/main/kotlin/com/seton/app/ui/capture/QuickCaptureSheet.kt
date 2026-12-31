package com.seton.app.ui.capture

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.core.view.HapticFeedbackConstantsCompat
import androidx.core.view.ViewCompat
import com.seton.app.R
import com.seton.app.core.ContextContent
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    var body by rememberSaveable { mutableStateOf(draft.body) }
    var choices by rememberSaveable { mutableStateOf(emptyMap<String, Boolean>()) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    val kept = draft.items.filter { choices[it.key] ?: it.keepByDefault }
    val canSave = !saving && !draft.readingImages && (body.isNotBlank() || kept.isNotEmpty())

    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    fun save() {
        if (!canSave) return
        saving = true
        failed = false
        scope.launch {
            val saved = saveCapture(context, noteId, body, kept)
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
                    if (!saving && (body.isBlank() || body == draft.body)) onDismiss()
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
                    NoteField(body, onChange = { body = it }, enabled = !saving)
                    for (item in draft.items) {
                        ItemRow(
                            item,
                            kept = item in kept,
                            enabled = !saving,
                            onKeptChange = { choices = choices + (item.key to it) },
                        )
                    }
                    if (draft.readingImages) Status(stringResource(R.string.capture_reading_images))
                }
                if (failed) {
                    Status(
                        stringResource(R.string.capture_save_failed),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onReadScreen != null) {
                        TextButton(onReadScreen, enabled = !saving) {
                            Text(stringResource(R.string.capture_read_screen))
                        }
                    }
                    Box(Modifier.weight(1f))
                    TextButton(onDismiss, enabled = !saving) { Text(stringResource(R.string.cancel)) }
                    Button(::save, enabled = canSave) { Text(stringResource(R.string.capture_save)) }
                }
            }
        }
    }
}

@Composable
private fun NoteField(text: String, onChange: (String) -> Unit, enabled: Boolean) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val window = LocalWindowInfo.current
    LaunchedEffect(Unit) {
        focus.requestFocus()
        // The keyboard ignores a window that isn't focused yet, as when an assistant session opens.
        snapshotFlow { window.isWindowFocused }.first { it }
        keyboard?.show()
    }
    TextField(
        value = text,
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
private fun ItemRow(item: CaptureItem, kept: Boolean, enabled: Boolean, onKeptChange: (Boolean) -> Unit) {
    val strength by animateFloatAsState(if (kept) 1f else 0.6f, label = "kept")
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(kept, enabled = enabled, role = Role.Checkbox, onValueChange = onKeptChange)
            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).alpha(strength)) {
            when (item) {
                is CaptureItem.Reference -> Reference(item.content)
                is CaptureItem.Picture -> Picture(item.image)
            }
        }
        Checkbox(kept, onCheckedChange = null, enabled = enabled)
    }
}

/** A quote in serif beside a rule, then where it came from. */
@Composable
private fun Reference(content: ContextContent) {
    val quote = when (content) {
        is ContextContent.Url -> content.quote
        is ContextContent.Source -> content.quote
        else -> null
    }
    val (title, detail) = content.origin()
    Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (quote != null) {
            Box(Modifier.width(2.dp).fillMaxHeight().background(MaterialTheme.colorScheme.primary))
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (quote != null) {
                Text(
                    quote,
                    style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (title != null) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (detail != null) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** A title and a quieter line under it. Either can be missing. */
private fun ContextContent.origin(): Pair<String?, String?> = when (this) {
    is ContextContent.Tag -> label to null
    is ContextContent.Url -> displayLabel to (url.toUri().host?.removePrefix("www.") ?: url)
    is ContextContent.Source -> {
        val position = mediaPositionMs?.let { DateUtils.formatElapsedTime(it / 1000) }
        label to listOfNotNull(mediaArtist, position).joinToString("  ").ifEmpty { null }
    }
    is ContextContent.Image -> null to null
}

@Composable
private fun Picture(image: CapturedImage) {
    val thumbnail by produceState<ImageBitmap?>(null, image) {
        value = withContext(Dispatchers.IO) {
            try {
                image.thumbnail(THUMBNAIL_EDGE).asImageBitmap()
            } catch (_: IOException) {
                null
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        val shape = RoundedCornerShape(8.dp)
        Box(
            Modifier
                .size(48.dp)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
        ) {
            thumbnail?.let {
                Image(it, null, Modifier.fillMaxSize(), Alignment.TopCenter, ContentScale.Crop)
            }
        }
        val name = when (image) {
            is CapturedImage.Screenshot -> R.string.capture_screenshot
            is CapturedImage.Shared -> R.string.capture_image
        }
        Text(stringResource(name), style = MaterialTheme.typography.bodyMedium)
    }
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
private const val THUMBNAIL_EDGE = 192
