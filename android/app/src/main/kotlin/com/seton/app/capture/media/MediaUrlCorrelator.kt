package com.seton.app.capture.media

import android.net.Uri
import java.util.Locale

data class CorrelatedMediaContext(
    val session: MediaSessionSnapshot,
    val timestamp: String?,
    val displayLabel: String,
    val timestampedUrl: String?,
)

object MediaUrlCorrelator {
    fun correlate(
        webUri: String?,
        foregroundPackage: String?,
        sessions: List<MediaSessionSnapshot>,
    ): CorrelatedMediaContext? {
        val foreground = foregroundPackage?.takeUnless(String::isBlank)
        val eligible = sessions.filter {
            it.playbackState.isPlaying || it.playbackState == MediaPlaybackState.PAUSED
        }.sortedByDescending { it.playbackState.isPlaying }
        val uri = webUri?.let(Uri::parse)
        val video = uri?.videoId()
        val matching = video?.let { id ->
            eligible.filter { session ->
                val mediaVideo = session.mediaUri?.let(Uri::parse)?.videoId()
                // An explicit video URL can rule out another tab from the same browser.
                if (mediaVideo != null) mediaVideo == id
                else session.packageName == foreground || session.mediaId == id
            }.maxByOrNull { it.packageName == foreground }
        }
        val session = matching ?: eligible.firstOrNull { it.packageName == foreground }
            ?: eligible.firstOrNull { it.playbackState.isPlaying }
            ?: return null

        val seconds = session.adjustedPositionMs?.coerceAtLeast(0)?.div(1000)
        val timestamp = seconds?.let(::formatTime)
        val name = listOfNotNull(session.title, session.artist)
            .map(String::trim).filter(String::isNotEmpty).joinToString(" — ")
            .ifEmpty { session.packageName }
        return CorrelatedMediaContext(
            session = session,
            timestamp = timestamp,
            displayLabel = if (timestamp == null) name else "$name @ $timestamp",
            timestampedUrl = if (matching != null) uri?.withTimestamp(seconds) else null,
        )
    }

    private fun Uri.videoId(): String? {
        if (scheme?.lowercase() !in listOf("http", "https")) return null
        return when (host?.lowercase()) {
            "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com" ->
                if (path == "/watch") getQueryParameter("v") else null
            "youtu.be" -> pathSegments.singleOrNull()
            else -> null
        }?.takeUnless(String::isBlank)
    }

    private fun Uri.withTimestamp(seconds: Long?): String {
        val params = encodedQuery.orEmpty().split('&').filter {
            it.isNotEmpty() && Uri.decode(it.substringBefore('=')) != "t"
        }.toMutableList()
        if (seconds != null && seconds > 0) params += "t=${seconds}s"
        return buildUpon().encodedQuery(params.joinToString("&").ifEmpty { null }).build().toString()
    }

    private fun formatTime(seconds: Long): String = if (seconds >= 3600) {
        String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    } else {
        String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
    }
}
