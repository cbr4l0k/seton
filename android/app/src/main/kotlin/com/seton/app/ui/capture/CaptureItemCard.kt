package com.seton.app.ui.capture

import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.seton.app.R
import com.seton.app.core.ContextContent
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One captured thing. A filled card goes with the note and an outlined one stays
 * behind. Tapping anywhere on it switches between the two.
 *
 * [edit] is the user's wording of the quote, if they changed it.
 */
@Composable
internal fun CaptureItemCard(
    item: CaptureItem,
    edit: String?,
    kept: Boolean,
    editing: Boolean,
    enabled: Boolean,
    onKeptChange: (Boolean) -> Unit,
    onEditingChange: (Boolean) -> Unit,
    onEdit: (String) -> Unit,
    onReadScreen: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val fill by animateColorAsState(
        if (kept) colors.surfaceContainer else colors.surfaceContainer.copy(alpha = 0f),
        label = "fill",
    )
    val outline by animateColorAsState(
        if (kept) colors.outlineVariant.copy(alpha = 0f) else colors.outlineVariant,
        label = "outline",
    )
    val strength by animateFloatAsState(if (kept || editing) 1f else 0.7f, label = "strength")
    // The icon and the checkbox sit beside the first line, or the middle of a picture.
    val firstLine = if (item is CaptureItem.Picture) 64.dp else 48.dp
    val toggle = Modifier.toggleable(kept, enabled = enabled, role = Role.Checkbox, onValueChange = onKeptChange)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(fill)
            .border(1.dp, outline, CardShape)
            // While the quote is open, a tap that just misses the text must not drop it.
            .then(if (editing) Modifier else toggle)
            .animateContentSize()
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.heightIn(min = firstLine).alpha(strength), contentAlignment = Alignment.Center) {
            if (item is CaptureItem.Reading) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Icon(painterResource(item.icon), null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            }
        }
        Box(
            Modifier.weight(1f).heightIn(min = firstLine).alpha(strength),
            contentAlignment = Alignment.CenterStart,
        ) {
            when (item) {
                is CaptureItem.Reference ->
                    Reference(item, edit, editing, enabled, onEditingChange, onEdit)
                is CaptureItem.Reading -> Text(
                    stringResource(
                        when (item.from) {
                            PictureKind.Screenshot -> R.string.capture_reading_screen
                            PictureKind.Shared -> R.string.capture_reading_image
                        }
                    ),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                is CaptureItem.Picture -> Picture(
                    item.image,
                    enabled,
                    onReadScreen.takeIf { item.image.kind == PictureKind.Screenshot },
                )
            }
        }
        Box(
            Modifier.then(if (editing) toggle else Modifier).heightIn(min = firstLine),
            contentAlignment = Alignment.Center,
        ) {
            Checkbox(kept, onCheckedChange = null, enabled = enabled)
        }
    }
}

private val CaptureItem.icon: Int
    @DrawableRes get() = when (this) {
        is CaptureItem.Picture -> R.drawable.ic_image
        is CaptureItem.Reading -> R.drawable.ic_scan_text
        is CaptureItem.Reference -> when {
            readFrom != null -> R.drawable.ic_scan_text
            content.quote != null -> R.drawable.ic_quote
            playing != null || (content as? ContextContent.Source)?.mediaPositionMs != null -> R.drawable.ic_media
            content is ContextContent.Source && content.mediaArtist != null -> R.drawable.ic_media
            else -> R.drawable.ic_link
        }
    }

/** The quote in serif, if there is one, then where it came from. */
@Composable
private fun Reference(
    item: CaptureItem.Reference,
    edit: String?,
    editing: Boolean,
    enabled: Boolean,
    onEditingChange: (Boolean) -> Unit,
    onEdit: (String) -> Unit,
) {
    val original = item.content.quote
    // Cleared for good, a quote with nothing else to it shows the original, unticked.
    val shown = item.withQuote(edit) as CaptureItem.Reference? ?: item
    val quoteStyle = MaterialTheme.typography.bodyLarge.copy(
        color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, lineHeight = 22.sp,
    )
    Column(
        // Lines the first line of a quote up with the icon and the checkbox.
        Modifier.padding(top = if (original != null) 13.dp else 10.dp, bottom = if (original != null) 4.dp else 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (editing) {
            QuoteField(edit ?: original.orEmpty(), onEdit, enabled, quoteStyle)
        } else {
            shown.content.quote?.let {
                Text(it, style = quoteStyle, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Origin(shown, Modifier.weight(1f))
            if (original != null) {
                TextButton(
                    { onEditingChange(!editing) },
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) {
                    Text(stringResource(if (editing) R.string.capture_edit_done else R.string.capture_edit_quote))
                }
            }
        }
    }
}

@Composable
private fun QuoteField(text: String, onChange: (String) -> Unit, enabled: Boolean, style: TextStyle) {
    val focus = remember { FocusRequester() }
    val description = stringResource(R.string.capture_quote_field)
    LaunchedEffect(Unit) { focus.requestFocus() }
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        text,
        onChange,
        Modifier
            .fillMaxWidth()
            .background(colors.surfaceContainerHigh, FieldShape)
            .border(1.dp, colors.primary, FieldShape)
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .focusRequester(focus)
            .semantics { contentDescription = description },
        readOnly = !enabled,
        textStyle = style,
        // Beyond this it scrolls, so the note stays within reach.
        maxLines = 8,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        cursorBrush = SolidColor(colors.primary),
    )
}

/** A title, and a quieter line under it that ends in where it opens. Any of it can be missing. */
@Composable
private fun Origin(item: CaptureItem.Reference, modifier: Modifier) {
    val content = item.content
    val host = (content as? ContextContent.Url)?.run { url.toUri().host?.removePrefix("www.") ?: url }
    val title: String?
    val detail: String?
    when (content) {
        is ContextContent.Url -> {
            title = item.playing?.title ?: content.displayLabel ?: host
            detail = item.playing?.artist ?: host.takeIf { it != title }
        }
        is ContextContent.Source -> {
            title = content.label
            detail = when (item.readFrom) {
                PictureKind.Screenshot -> stringResource(R.string.capture_read_from_screen)
                PictureKind.Shared -> stringResource(R.string.capture_read_from_image)
                null -> content.mediaArtist
            }
        }
        is ContextContent.Tag -> {
            title = content.label
            detail = null
        }
        is ContextContent.Image -> {
            title = null
            detail = null
        }
    }
    val seconds = when (content) {
        is ContextContent.Url -> linkedSeconds(content.url)
        is ContextContent.Source -> content.mediaPositionMs?.div(1000)
        else -> null
    }
    val pill = when {
        seconds != null -> stringResource(R.string.capture_timestamp, DateUtils.formatElapsedTime(seconds))
        content is ContextContent.Url && TEXT_FRAGMENT in content.url -> stringResource(R.string.capture_opens_at_quote)
        else -> null
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (title != null) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (detail != null || pill != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (detail != null) {
                    Text(
                        detail,
                        Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (pill != null) Pill(pill)
            }
        }
    }
}

@Composable
private fun Pill(text: String) {
    Text(
        text,
        Modifier
            .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
        color = MaterialTheme.colorScheme.onSecondaryContainer,
        maxLines = 1,
    )
}

@Composable
private fun Picture(image: CapturedImage, enabled: Boolean, onRead: (() -> Unit)?) {
    val thumbnail by produceState<ImageBitmap?>(null, image) {
        value = withContext(Dispatchers.IO) {
            try {
                image.thumbnail(THUMBNAIL_EDGE).asImageBitmap()
            } catch (_: IOException) {
                null
            }
        }
    }
    Row(
        Modifier.padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(48.dp)
                .clip(FieldShape)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, FieldShape)
        ) {
            thumbnail?.let {
                Image(it, null, Modifier.fillMaxSize(), Alignment.TopCenter, ContentScale.Crop)
            }
        }
        val name = when (image.kind) {
            PictureKind.Screenshot -> R.string.capture_screenshot
            PictureKind.Shared -> R.string.capture_image
        }
        Text(
            stringResource(name),
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (onRead != null) {
            TextButton(onRead, enabled = enabled, contentPadding = PaddingValues(horizontal = 12.dp)) {
                Text(stringResource(R.string.capture_read_screen))
            }
        }
    }
}

/** Where a video or audio link starts, from a `t=` such as `62`, `62s` or `1h2m3s`. */
internal fun linkedSeconds(url: String): Long? {
    val value = LINK_TIME.find(url)?.groupValues?.get(1) ?: return null
    val parts = DURATION.matchEntire(value)?.groupValues?.drop(1) ?: return null
    if (parts.all(String::isEmpty)) return null
    val (hours, minutes, seconds) = parts.map { it.toLongOrNull() ?: 0 }
    // Sites also use `t` for cache-busting clocks and IDs.
    return (hours * 3600 + minutes * 60 + seconds).takeIf { it in 1 until 24 * 3600 }
}

private val LINK_TIME = Regex("""[?&#]t=([^&#]*)""")
private val DURATION = Regex("""(?:(\d{1,2})h)?(?:(\d{1,4})m)?(?:(\d{1,6})s?)?""")
private const val TEXT_FRAGMENT = ":~:text="
private val CardShape = RoundedCornerShape(12.dp)
private val FieldShape = RoundedCornerShape(8.dp)
private const val THUMBNAIL_EDGE = 192
