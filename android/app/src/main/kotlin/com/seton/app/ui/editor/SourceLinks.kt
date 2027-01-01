package com.seton.app.ui.editor

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.net.toUri
import com.seton.app.R
import com.seton.app.core.ContextContent

/** The place inside a source that a deep link opens at. */
internal sealed interface LinkSpot {
    /** A `#:~:text=` link, which scrolls to the passage. */
    data object Passage : LinkSpot

    /** A `t=` link, as YouTube writes them. */
    data class Time(val seconds: Long) : LinkSpot
}

internal fun linkSpot(url: String): LinkSpot? {
    val uri = url.webUri() ?: return null
    if (":~:text=" in uri.encodedFragment.orEmpty()) return LinkSpot.Passage
    val time = uri.getQueryParameter("t")
        ?: uri.getQueryParameter("start")
        ?: uri.encodedFragment?.takeIf { it.startsWith("t=") }?.removePrefix("t=")
    return time?.let(::parseSeconds)?.let(LinkSpot::Time)
}

/** `134`, `134s` or `1h2m14s`. Other sites use `t` for other things, so anything else is null. */
private fun parseSeconds(time: String): Long? {
    val parts = TIME.matchEntire(time)?.groupValues?.drop(1) ?: return null
    if (parts.all(String::isEmpty)) return null
    val (hours, minutes, seconds) = parts.map { it.toLongOrNull() ?: 0 }
    return hours * 3600 + minutes * 60 + seconds
}

private val TIME = Regex("""(?:(\d{1,3})h)?(?:(\d{1,5})m)?(?:(\d{1,7})s?)?""")

internal fun displayHost(url: String): String? =
    url.webUri()?.host?.removePrefix("www.")?.ifEmpty { null }

/** The link that reopens this source, at the captured position where the site has a way to ask. */
internal fun ContextContent.Source.link(): String? {
    val uri = uri?.webUri() ?: return uri
    val seconds = mediaPositionMs?.div(1000) ?: return this.uri
    val takesTime = uri.host.orEmpty().let { it == "youtu.be" || it == "youtube.com" || it.endsWith(".youtube.com") }
    if (!takesTime || linkSpot(this.uri) != null) return this.uri
    return uri.buildUpon().appendQueryParameter("t", "${seconds}s").build().toString()
}

/** Links to files on another computer sync over too. Android won't let one app hand another a path. */
internal fun canOpen(url: String): Boolean =
    url.toUri().normalizeScheme().scheme.let { it != null && it != "file" }

/** Opens [url] in the browser, or in the app that claims it. */
internal fun Context.openSource(url: String) {
    val opened = canOpen(url) && try {
        startActivity(Intent(Intent.ACTION_VIEW, url.toUri().normalizeScheme()))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false // The app that claims it keeps that screen to itself.
    }
    if (!opened) Toast.makeText(this, R.string.link_not_opened, Toast.LENGTH_SHORT).show()
}

/** What was typed as a web address, with `https://` added if it was left out. Null if it isn't one. */
internal fun normalizeLink(typed: String): String? {
    val link = typed.trim().let { if ("://" in it) it else "https://$it" }
    val host = link.webUri()?.host.orEmpty()
    return link.takeIf { link.none(Char::isWhitespace) && ('.' in host.trim('.') || host == "localhost") }
}

internal fun normalizeTag(typed: String): String? = typed.trim().trimStart('#').trim().ifEmpty { null }

private fun String.webUri(): Uri? =
    toUri().normalizeScheme().takeIf { it.isHierarchical && (it.scheme == "http" || it.scheme == "https") }
