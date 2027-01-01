package com.seton.app.ui.capture

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.FrameLayout
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.SetonApplication
import com.seton.app.capture.assist.AssistContextExtractor
import com.seton.app.capture.assist.AssistNodeSummary
import com.seton.app.capture.assist.SetonVoiceInteractionSession
import com.seton.app.capture.ocr.OcrResult
import com.seton.app.capture.ocr.OnDeviceOcrEngine
import com.seton.app.capture.share.ShareCaptureActivity
import com.seton.app.core.ContextContent
import com.seton.app.core.NoteDetail
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

/** Runs both capture hosts against real storage. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QuickCaptureTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<SetonApplication>()
    private val managedImages get() = File(app.filesDir, "capture-contexts/images").listFiles().orEmpty()
    private val temporaryImages
        get() = app.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("shared-") }

    /** Replace it to hold recognition back. */
    private var reading = CompletableDeferred(Unit)

    private val ocr = object : OnDeviceOcrEngine {
        override suspend fun recognize(bitmap: Bitmap?, cropSystemBars: Boolean, language: String): OcrResult {
            reading.await()
            return OcrResult("Words on screen", language, 0, false)
        }

        override fun recycle() = Unit
    }

    private fun share(intent: Intent): ShareCaptureActivity {
        val controller = Robolectric.buildActivity(ShareCaptureActivity::class.java, intent)
        controller.get().engineFactory = { ocr }
        return controller.setup().get()
    }

    private fun shareText(text: String, subject: String? = null) = share(
        Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text)
            .putExtra(Intent.EXTRA_SUBJECT, subject)
    )

    private fun png() = ByteArrayOutputStream().also {
        Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    private fun shareImage(bytes: ByteArray): ShareCaptureActivity {
        val uri = Uri.parse("content://photos/1")
        shadowOf(app.contentResolver).registerInputStream(uri, bytes.inputStream())
        return share(Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri))
    }

    private fun notes(): List<NoteDetail> = runBlocking {
        app.container.core.listRecentNotes().map { app.container.core.getNote(it.id) }
    }

    /** Saving finishes on the main looper, which only runs while the test idles. */
    private fun until(condition: () -> Boolean) = compose.waitUntil(TIMEOUT) {
        compose.waitForIdle()
        condition()
    }

    private fun waitFor(text: String) = compose.waitUntilExactlyOneExists(hasText(text), TIMEOUT)

    @Test
    fun sharedQuoteSavesWithoutAThought() {
        val activity = shareText("Attention is the beginning of devotion", "Quote from the book Upstream")
        compose.onNode(hasSetTextAction()).assertIsFocused()
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        until { activity.isFinishing }

        val note = notes().single()
        assertEquals("", note.body)
        assertEquals(
            listOf(ContextContent.Source("Attention is the beginning of devotion", "Upstream")),
            note.contexts.map { it.content },
        )
        assertEquals("Saved to Seton", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun uncheckedContextIsNotSaved() {
        val activity = shareText("Upstream https://example.com/upstream")
        compose.onNodeWithText("Upstream").performClick()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Read this again")
        compose.onNodeWithText("Save").performClick()
        until { activity.isFinishing }

        val note = notes().single()
        assertEquals("Read this again", note.body)
        assertTrue(note.contexts.isEmpty())
    }

    @Test
    fun cancelStoresNothing() {
        val activity = shareText("A line I was only looking at")
        compose.onNodeWithText("Cancel").performClick()
        until { activity.isFinishing }
        assertTrue(notes().isEmpty())
    }

    @Test
    fun sharedImageIsCopiedOnlyWhenSaved() {
        val bytes = png()
        val cancelled = shareImage(bytes)
        waitFor("Words on screen")
        compose.onNodeWithText("Cancel").performClick()
        until { cancelled.isFinishing && temporaryImages.isEmpty() }
        assertEquals(0, managedImages.size)
        assertTrue(notes().isEmpty())

        val saved = shareImage(bytes)
        waitFor("Words on screen")
        compose.onNodeWithText("Save").performClick()
        until { saved.isFinishing && temporaryImages.isEmpty() }
        val stored = managedImages.single()
        assertEquals("png", stored.extension)
        assertArrayEquals(bytes, stored.readBytes())
        assertEquals(
            listOf(ContextContent.Image(stored.path), ContextContent.Source(quote = "Words on screen")),
            notes().single().contexts.map { it.content },
        )
    }

    @Test
    fun imageIsShownAndCanBeSavedBeforeItsTextIsRead() {
        reading = CompletableDeferred()
        val bytes = png()
        val activity = shareImage(bytes)
        waitFor("Image")
        compose.onNodeWithText("Image").assertIsOn()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Reading the text in the image…").performClick()
        compose.onNodeWithText("Save").assertIsEnabled().performClick()
        until { activity.isFinishing && temporaryImages.isEmpty() }
        val stored = managedImages.single()
        assertArrayEquals(bytes, stored.readBytes())
        assertEquals(listOf(ContextContent.Image(stored.path)), notes().single().contexts.map { it.content })
    }

    @Test
    fun correctedImageTextIsSavedWithoutTheImage() {
        val activity = shareImage(png())
        waitFor("Words on screen")
        compose.onNodeWithText("Image").performClick()
        compose.onNodeWithText("Edit").performClick()
        compose.onNode(hasSetTextAction() and hasContentDescription("Quote"))
            .performTextReplacement("Words on a page")
        compose.onNodeWithText("Save").performClick()
        until { activity.isFinishing && temporaryImages.isEmpty() }
        assertEquals(
            listOf(ContextContent.Source(quote = "Words on a page")),
            notes().single().contexts.map { it.content },
        )
        assertEquals(0, managedImages.size)
    }

    @Test
    fun failedSaveKeepsTheSheetAndLeavesNoImage() {
        val activity = shareImage(png())
        waitFor("Words on screen")
        compose.onNode(hasSetTextAction()).performTextInput("Keep me")
        // A file where the image directory belongs makes storing the image fail.
        val managed = File(app.filesDir, "capture-contexts/images")
        managed.parentFile!!.mkdirs()
        managed.writeText("not a directory")
        compose.onNodeWithText("Save").performClick()
        waitFor("Your note couldn’t be saved. Try again.")
        assertFalse(activity.isFinishing)
        compose.onNode(hasSetTextAction() and hasText("Keep me")).assertExists()
        assertTrue(notes().isEmpty())

        managed.delete()
        compose.onNodeWithText("Save").performClick()
        until { activity.isFinishing }
        assertEquals("Keep me", notes().single().body)
    }

    @Test
    fun assistantSavesTheSelectionAndDropsTheScreenshot() {
        val dialog = Dialog(app)
        var hides = 0
        val session = object : SetonVoiceInteractionSession(app, ocr) {
            override fun getWindow() = dialog
            override fun finish() { hides++ }
        }
        compose.runOnUiThread {
            val content = session.onCreateContentView()
            dialog.setContentView(content, FrameLayout.LayoutParams(MATCH, MATCH))
            dialog.window!!.setLayout(MATCH, MATCH)
            dialog.show()
        }
        val page = AssistContextExtractor.extract(null, null).copy(
            packageName = "com.brave.browser",
            webUri = "https://www.example.com/essay",
            nodes = listOf(AssistNodeSummary("A whole paragraph", "paragraph")),
            needsScreenshotOcrFallback = false,
        )
        fun show() = compose.runOnUiThread {
            session.onShow(null, 0)
            session.lifecycle.handleAssist(session.lifecycle.invocationId!!) { page }
            session.onHandleScreenshot(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        }

        show()
        waitFor("example.com")
        compose.onNode(hasSetTextAction()).assertIsFocused().performTextInput("Never mind")
        compose.onNodeWithText("Cancel").performClick()
        until { hides == 1 }
        assertTrue(notes().isEmpty())

        show()
        waitFor("example.com")
        compose.onNode(hasText("Never mind")).assertDoesNotExist()
        compose.onNodeWithText("Screenshot").assertIsOff()
        compose.onNodeWithText("Read text").performClick()
        waitFor("Words on screen")
        compose.onNodeWithText("Words on screen").performClick()
        compose.onNodeWithText("Save").performClick()
        until { hides == 2 }
        assertEquals(
            listOf(ContextContent.Url("https://www.example.com/essay", quote = "paragraph")),
            notes().single().contexts.map { it.content },
        )
        assertEquals(0, managedImages.size)

        show()
        waitFor("Screenshot")
        // The dialog's padding makes the card narrow enough for "Read text" to reach its middle.
        compose.onNodeWithText("Screenshot").performTouchInput { click(centerLeft + Offset(24f, 0f)) }
        compose.onNodeWithText("Save").performClick()
        until { hides == 3 }
        assertEquals("png", managedImages.single().extension)
        compose.runOnUiThread {
            session.onDestroy()
            dialog.dismiss()
        }
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
    }
}
