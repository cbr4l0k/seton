package com.seton.app.capture.media

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29, 36])
class MediaContextExtractorTest {

    @Test
    @Suppress("DEPRECATION")
    fun tokenServiceIsRegisteredWithBindPermissionAndNoNotificationOverrides() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val intent = Intent(NotificationListenerService.SERVICE_INTERFACE).setPackage(app.packageName)
        val resolved = requireNotNull(app.packageManager.resolveService(intent, PackageManager.GET_META_DATA))
        val serviceInfo = resolved.serviceInfo

        assertEquals(SetonMediaTokenService::class.java.name, serviceInfo.name)
        assertTrue(serviceInfo.exported)
        assertEquals(
            "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
            serviceInfo.permission,
        )

        val declaredMethodNames = SetonMediaTokenService::class.java.declaredMethods.map { it.name }.toSet()
        assertFalse(
            "SetonMediaTokenService must never override onNotificationPosted",
            "onNotificationPosted" in declaredMethodNames,
        )
        assertFalse(
            "SetonMediaTokenService must never override onNotificationRemoved",
            "onNotificationRemoved" in declaredMethodNames,
        )
    }

    @Test
    fun returnsEmptyWithoutExceptionWhenNotificationAccessNotGranted() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", null)

        assertFalse(MediaContextExtractor.isNotificationListenerEnabled(app))
        assertTrue(MediaContextExtractor.extract(app).isEmpty())
        assertNull(MediaContextExtractor.extractPrimary(app))
    }

    @Test
    fun returnsEmptyGracefullyWhenGetActiveSessionsThrowsSecurityException() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        grantNotificationListenerAccess(app)
        assertTrue(MediaContextExtractor.isNotificationListenerEnabled(app))

        val result = MediaContextExtractor.extract(
            context = app,
            activeControllers = { throw SecurityException("Notification access revoked") },
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun extractsAndPrioritizesActiveControllersWhenGranted() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        grantNotificationListenerAccess(app)

        val telegramPaused = controller(
            packageName = "org.telegram.messenger",
            metadata = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Voice Note")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Alice")
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "Saved Messages")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, 90_000L)
                .build(),
            playbackState = PlaybackState.Builder()
                .setState(PlaybackState.STATE_PAUSED, 15_000L, 1.0f, 5_000L)
                .build(),
        )
        val youtubePlaying = controller(
            packageName = "com.brave.browser",
            metadata = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Distributed Systems Lecture")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "MIT OpenCourseWare")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, 3_600_000L)
                .build(),
            playbackState = PlaybackState.Builder()
                .setState(PlaybackState.STATE_PLAYING, 120_000L, 1.5f, 10_000L)
                .build(),
        )

        val manager = app.getSystemService(MediaSessionManager::class.java)
        val shadowManager = Shadows.shadowOf(manager)
        // Add paused Telegram first to confirm prioritization reorders YouTube-in-Brave ahead of it.
        shadowManager.addController(telegramPaused)
        shadowManager.addController(youtubePlaying)

        val sessions = MediaContextExtractor.extract(
            context = app,
            foregroundPackage = "com.brave.browser",
            nowElapsedRealtimeMs = 20_000L,
        )

        assertEquals(2, sessions.size)
        val primary = sessions[0]
        assertEquals("com.brave.browser", primary.packageName)
        assertEquals("Distributed Systems Lecture", primary.title)
        assertEquals("MIT OpenCourseWare", primary.artist)
        assertNull(primary.album)
        assertEquals(3_600_000L, primary.durationMs)
        assertEquals(MediaPlaybackState.PLAYING, primary.playbackState)
        assertEquals(120_000L, primary.rawPositionMs)
        assertEquals(1.5f, primary.playbackSpeed)
        assertEquals(10_000L, primary.lastPositionUpdateTimeMs)
        assertEquals(135_000L, primary.adjustedPositionMs)

        val secondary = sessions[1]
        assertEquals("org.telegram.messenger", secondary.packageName)
        assertEquals("Voice Note", secondary.title)
        assertEquals("Alice", secondary.artist)
        assertEquals("Saved Messages", secondary.album)
        assertEquals(90_000L, secondary.durationMs)
        assertEquals(MediaPlaybackState.PAUSED, secondary.playbackState)
        assertEquals(15_000L, secondary.adjustedPositionMs)
    }

    @Test
    fun computeAdjustedPositionExtrapolatesPlayingAtNormalAndVariableSpeeds() {
        assertEquals(
            35_500L,
            MediaContextExtractor.computeAdjustedPositionMs(
                playbackState = MediaPlaybackState.PLAYING,
                rawPositionMs = 30_000L,
                playbackSpeed = 1.0f,
                lastPositionUpdateTimeMs = 10_000L,
                durationMs = 120_000L,
                nowElapsedRealtimeMs = 15_500L,
            ),
        )
        assertEquals(
            25_000L,
            MediaContextExtractor.computeAdjustedPositionMs(
                playbackState = MediaPlaybackState.PLAYING,
                rawPositionMs = 10_000L,
                playbackSpeed = 1.5f,
                lastPositionUpdateTimeMs = 1_000L,
                durationMs = 120_000L,
                nowElapsedRealtimeMs = 11_000L,
            ),
        )
        assertEquals(
            30_000L,
            MediaContextExtractor.computeAdjustedPositionMs(
                playbackState = MediaPlaybackState.PLAYING,
                rawPositionMs = 10_000L,
                playbackSpeed = 2.0f,
                lastPositionUpdateTimeMs = 1_000L,
                durationMs = 120_000L,
                nowElapsedRealtimeMs = 11_000L,
            ),
        )
    }

    @Test
    fun computeAdjustedPositionClampsToDurationAndHandlesMissingDuration() {
        assertEquals(
            120_000L,
            MediaContextExtractor.computeAdjustedPositionMs(
                playbackState = MediaPlaybackState.PLAYING,
                rawPositionMs = 110_000L,
                playbackSpeed = 1.5f,
                lastPositionUpdateTimeMs = 1_000L,
                durationMs = 120_000L,
                nowElapsedRealtimeMs = 31_000L,
            ),
        )
        // Missing duration (e.g. live stream) extrapolates without an upper clamp.
        assertEquals(
            70_000L,
            MediaContextExtractor.computeAdjustedPositionMs(
                playbackState = MediaPlaybackState.PLAYING,
                rawPositionMs = 60_000L,
                playbackSpeed = 1.0f,
                lastPositionUpdateTimeMs = 5_000L,
                durationMs = null,
                nowElapsedRealtimeMs = 15_000L,
            ),
        )
        // Rewinding past zero clamps to 0.
        assertEquals(
            0L,
            MediaContextExtractor.computeAdjustedPositionMs(
                playbackState = MediaPlaybackState.REWINDING,
                rawPositionMs = 5_000L,
                playbackSpeed = -2.0f,
                lastPositionUpdateTimeMs = 1_000L,
                durationMs = 120_000L,
                nowElapsedRealtimeMs = 10_000L,
            ),
        )
    }

    @Test
    fun computeAdjustedPositionDoesNotAdvanceWhenPausedBufferingStoppedOrMissingTimestamp() {
        for (state in listOf(
            MediaPlaybackState.PAUSED,
            MediaPlaybackState.BUFFERING,
            MediaPlaybackState.STOPPED,
        )) {
            assertEquals(
                42_000L,
                MediaContextExtractor.computeAdjustedPositionMs(
                    playbackState = state,
                    rawPositionMs = 42_000L,
                    playbackSpeed = 1.0f,
                    lastPositionUpdateTimeMs = 1_000L,
                    durationMs = 120_000L,
                    nowElapsedRealtimeMs = 100_000L,
                ),
            )
        }
        // Unknown raw position -> null.
        assertNull(
            MediaContextExtractor.computeAdjustedPositionMs(
                playbackState = MediaPlaybackState.PLAYING,
                rawPositionMs = null,
                playbackSpeed = 1.0f,
                lastPositionUpdateTimeMs = 1_000L,
                durationMs = 120_000L,
                nowElapsedRealtimeMs = 10_000L,
            ),
        )
        // Missing update timestamp -> does not extrapolate.
        assertEquals(
            42_000L,
            MediaContextExtractor.computeAdjustedPositionMs(
                playbackState = MediaPlaybackState.PLAYING,
                rawPositionMs = 42_000L,
                playbackSpeed = 1.5f,
                lastPositionUpdateTimeMs = null,
                durationMs = 120_000L,
                nowElapsedRealtimeMs = 100_000L,
            ),
        )
        // Clock skew (now < lastUpdate) -> does not move backward.
        assertEquals(
            42_000L,
            MediaContextExtractor.computeAdjustedPositionMs(
                playbackState = MediaPlaybackState.PLAYING,
                rawPositionMs = 42_000L,
                playbackSpeed = 1.5f,
                lastPositionUpdateTimeMs = 50_000L,
                durationMs = 120_000L,
                nowElapsedRealtimeMs = 40_000L,
            ),
        )
    }

    @Test
    fun prioritizeSessionsRanksPlayingOverPausedAndPrefersForegroundPackage() {
        val stopped = snapshot("com.podcast.app", MediaPlaybackState.STOPPED)
        val telegramPaused = snapshot("org.telegram.messenger", MediaPlaybackState.PAUSED)
        val bravePaused = snapshot("com.brave.browser", MediaPlaybackState.PAUSED)
        val buffering = snapshot("com.radio.app", MediaPlaybackState.BUFFERING)
        val spotifyPlaying = snapshot("com.spotify.music", MediaPlaybackState.PLAYING)
        val bravePlaying = snapshot("com.brave.browser", MediaPlaybackState.PLAYING)

        val rankedPlaying = MediaContextExtractor.prioritizeSessions(
            sessions = listOf(stopped, telegramPaused, buffering, spotifyPlaying, bravePlaying),
            foregroundPackage = "com.brave.browser",
        )
        assertEquals(
            listOf(
                "com.brave.browser",
                "com.spotify.music",
                "com.radio.app",
                "org.telegram.messenger",
                "com.podcast.app",
            ),
            rankedPlaying.map { it.packageName },
        )

        val rankedPaused = MediaContextExtractor.prioritizeSessions(
            sessions = listOf(telegramPaused, bravePaused),
            foregroundPackage = "com.brave.browser",
        )
        assertEquals(listOf("com.brave.browser", "org.telegram.messenger"), rankedPaused.map { it.packageName })
    }

    @Test
    fun snapshotFromPlatformHandlesMetadataFallbacksAndMissingValues() {
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "   ")
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, "Fallback Title")
            .putString(MediaMetadata.METADATA_KEY_AUTHOR, "Channel Author")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, -1L)
            .build()
        val playbackState = PlaybackState.Builder()
            .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f, 5_000L)
            .build()

        val snap = MediaContextExtractor.snapshotFromPlatform(
            packageName = "com.example.player",
            metadata = metadata,
            playbackState = playbackState,
            nowElapsedRealtimeMs = 10_000L,
        )
        assertEquals("Fallback Title", snap.title)
        assertEquals("Channel Author", snap.artist)
        assertNull(snap.album)
        assertNull(snap.durationMs)
        assertNull(snap.rawPositionMs)
        assertNull(snap.adjustedPositionMs)

        val emptySnap = MediaContextExtractor.snapshotFromPlatform(
            packageName = "com.example.empty",
            metadata = null,
            playbackState = null,
            nowElapsedRealtimeMs = 10_000L,
        )
        assertNull(emptySnap.title)
        assertNull(emptySnap.artist)
        assertNull(emptySnap.durationMs)
        assertEquals(MediaPlaybackState.NONE, emptySnap.playbackState)
        assertNull(emptySnap.adjustedPositionMs)
    }

    private fun grantNotificationListenerAccess(app: Application) {
        val token = ComponentName(app, SetonMediaTokenService::class.java).flattenToString()
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", token)
    }

    private fun controller(
        packageName: String,
        metadata: MediaMetadata?,
        playbackState: PlaybackState?,
    ): MediaController {
        val controller = Shadow.newInstanceOf(MediaController::class.java)
        val shadow = Shadows.shadowOf(controller)
        shadow.setPackageName(packageName)
        shadow.setMetadata(metadata)
        shadow.setPlaybackState(playbackState)
        return controller
    }

    private fun snapshot(packageName: String, state: MediaPlaybackState) = MediaSessionSnapshot(
        packageName = packageName,
        title = "Title",
        artist = "Artist",
        album = null,
        durationMs = 60_000L,
        playbackState = state,
        rawPositionMs = 10_000L,
        playbackSpeed = 1.0f,
        lastPositionUpdateTimeMs = 1_000L,
        adjustedPositionMs = 10_000L,
    )
}
