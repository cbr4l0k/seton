package com.seton.app.ui.capture

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.SetonApplication
import com.seton.app.core.ContextContent
import com.seton.app.ui.SetonTheme
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/** What the sheet shows for each kind of capture, and what it then saves. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CaptureItemCardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app = ApplicationProvider.getApplicationContext<SetonApplication>()
    private var saved = false
    private var draft by mutableStateOf(CaptureDraft())

    private val note = hasSetTextAction() and !hasContentDescription("Quote")
    private val quoteField = hasSetTextAction() and hasContentDescription("Quote")

    private val book = ContextContent.Source(quote = "Attention is the begining", label = "Upstream")
    private val scanned = CaptureItem.Reference(
        "text", ContextContent.Source(quote = "Tbe woods"), readFrom = PictureKind.Shared,
    )
    private val screenshot = CaptureItem.Picture(
        "screenshot",
        CapturedImage.Screenshot(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)),
        keepByDefault = false,
    )

    private fun show(vararg items: CaptureItem, onReadScreen: (() -> Unit)? = null) {
        draft = CaptureDraft(items = items.toList())
        compose.setContent {
            SetonTheme {
                QuickCaptureSheet(draft, onSaved = { saved = true }, onDismiss = {}, onReadScreen = onReadScreen)
            }
        }
    }

    private fun show(content: ContextContent) = show(CaptureItem.Reference("item", content))

    /** The card, which reads out everything on it as one checkbox. */
    private fun card(vararg texts: String) =
        compose.onNode(texts.fold(isToggleable()) { matcher, text -> matcher and hasText(text) })

    private fun save(): List<ContextContent> {
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(10_000) {
            compose.waitForIdle()
            saved
        }
        return runBlocking {
            app.container.core.listRecentNotes().map { app.container.core.getNote(it.id) }
        }.single().contexts.map { it.content }
    }

    @Test
    fun linkShowsItsTitleSiteAndWhereItOpens() {
        show(
            CaptureItem.Reference("a", ContextContent.Url("https://www.example.com/a#:~:text=woods", "Walden")),
            CaptureItem.Reference("b", ContextContent.Url("https://youtu.be/abc?t=1h2m3s", "A talk")),
            CaptureItem.Reference("c", ContextContent.Url("https://plain.example/page")),
        )
        card("Walden", "example.com", "Opens at the quote").assertIsOn()
        card("A talk", "youtu.be", "@ 1:02:03").assertIsOn()
        card("plain.example").assertTextEquals("plain.example")
    }

    @Test
    fun mediaShowsWhoIsPlayingAndWhere() {
        show(
            CaptureItem.Reference(
                "song", ContextContent.Source(label = "Aria", mediaArtist = "Gould", mediaPositionMs = 62_000),
            ),
            CaptureItem.Reference(
                "video",
                ContextContent.Url("https://www.youtube.com/watch?v=abc&t=754s", "Tides — PBS @ 12:34"),
                playing = Playing("Tides", "PBS"),
            ),
        )
        card("Aria").assertTextEquals("Aria", "Gould", "@ 01:02")
        card("Tides").assertTextEquals("Tides", "PBS", "@ 12:34")
    }

    @Test
    fun everyKindOfCardCanBeDropped() {
        show(
            CaptureItem.Reference("link", ContextContent.Url("https://example.com", "A page")),
            CaptureItem.Reference("book", book),
            CaptureItem.Reference("song", ContextContent.Source(label = "Aria", mediaPositionMs = 1_000)),
            scanned,
            screenshot.copy(keepByDefault = true),
        )
        for (text in listOf("A page", "Upstream", "Aria", "Tbe woods", "Screenshot")) {
            card(text).performScrollTo().assertIsOn().performClick().assertIsOff()
        }
        compose.onNodeWithText("Save").assertIsNotEnabled()
        card("Aria").performScrollTo().performClick()
        assertEquals(listOf(ContextContent.Source(label = "Aria", mediaPositionMs = 1_000)), save())
        assertTrue(File(app.filesDir, "capture-contexts/images").listFiles().isNullOrEmpty())
    }

    @Test
    fun editedQuoteIsSavedWithItsSource() {
        show(book)
        card("Attention is the begining", "Upstream").assertIsOn()
        compose.onNodeWithText("Edit").performClick()
        compose.onNode(quoteField).assertIsFocused().performTextReplacement(" Attention is the beginning\n")
        compose.onNodeWithText("Done").performClick()
        compose.onNode(quoteField).assertDoesNotExist()
        compose.onNode(note).assertIsFocused()
        card("Attention is the beginning").assertIsOn()
        assertEquals(listOf(book.copy(quote = "Attention is the beginning")), save())
    }

    @Test
    fun recognizedTextCanBeCorrectedAndSavedWithoutClosingIt() {
        show(scanned.copy(keepByDefault = false))
        card("Tbe woods", "Read from the image").assertIsOff()
        compose.onNodeWithText("Edit").performClick()
        compose.onNode(quoteField).performTextReplacement("The woods")
        // Correcting it means wanting it.
        compose.onNode(isToggleable()).assertIsOn()
        assertEquals(listOf(ContextContent.Source(quote = "The woods")), save())
    }

    @Test
    fun clearedQuoteIsLeftOutUntilTickedAgain() {
        show(book)
        compose.onNodeWithText("Edit").performClick()
        compose.onNode(quoteField).performTextClearance()
        compose.onNode(isToggleable()).assertIsOff()
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.onNodeWithText("Done").performClick()
        card("Attention is the begining").assertIsOff().performClick().assertIsOn()
        assertEquals(listOf(book), save())
    }

    @Test
    fun clearingTheQuoteOnALinkKeepsTheLink() {
        val link = CaptureItem.Reference("page", ContextContent.Url("https://example.com", "A page", "words"))
        assertEquals(ContextContent.Url("https://example.com", "A page"), (link.withQuote(" ") as CaptureItem.Reference).content)
        assertNull(CaptureItem.Reference("book", book).withQuote(" "))
    }

    @Test
    fun screenshotIsStoredOnlyWhenTicked() {
        var asked = 0
        show(screenshot, onReadScreen = { asked++ })
        card("Screenshot").assertIsOff()
        compose.onNodeWithText("Read text").performClick()
        assertEquals(1, asked)
        card("Screenshot").assertIsOff().performClick()
        val image = save().single() as ContextContent.Image
        assertTrue(File(image.managedPath).isFile)
    }

    @Test
    fun writingGoesOnWhileTextIsBeingRead() {
        val reading = CaptureItem.Reading("text", PictureKind.Shared, keepByDefault = true)
        show(reading)
        card("Reading the text in the image…").assertIsDisplayed().assertIsOn()
        compose.onNode(note).performTextInput("Before")
        // Saving now would lose the text the user is waiting for.
        compose.onNodeWithText("Save").assertIsNotEnabled()

        draft = CaptureDraft(items = listOf(scanned))
        card("Tbe woods").assertIsOn()
        compose.onNode(note).assertIsFocused().performTextInput(" and after")
        compose.onNode(note and hasText("Before and after")).assertExists()
        compose.onNodeWithText("Save").assertIsEnabled()
        assertEquals(listOf(scanned.content), save())
    }

    @Test
    fun textBeingReadCanBeDroppedToSaveNow() {
        show(CaptureItem.Reading("text", PictureKind.Shared, keepByDefault = true))
        compose.onNode(note).performTextInput("Just this")
        card("Reading the text in the image…").performClick()
        compose.onNodeWithText("Save").assertIsEnabled()
        // The choice holds once the text arrives.
        draft = CaptureDraft(items = listOf(scanned))
        card("Tbe woods").assertIsOff()
        assertTrue(save().isEmpty())
    }

    @Test
    fun saysWhenTheScreenHasNoText() {
        show(screenshot)
        draft = draft.copy(foundNoText = true)
        compose.onNodeWithText("No text found on the screen.").assertExists()
    }

    @Test
    fun linkTimesAreReadOnlyWhenTheyAreTimes() {
        for ((time, seconds) in mapOf(
            "62" to 62L, "62s" to 62L, "1m2s" to 62L, "1h" to 3600L,
            "" to null, "0" to null, "abc" to null, "1700000000" to null, "999999" to null,
        )) {
            assertEquals(time, seconds, linkedSeconds("https://youtu.be/abc?si=x&t=$time"))
        }
        assertEquals(30L, linkedSeconds("https://vimeo.com/1#t=30s"))
        assertNull(linkedSeconds("https://example.com/?start=62#:~:text=t"))
    }
}
