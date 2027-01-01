package com.seton.app.ui.capture

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.SetonApplication
import com.seton.app.core.ContextContent
import com.seton.app.core.NoteDetail
import com.seton.app.core.SaveNoteInput
import com.seton.app.ui.SetonTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/** The suggestion strip, against real storage. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QuickCaptureTagsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val notes = ApplicationProvider.getApplicationContext<SetonApplication>().container.notes
    private val field = hasSetTextAction()
    private var saved = false

    /** Saves one note for each list of tags, then opens the sheet. */
    private fun show(vararg tagged: List<String>) {
        runBlocking {
            tagged.forEach { notes.saveNote(SaveNoteInput(body = "old", contexts = it.map(ContextContent::Tag))) }
        }
        compose.setContent {
            SetonTheme { QuickCaptureSheet(CaptureDraft(), onSaved = { saved = true }, onDismiss = {}) }
        }
    }

    private fun suggestion(text: String) =
        hasText(text) and hasClickAction() and !field and !hasContentDescription("Remove tag")

    private fun attached(label: String) = hasText("#$label") and hasContentDescription("Remove tag")

    private fun waitFor(text: String) = compose.waitUntilExactlyOneExists(suggestion(text), TIMEOUT)

    private fun waitUntilGone(text: String) = compose.waitUntilDoesNotExist(suggestion(text), TIMEOUT)

    private fun type(text: String) = compose.onNode(field).performTextInput(text)

    private fun tap(text: String) {
        waitFor(text)
        compose.onNode(suggestion(text)).performScrollTo().performClick()
    }

    private fun left(text: String) = compose.onNode(suggestion(text)).getBoundsInRoot().left

    private fun save(): NoteDetail {
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(TIMEOUT) {
            compose.waitForIdle()
            saved
        }
        return runBlocking { notes.listRecentNotes(10).map { notes.getNote(it.id) } }.single { it.body != "old" }
    }

    private val NoteDetail.tags get() = contexts.map { (it.content as ContextContent.Tag).label }

    @Test
    fun idleSuggestsTheMostUsedTagsThenRelatedOnes() {
        show(listOf("books", "walden"), listOf("books"), listOf("books"), listOf("rust"), listOf("rust"))
        waitFor("#walden")
        assertTrue(left("#books") < left("#rust") && left("#rust") < left("#walden"))

        tap("#books")
        waitUntilGone("#books")
        compose.waitUntil(TIMEOUT) { left("#walden") < left("#rust") }
        compose.onNode(attached("books")).assertExists()
        compose.onNode(field).assertIsFocused().assertTextEquals("Add a thought", "", includeEditableText = true)
        // seton-core won't store a note that is only tags.
        compose.onNodeWithText("Save").assertIsNotEnabled()

        compose.onNode(attached("books")).performClick()
        waitFor("#books")
        tap("#walden")
        type("Simplify")
        save().run {
            assertEquals("Simplify", body)
            assertEquals(listOf("walden"), tags)
        }
    }

    @Test
    fun typingFiltersAndCompletesInPlace() {
        show(listOf("walden", "woods", "rust"))
        waitFor("#rust")
        type("On  today")
        compose.onNode(field).performTextInputSelection(TextRange(3))
        type("#w")
        waitUntilGone("#rust")
        waitFor("#woods")
        type("al")
        waitUntilGone("#woods")
        tap("#walden")
        compose.onNode(field).assertIsFocused().assertTextEquals("On #walden today")
        type("again")
        compose.onNode(field).assertTextEquals("On #walden againtoday")
        // It is on the note now, so it isn't offered again.
        waitFor("#rust")
        compose.onNode(suggestion("#walden")).assertDoesNotExist()
        assertEquals(listOf("walden"), save().tags)
    }

    @Test
    fun aNewTagCanBeAdded() {
        show()
        type("Notes on #solitude")
        tap("New tag #solitude")
        compose.onNode(field).assertTextEquals("Notes on #solitude ")
        save().run {
            assertEquals("Notes on #solitude", body)
            assertEquals(listOf("solitude"), tags)
        }
    }

    @Test
    fun aKnownTagIsNotOfferedAsNew() {
        show(listOf("Walden"))
        type("#walden")
        tap("#Walden")
        compose.onNode(field).assertTextEquals("#Walden ")
        type("#walden")
        waitUntilGone("#Walden")
        compose.onNode(suggestion("New tag #walden")).assertDoesNotExist()
        assertEquals(listOf("Walden"), save().tags)
    }

    @Test
    fun aTagWithASpaceIsAttachedInsteadOfWritten() {
        show(listOf("Applied cryptography"))
        type("Keys #app")
        tap("#Applied cryptography")
        compose.onNode(field).assertTextEquals("Keys ")
        compose.onNode(attached("Applied cryptography")).assertExists()
        save().run {
            assertEquals("Keys", body)
            assertEquals(listOf("Applied cryptography"), tags)
        }
    }

    @Test
    fun attachedAndWrittenTagsAreSavedOnce() {
        show(listOf("books"))
        tap("#books")
        compose.onNode(field).performTextReplacement("#Books and #ideas, but not #42")
        assertEquals(listOf("books", "ideas"), save().tags)
    }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
