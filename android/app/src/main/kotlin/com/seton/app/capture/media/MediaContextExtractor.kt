package com.seton.app.capture.media

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.provider.Settings
import kotlin.math.roundToLong

enum class MediaPlaybackState {
    PLAYING,
    PAUSED,
    BUFFERING,
    STOPPED,
    FAST_FORWARDING,
    REWINDING,
    CONNECTING,
    SKIPPING_TO_PREVIOUS,
    SKIPPING_TO_NEXT,
    SKIPPING_TO_QUEUE_ITEM,
    ERROR,
    NONE,
    UNKNOWN;

    val isAdvancing: Boolean
        get() = this == PLAYING || this == FAST_FORWARDING || this == REWINDING

    val isPlaying: Boolean
        get() = this == PLAYING

    companion object {
        fun fromPlatformState(state: Int): MediaPlaybackState = when (state) {
            PlaybackState.STATE_PLAYING -> PLAYING
            PlaybackState.STATE_PAUSED -> PAUSED
            PlaybackState.STATE_BUFFERING -> BUFFERING
            PlaybackState.STATE_STOPPED -> STOPPED
            PlaybackState.STATE_FAST_FORWARDING -> FAST_FORWARDING
            PlaybackState.STATE_REWINDING -> REWINDING
            PlaybackState.STATE_CONNECTING -> CONNECTING
            PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> SKIPPING_TO_PREVIOUS
            PlaybackState.STATE_SKIPPING_TO_NEXT -> SKIPPING_TO_NEXT
            PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> SKIPPING_TO_QUEUE_ITEM
            PlaybackState.STATE_ERROR -> ERROR
            PlaybackState.STATE_NONE -> NONE
            else -> UNKNOWN
        }
    }
}

data class MediaSessionSnapshot(
    val packageName: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val mediaId: String? = null,
    val mediaUri: String? = null,
    val durationMs: Long?,
    val playbackState: MediaPlaybackState,
    val rawPositionMs: Long?,
    val playbackSpeed: Float?,
    val lastPositionUpdateTimeMs: Long?,
    val adjustedPositionMs: Long?,
)

object MediaContextExtractor {
    fun tokenComponent(context: Context): ComponentName =
        ComponentName(context, SetonMediaTokenService::class.java)

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val token = tokenComponent(context)
        val grantedByManager = runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm?.isNotificationListenerAccessGranted(token) == true
        }.getOrDefault(false)
        if (grantedByManager) return true

        val enabledListeners = runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        }.getOrNull() ?: return false

        return enabledListeners.split(':').any { entry ->
            ComponentName.unflattenFromString(entry.trim()) == token
        }
    }

    /**
     * Queries active media sessions using [SetonMediaTokenService] as the component token.
     *
     * Returns an empty list without throwing if Notification Access is not granted or if
     * the system service rejects the query.
     */
    fun extract(
        context: Context,
        foregroundPackage: String? = null,
        nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
    ): List<MediaSessionSnapshot> {
        val manager = context.getSystemService(MediaSessionManager::class.java) ?: return emptyList()
        return extract(
            context = context,
            foregroundPackage = foregroundPackage,
            nowElapsedRealtimeMs = nowElapsedRealtimeMs,
            activeControllers = { token -> manager.getActiveSessions(token) },
        )
    }

    internal fun extract(
        context: Context,
        foregroundPackage: String? = null,
        nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
        activeControllers: (ComponentName) -> List<MediaController>,
    ): List<MediaSessionSnapshot> {
        if (!isNotificationListenerEnabled(context)) return emptyList()

        val controllers = try {
            activeControllers(tokenComponent(context))
        } catch (_: SecurityException) {
            return emptyList()
        }
        return extractFromControllers(
            controllers = controllers,
            foregroundPackage = foregroundPackage,
            nowElapsedRealtimeMs = nowElapsedRealtimeMs,
        )
    }

    fun extractPrimary(
        context: Context,
        foregroundPackage: String? = null,
        nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
    ): MediaSessionSnapshot? = extract(context, foregroundPackage, nowElapsedRealtimeMs).firstOrNull()

    fun extractFromControllers(
        controllers: List<MediaController>,
        foregroundPackage: String? = null,
        nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
    ): List<MediaSessionSnapshot> {
        val snapshots = controllers.map { controller ->
            snapshotFromController(controller, nowElapsedRealtimeMs)
        }
        return prioritizeSessions(snapshots, foregroundPackage)
    }

    fun snapshotFromController(
        controller: MediaController,
        nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
    ): MediaSessionSnapshot = snapshotFromPlatform(
        packageName = controller.packageName.orEmpty(),
        metadata = controller.metadata,
        playbackState = controller.playbackState,
        nowElapsedRealtimeMs = nowElapsedRealtimeMs,
    )

    fun snapshotFromPlatform(
        packageName: String,
        metadata: MediaMetadata?,
        playbackState: PlaybackState?,
        nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
    ): MediaSessionSnapshot {
        val title = metadata.firstNonBlankString(
            MediaMetadata.METADATA_KEY_TITLE,
            MediaMetadata.METADATA_KEY_DISPLAY_TITLE,
        )
        val artist = metadata.firstNonBlankString(
            MediaMetadata.METADATA_KEY_ARTIST,
            MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            MediaMetadata.METADATA_KEY_AUTHOR,
        )
        val album = metadata.firstNonBlankString(MediaMetadata.METADATA_KEY_ALBUM)
        val mediaId = metadata.firstNonBlankString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        val mediaUri = metadata.firstNonBlankString(MediaMetadata.METADATA_KEY_MEDIA_URI)
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0L }

        val mappedState = playbackState?.let { MediaPlaybackState.fromPlatformState(it.state) }
            ?: MediaPlaybackState.NONE
        val rawPositionMs = playbackState?.position?.takeIf { it >= 0L }
        val playbackSpeed = playbackState?.playbackSpeed
        val lastUpdateMs = playbackState?.lastPositionUpdateTime?.takeIf { it > 0L }
        val adjustedPositionMs = computeAdjustedPositionMs(
            playbackState = mappedState,
            rawPositionMs = rawPositionMs,
            playbackSpeed = playbackSpeed,
            lastPositionUpdateTimeMs = lastUpdateMs,
            durationMs = durationMs,
            nowElapsedRealtimeMs = nowElapsedRealtimeMs,
        )

        return MediaSessionSnapshot(
            packageName = packageName,
            title = title,
            artist = artist,
            album = album,
            mediaId = mediaId,
            mediaUri = mediaUri,
            durationMs = durationMs,
            playbackState = mappedState,
            rawPositionMs = rawPositionMs,
            playbackSpeed = playbackSpeed,
            lastPositionUpdateTimeMs = lastUpdateMs,
            adjustedPositionMs = adjustedPositionMs,
        )
    }

    /**
     * Computes live playback position in milliseconds.
     *
     * When [playbackState] is advancing (e.g. [MediaPlaybackState.PLAYING]) and both
     * [rawPositionMs] and [lastPositionUpdateTimeMs] are known, extrapolates using
     * `rawPositionMs + (nowElapsedRealtimeMs - lastPositionUpdateTimeMs) * playbackSpeed`.
     * Clamps to `[0, durationMs]` when [durationMs] is positive, or `>= 0` otherwise.
     */
    fun computeAdjustedPositionMs(
        playbackState: MediaPlaybackState,
        rawPositionMs: Long?,
        playbackSpeed: Float?,
        lastPositionUpdateTimeMs: Long?,
        durationMs: Long?,
        nowElapsedRealtimeMs: Long,
    ): Long? {
        if (rawPositionMs == null || rawPositionMs < 0L) return null

        val extrapolated = if (
            playbackState.isAdvancing &&
            lastPositionUpdateTimeMs != null &&
            lastPositionUpdateTimeMs > 0L
        ) {
            val elapsedDeltaMs = (nowElapsedRealtimeMs - lastPositionUpdateTimeMs).coerceAtLeast(0L)
            val speed = playbackSpeed?.takeIf { it.isFinite() } ?: 1f
            val advanceMs = (elapsedDeltaMs.toDouble() * speed.toDouble()).roundToLong()
            rawPositionMs + advanceMs
        } else {
            rawPositionMs
        }

        return if (durationMs != null && durationMs > 0L) {
            extrapolated.coerceIn(0L, durationMs)
        } else {
            extrapolated.coerceAtLeast(0L)
        }
    }

    /**
     * Prioritizes active [MediaPlaybackState.PLAYING] sessions over [MediaPlaybackState.PAUSED]
     * sessions, and prefers sessions matching [foregroundPackage] within the same playback tier.
     */
    fun prioritizeSessions(
        sessions: List<MediaSessionSnapshot>,
        foregroundPackage: String? = null,
    ): List<MediaSessionSnapshot> {
        val foreground = foregroundPackage?.takeUnless(String::isBlank)
        return sessions.sortedWith(
            compareBy<MediaSessionSnapshot> { statePriority(it.playbackState) }
                .thenBy { if (foreground != null && it.packageName == foreground) 0 else 1 },
        )
    }

    private fun statePriority(state: MediaPlaybackState): Int = when (state) {
        MediaPlaybackState.PLAYING,
        MediaPlaybackState.FAST_FORWARDING,
        MediaPlaybackState.REWINDING,
        -> 0
        MediaPlaybackState.BUFFERING,
        MediaPlaybackState.CONNECTING,
        -> 1
        MediaPlaybackState.PAUSED,
        MediaPlaybackState.SKIPPING_TO_PREVIOUS,
        MediaPlaybackState.SKIPPING_TO_NEXT,
        MediaPlaybackState.SKIPPING_TO_QUEUE_ITEM,
        -> 2
        MediaPlaybackState.STOPPED,
        MediaPlaybackState.ERROR,
        MediaPlaybackState.NONE,
        MediaPlaybackState.UNKNOWN,
        -> 3
    }

    private fun MediaMetadata?.firstNonBlankString(vararg keys: String): String? {
        if (this == null) return null
        for (key in keys) {
            val value = getString(key)?.trim()?.takeUnless(String::isEmpty)
            if (value != null) return value
        }
        return null
    }
}
