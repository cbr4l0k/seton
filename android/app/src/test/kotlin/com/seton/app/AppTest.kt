package com.seton.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.core.view.drawToBitmap
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-420dpi")
class AppTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as SetonApplication

    @Test
    fun writesReopensAndDeletesANote() {
        compose.waitUntilExactlyOneExists(hasText("No notes yet"), TIMEOUT)
        screenshot("empty")

        write("Buy film for the weekend")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("Buy film for the weekend"), TIMEOUT)
        screenshot("notes")

        // Reopen the core from disk, as a new process would.
        runBlocking { app.container.core.shutdown() }
        compose.onNodeWithText("Buy film for the weekend").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Edit"), TIMEOUT)
        compose.onNodeWithText("Buy film for the weekend").assertExists()

        compose.onNodeWithContentDescription("Delete").performClick()
        compose.onNode(hasText("Delete") and hasAnyAncestor(isDialog())).performClick()
        compose.waitUntilExactlyOneExists(hasText("No notes yet"), TIMEOUT)
    }

    @Test
    fun savesWhenTheAppIsHidden() {
        write("Half a thought")
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.waitUntil(TIMEOUT) { storedPreviews() == listOf("Half a thought") }

        // Coming back and leaving the editor must not create a second note.
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNode(hasSetTextAction()).performTextInput(" and more")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntil(TIMEOUT) { storedPreviews() == listOf("Half a thought and more") }
    }

    @Test
    fun staysUnpairedByDefaultWithSyncPermissionsDeclared() {
        assertEquals(
            PackageManager.PERMISSION_GRANTED,
            app.packageManager.checkPermission(Manifest.permission.INTERNET, app.packageName),
        )
        assertEquals(
            PackageManager.PERMISSION_GRANTED,
            app.packageManager.checkPermission(Manifest.permission.ACCESS_NETWORK_STATE, app.packageName),
        )
        assertEquals(false, app.container.syncManager.isPaired())
    }

    private fun write(text: String) {
        compose.onNodeWithContentDescription("New note").performClick()
        compose.waitUntilExactlyOneExists(hasSetTextAction(), TIMEOUT)
        compose.onNode(hasSetTextAction()).performTextInput(text)
    }

    private fun storedPreviews() =
        runBlocking { app.container.core.listRecentNotes().map { it.preview } }

    private fun screenshot(name: String) {
        val file = File("build/outputs/screenshots/$name-sdk${Build.VERSION.SDK_INT}.png")
        file.parentFile!!.mkdirs()
        compose.waitForIdle()
        val image = compose.activity.window.decorView.drawToBitmap()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
