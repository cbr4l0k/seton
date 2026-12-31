package com.seton.app.ui.editor

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import com.seton.app.R
import com.seton.app.ui.Message
import com.seton.app.ui.editor.EditorViewModel.Phase
import com.seton.app.ui.feed.relativeTime
import java.time.Instant
import kotlinx.coroutines.launch

private enum class EditorDialog { Tag, Link, Delete }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    onClose: () -> Unit,
    viewModel: EditorViewModel = viewModel(factory = EditorViewModel.Factory),
) {
    var dialog by rememberSaveable { mutableStateOf<EditorDialog?>(null) }
    var openImage by rememberSaveable { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(viewModel.phase) { if (viewModel.phase == Phase.Closed) onClose() }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.save() }
    BackHandler(enabled = viewModel.hasUnsavedChanges) { viewModel.saveAndClose() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { BarIcon(R.drawable.ic_back, R.string.back, viewModel::saveAndClose) },
                actions = { if (viewModel.phase == Phase.Open) Actions(viewModel) { dialog = EditorDialog.Delete } },
            )
        },
        bottomBar = { if (viewModel.phase == Phase.Open) BottomBar(viewModel) { dialog = it } },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { insets ->
        when (viewModel.phase) {
            Phase.Loading, Phase.Closed -> Unit
            Phase.LoadFailed -> Message(stringResource(R.string.editor_load_failed), insets)
            Phase.Open -> Column(Modifier.fillMaxSize().padding(insets)) {
                viewModel.error?.let {
                    Text(
                        stringResource(it),
                        Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Note(viewModel, snackbar, onOpenImage = { openImage = it })
            }
        }
    }

    openImage?.let { path -> Lightbox(path, onClose = { openImage = null }) }

    val dismiss = { dialog = null }
    when (dialog) {
        null -> Unit
        EditorDialog.Tag -> AddDialog(
            R.string.add_tag, R.string.tag_label, KeyboardType.Text, ::normalizeTag, dismiss, viewModel::addTag,
        )
        EditorDialog.Link -> AddDialog(
            R.string.add_link, R.string.link_label, KeyboardType.Uri, ::normalizeLink, dismiss, viewModel::addLink,
        )
        EditorDialog.Delete -> DeleteDialog(dismiss, viewModel::delete)
    }
}

@Composable
private fun Actions(viewModel: EditorViewModel, onDelete: () -> Unit) {
    if (!viewModel.reading) {
        val unsaved = viewModel.hasUnsavedChanges
        TextButton(onClick = viewModel::save, enabled = unsaved) {
            Text(stringResource(if (viewModel.exists && !unsaved) R.string.saved else R.string.save))
        }
    }
    if (viewModel.reading) {
        BarIcon(R.drawable.ic_edit, R.string.edit, viewModel::toggleReading)
    } else {
        BarIcon(R.drawable.ic_read, R.string.read, viewModel::toggleReading)
    }
    if (viewModel.exists) BarIcon(R.drawable.ic_delete, R.string.delete, onDelete)
}

/** What can be attached while writing, the note's age while reading, and the review either way. */
@Composable
private fun BottomBar(viewModel: EditorViewModel, onAdd: (EditorDialog) -> Unit) {
    val pickImages = rememberLauncherForActivityResult(PickMultipleVisualMedia()) {
        if (it.isNotEmpty()) viewModel.addImages(it)
    }
    Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))) {
        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (viewModel.reading) {
                viewModel.updatedAt?.let {
                    val now = remember(it) { Instant.now() }
                    Text(
                        relativeTime(it, now),
                        Modifier.padding(start = 12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                BarIcon(R.drawable.ic_tag, R.string.add_tag) { onAdd(EditorDialog.Tag) }
                BarIcon(R.drawable.ic_link, R.string.add_link) { onAdd(EditorDialog.Link) }
                BarIcon(R.drawable.ic_image, R.string.add_images) {
                    pickImages.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                }
            }
            Spacer(Modifier.weight(1f))
            val reviewed = viewModel.reviewed
            TextButton(
                onClick = viewModel::toggleReviewed,
                enabled = viewModel.exists || viewModel.hasUnsavedChanges,
                colors = if (reviewed) {
                    ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    ButtonDefaults.textButtonColors()
                },
            ) {
                if (reviewed) {
                    Icon(
                        painterResource(R.drawable.ic_check),
                        contentDescription = null,
                        Modifier.padding(end = 8.dp).size(18.dp),
                    )
                }
                Text(stringResource(if (reviewed) R.string.reviewed else R.string.mark_reviewed))
            }
        }
    }
}

@Composable
private fun Note(viewModel: EditorViewModel, snackbar: SnackbarHostState, onOpenImage: (String) -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val openLink = remember(context) { { url: String -> context.openSource(url) } }
    val remove = { index: Int ->
        val removed = viewModel.contexts[index]
        viewModel.removeContext(index)
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val result = snackbar.showSnackbar(
                resources.getString(R.string.attachment_removed),
                actionLabel = resources.getString(R.string.undo),
                duration = SnackbarDuration.Long,
            )
            if (result == SnackbarResult.ActionPerformed) viewModel.restoreContext(index, removed)
        }
        Unit
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewport = maxHeight
        val contexts = viewModel.contexts
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            if (!viewModel.reading) {
                BodyField(
                    viewModel.body,
                    onChange = { viewModel.body = it },
                    focusOnOpen = !viewModel.exists,
                    // Tapping anywhere in the empty space starts writing.
                    minHeight = if (contexts.isEmpty()) viewport else viewport / 3,
                )
            } else if (viewModel.body.isNotBlank()) {
                Markdown(viewModel.body, openLink, Modifier.fillMaxWidth().padding(vertical = 8.dp))
            } else if (contexts.isEmpty()) {
                Text(
                    stringResource(R.string.nothing_to_read),
                    Modifier.padding(vertical = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (contexts.isNotEmpty()) {
                ContextPanel(
                    contexts,
                    openLink,
                    onOpenImage,
                    onRemove = remove.takeUnless { viewModel.reading },
                    modifier = Modifier.padding(top = 16.dp, bottom = 24.dp),
                )
            }
        }
    }
}

@Composable
private fun BodyField(text: String, onChange: (String) -> Unit, focusOnOpen: Boolean, minHeight: Dp) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (focusOnOpen) focus.requestFocus() }
    val style = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface)
    BasicTextField(
        value = text,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth().heightIn(min = minHeight).focusRequester(focus),
        textStyle = style,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorationBox = { field ->
            Box(Modifier.padding(vertical = 8.dp)) {
                if (text.isEmpty()) {
                    Text(
                        stringResource(R.string.editor_hint),
                        style = style,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                field()
            }
        },
    )
}

@Composable
private fun BarIcon(@DrawableRes icon: Int, @StringRes label: Int, onClick: () -> Unit) {
    IconButton(onClick) { Icon(painterResource(icon), stringResource(label)) }
}

/** Asks for one line of text. It can be added once [normalize] accepts it. */
@Composable
private fun AddDialog(
    @StringRes title: Int,
    @StringRes label: Int,
    keyboard: KeyboardType,
    normalize: (String) -> String?,
    onDismiss: () -> Unit,
    onAdd: (String) -> Unit,
) {
    var typed by rememberSaveable { mutableStateOf("") }
    val value = normalize(typed)
    val add = {
        if (value != null) {
            onAdd(value)
            onDismiss()
        }
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            OutlinedTextField(
                typed,
                { typed = it },
                Modifier.fillMaxWidth().focusRequester(focus),
                label = { Text(stringResource(label)) },
                keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { add() }),
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(onClick = add, enabled = value != null) { Text(stringResource(R.string.add)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun DeleteDialog(onDismiss: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_question)) },
        text = { Text(stringResource(R.string.delete_explanation)) },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    onDelete()
                },
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                ),
            ) { Text(stringResource(R.string.delete)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
