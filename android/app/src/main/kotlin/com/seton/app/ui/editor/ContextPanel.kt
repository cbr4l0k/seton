package com.seton.app.ui.editor

import android.text.format.DateUtils
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.seton.app.R
import com.seton.app.core.ContextContent

/**
 * Everything attached to a note: tags, then images, then sources. With
 * [onRemove], which takes an index into [contexts], each can be removed.
 */
@Composable
internal fun ContextPanel(
    contexts: List<ContextContent>,
    onOpenLink: (String) -> Unit,
    onOpenImage: (String) -> Unit,
    onRemove: ((Int) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val (tags, rest) = contexts.withIndex().partition { it.value is ContextContent.Tag }
    val (images, sources) = rest.partition { it.value is ContextContent.Image }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (tags.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                // Removable chips already bring the space a finger needs.
                verticalArrangement = Arrangement.spacedBy(if (onRemove == null) 6.dp else 0.dp),
            ) {
                tags.forEach { (index, tag) ->
                    TagChip((tag as ContextContent.Tag).label, onRemove?.let { { it(index) } })
                }
            }
        }
        if (images.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                images.forEach { (index, image) ->
                    val path = (image as ContextContent.Image).managedPath
                    Thumbnail(path, { onOpenImage(path) }, onRemove?.let { { it(index) } })
                }
            }
        }
        sources.forEach { (index, content) ->
            val remove = onRemove?.let { { it(index) } }
            when (content) {
                is ContextContent.Url -> SourceCard(content.describe(), onOpenLink, remove)
                is ContextContent.Source -> SourceCard(content.describe(), onOpenLink, remove)
                is ContextContent.Tag, is ContextContent.Image -> Unit
            }
        }
    }
}

@Composable
private fun TagChip(label: String, onRemove: (() -> Unit)?) {
    val shape = RoundedCornerShape(6.dp)
    val color = MaterialTheme.colorScheme.surfaceContainer
    val content = @Composable {
        Row(
            Modifier.heightIn(min = 28.dp).padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "#$label",
                Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (onRemove != null) {
                Icon(
                    painterResource(R.drawable.ic_close),
                    stringResource(R.string.remove_tag),
                    Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    if (onRemove == null) {
        Surface(shape = shape, color = color, content = content)
    } else {
        Surface(onRemove, shape = shape, color = color, content = content)
    }
}

@Composable
private fun Thumbnail(path: String, onOpen: () -> Unit, onRemove: (() -> Unit)?) {
    val image by rememberManagedImage(path, THUMBNAIL_EDGE)
    val label = stringResource(R.string.attached_image)
    Box(
        Modifier
            .size(112.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.view_image), onClick = onOpen)
    ) {
        when (val current = image) {
            LoadedImage.Loading -> Unit
            LoadedImage.Unavailable -> Icon(
                painterResource(R.drawable.ic_image),
                stringResource(R.string.image_unavailable),
                Modifier.align(Alignment.Center),
                tint = MaterialTheme.colorScheme.outline,
            )
            is LoadedImage.Ready ->
                Image(current.bitmap, label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        if (onRemove != null) {
            IconButton(onRemove, Modifier.align(Alignment.TopEnd)) {
                Icon(
                    painterResource(R.drawable.ic_close),
                    stringResource(R.string.remove_image),
                    Modifier
                        .background(MaterialTheme.colorScheme.surface, CircleShape)
                        .padding(5.dp)
                        .size(16.dp),
                )
            }
        }
    }
}

private class SourceDescription(
    @param:DrawableRes val icon: Int,
    val quote: String?,
    val title: String?,
    val detail: String?,
    /** Where in the source the capture was made. */
    val spot: String?,
    val link: String?,
)

@Composable
private fun ContextContent.Url.describe(): SourceDescription {
    val host = displayHost(url)
    val label = displayLabel.orNull()
    return SourceDescription(
        icon = R.drawable.ic_link,
        quote = quote.orNull(),
        title = label ?: host ?: url,
        detail = host.takeIf { label != null },
        spot = when (val spot = linkSpot(url)) {
            null -> null
            LinkSpot.Passage -> stringResource(R.string.opens_at_passage)
            is LinkSpot.Time -> stringResource(R.string.opens_at_time, DateUtils.formatElapsedTime(spot.seconds))
        },
        link = url,
    )
}

@Composable
private fun ContextContent.Source.describe(): SourceDescription {
    val host = uri?.let(::displayHost)
    val isMedia = mediaArtist != null || mediaPositionMs != null
    val title = label.orNull() ?: mediaArtist.orNull() ?: host
    val position = mediaPositionMs?.let {
        stringResource(R.string.at_time, DateUtils.formatElapsedTime(it / 1000))
    }
    return SourceDescription(
        icon = when {
            isMedia -> R.drawable.ic_media
            uri != null -> R.drawable.ic_link
            else -> R.drawable.ic_read
        },
        quote = quote.orNull(),
        title = title,
        detail = (if (isMedia) mediaArtist.orNull() else host).takeIf { it != title },
        spot = position
            ?: stringResource(R.string.opens_at_passage).takeIf { uri?.let(::linkSpot) == LinkSpot.Passage },
        link = link(),
    )
}

private fun String?.orNull() = this?.trim()?.ifEmpty { null }

@Composable
private fun SourceCard(source: SourceDescription, onOpenLink: (String) -> Unit, onRemove: (() -> Unit)?) {
    val link = source.link?.takeIf(::canOpen)
    val content = @Composable {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(
                Modifier.weight(1f).padding(start = 16.dp, top = 14.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                source.quote?.let {
                    Text(
                        it,
                        Modifier.quoteRule(MaterialTheme.colorScheme.primary),
                        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 24.sp),
                    )
                }
                if (source.title != null || source.spot != null) Attribution(source)
            }
            if (onRemove != null) {
                IconButton(onRemove) {
                    Icon(
                        painterResource(R.drawable.ic_close),
                        stringResource(R.string.remove_source),
                        Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Box(Modifier.size(width = 48.dp, height = 24.dp), Alignment.Center) {
                    if (link != null) {
                        Icon(
                            painterResource(R.drawable.ic_open),
                            contentDescription = null,
                            Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
    val shape = RoundedCornerShape(12.dp)
    val color = MaterialTheme.colorScheme.surfaceContainerHigh
    if (link == null) {
        Surface(Modifier.fillMaxWidth(), shape, color, content = content)
    } else {
        Surface({ onOpenLink(link) }, Modifier.fillMaxWidth(), shape = shape, color = color, content = content)
    }
}

@Composable
private fun Attribution(source: SourceDescription) {
    val colors = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(
            painterResource(source.icon),
            contentDescription = null,
            Modifier.padding(top = 1.dp).size(18.dp),
            tint = colors.onSurfaceVariant,
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            source.title?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (source.detail != null || source.spot != null) {
                Text(
                    buildAnnotatedString {
                        source.detail?.let(::append)
                        source.spot?.let {
                            if (source.detail != null) append("  ")
                            withStyle(SpanStyle(colors.primary, fontWeight = FontWeight.Medium)) { append(it) }
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

private const val THUMBNAIL_EDGE = 640
