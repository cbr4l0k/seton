package com.seton.app.ui.tags

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.drawToBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.MainActivity
import com.seton.app.SetonApplication
import com.seton.app.core.ContextContent
import com.seton.app.core.SaveNoteInput
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-420dpi")
class TagsScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as SetonApplication
    private val notes get() = app.container.notes

    @Test
    fun listsCountsAndRelatedTagsInEitherOrder() {
        add("One", "walks", "city")
        add("Two", "walks", "city")
        add("Three", "walks", "birds")
        runBlocking { notes.deleteNote(add("Gone", "attic").id) }
        openTags()
        waitFor("#walks")

        compose.onNode(hasText("#walks") and hasText("3 notes") and hasText("Often with city, birds")).assertExists()
        compose.onNode(hasText("#birds") and hasText("1 note") and hasText("Often with walks")).assertExists()
        compose.onNode(hasText("#attic") and hasText("No notes")).assertIsNotEnabled()
        assertInOrder("#walks", "#city", "#birds", "#attic")

        compose.onNodeWithText("A to Z").performClick()
        compose.onNode(hasText("A to Z") and isSelectable()).assertIsSelected()
        compose.waitUntil(TIMEOUT) { top("#attic") < top("#walks") }
        assertInOrder("#attic", "#birds", "#city", "#walks")
    }

    @Test
    fun filtersByName() {
        add("One", "Cafés", "birds")
        openTags()
        waitFor("#birds")
        compose.onNode(hasSetTextAction()).performTextInput("cafe")
        compose.waitUntilDoesNotExist(hasText("#birds"), TIMEOUT)
        compose.onNodeWithText("#Cafés").assertExists()

        compose.onNode(hasSetTextAction()).performTextReplacement("zebra")
        waitFor("No matches")
        compose.onNodeWithContentDescription("Clear search").performClick()
        waitFor("#birds")
    }

    @Test
    fun aTagOpensItsNotesAndBackReturnsToTheList() {
        // A name that would break a route it isn't escaped in.
        add("Written by the sea", "R&D / 50% #1?")
        add("Something else", "other")
        openTags()
        waitFor("#other")
        compose.onNode(hasSetTextAction()).performTextInput("r&d")
        compose.waitUntilDoesNotExist(hasText("#other"), TIMEOUT)
        compose.onNodeWithText("#R&D / 50% #1?").performClick()

        waitFor("Written by the sea")
        compose.onNode(hasText("#R&D / 50% #1?") and isSelected()).assertExists()
        compose.onNodeWithText("Something else").assertDoesNotExist()

        // A note opened from here comes back here.
        compose.onNodeWithText("Written by the sea").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Edit"), TIMEOUT)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasText("#R&D / 50% #1?") and isSelected(), TIMEOUT)

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasSetTextAction() and hasText("r&d"), TIMEOUT)
        compose.onNode(hasText("Tags") and isSelectable()).assertIsSelected()

        // The Search tab was not touched.
        compose.onNode(hasText("Search") and isSelectable()).performClick()
        waitFor("Find a note")
    }

    @Test
    fun renamesATagOnceTheNameIsFree() {
        val note = add("One", "wlaks", "city")
        openTags()
        waitFor("#wlaks")
        choose("wlaks", "Rename")
        waitFor("This changes the tag on 1 note.")
        // Nothing to do until the name is a new one.
        confirm("Rename").assertIsNotEnabled()
        nameField().performTextReplacement(" # ")
        confirm("Rename").assertIsNotEnabled()

        nameField().performTextReplacement("City")
        confirm("Rename").performClick()
        waitFor("You already have a tag with that name.")
        nameField().performTextReplacement("#walks")
        compose.onNodeWithText("You already have a tag with that name.").assertDoesNotExist()
        confirm("Rename").performClick()

        compose.waitUntilDoesNotExist(isDialog(), TIMEOUT)
        waitFor("#walks")
        compose.onNodeWithText("#wlaks").assertDoesNotExist()
        compose.onNode(hasText("#city") and hasText("Often with walks")).assertExists()
        assertEquals(listOf("walks", "city"), tagsOf(note.id))
    }

    @Test
    fun deletesATagOnlyOnceConfirmed() {
        val note = add("One", "walks", "city")
        openTags()
        waitFor("#walks")
        choose("walks", "Delete")
        waitFor("It will be taken off 1 note. The note itself stays.")
        confirm("Cancel").performClick()
        compose.waitUntilDoesNotExist(isDialog(), TIMEOUT)
        assertEquals(listOf("walks", "city"), tagsOf(note.id))

        choose("walks", "Delete")
        waitFor("Delete #walks?")
        confirm("Delete").performClick()
        compose.waitUntilDoesNotExist(hasText("#walks"), TIMEOUT)
        compose.onNode(hasText("Often with", substring = true)).assertDoesNotExist()
        assertEquals(listOf("city"), tagsOf(note.id))

        choose("city", "Delete")
        confirm("Delete").performClick()
        waitFor("No tags yet")
        assertEquals("One", runBlocking { notes.getNote(note.id).body })
    }

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp-night-420dpi")
    fun darkScreenshots() = screenshots("dark")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp-notnight-420dpi")
    fun lightScreenshots() = screenshots("light")

    /** Writes the images behind `android/docs/tags.png`. */
    private fun screenshots(theme: String) {
        repeat(9) { add("Note", "reading", "writing") }
        repeat(5) { add("Note", "reading", "philosophy") }
        repeat(4) { add("Note", "reading", "cafés") }
        repeat(7) { add("Note", "travel", "lisbon") }
        repeat(4) { add("Note", "travel", "cafés", "lisbon") }
        repeat(3) { add("Note", "travel", "trains") }
        repeat(2) { add("Note", "errands", "cafés") }
        repeat(3) { add("Note", "errands") }
        add("Note", "writing", "letters")
        runBlocking { notes.deleteNote(add("Note", "moving house").id) }
        openTags()
        waitFor("#reading")
        write("list-$theme", render())

        choose("lisbon", "Rename")
        compose.waitUntilExactlyOneExists(isDialog(), TIMEOUT)
        nameField().performTextReplacement("portugal")
        write("rename-$theme", renderWithDialog())
        nameField().performTextReplacement("travel")
        confirm("Rename").performClick()
        waitFor("You already have a tag with that name.")
        write("duplicate-$theme", renderWithDialog())
        confirm("Cancel").performClick()
        compose.waitUntilDoesNotExist(isDialog(), TIMEOUT)

        choose("lisbon", "Delete")
        compose.waitUntilExactlyOneExists(isDialog(), TIMEOUT)
        write("delete-$theme", renderWithDialog())
        confirm("Cancel").performClick()
        compose.waitUntilDoesNotExist(isDialog(), TIMEOUT)

        compose.onNodeWithText("#travel").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Back"), TIMEOUT)
        compose.waitUntilAtLeastOneExists(hasText("Note"), TIMEOUT)
        write("notes-$theme", render())
    }

    private fun add(body: String, vararg tags: String) = runBlocking {
        notes.saveNote(SaveNoteInput(body = body, contexts = tags.map(ContextContent::Tag)))
    }

    private fun tagsOf(noteId: String) =
        runBlocking { notes.getNote(noteId).contexts.map { (it.content as ContextContent.Tag).label } }

    private fun openTags() = compose.onNode(hasText("Tags") and isSelectable()).performClick()

    private fun choose(tag: String, action: String) {
        compose.onNodeWithContentDescription("Options for #$tag").performClick()
        waitFor(action)
        if (action == "Delete") {
            compose.onNodeWithText(action).performClick()
            return
        }
        // Robolectric lays out a text field in a dialog forever if the window wraps its content, so
        // the window gets a fixed size before its first layout: no step here waits for the app to be idle.
        val click = compose.onNodeWithText(action).fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread {
            click()
            Snapshot.sendApplyNotifications()
        }
        compose.mainClock.advanceTimeUntil { ShadowDialog.getLatestDialog()?.isShowing == true }
        compose.runOnUiThread {
            val margins = (48 * compose.activity.resources.displayMetrics.density).toInt()
            ShadowDialog.getLatestDialog().window!!
                .setLayout(compose.activity.window.decorView.width - margins, MATCH_PARENT)
        }
        compose.mainClock.autoAdvance = true
    }

    private fun nameField() = compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))

    private fun confirm(label: String) =
        compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog()))

    private fun top(text: String) = compose.onNodeWithText(text).getUnclippedBoundsInRoot().top

    private fun assertInOrder(vararg labels: String) =
        assertTrue(labels.toList().zipWithNext().all { (above, below) -> top(above) < top(below) })

    private fun waitFor(text: String) = compose.waitUntilExactlyOneExists(hasText(text), TIMEOUT)

    private fun render(): Bitmap {
        compose.waitForIdle()
        return compose.activity.window.decorView.drawToBitmap()
    }

    /** A dialog is a window of its own, so it is drawn over the dimmed screen here. */
    private fun renderWithDialog(): Bitmap {
        val screen = render().copy(Bitmap.Config.ARGB_8888, true)
        val window = ShadowDialog.getLatestDialog().window!!
        val dialog = window.decorView.drawToBitmap()
        Canvas(screen).run {
            drawColor(Color.argb(window.attributes.dimAmount, 0f, 0f, 0f))
            drawBitmap(dialog, (width - dialog.width) / 2f, (height - dialog.height) / 2f, null)
        }
        return screen
    }

    private fun write(name: String, image: Bitmap) {
        val file = File("build/outputs/screenshots/tags-$name.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
