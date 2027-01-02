package com.seton.app.ui.sync

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.drawToBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.seton.app.MainActivity
import com.seton.app.core.SetonCoreException
import com.seton.app.core.SyncBackend
import com.seton.app.core.SyncConfig
import com.seton.app.core.WebDavAuth
import com.seton.app.sync.CA_PEM
import com.seton.app.sync.MAILBOX
import com.seton.app.sync.PIN
import com.seton.app.sync.RELAY_CODE
import com.seton.app.sync.SYNC_KEY
import com.seton.app.sync.SyncTestApplication
import com.seton.app.sync.WEBDAV_CODE
import com.seton.app.ui.SetonTheme
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = SyncTestApplication::class, qualifiers = "w411dp-h891dp-420dpi")
class SyncFlowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as SyncTestApplication
    private val sync get() = app.container.syncManager

    @After
    fun unlink() = runBlocking {
        if (sync.isPaired()) sync.unpair()
        app.container.core.shutdown()
    }

    @Test
    fun pairsWithAPastedCodeSyncsAndUnlinks() {
        openSettings()
        waitForStatus("Off")
        click("Pair with your computer")
        // Robolectric's phone has no camera, so this starts at the code.
        waitFor("Pairing code")
        compose.onNodeWithText("Scan the code instead").assertDoesNotExist()
        compose.onNodeWithText("Continue").assertIsNotEnabled()

        type("Pairing code", "seton-sync://v1?b=relay")
        click("Continue")
        waitFor("That isn’t a complete Seton pairing code. Copy all of it and try again.")

        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("", " $RELAY_CODE\n"))
        click("Paste")
        click("Continue")
        waitFor("Is this your server?")
        compose.onNodeWithText("relay.example.com").assertExists()
        compose.onNodeWithText("Username").assertDoesNotExist()
        assertFalse("Nothing may happen before the server is confirmed", sync.isPaired())
        assertEquals(0, app.bridge.syncs)

        click("Pair")
        waitFor("Up to date")
        assertEquals(1, app.bridge.syncs)
        compose.onNodeWithText("Last synced just now").assertExists()
        compose.onNodeWithText("https://relay.example.com").assertExists()
        compose.onNodeWithText("Seton relay").assertExists()
        compose.onNodeWithText(MAILBOX).assertExists()
        compose.onNodeWithText(runBlocking { sync.status() }.deviceId).assertExists()

        click("Sync now")
        compose.waitUntil(TIMEOUT) { app.bridge.syncs == 2 }

        // Back goes to Settings, not through pairing again.
        compose.onNodeWithContentDescription("Back").performClick()
        waitForStatus("Paired")
        click("Open sync")
        waitFor("Unlink this phone")
        click("Unlink this phone")
        compose.onNodeWithText("Cancel").performClick()
        assertTrue(sync.isPaired())
        click("Unlink this phone")
        compose.onNodeWithText("Unlink").performClick()
        waitForStatus("Off")
        assertFalse(sync.isPaired())
    }

    @Test
    fun fillsInAWebDavServerByHand() {
        openSettings()
        click("Pair with your computer")
        click("Fill in the server details by hand")
        click("Pair")
        waitFor("Enter the address of your server.")

        click("WebDAV")
        type("Server address", "http://cloud.home.example/dav")
        click("Pair")
        waitFor("The address must start with https://.")
        type("Server address", "cloud.home.example/dav")
        type("Mailbox ID", MAILBOX.uppercase())
        type("Sync key", SYNC_KEY)
        type("Username", "ana")
        type("Password or app password", "app-password")
        click("Only for a home server with its own certificate")
        type("Key fingerprint (SPKI SHA-256)", "nope")
        type("CA certificate (PEM)", CA_PEM)
        waitFor("Home Lab Root CA")
        click("Pair")
        waitFor("A SHA-256 fingerprint is 43 characters of base64, or 64 of hex.")
        type("Key fingerprint (SPKI SHA-256)", "sha256/$PIN")
        click("Pair")
        waitFor("Up to date")
        assertEquals(webDav, runBlocking { sync.savedConfig() })
        compose.onNodeWithText("Signed by Home Lab Root CA, and matches your fingerprint").assertExists()
    }

    @Test
    fun changesTheServer() {
        pairAndOpen(webDav)
        click("Change server")
        waitFor("Save changes")
        compose.onNodeWithText("Leave empty to keep the saved one.").assertExists()
        compose.onNodeWithText("app-password").assertDoesNotExist()

        type("Server address", "https://other.example/dav")
        waitFor("The certificate settings were for the old address. Add them again if the new server needs them.")
        click("Save changes")
        waitFor("This is needed to pair.")
        type("Password or app password", "other")
        click("Save changes")
        // The address alone is also in the form.
        waitFor("Public authority")
        compose.onNodeWithText("https://other.example/dav").assertExists()
        assertEquals(
            webDav.copy(
                serverUrl = "https://other.example/dav",
                webDavAuth = WebDavAuth.Basic("ana", "other"),
                customRootCaPem = null,
                spkiPinB64u = null,
            ),
            runBlocking { sync.savedConfig() },
        )
    }

    @Test
    fun saysWhatWentWrong() {
        pairAndOpen(webDav)
        app.bridge.failure = SetonCoreException.SyncTransient("connection dropped")
        click("Sync now")
        waitFor("Can’t reach the server")
        click("Error details")
        waitFor("connection dropped")
        click("Copy details")
        assertEquals(
            "connection dropped",
            app.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text,
        )

        // One from the background shows up by itself.
        app.bridge.failure = SetonCoreException.SyncUnauthorized("HTTP 401")
        runBlocking { sync.runSyncWorkerTick() }
        waitFor("The server refused this phone")
        compose.onNodeWithText("Can’t reach the server").assertDoesNotExist()

        compose.onNodeWithContentDescription("Back").performClick()
        waitForStatus("Needs attention")
        click("Open sync")
        app.bridge.failure = null
        click("Sync now")
        compose.waitUntilDoesNotExist(hasText("The server refused this phone"), TIMEOUT)
        waitFor("Up to date")
    }

    @Test
    fun showsARunningSyncAndWhatWaits() {
        pairAndOpen(webDav)
        val finish = CompletableDeferred<Unit>()
        app.bridge.onSync = { finish.await() }
        click("Sync now")
        waitFor("Syncing…")
        compose.onNodeWithText("Sync now").assertIsNotEnabled()
        app.bridge.waiting = 3
        finish.complete(Unit)
        waitFor("3 changes waiting")
        compose.onNodeWithText("Sync now").assertIsEnabled()
    }

    @Test
    fun asksForTheCameraOnlyWhenTold() {
        addCamera()
        openSettings()
        click("Pair with your computer")
        waitFor("Scan the pairing code")
        assertEquals(null, shadowOf(compose.activity).lastRequestedPermission)
        click("Allow camera")
        assertEquals(
            listOf(Manifest.permission.CAMERA),
            shadowOf(compose.activity).lastRequestedPermission.requestedPermissions.toList(),
        )
        answer(PackageManager.PERMISSION_DENIED)
        waitFor("The camera is off for Seton.", substring = true)
        click("Open App info")
        assertEquals(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            shadowOf(app).nextStartedActivity.let { if (it.action == REQUEST) shadowOf(app).nextStartedActivity else it }.action,
        )
        click("Enter the code instead")
        waitFor("Pairing code")
        click("Scan the code instead")
        waitFor("Scan the pairing code")
    }

    @Test
    fun scansUntilItFindsAPairingCode() {
        lateinit var camera: (String) -> Unit
        val viewModel = showPairing { onCode, _, _ -> camera = onCode }
        compose.onNodeWithContentDescription("Camera, looking for a pairing code").assertExists()

        compose.runOnIdle { camera("https://example.com/menu") }
        waitFor("That isn’t a Seton pairing code.")
        compose.runOnIdle { repeat(3) { camera(WEBDAV_CODE) } }
        waitFor("Is this your server?")
        // A fingerprint that comes with the code is always in view.
        compose.onNodeWithText(PIN).assertExists()
        compose.onNodeWithText("This came with the pairing code. Check that your computer shows the same.").assertExists()
        click("Pair")
        compose.waitForIdle()
        assertEquals(2, viewModel.state.value.problems.size)
        assertFalse(sync.isPaired())

        // Back to the camera, where the same code can be scanned again.
        compose.onNodeWithContentDescription("Back").performClick()
        waitFor("On your computer, open Seton’s settings", substring = true)
        compose.runOnIdle { camera(WEBDAV_CODE) }
        waitFor("Is this your server?")
    }

    @Test
    fun aCameraThatFailsLeavesTheCode() {
        val viewModel = PairViewModel(sync, editServer = false)
        // The real one reports a camera that won't open the same way.
        show {
            var access by remember { mutableStateOf(CameraAccess.Granted) }
            PairContent(PairUiState(), access, viewModel, {}, {}, { access = CameraAccess.Failed }) { _, fail, _ ->
                LaunchedEffect(Unit) { fail() }
            }
        }
        waitFor("The camera didn’t open")
        click("Enter the code instead")
        assertEquals(PairStep.Code, viewModel.state.value.step)
    }

    @Test
    fun importsACertificateFile() {
        val viewModel = PairViewModel(sync, editServer = false)
        val resolver = shadowOf(app.contentResolver)
        val (good, bad) = Uri.parse("content://files/ca.pem") to Uri.parse("content://files/photo.jpg")
        resolver.registerInputStream(good, ByteArrayInputStream(CA_PEM.toByteArray()))
        resolver.registerInputStream(bad, ByteArrayInputStream(byteArrayOf(1, 2, 3)))

        viewModel.importCertificate(app.contentResolver, bad)
        waitUntilIdle { viewModel.state.value.problems.isNotEmpty() }
        viewModel.importCertificate(app.contentResolver, good)
        waitUntilIdle { viewModel.state.value.form.certificate == CA_PEM }
        assertTrue(viewModel.state.value.problems.isEmpty())
    }

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp-night-420dpi")
    fun darkScreenshots() = screenshots("dark")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp-notnight-420dpi")
    fun lightScreenshots() = screenshots("light")

    /** Writes the images behind `android/docs/sync-*.png`. */
    private fun screenshots(theme: String) {
        openSettings()
        waitForStatus("Off")
        compose.onNodeWithText("Pair with your computer").performScrollTo()
        write("settings-off-$theme")
        click("Pair with your computer")
        waitFor("Pairing code")
        type("Pairing code", RELAY_CODE)
        write("code-$theme")
        click("Fill in the server details by hand")
        click("WebDAV")
        type("Server address", "https://cloud.home.example/remote.php/dav/files/ana/")
        type("Mailbox ID", MAILBOX)
        type("Sync key", SYNC_KEY)
        compose.onNodeWithText("Server").performScrollTo()
        write("manual-$theme")
        compose.onNodeWithContentDescription("Back").performClick()
        type("Pairing code", WEBDAV_CODE)
        click("Continue")
        waitFor("Is this your server?")
        write("confirm-$theme")
        type("Username", "ana")
        type("Password or app password", "app-password")
        click("Only for a home server with its own certificate")
        type("CA certificate (PEM)", CA_PEM)
        waitFor("Home Lab Root CA")
        compose.onNodeWithText("Pair").performScrollTo()
        write("certificate-$theme")
        click("Pair")
        waitFor("Up to date")
        write("paired-$theme")
        val finish = CompletableDeferred<Unit>()
        app.bridge.waiting = 3
        app.bridge.onSync = { finish.await() }
        app.bridge.failure = SetonCoreException.SyncTransient(
            "Transient sync error: connection dropped: error sending request for url " +
                "(https://cloud.home.example/remote.php/dav/files/ana/)",
        )
        click("Sync now")
        waitFor("Syncing…")
        write("syncing-$theme")
        finish.complete(Unit)
        waitFor("Can’t reach the server")
        click("Error details")
        write("error-$theme")
        compose.onNodeWithContentDescription("Back").performClick()
        waitForStatus("Needs attention")
        compose.onNodeWithText("Open sync").performScrollTo()
        write("settings-error-$theme")

        showPairing { _, _, modifier -> StandInCamera(modifier) }
        write("scan-$theme")
        val viewModel = PairViewModel(sync, editServer = false)
        show { PairContent(PairUiState(), CameraAccess.Ask, viewModel, {}, {}, {}) }
        write("permission-$theme")
    }

    private val webDav = SyncConfig(
        backend = SyncBackend.WebDav,
        serverUrl = "https://cloud.home.example/dav",
        mailboxId = MAILBOX,
        secretB64u = SYNC_KEY,
        webDavAuth = WebDavAuth.Basic("ana", "app-password"),
        customRootCaPem = CA_PEM,
        spkiPinB64u = PIN,
    )

    private fun pairAndOpen(config: SyncConfig) {
        runBlocking { sync.pair(config) }
        openSettings()
        waitForStatus("Paired")
        click("Open sync")
        // The first sync, which opening the screen runs.
        waitFor("Up to date")
    }

    private fun showPairing(camera: CameraView): PairViewModel {
        val viewModel = PairViewModel(sync, editServer = false)
        show {
            val state by viewModel.state.collectAsStateWithLifecycle()
            PairContent(state, CameraAccess.Granted, viewModel, {}, {}, {}, camera)
        }
        return viewModel
    }

    private fun show(content: @Composable () -> Unit) {
        compose.activityRule.scenario.onActivity { it.setContent { SetonTheme(content) } }
        compose.waitForIdle()
    }

    private fun addCamera() =
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)

    private fun answer(result: Int) {
        val request = shadowOf(compose.activity).lastRequestedPermission
        compose.activityRule.scenario.onActivity {
            @Suppress("DEPRECATION")
            it.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(result))
        }
    }

    private fun openSettings() {
        compose.onNodeWithContentDescription("Settings").performClick()
        waitFor("Media timestamps")
    }

    private fun click(text: String) {
        waitFor(text)
        compose.onNodeWithText(text).run {
            runCatching { performScrollTo() }
            performClick()
        }
    }

    private fun type(label: String, value: String) {
        compose.onNode(hasText(label) and hasSetTextAction()).performScrollTo().performTextReplacement(value)
    }

    private fun waitForStatus(status: String) =
        compose.waitUntilExactlyOneExists(hasContentDescription("Sync: $status"), TIMEOUT)

    private fun waitFor(text: String, substring: Boolean = false) =
        compose.waitUntilExactlyOneExists(hasText(text, substring), TIMEOUT)

    /** For state that isn't on screen: lets the main thread run between checks. */
    private fun waitUntilIdle(condition: () -> Boolean) = compose.waitUntil(TIMEOUT) {
        compose.waitForIdle()
        condition()
    }

    private fun write(name: String) {
        compose.waitForIdle()
        val file = File("build/outputs/screenshots/sync-$name.png")
        file.parentFile!!.mkdirs()
        val image = compose.activity.window.decorView.drawToBitmap()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val REQUEST = "android.content.pm.action.REQUEST_PERMISSIONS"
    }
}

/** A computer screen showing a real pairing code, in place of the camera Robolectric doesn't have. */
@Composable
private fun StandInCamera(modifier: Modifier) {
    val code = QRCodeWriter().encode(RELAY_CODE, BarcodeFormat.QR_CODE, 1, 1)
    Canvas(modifier) {
        drawRect(Color(0xFF2B2E2D))
        rotate(-3f) {
            val side = size.minDimension * 0.6f
            val sheet = Size(side * 1.5f, side * 1.7f)
            drawRect(Color(0xFFE4E7E3), center - Offset(sheet.width / 2, sheet.height / 2), sheet)
            val cell = side / code.width
            val start = center - Offset(side / 2, side / 2)
            for (y in 0 until code.height) for (x in 0 until code.width) {
                if (code[x, y]) {
                    drawRect(Color(0xFF1B201E), start + Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
                }
            }
        }
    }
}
