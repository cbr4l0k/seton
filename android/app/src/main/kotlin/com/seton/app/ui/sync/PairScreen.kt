package com.seton.app.ui.sync

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.seton.app.R
import com.seton.app.ui.feed.CardShape
import com.seton.app.ui.settings.Body
import com.seton.app.ui.settings.SecondaryButton
import com.seton.app.ui.settings.appInfo
import com.seton.app.ui.settings.openFirst

/** What stands between the user and a working camera. */
internal enum class CameraAccess { Granted, Ask, Denied, Failed, Missing }

/** Shows the camera. Replaced in tests, which have none. */
internal typealias CameraView =
    @Composable (onCode: (String) -> Unit, onUnavailable: () -> Unit, modifier: Modifier) -> Unit

/** Scan or enter a code, confirm the server, pair. Or change the server of a paired phone. */
@Composable
fun PairScreen(
    onClose: () -> Unit,
    onPaired: () -> Unit,
    viewModel: PairViewModel = viewModel(factory = PairViewModel.Factory),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.done) { if (state.done) onPaired() }

    val context = LocalContext.current
    val activity = LocalActivity.current
    var granted by remember { mutableStateOf(context.canUseCamera()) }
    var denied by rememberSaveable { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        // Once Android stops showing the question, only its settings can change the answer.
        denied = !it && activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) != true
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        granted = context.canUseCamera()
        if (granted) denied = false
    }
    val camera = when {
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) -> CameraAccess.Missing
        failed -> CameraAccess.Failed
        granted -> CameraAccess.Granted
        denied -> CameraAccess.Denied
        else -> CameraAccess.Ask
    }
    PairContent(
        state,
        camera,
        viewModel,
        onClose = onClose,
        onAllowCamera = { ask.launch(Manifest.permission.CAMERA) },
        onCameraFailed = { failed = true },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PairContent(
    state: PairUiState,
    camera: CameraAccess,
    viewModel: PairViewModel,
    onClose: () -> Unit,
    onAllowCamera: () -> Unit,
    onCameraFailed: () -> Unit,
    cameraView: CameraView = { onCode, onUnavailable, modifier -> Viewfinder(onCode, onUnavailable, modifier) },
) {
    // A phone without a camera starts at the code.
    val step = if (state.step == PairStep.Scan && camera == CameraAccess.Missing) PairStep.Code else state.step
    val editing = state.form.saved != null
    val canGoBack = when (step) {
        PairStep.Scan -> false
        PairStep.Code -> camera != CameraAccess.Missing
        PairStep.Details -> !editing
    }
    val goBack = {
        when {
            state.pairing -> Unit
            !canGoBack -> onClose()
            step == PairStep.Details && !state.form.scanned -> viewModel.enterCode()
            else -> viewModel.scan()
        }
    }
    BackHandler(canGoBack || state.pairing, goBack)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(if (editing) R.string.pair_edit_title else R.string.pair_title)) },
                navigationIcon = {
                    IconButton(goBack) { Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back)) }
                },
            )
        },
    ) { insets ->
        when (step) {
            PairStep.Scan -> Scan(
                state, camera, insets, viewModel::onScanned, viewModel::enterCode,
                onAllowCamera, onCameraFailed, cameraView,
            )
            PairStep.Code -> Code(state, camera != CameraAccess.Missing, insets, viewModel)
            PairStep.Details -> Details(state, insets, viewModel)
        }
    }
}

@Composable
private fun Scan(
    state: PairUiState,
    camera: CameraAccess,
    insets: PaddingValues,
    onCode: (String) -> Unit,
    onEnterCode: () -> Unit,
    onAllowCamera: () -> Unit,
    onCameraFailed: () -> Unit,
    cameraView: CameraView,
) {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxSize().padding(insets).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (camera == CameraAccess.Granted) {
            val description = stringResource(R.string.pair_viewfinder)
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(CardShape)
                    .background(Color.Black)
                    .framed()
                    .semantics { contentDescription = description },
            ) { cameraView(onCode, onCameraFailed, Modifier.fillMaxSize()) }
            Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                if (state.codeRefused) Problem(R.string.pair_scan_wrong) else Body(R.string.pair_scan_body)
            }
        } else {
            Surface(Modifier.weight(1f).fillMaxWidth(), CardShape, MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                    Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                    Alignment.CenterHorizontally,
                ) {
                    val failed = camera == CameraAccess.Failed
                    Icon(
                        painterResource(R.drawable.ic_qr),
                        null,
                        Modifier.size(48.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        stringResource(if (failed) R.string.pair_camera_failed_title else R.string.pair_camera_title),
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        stringResource(
                            when (camera) {
                                CameraAccess.Failed -> R.string.pair_camera_failed
                                CameraAccess.Denied -> R.string.pair_camera_denied
                                else -> R.string.pair_camera_body
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                    if (camera == CameraAccess.Ask) {
                        Button(onAllowCamera) { Text(stringResource(R.string.pair_camera_allow)) }
                    }
                    if (camera == CameraAccess.Denied) {
                        Button({ context.openFirst(R.string.app_info_failed, context.appInfo()) }) {
                            Text(stringResource(R.string.app_info_open))
                        }
                    }
                }
            }
        }
        SecondaryButton(R.string.pair_enter_code, onClick = onEnterCode)
    }
}

/** Corners around where the code should go, in the highlighter's color. */
private fun Modifier.framed() = drawWithContent {
    drawContent()
    val side = size.minDimension * 0.72f
    val arm = side * 0.14f
    val origin = Offset((size.width - side) / 2, (size.height - side) / 2)
    val corners = Path().apply {
        for ((x, y) in listOf(0f to 0f, 1f to 0f, 1f to 1f, 0f to 1f)) {
            val corner = origin + Offset(x * side, y * side)
            val inward = Size(if (x == 0f) arm else -arm, if (y == 0f) arm else -arm)
            moveTo(corner.x + inward.width, corner.y)
            lineTo(corner.x, corner.y)
            lineTo(corner.x, corner.y + inward.height)
        }
    }
    drawPath(corners, Highlighter, style = Stroke(4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
}

private val Highlighter = Color(0xFFE8D474)

@Composable
private fun Code(state: PairUiState, canScan: Boolean, insets: PaddingValues, viewModel: PairViewModel) {
    val context = LocalContext.current
    FormColumn(insets) {
        Body(R.string.pair_code_body)
        Field(
            state.code,
            viewModel::onCodeChange,
            R.string.pair_code_label,
            problem = R.string.pair_code_wrong.takeIf { state.codeRefused },
            hint = R.string.pair_code_secret,
            code = true,
            imeAction = ImeAction.Done,
            maxLines = 6,
        )
        Button(viewModel::submitCode, Modifier.fillMaxWidth(), enabled = state.code.isNotBlank()) {
            Text(stringResource(R.string.pair_continue))
        }
        SecondaryButton(R.string.pair_paste) { context.pasted()?.let(viewModel::onCodeChange) }
        Column {
            TextButton(viewModel::enterDetails, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.pair_by_hand))
            }
            if (canScan) {
                TextButton(viewModel::scan, Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.pair_scan_instead))
                }
            }
        }
    }
}

/** A scrolling column that stays above the keyboard. */
@Composable
internal fun FormColumn(insets: PaddingValues, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier
        .fillMaxSize()
        .padding(insets)
        .imePadding()
        .verticalScroll(rememberScrollState())
        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp),
    content = content,
)

private fun Context.canUseCamera() =
    checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private fun Context.pasted(): String? =
    getSystemService(ClipboardManager::class.java).primaryClip
        ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
