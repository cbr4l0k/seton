package com.seton.app.ui.editor

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.view.View
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.drawToBitmap
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.MainActivity
import com.seton.app.SetonApplication
import com.seton.app.core.ContextContent
import com.seton.app.core.NoteDetail
import com.seton.app.core.SaveNoteInput
import com.seton.app.ui.NOTE_ID
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-420dpi")
class EditorScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as SetonApplication
    private val notes get() = app.container.notes

    @Test
    fun togglingModesKeepsWhatWasTyped() {
        val note = open("plain", ContextContent.Tag("kept"))
        compose.onNodeWithContentDescription("Edit").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("# Title\n\n- [x] **bold** ~~gone~~ `code`")
        compose.onNodeWithContentDescription("Read").performClick()
        compose.onNodeWithText("Title").assertExists()
        compose.onNodeWithText("bold gone code").assertExists()
        compose.onNodeWithContentDescription("Done").assertExists()

        compose.onNodeWithContentDescription("Edit").performClick()
        compose.onNode(hasSetTextAction() and hasText("# Title", substring = true)).assertExists()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntilExactlyOneExists(hasText("Saved"), TIMEOUT)
        assertEquals("# Title\n\n- [x] **bold** ~~gone~~ `code`", stored(note).body)
        assertEquals(note.contexts, stored(note).contexts)
    }

    /** Not through the dialogs: a focused text field in one never goes idle under Robolectric. */
    @Test
    fun attachmentsAreSavedOnLeaving() {
        val source = ContextContent.Source(quote = "a line", label = "A book")
        val contexts = listOf(ContextContent.Tag("old"), source)
        val note = runBlocking { notes.saveNote(SaveNoteInput(body = "body", contexts = contexts)) }
        val editor = EditorViewModel(notes, SavedStateHandle(mapOf(NOTE_ID to note.id))) { it.toString() }
        waitFor(editor, EditorViewModel.Phase.Open)

        editor.addTag("new")
        editor.addTag("NEW")
        editor.addLink("https://example.org/page")
        editor.removeContext(0)
        editor.saveAndClose()
        waitFor(editor, EditorViewModel.Phase.Closed)
        assertEquals(
            listOf(source, ContextContent.Tag("new"), ContextContent.Url("https://example.org/page")),
            stored(note).contexts.map { it.content },
        )
    }

    @Test
    fun aRemovedSourceCanBePutBack() {
        val source = ContextContent.Source(quote = "a line", label = "A book")
        val note = open("body", source, ContextContent.Tag("t"))
        compose.onNodeWithContentDescription("Edit").performClick()
        compose.onNodeWithContentDescription("Remove source").performClick()
        compose.onNodeWithText("a line").assertDoesNotExist()
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntilExactlyOneExists(hasText("a line"), TIMEOUT)
        compose.onNodeWithText("Saved").assertIsNotEnabled()
        assertEquals(note.contexts, stored(note).contexts)
    }

    @Test
    fun reviewingSavesTheEditFirst() {
        val note = open("before")
        compose.onNodeWithContentDescription("Edit").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("after")
        compose.onNodeWithText("Mark reviewed").performClick()
        compose.waitUntilExactlyOneExists(hasText("Reviewed"), TIMEOUT)
        assertEquals("after", stored(note).body)
        assertNotNull(stored(note).reviewedAt)

        compose.onNodeWithText("Reviewed").performClick()
        compose.waitUntilExactlyOneExists(hasText("Mark reviewed"), TIMEOUT)
        assertNull(stored(note).reviewedAt)
    }

    @Test
    fun linksReopenTheirSource() {
        val passage = "https://example.org/essay#:~:text=the%20habit"
        shadowOf(app).checkActivities(false)
        open(
            "See [the essay](https://example.org/linked)",
            ContextContent.Url(passage, "On maintenance", "the habit"),
            ContextContent.Source(label = "Talk", uri = "https://youtu.be/x", mediaPositionMs = 134_000),
        )
        compose.onNodeWithText("See the essay").performFirstLinkClick()
        assertOpened("https://example.org/linked")
        compose.onNodeWithText("On maintenance").performClick()
        assertOpened(passage)
        compose.onNodeWithText("Talk").performClick()
        assertOpened("https://youtu.be/x?t=134s")

        // With nothing installed to open it, the note says so and stays open.
        shadowOf(app).checkActivities(true)
        compose.onNodeWithText("On maintenance").performClick()
        compose.waitForIdle()
        assertEquals("No app on this phone can open that link", ShadowToast.getTextOfLatestToast())
        compose.onNodeWithText("On maintenance").assertExists()
    }

    @Test
    fun aPickedImageIsStoredWithANewNote() {
        val bytes = File(app.cacheDir, "picked.png").also(::drawPicture).readBytes()
        val picked = Uri.parse("content://pictures/1")
        shadowOf(app.contentResolver).registerInputStream(picked, ByteArrayInputStream(bytes))
        compose.onNodeWithContentDescription("New note").performClick()
        compose.waitUntilExactlyOneExists(hasSetTextAction(), TIMEOUT)
        compose.onNodeWithText("Mark reviewed").assertIsNotEnabled()

        compose.onNodeWithContentDescription("Add images").performClick()
        compose.waitForIdle()
        shadowOf(compose.activity).run {
            receiveResult(nextStartedActivityForResult.intent, Activity.RESULT_OK, Intent().setData(picked))
        }
        compose.waitUntilExactlyOneExists(hasText("Saved"), TIMEOUT)

        val note = runBlocking { notes.getNote(notes.listRecentNotes(10).single().id) }
        val stored = File((note.contexts.single().content as ContextContent.Image).managedPath)
        assertEquals(File(app.filesDir, "capture-contexts/images"), stored.parentFile)
        assertArrayEquals(bytes, stored.readBytes())

        val image = hasContentDescription("Attached image")
        compose.waitUntilExactlyOneExists(image, TIMEOUT)
        compose.onNode(image).performClick()
        compose.waitUntilExactlyOneExists(image and hasAnyAncestor(isDialog()), TIMEOUT)
        compose.onNodeWithContentDescription("Close").performClick()
        compose.waitUntilDoesNotExist(isDialog(), TIMEOUT)
    }

    @Test
    fun anUnreadableImageAddsNothing() {
        val picked = Uri.parse("content://pictures/gone")
        shadowOf(app.contentResolver).registerInputStreamSupplier(picked) { throw SecurityException() }
        assertThrows(IOException::class.java) { runBlocking { app.importImage(picked) } }
        assertEquals(0, File(app.filesDir, "capture-contexts/images").list()!!.size)
    }

    @Test
    fun screenshots() {
        open(ESSAY, *essayContexts())
        compose.waitUntilExactlyOneExists(hasContentDescription("Attached image"), TIMEOUT)
        screenshot("note-read")
        compose.onNodeWithText("Night bus").performScrollTo()
        screenshot("note-contexts")
        compose.onNodeWithContentDescription("Attached image").performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(
            hasContentDescription("Attached image") and hasAnyAncestor(isDialog()), TIMEOUT,
        )
        screenshot("note-lightbox", ShadowDialog.getLatestDialog().window!!.decorView)
        compose.onNodeWithContentDescription("Close").performClick()

        compose.onNodeWithContentDescription("Edit").performClick()
        compose.onNode(hasSetTextAction()).performScrollTo()
        screenshot("note-edit")
        compose.onNodeWithText("Night bus").performScrollTo()
        screenshot("note-edit-contexts")
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-night-420dpi")
    fun darkScreenshot() {
        open(ESSAY, *essayContexts())
        compose.waitUntilExactlyOneExists(hasContentDescription("Attached image"), TIMEOUT)
        screenshot("note-read-dark")
        compose.onNodeWithText("Night bus").performScrollTo()
        screenshot("note-contexts-dark")
    }

    private fun essayContexts(): Array<ContextContent> {
        val picture = File(app.filesDir, "capture-contexts/images/desk.png")
        picture.parentFile!!.mkdirs()
        drawPicture(picture)
        return arrayOf(
            ContextContent.Tag("maintenance"), ContextContent.Tag("books"), ContextContent.Tag("habits"),
            ContextContent.Url(
                "https://www.example.org/essays/upkeep#:~:text=The%20unit%20of%20maintenance",
                "On upkeep", "The unit of maintenance is the habit, not the repair.",
            ),
            ContextContent.Source(quote = "What is kept in use is kept.", label = "A Reader, p. 41"),
            ContextContent.Source(
                label = "Night bus", mediaArtist = "The Brushes",
                uri = "https://youtu.be/example", mediaPositionMs = 134_000,
            ),
            ContextContent.Image(picture.path),
        )
    }

    /** Stores a note and opens it from the feed. */
    private fun open(body: String, vararg contexts: ContextContent): NoteDetail {
        val note = runBlocking { notes.saveNote(SaveNoteInput(body = body, contexts = contexts.toList())) }
        val card = hasText("Just now")
        compose.waitUntilExactlyOneExists(card, TIMEOUT)
        compose.onNode(card).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Edit"), TIMEOUT)
        return note
    }

    private fun waitFor(editor: EditorViewModel, phase: EditorViewModel.Phase) =
        compose.waitUntil(TIMEOUT) {
            // Nothing on screen shows this editor, so its coroutines have to be let run.
            compose.waitForIdle()
            editor.phase == phase
        }

    private fun stored(note: NoteDetail) = runBlocking { notes.getNote(note.id) }

    private fun assertOpened(url: String) {
        compose.waitForIdle()
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(url, intent.dataString)
    }

    /** A desk by a window, near enough. */
    private fun drawPicture(file: File) {
        val image = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        Canvas(image).run {
            drawColor(0xFFB9C7C4.toInt())
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            fun block(color: Long, left: Float, top: Float, right: Float, bottom: Float) {
                paint.color = color.toInt()
                drawRect(left, top, right, bottom, paint)
            }
            block(0xFFF1EBD9, 160f, 90f, 620f, 560f)
            block(0xFFB9C7C4, 380f, 90f, 400f, 560f)
            block(0xFF7A5B43, 0f, 640f, 1200f, 900f)
            block(0xFF0E5F6E, 720f, 440f, 780f, 640f)
            block(0xFFAD6A3A, 790f, 400f, 840f, 640f)
            block(0xFF2E3A37, 850f, 460f, 930f, 640f)
        }
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun screenshot(name: String, view: View = compose.activity.window.decorView) {
        val file = File("build/outputs/screenshots/$name-sdk${Build.VERSION.SDK_INT}.png")
        file.parentFile!!.mkdirs()
        compose.waitForIdle()
        file.outputStream().use { view.drawToBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TIMEOUT = 10_000L

        val ESSAY = """
            # Keeping things running

            Maintenance is **mostly attention**. The essay calls it *a habit*, not ~~a chore~~ an event.

            > Look at it every day and you will know when it changes.

            ## This week

            - [x] Oil the hinge
            - [ ] Back up the film scans
            - [ ] Reread [the essay](https://example.org/upkeep)

            1. Run `seton export` first
            2. Then copy the folder

            ```
            seton export --to ~/backup
            rsync -a ~/backup nas:/notes
            ```
        """.trimIndent()
    }
}
