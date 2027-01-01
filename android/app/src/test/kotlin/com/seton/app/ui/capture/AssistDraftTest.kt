package com.seton.app.ui.capture

import android.app.Application
import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.capture.assist.AssistCaptureResult
import com.seton.app.capture.assist.AssistContextExtractor
import com.seton.app.capture.assist.AssistNodeSummary
import com.seton.app.capture.media.MediaPlaybackState
import com.seton.app.capture.media.MediaSessionSnapshot
import com.seton.app.capture.media.MediaUrlCorrelator
import com.seton.app.capture.ocr.OcrResult
import com.seton.app.core.ContextContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class AssistDraftTest {
    private val empty = AssistContextExtractor.extract(null, null)
    private val song = MediaSessionSnapshot(
        packageName = "com.player", title = "Aria", artist = "Gould", album = null, durationMs = null,
        playbackState = MediaPlaybackState.PLAYING, rawPositionMs = 62_000, playbackSpeed = 1f,
        lastPositionUpdateTimeMs = null, adjustedPositionMs = 62_000,
    )

    private fun kept(draft: CaptureDraft) =
        draft.items.filter { it.keepByDefault }.map { (it as CaptureItem.Reference).content }

    @Test
    fun screenAloneIsOfferedButNotKept() {
        val capture = empty.copy(screenshotOcr = OcrResult("Home screen", "eng", 0, false))
        val draft = assistDraft(capture, Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
        assertEquals(listOf("screen-text", "screenshot"), draft.items.map { it.key })
        assertTrue(kept(draft).isEmpty())
        assertTrue(assistDraft(null, null).items.isEmpty())
    }

    @Test
    fun screenTextIsAnnouncedWhileItIsRead() {
        val screenshot = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        fun reading(capture: AssistCaptureResult, asked: Boolean = false) =
            assistDraft(capture, screenshot, askedToRead = asked).items.filterIsInstance<CaptureItem.Reading>()

        // Read unasked, it must not hold up saving.
        assertFalse(reading(empty.copy(needsScreenshotOcrFallback = true)).single().keepByDefault)
        val readable = empty.copy(needsScreenshotOcrFallback = false)
        assertTrue(reading(readable).isEmpty())
        assertTrue(reading(readable, asked = true).single().keepByDefault)

        val blank = assistDraft(
            readable.copy(screenshotOcr = OcrResult(" ", "eng", 0, false)), screenshot, askedToRead = true,
        )
        assertTrue(blank.foundNoText)
        assertEquals(listOf("screenshot"), blank.items.map { it.key })
    }

    @Test
    fun documentKeepsItsNameAndSelection() {
        val draft = assistDraft(
            empty.copy(
                intentData = "content://documents/document/primary%3ABooks%2Freport.pdf",
                nodes = listOf(AssistNodeSummary("The finding matters", "finding")),
            ),
            null,
        )
        assertEquals(
            listOf(
                ContextContent.Source(
                    quote = "finding",
                    label = "report.pdf",
                    uri = "content://documents/document/primary%3ABooks%2Freport.pdf",
                )
            ),
            kept(draft),
        )
    }

    @Test
    fun selectionFallsBackToTheAppName() {
        val capture = empty.copy(nodes = listOf(AssistNodeSummary("Some words", "words")))
        assertEquals(
            listOf(ContextContent.Source(quote = "words", label = "Reader")),
            kept(assistDraft(capture, null, "Reader")),
        )
    }

    @Test
    fun mediaIsKeptOnlyFromTheAppInFront() {
        val source = ContextContent.Source(
            label = "Aria", mediaArtist = "Gould", mediaPositionMs = 62_000,
        )
        for (front in listOf("com.player", "com.brave.browser")) {
            val draft = assistDraft(
                empty.copy(
                    packageName = front,
                    mediaContext = MediaUrlCorrelator.correlate(null, front, listOf(song)),
                ),
                null,
            )
            assertEquals(source, (draft.items.single() as CaptureItem.Reference).content)
            assertEquals(front == "com.player", draft.items.single().keepByDefault)
        }
    }

    @Test
    fun videoIsSavedOnceAtItsTimestamp() {
        val url = "https://www.youtube.com/watch?v=abc"
        val front = "com.brave.browser"
        val draft = assistDraft(
            empty.copy(
                packageName = front,
                webUri = url,
                mediaContext = MediaUrlCorrelator.correlate(url, front, listOf(song.copy(packageName = front))),
            ),
            null,
        )
        assertEquals(
            listOf(ContextContent.Url("$url&t=62s", "Aria — Gould @ 1:02")),
            draft.items.map { (it as CaptureItem.Reference).content },
        )
    }

    @Test
    fun numericDocumentSegmentFallsBackToAppLabel() {
        val draft = assistDraft(
            empty.copy(intentData = "content://org.readera.provider/docs/548"),
            null,
            appLabel = "ReadEra",
        )
        assertEquals(
            listOf(ContextContent.Source(label = "ReadEra", uri = "content://org.readera.provider/docs/548")),
            kept(draft),
        )
    }

    @Test
    fun documentAndOcrSourcesMergeIntoOneContext() {
        val merged = mergeDocumentAndOcrSources(
            listOf(
                ContextContent.Source(label = "report (1).pdf", uri = "file:///report.pdf"),
                ContextContent.Source(quote = "Modular rule systems", label = "MJ PDF"),
                ContextContent.Image("/tmp/screen.png"),
            )
        )
        assertEquals(
            listOf(
                ContextContent.Source(quote = "Modular rule systems", label = "report (1).pdf", uri = "file:///report.pdf"),
                ContextContent.Image("/tmp/screen.png"),
            ),
            merged,
        )
    }
}
