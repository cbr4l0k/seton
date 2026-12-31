package com.seton.app.capture.share

import android.content.Intent
import android.net.Uri
import com.seton.app.core.ContextContent

/**
 * Pure parser for `ACTION_SEND` (`text/plain`) share payloads.
 *
 * Handles empirical share formats observed on Android:
 * 1. ReadEra (`More -> Share`): exact quote in `EXTRA_TEXT`, book title in `EXTRA_SUBJECT`
 *    (e.g. `"Quote from the book Rewiring Democracy"`), often with a null referrer.
 * 2. Brave / Chromium (selection -> Share): quoted text + `https://...#:~:text=...` URL
 *    in `EXTRA_TEXT`, with noisy `"Including link: ..."` in `EXTRA_SUBJECT`.
 * 3. Plain URL shares (YouTube, Brave, browsers, apps): bare URL or title + URL.
 * 4. General plain text: preserves multiline and Unicode content cleanly.
 */
object ShareTextParser {
    private const val TEXT_PLAIN = "text/plain"
    private const val SCROLL_TO_TEXT_FRAGMENT = "#:~:text="
    private const val MAX_INLINE_TITLE_LENGTH = 140

    private val READERA_PACKAGES = setOf(
        "org.readera",
        "org.readera.premium",
    )

    private val URL_REGEX = Regex("""https?://[^\s<>]+""", RegexOption.IGNORE_CASE)

    private val READERA_SUBJECT_PREFIX = Regex(
        """^quote\s+from\s+the\s+book\s*:?\s+(.+)$""",
        setOf(RegexOption.IGNORE_CASE),
    )

    private val NOISY_SUBJECT_PREFIX = Regex(
        """^including\s+link\s*:""",
        setOf(RegexOption.IGNORE_CASE),
    )

    private val INLINE_LABEL_TRAILING_SEPARATORS = Regex("""[\s\-–—|:]+$""")

    private val OUTER_QUOTE_PAIRS = listOf(
        '"' to '"',
        '“' to '”',
        '«' to '»',
        '„' to '“',
        '„' to '”',
    )

    /**
     * Parses an Android [Intent] into a [SharedCapturePayload], or returns `null` if the
     * intent is not a supported `ACTION_SEND` or `ACTION_PROCESS_TEXT` (`text/plain`) capture
     * or carries no text.
     */
    fun parse(intent: Intent?, referrer: Uri? = null, callingPackage: String? = null): SharedCapturePayload? {
        if (intent == null) return null
        val referrerPackage = extractReferrerPackage(referrer) ?: normalizePackageName(callingPackage)
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                if (!isPlainTextMimeType(intent.type)) return null
                val rawText = extractRawText(intent) ?: return null
                val rawSubject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()
                val rawTitle = intent.getCharSequenceExtra(Intent.EXTRA_TITLE)?.toString()
                parseText(
                    text = rawText,
                    subject = rawSubject,
                    title = rawTitle,
                    referrerPackage = referrerPackage,
                )
            }
            Intent.ACTION_PROCESS_TEXT -> {
                if (intent.type != null && !isPlainTextMimeType(intent.type)) return null
                val rawText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
                parseProcessText(
                    text = rawText,
                    referrerPackage = referrerPackage,
                )
            }
            else -> null
        }
    }

    /**
     * Pure entry point for `ACTION_PROCESS_TEXT` (`EXTRA_PROCESS_TEXT`) selections.
     * Pre-attaches the selected text as a quote without modifying source text.
     */
    fun parseProcessText(
        text: CharSequence?,
        referrerPackage: String? = null,
    ): SharedCapturePayload? {
        val normalizedText = normalizeLineEndings(text?.toString() ?: return null).trim()
        if (normalizedText.isEmpty()) return null
        val normalizedReferrer = normalizePackageName(referrerPackage)
        return SharedCapturePayload(
            kind = ShareCaptureKind.SOURCE_QUOTE,
            contexts = listOf(ContextContent.Source(quote = normalizedText)),
            quote = normalizedText,
            referrerPackage = normalizedReferrer,
            rawText = normalizedText,
        )
    }

    /**
     * Pure entry point for JVM tests and callers that already extracted intent fields.
     */
    fun parseText(
        text: String?,
        subject: String? = null,
        title: String? = null,
        referrerPackage: String? = null,
    ): SharedCapturePayload? {
        val normalizedText = normalizeLineEndings(text ?: return null).trim()
        if (normalizedText.isEmpty()) return null

        val normalizedSubject = subject?.let(::normalizeLineEndings)?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedTitle = title?.let(::normalizeLineEndings)?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedReferrer = normalizePackageName(referrerPackage)

        val urlMatch = findLastUrl(normalizedText)
        if (urlMatch != null) {
            return parseWithUrl(
                rawText = normalizedText,
                urlMatch = urlMatch,
                rawSubject = normalizedSubject,
                rawTitle = normalizedTitle,
                referrerPackage = normalizedReferrer,
            )
        }

        val readEraBookTitle = extractReadEraBookTitle(normalizedSubject, normalizedReferrer)
        if (readEraBookTitle != null || normalizedReferrer in READERA_PACKAGES) {
            val label = readEraBookTitle ?: cleanDisplayLabel(normalizedSubject, normalizedText, null)
            return SharedCapturePayload(
                kind = ShareCaptureKind.SOURCE_QUOTE,
                contexts = listOf(ContextContent.Source(quote = normalizedText, label = label)),
                quote = normalizedText,
                displayLabel = label,
                referrerPackage = normalizedReferrer,
                rawText = normalizedText,
                rawSubject = normalizedSubject,
            )
        }

        val displayLabel = cleanDisplayLabel(normalizedSubject, normalizedText, null)
            ?: cleanDisplayLabel(normalizedTitle, normalizedText, null)
        return SharedCapturePayload(
            kind = ShareCaptureKind.PLAIN_TEXT,
            contexts = emptyList(),
            noteBody = normalizedText,
            displayLabel = displayLabel,
            referrerPackage = normalizedReferrer,
            rawText = normalizedText,
            rawSubject = normalizedSubject,
        )
    }

    /** Safely extracts an Android package name from an `android-app://<pkg>` referrer URI. */
    fun extractReferrerPackage(referrer: Uri?): String? {
        if (referrer == null) return null
        if (!"android-app".equals(referrer.scheme, ignoreCase = true)) return null
        return normalizePackageName(referrer.host)
    }

    /** Overload for string-based referrer values (e.g. `"android-app://com.brave.browser"`). */
    fun extractReferrerPackage(referrerString: String?): String? {
        val trimmed = referrerString?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if ("://" !in trimmed) return normalizePackageName(trimmed)
        return if (trimmed.startsWith("android-app://", ignoreCase = true)) {
            val host = trimmed.substringAfter("://").substringBefore('/').substringBefore('?')
            normalizePackageName(host)
        } else {
            null
        }
    }

    private fun parseWithUrl(
        rawText: String,
        urlMatch: ExtractedUrl,
        rawSubject: String?,
        rawTitle: String?,
        referrerPackage: String?,
    ): SharedCapturePayload {
        val url = urlMatch.url
        val subjectLabel = cleanDisplayLabel(rawSubject, rawText, url)
            ?: cleanDisplayLabel(rawTitle, rawText, url)
        val accompanying = removeSpan(rawText, urlMatch.start, urlMatch.end)

        if (accompanying.isEmpty() || accompanying.none(Char::isLetterOrDigit)) {
            return SharedCapturePayload(
                kind = ShareCaptureKind.URL,
                contexts = listOf(ContextContent.Url(url = url, displayLabel = subjectLabel)),
                url = url,
                displayLabel = subjectLabel,
                referrerPackage = referrerPackage,
                rawText = rawText,
                rawSubject = rawSubject,
            )
        }

        val hasScrollToText = url.contains(SCROLL_TO_TEXT_FRAGMENT, ignoreCase = true)
        val isWrappedInQuotes = isOuterQuoted(accompanying)
        val isLongOrMultiline = '\n' in accompanying || accompanying.length > MAX_INLINE_TITLE_LENGTH

        if (hasScrollToText || isWrappedInQuotes || isLongOrMultiline) {
            val quote = unwrapOuterQuotes(accompanying).trim()
            if (quote.isNotEmpty()) {
                return SharedCapturePayload(
                    kind = ShareCaptureKind.WEB_QUOTE,
                    contexts = listOf(
                        ContextContent.Url(
                            url = url,
                            displayLabel = subjectLabel,
                            quote = quote,
                        ),
                    ),
                    quote = quote,
                    url = url,
                    displayLabel = subjectLabel,
                    referrerPackage = referrerPackage,
                    rawText = rawText,
                    rawSubject = rawSubject,
                )
            }
        }

        val inlineLabel = accompanying
            .replace(INLINE_LABEL_TRAILING_SEPARATORS, "")
            .trim()
            .takeIf { it.isNotEmpty() && !it.equals(url, ignoreCase = true) }
        val displayLabel = inlineLabel ?: subjectLabel

        return SharedCapturePayload(
            kind = ShareCaptureKind.URL,
            contexts = listOf(ContextContent.Url(url = url, displayLabel = displayLabel)),
            url = url,
            displayLabel = displayLabel,
            referrerPackage = referrerPackage,
            rawText = rawText,
            rawSubject = rawSubject,
        )
    }

    private fun extractRawText(intent: Intent): String? {
        val extraText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (!extraText.isNullOrBlank()) return extraText

        val clipData = intent.clipData ?: return null
        for (i in 0 until clipData.itemCount) {
            val itemText = clipData.getItemAt(i)?.text?.toString()
            if (!itemText.isNullOrBlank()) return itemText
        }
        return null
    }

    private fun isPlainTextMimeType(mimeType: String?): Boolean {
        if (mimeType.isNullOrBlank()) return false
        val base = mimeType.substringBefore(';').trim()
        return base.equals(TEXT_PLAIN, ignoreCase = true)
    }

    private fun extractReadEraBookTitle(subject: String?, referrerPackage: String?): String? {
        if (subject == null) return null
        val match = READERA_SUBJECT_PREFIX.matchEntire(subject)
        if (match != null) {
            return unwrapOuterQuotes(match.groupValues[1].trim()).trim().takeIf { it.isNotEmpty() }
        }
        if (referrerPackage in READERA_PACKAGES && !NOISY_SUBJECT_PREFIX.containsMatchIn(subject)) {
            return unwrapOuterQuotes(subject).trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun cleanDisplayLabel(candidate: String?, rawText: String, url: String?): String? {
        val trimmed = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (NOISY_SUBJECT_PREFIX.containsMatchIn(trimmed)) return null
        if (trimmed.equals(rawText, ignoreCase = true)) return null
        if (url != null && trimmed.equals(url, ignoreCase = true)) return null
        return trimmed
    }

    private data class ExtractedUrl(val url: String, val start: Int, val end: Int)

    private fun findLastUrl(text: String): ExtractedUrl? {
        val match = URL_REGEX.findAll(text).lastOrNull() ?: return null
        val raw = match.value
        val cleaned = trimTrailingUrlPunctuation(raw)
        if (cleaned.substringAfter("://", "").isEmpty()) return null
        return ExtractedUrl(
            url = cleaned,
            start = match.range.first,
            end = match.range.first + cleaned.length,
        )
    }

    private fun trimTrailingUrlPunctuation(rawUrl: String): String {
        val hasTextFragment = rawUrl.contains(SCROLL_TO_TEXT_FRAGMENT, ignoreCase = true)
        var end = rawUrl.length
        while (end > 0) {
            val ch = rawUrl[end - 1]
            val shouldTrim = when {
                ch in setOf('"', '\'', '”', '’', '»', ']') -> true
                ch == ')' -> rawUrl.substring(0, end).count { it == '(' } < rawUrl.substring(0, end).count { it == ')' }
                !hasTextFragment && ch in setOf('.', ',', ';', ':', '!', '?') -> true
                else -> false
            }
            if (!shouldTrim) break
            end--
        }
        return rawUrl.substring(0, end)
    }

    private fun removeSpan(text: String, start: Int, end: Int): String {
        val before = text.substring(0, start).trim()
        val after = text.substring(end).trim()
        return when {
            before.isEmpty() -> after
            after.isEmpty() -> before
            else -> "$before\n$after"
        }
    }

    private fun isOuterQuoted(text: String): Boolean {
        if (text.length < 2) return false
        val first = text.first()
        val last = text.last()
        return OUTER_QUOTE_PAIRS.any { (open, close) -> first == open && last == close }
    }

    private fun unwrapOuterQuotes(text: String): String {
        if (!isOuterQuoted(text)) return text
        return text.substring(1, text.length - 1)
    }

    private fun normalizeLineEndings(value: String): String =
        value.replace("\r\n", "\n").replace('\r', '\n')

    private fun normalizePackageName(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() && !it.any(Char::isWhitespace) }
}
