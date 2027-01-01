package com.seton.app.ui.capture

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.core.view.drawToBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.SetonApplication
import com.seton.app.core.ContextContent
import com.seton.app.core.SaveNoteInput
import com.seton.app.ui.SetonTheme
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Writes the images behind `android/docs/quick-capture.png` and `quick-capture-chips.png`. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QuickCaptureScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val quote = ContextContent.Url(
        url = "https://www.gutenberg.org/files/205",
        displayLabel = "Walden",
        quote = "I went to the woods because I wished to live deliberately, to front only the " +
            "essential facts of life.",
    )

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h731dp-night-420dpi")
    fun dark() = capture("dark")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h731dp-notnight-420dpi")
    fun light() = capture("light")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h731dp-night-420dpi")
    fun chipsDark() = captureChips("dark")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h731dp-notnight-420dpi")
    fun chipsLight() = captureChips("light")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h731dp-night-420dpi")
    fun tagsDark() = captureTags("dark")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h731dp-notnight-420dpi")
    fun tagsLight() = captureTags("light")

    private fun captureTags(theme: String) {
        val notes = ApplicationProvider.getApplicationContext<SetonApplication>().container.notes
        runBlocking {
            listOf(
                listOf("reading", "philosophy"), listOf("reading", "philosophy"), listOf("reading", "writing"),
                listOf("walden", "simplicity"), listOf("walden", "simplicity", "nature"), listOf("walking", "nature"),
                listOf("work"), listOf("work"), listOf("work"), listOf("slow web"),
            ).forEach { notes.saveNote(SaveNoteInput(body = "Note", contexts = it.map(ContextContent::Tag))) }
        }
        compose.setContent {
            SetonTheme {
                Box {
                    Page()
                    QuickCaptureSheet(
                        CaptureDraft(items = listOf(CaptureItem.Reference("page", quote))), onSaved = {}, onDismiss = {},
                    )
                }
            }
        }
        fun suggestion(text: String) = hasText(text) and hasClickAction() and !hasSetTextAction()
        fun waitFor(text: String) = compose.waitUntilAtLeastOneExists(suggestion(text), 10_000)
        fun waitUntilGone(text: String) = compose.waitUntilDoesNotExist(suggestion(text), 10_000)

        waitFor("#work")
        write("tags-top-$theme")

        compose.onNode(hasSetTextAction()).performTextInput("Deliberately is the word I keep skipping. #wa")
        waitUntilGone("#work")
        waitFor("New tag #wa")
        write("tags-typing-$theme")

        compose.onNode(suggestion("#walden")).performClick()
        waitFor("#reading")
        compose.onNode(suggestion("#simplicity")).performClick()
        waitFor("#nature")
        compose.waitUntil(10_000) { compose.onAllNodes(suggestion("#simplicity")).fetchSemanticsNodes().size == 1 }
        write("tags-related-$theme")
    }

    private fun captureChips(theme: String) {
        var items by mutableStateOf<List<CaptureItem>?>(null)
        compose.setContent {
            SetonTheme {
                Box {
                    Page()
                    items?.let {
                        key(it) {
                            QuickCaptureSheet(CaptureDraft(items = it), onSaved = {}, onDismiss = {}, onReadScreen = {})
                        }
                    }
                }
            }
        }
        val page = render()
        items = listOf(
            CaptureItem.Reference(
                "quote",
                ContextContent.Url(
                    "https://www.gutenberg.org/files/205#:~:text=I%20went", "Walden", quote.quote,
                ),
            ),
            CaptureItem.Reference(
                "link", ContextContent.Url("https://www.thoreausociety.org/visit", "Visiting Walden Pond"),
            ),
            CaptureItem.Reference(
                "media",
                ContextContent.Source(
                    label = "Walden, read aloud", mediaArtist = "LibriVox", mediaPositionMs = 754_000,
                ),
            ),
            CaptureItem.Picture("screenshot", CapturedImage.Screenshot(page), keepByDefault = false),
        )
        write("chips-$theme")

        val file = CapturedImage.Screenshot(page).writeTo(compose.activity.cacheDir, "page-$theme")
        val image = CaptureItem.Picture("image", CapturedImage.Shared(file), keepByDefault = true)
        items = listOf(image, CaptureItem.Reading("text", PictureKind.Shared, keepByDefault = true))
        compose.onNode(hasSetTextAction()).performTextInput("The choosing, not the woods.")
        write("reading-$theme")

        items = listOf(
            image.copy(keepByDefault = false),
            CaptureItem.Reference(
                "text",
                ContextContent.Source(quote = quote.quote!!.replace("the woods", "tbe woods")),
                readFrom = PictureKind.Shared,
            ),
        )
        compose.onNodeWithText("Edit").performClick()
        compose.onNode(hasSetTextAction() and hasContentDescription("Quote")).performTextReplacement(quote.quote!!)
        write("editing-$theme")
    }

    private fun capture(theme: String) {
        // The screenshot offered is the page itself, as the assistant would take it.
        var draft by mutableStateOf<CaptureDraft?>(null)
        compose.setContent {
            SetonTheme {
                Box {
                    Page()
                    draft?.let { QuickCaptureSheet(it, onSaved = {}, onDismiss = {}, onReadScreen = {}) }
                }
            }
        }
        val page = CapturedImage.Screenshot(render())
        draft = CaptureDraft(
            items = listOf(
                CaptureItem.Reference("page", quote),
                CaptureItem.Picture("screenshot", page, keepByDefault = false),
            )
        )
        write("empty-$theme")
        compose.onNode(hasSetTextAction()).performTextInput(
            "Deliberately is the word I keep skipping. Not the woods, the choosing."
        )
        write("written-$theme")
    }

    private fun render(): Bitmap {
        compose.waitForIdle()
        return compose.activity.window.decorView.drawToBitmap()
    }

    private fun write(name: String) {
        val file = File("build/outputs/screenshots/quick-capture-$name.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { render().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Stands in for the app behind the sheet. */
    @Composable
    private fun Page() {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Walden", style = MaterialTheme.typography.headlineMedium)
                Text(WALDEN, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }

    private companion object {
        const val WALDEN = "I went to the woods because I wished to live deliberately, to front only the " +
            "essential facts of life, and see if I could not learn what it had to teach, and not, when I " +
            "came to die, discover that I had not lived. I did not wish to live what was not life, living " +
            "is so dear; nor did I wish to practise resignation, unless it was quite necessary. I wanted " +
            "to live deep and suck out all the marrow of life, to live so sturdily and Spartan-like as to " +
            "put to rout all that was not life, to cut a broad swath and shave close, to drive life into " +
            "a corner, and reduce it to its lowest terms."
    }
}
