package com.seton.app.ui.editor

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.seton.app.R

/** One image over the whole screen. Pinch to zoom, tap or go back to close. */
@Composable
internal fun Lightbox(path: String, onClose: () -> Unit) {
    val image by rememberManagedImage(path, LIGHTBOX_EDGE)
    var size by remember { mutableStateOf(IntSize.Zero) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val gestures = rememberTransformableState { _, zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        val limitX = size.width * (scale - 1) / 2
        val limitY = size.height * (scale - 1) / 2
        offset = Offset(
            (offset.x + pan.x).coerceIn(-limitX, limitX),
            (offset.y + pan.y).coerceIn(-limitY, limitY),
        )
    }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onSizeChanged { size = it }
                .pointerInput(onClose) { detectTapGestures { onClose() } }
                .transformable(gestures),
        ) {
            when (val current = image) {
                LoadedImage.Loading -> Unit
                LoadedImage.Unavailable -> Text(
                    stringResource(R.string.image_unavailable),
                    Modifier.align(Alignment.Center).padding(32.dp),
                    color = Color.White,
                )
                is LoadedImage.Ready -> Image(
                    current.bitmap,
                    stringResource(R.string.attached_image),
                    Modifier.fillMaxSize().graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
                    contentScale = ContentScale.Fit,
                )
            }
            IconButton(onClose, Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(4.dp)) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.close), tint = Color.White)
            }
        }
    }
}

private const val LIGHTBOX_EDGE = 2560
