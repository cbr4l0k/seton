package com.seton.app.ui.search

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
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
import com.seton.app.core.LocalCoreBridge
import com.seton.app.core.SaveNoteInput
import java.io.File
import java.time.Duration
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
class SearchScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as SetonApplication
    private val notes get() = app.container.notes

    @Test
    fun aResultOpensItsNoteAndBackReturnsToTheSearch() {
        add("Café notes 🚀 from Lisbon")
        add("Something else")
        openSearch()
        waitFor("Find a note")
        type("cafe")
        waitFor("Café notes 🚀 from Lisbon")
        compose.onNodeWithText("Something else").assertDoesNotExist()

        compose.onNodeWithText("Café notes 🚀 from Lisbon").performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Edit"), TIMEOUT)
        compose.onNodeWithText("Café notes 🚀 from Lisbon").assertExists()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilExactlyOneExists(hasSetTextAction() and hasText("cafe"), TIMEOUT)
        waitFor("Café notes 🚀 from Lisbon")
    }

    @Test
    fun marksMultiByteMatchesInBodiesQuotesAndTags() {
        add(
            "👩‍🚀🚀 El niño comió piñata, 日本語 🎉",
            ContextContent.Tag("🎈 piñatas"),
            ContextContent.Url("https://example.org", "Page", "“Una piñata 🪅 rota”"),
        )
        openSearch()
        type("pinata")
        waitFor("👩‍🚀🚀 El niño comió piñata, 日本語 🎉")
        assertEquals(listOf("piñata"), marked("👩‍🚀🚀 El niño comió piñata, 日本語 🎉"))
        assertEquals(listOf("piñata"), marked("“Una piñata 🪅 rota”"))
        assertEquals(listOf("piñatas"), marked("🎈 piñatas"))

        compose.onNode(hasSetTextAction()).performTextReplacement("日本")
        compose.waitUntil(TIMEOUT) { marked("👩‍🚀🚀 El niño comió piñata, 日本語 🎉") == listOf("日本語") }
    }

    @Test
    fun tagsNarrowResultsWithAndWithoutWords() {
        add("Walking home", ContextContent.Tag("city"))
        add("Walking the ridge", ContextContent.Tag("nature"), ContextContent.Tag("city"))
        add("Moss", ContextContent.Tag("nature"))
        openSearch()

        // No words: every note with the tag.
        chip("#nature").let { compose.onNode(it).performClick() }
        waitFor("Moss")
        waitFor("Walking the ridge")
        compose.onNodeWithText("Walking home").assertDoesNotExist()
        compose.onNode(chip("#nature") and isSelected()).assertExists()

        type("walk")
        compose.waitUntilDoesNotExist(hasText("Moss"), TIMEOUT)
        compose.onNodeWithText("Walking the ridge").assertExists()

        compose.onNode(chip("#nature")).performClick()
        waitFor("Walking home")
        compose.onNode(chip("#nature") and isSelected()).assertDoesNotExist()

        compose.onNodeWithContentDescription("Clear search").performClick()
        waitFor("Find a note")
    }

    @Test
    fun saysSoWhenNothingMatches() {
        add("A note")
        openSearch()
        type("zebra 🦓")
        waitFor("No matches")
        // The index has no emoji in it, so this must not list everything.
        compose.onNode(hasSetTextAction()).performTextReplacement("🚀")
        compose.waitForIdle()
        compose.onNodeWithText("No matches").assertExists()
        compose.onNode(hasSetTextAction()).performTextReplacement("no")
        waitFor("A note")
    }

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h731dp-night-420dpi")
    fun darkScreenshots() = screenshots("dark")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h731dp-notnight-420dpi")
    fun lightScreenshots() = screenshots("light")

    /** Writes the images behind `android/docs/search.png`. */
    private fun screenshots(theme: String) {
        add(
            "Ferry times: last boat back is 18:40 on Sundays", Duration.ofDays(9),
            ContextContent.Tag("travel"),
        )
        add(
            "Ask the café on the corner whether they still roast on Tuesdays ☕", Duration.ofDays(6),
            ContextContent.Tag("coffee"), ContextContent.Tag("errands"),
        )
        add(
            "The choosing, not the woods.", Duration.ofDays(3),
            ContextContent.Tag("reading"), ContextContent.Tag("travel"),
            ContextContent.Url(
                "https://example.org/essay", "On cafés",
                "A café is a place to be alone in company, which is most of what writing asks for.",
            ),
        )
        add(
            "Lisbon 🇵🇹 day two: tram 28 up, walk down. Cafés by the river are twice the price, " +
                "so go one street back 🚋 and look for the tiled doorway.",
            Duration.ofHours(5),
            ContextContent.Tag("travel"), ContextContent.Tag("cafés"), ContextContent.Tag("lisbon"),
        )
        openSearch()
        compose.waitUntilExactlyOneExists(chip("#coffee"), TIMEOUT)
        write("idle-$theme")
        type("cafe")
        compose.waitUntilAtLeastOneExists(hasText("Lisbon", substring = true) and hasClickAction(), TIMEOUT)
        write("results-$theme")
        compose.onNode(chip("#travel")).performClick()
        compose.waitUntilDoesNotExist(hasText("Ask the café", substring = true), TIMEOUT)
        write("filtered-$theme")
        compose.onNode(hasSetTextAction()).performTextReplacement("cafeteria")
        waitFor("No matches")
        write("empty-$theme")
    }

    private fun add(body: String, vararg contexts: ContextContent) = add(body, Duration.ZERO, *contexts)

    private fun add(body: String, age: Duration, vararg contexts: ContextContent) = runBlocking {
        val note = notes.saveNote(SaveNoteInput(body = body, contexts = contexts.toList()))
        SQLiteDatabase.openDatabase(
            File(app.filesDir, LocalCoreBridge.FILE_NAME).path, null, SQLiteDatabase.OPEN_READWRITE,
        ).use {
            it.execSQL(
                "UPDATE notes SET updated_at = updated_at - ? WHERE id = ?", arrayOf<Any>(age.toMillis(), note.id),
            )
        }
        if (age > Duration.ofDays(1)) notes.setReviewed(note.id, true)
    }

    private fun openSearch() {
        compose.onNode(hasText("Search") and isSelectable()).performClick()
        compose.waitUntilExactlyOneExists(hasSetTextAction(), TIMEOUT)
    }

    private fun type(text: String) = compose.onNode(hasSetTextAction()).performTextInput(text)

    private fun chip(label: String) = hasText(label) and hasClickAction() and !hasSetTextAction()

    private fun waitFor(text: String) = compose.waitUntilExactlyOneExists(hasText(text), TIMEOUT)

    /** The highlighted parts of the text on screen that reads [text]. */
    private fun marked(text: String): List<String> =
        compose.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.Text)!!.single { it.text == text }
            .let { shown -> shown.spanStyles.map { shown.text.substring(it.start, it.end) } }

    private fun write(name: String) {
        val file = File("build/outputs/screenshots/search-$name.png")
        file.parentFile!!.mkdirs()
        compose.waitForIdle()
        val image = compose.activity.window.decorView.drawToBitmap()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
