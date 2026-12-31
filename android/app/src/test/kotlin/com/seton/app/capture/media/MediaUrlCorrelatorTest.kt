package com.seton.app.capture.media

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29])
class MediaUrlCorrelatorTest {
    private val brave = "com.brave.browser"
    private val watch = "https://m.youtube.com/watch?v=abc"
    private val video = MediaSessionSnapshot(
        packageName = brave, title = "Title", artist = "Channel", album = null,
        durationMs = null, playbackState = MediaPlaybackState.PAUSED,
        rawPositionMs = 1000, playbackSpeed = 1f, lastPositionUpdateTimeMs = null,
        adjustedPositionMs = 754999,
    )
    private val telegram = video.copy(packageName = "org.telegram.messenger", artist = null)

    private fun capture(url: String?, vararg sessions: MediaSessionSnapshot) =
        MediaUrlCorrelator.correlate(url, brave, sessions.toList())

    @Test
    fun foregroundVideoWinsOverPlayingAudio() {
        val result = requireNotNull(capture(watch, telegram.copy(playbackState = MediaPlaybackState.PLAYING), video))
        assertEquals("$watch&t=754s", result.timestampedUrl)
        assertEquals("Title — Channel @ 12:34", result.displayLabel)
    }

    @Test
    fun replacesAllTimesPreservingEncodedParametersAndFragment() {
        val url = "https://youtube.com/watch?v=abc&t=10s&list=a%2Bb&t=11#part"
        assertEquals(
            "https://youtube.com/watch?v=abc&list=a%2Bb&t=754s#part",
            capture(url, video)?.timestampedUrl,
        )
    }

    @Test
    fun shortAndMusicLinksUseWholeSeconds() {
        val long = video.copy(adjustedPositionMs = 3725000, title = null)
        for (url in listOf("https://youtu.be/abc", "https://music.youtube.com/watch?v=abc")) {
            val result = requireNotNull(capture(url, long))
            assertEquals("Channel @ 1:02:05", result.displayLabel)
            assertEquals("3725s", android.net.Uri.parse(requireNotNull(result.timestampedUrl)).getQueryParameter("t"))
        }
    }

    @Test
    fun switchesToHoursAtTheHourBoundary() {
        assertEquals("59:59", capture(watch, video.copy(adjustedPositionMs = 3599999))?.timestamp)
        assertEquals("1:00:00", capture(watch, video.copy(adjustedPositionMs = 3600000))?.timestamp)
    }

    @Test
    fun noPositivePositionRemovesOldTime() {
        for (ms in listOf(null, -1L, 0L, 999L)) {
            assertEquals(watch, capture("$watch&t=10s", video.copy(adjustedPositionMs = ms))?.timestampedUrl)
        }
    }

    @Test
    fun unrelatedPlaybackNeverSuppliesVideoTime() {
        val playing = telegram.copy(playbackState = MediaPlaybackState.PLAYING)
        for (url in listOf(watch, "https://example.org/article", null)) {
            assertNull(capture(url, telegram))
            val audio = requireNotNull(capture(url, playing))
            assertNull(audio.timestampedUrl)
            assertEquals("Title @ 12:34", audio.displayLabel)
            assertEquals(playing, audio.session)
        }
        assertNull(capture(watch, video.copy(playbackState = MediaPlaybackState.STOPPED)))
        assertNull(capture(watch, video.copy(mediaUri = "https://youtu.be/other"))?.timestampedUrl)
    }

    @Test
    fun matchingVideoUriCanIdentifyAnotherPlayer() {
        val player = video.copy(packageName = "player", mediaUri = "https://youtu.be/abc")
        assertEquals("$watch&t=754s", capture(watch, player)?.timestampedUrl)
    }

    @Test
    fun leavesNonVideoUrlsAloneEvenForForegroundMedia() {
        for (url in listOf("https://example.org/article", "https://youtube.com.evil/watch?v=abc", "https://youtube.com/watch")) {
            assertNull(requireNotNull(capture(url, video)).timestampedUrl)
        }
    }

    @Test
    fun missingNotificationAccessLeavesCaptureWithoutMedia() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val sessions = MediaContextExtractor.extract(app, brave) { error("Unexpected controller query") }
        assertNull(MediaUrlCorrelator.correlate(watch, brave, sessions))
    }
}
