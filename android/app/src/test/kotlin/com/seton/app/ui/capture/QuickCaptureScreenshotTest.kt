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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.core.view.drawToBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.core.ContextContent
import com.seton.app.ui.SetonTheme
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Writes the images behind `android/docs/quick-capture.png`. */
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
