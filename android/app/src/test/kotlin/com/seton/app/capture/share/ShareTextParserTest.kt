package com.seton.app.capture.share

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.text.SpannableString
import com.seton.app.core.ContextContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29, 36])
class ShareTextParserTest {

    @Test
    fun parsesEmpiricalReadEraQuoteAndBookTitleWithoutReferrer() {
        val quote = "Finally, we come to sophistication—AIs taking more factors into consideration"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, quote)
            putExtra(Intent.EXTRA_SUBJECT, "Quote from the book Rewiring Democracy")
        }

        val payload = requireNotNull(ShareTextParser.parse(intent, referrer = null))
        assertEquals(ShareCaptureKind.SOURCE_QUOTE, payload.kind)
        assertEquals(quote, payload.quote)
        assertEquals("Rewiring Democracy", payload.displayLabel)
        assertNull(payload.url)
        assertNull(payload.noteBody)
        assertNull(payload.referrerPackage)
        assertEquals(
            listOf(ContextContent.Source(quote = quote, label = "Rewiring Democracy")),
            payload.contexts,
        )
    }

    @Test
    fun parsesReadEraVariationsAndPreservesDialogueQuotes() {
        val quotedDialogue = "\"To be, or not to be.\""
        val fromColonSubject = requireNotNull(
            ShareTextParser.parseText(
                text = quotedDialogue,
                subject = "Quote from the book: \"Hamlet\"",
            ),
        )
        assertEquals(ShareCaptureKind.SOURCE_QUOTE, fromColonSubject.kind)
        assertEquals(quotedDialogue, fromColonSubject.quote)
        assertEquals("Hamlet", fromColonSubject.displayLabel)

        val localizedReadEra = requireNotNull(
            ShareTextParser.parseText(
                text = "Цитата з книги українською мовою.",
                subject = "Кобзар",
                referrerPackage = "org.readera.premium",
            ),
        )
        assertEquals(ShareCaptureKind.SOURCE_QUOTE, localizedReadEra.kind)
        assertEquals("Кобзар", localizedReadEra.displayLabel)
        assertEquals("org.readera.premium", localizedReadEra.referrerPackage)

        val readEraWithoutSubject = requireNotNull(
            ShareTextParser.parseText(
                text = "Passage without book title",
                subject = "",
                referrerPackage = "org.readera",
            ),
        )
        assertEquals(ShareCaptureKind.SOURCE_QUOTE, readEraWithoutSubject.kind)
        assertNull(readEraWithoutSubject.displayLabel)
        assertEquals(
            ContextContent.Source(quote = "Passage without book title", label = null),
            readEraWithoutSubject.primaryContext,
        )
    }

    @Test
    fun parsesEmpiricalBraveQuoteAndScrollToTextDeepLink() {
        val quote =
            "right, making the code self-describing, breaking large changes into reviewable commits, and so on. This was my hobby, perhaps"
        val deepLink =
            "https://pointlessramblings.com/posts/on-the-end-of-coding-and-the-beginning-of-doing/" +
                "#:~:text=right%2C%20making%20the%20code%20self%2Ddescribing%2C%20breaking%20large%20" +
                "changes%20into%20reviewable%20commits%2C%20and%20so%20on.%20This%20was%20my%20hobby%2C%20perhaps"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "\"$quote\"\n $deepLink")
            putExtra(Intent.EXTRA_SUBJECT, "Including link: https://pointlessramblings.com/")
            putExtra(Intent.EXTRA_TITLE, "Including link: https://pointlessramblings.com/")
        }

        val payload = requireNotNull(
            ShareTextParser.parse(intent, referrer = Uri.parse("android-app://com.brave.browser")),
        )
        assertEquals(ShareCaptureKind.WEB_QUOTE, payload.kind)
        assertEquals(quote, payload.quote)
        assertEquals(deepLink, payload.url)
        assertNull(payload.displayLabel)
        assertNull(payload.noteBody)
        assertEquals("com.brave.browser", payload.referrerPackage)
        assertEquals(
            listOf(ContextContent.Url(url = deepLink, displayLabel = null, quote = quote)),
            payload.contexts,
        )
    }

    @Test
    fun preservesScrollToTextTrailingPeriodAndCurlyQuotes() {
        val deepLink = "https://example.org/essay#:~:text=Hello%20world."
        val payload = requireNotNull(
            ShareTextParser.parseText(
                text = "“Hello world.”\n$deepLink",
                subject = "An Essay",
                referrerPackage = "com.android.chrome",
            ),
        )
        assertEquals(ShareCaptureKind.WEB_QUOTE, payload.kind)
        assertEquals("Hello world.", payload.quote)
        assertEquals(deepLink, payload.url)
        assertEquals("An Essay", payload.displayLabel)
    }

    @Test
    fun parsesEmpiricalYouTubeUrlShareIgnoringScreenshotClipData() {
        val url = "https://youtu.be/qmS4HGf2nkg?si=40AP34--mdrW9FD0"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
            putExtra(Intent.EXTRA_SUBJECT, "")
            putExtra(Intent.EXTRA_TITLE, "")
            clipData = ClipData.newRawUri(
                "",
                Uri.parse("content://com.brave.browser.FileProvider/images/screenshot/123.png"),
            )
        }

        val payload = requireNotNull(
            ShareTextParser.parse(intent, referrer = Uri.parse("android-app://com.brave.browser")),
        )
        assertEquals(ShareCaptureKind.URL, payload.kind)
        assertEquals(url, payload.url)
        assertNull(payload.displayLabel)
        assertNull(payload.quote)
        assertNull(payload.noteBody)
        assertEquals("com.brave.browser", payload.referrerPackage)
        assertEquals(listOf(ContextContent.Url(url = url, displayLabel = null)), payload.contexts)
    }

    @Test
    fun parsesUrlWithTitlePrefixSubjectAndBalancedParentheses() {
        val withPrefix = requireNotNull(
            ShareTextParser.parseText(
                text = "Elite debaters notice what everybody else misses - https://youtu.be/qmS4HGf2nkg",
            ),
        )
        assertEquals(ShareCaptureKind.URL, withPrefix.kind)
        assertEquals("https://youtu.be/qmS4HGf2nkg", withPrefix.url)
        assertEquals("Elite debaters notice what everybody else misses", withPrefix.displayLabel)

        val withSubject = requireNotNull(
            ShareTextParser.parseText(
                text = "https://en.wikipedia.org/wiki/Rust_(programming_language).",
                subject = "Rust (programming language)",
            ),
        )
        assertEquals(ShareCaptureKind.URL, withSubject.kind)
        assertEquals("https://en.wikipedia.org/wiki/Rust_(programming_language)", withSubject.url)
        assertEquals("Rust (programming language)", withSubject.displayLabel)
    }

    @Test
    fun preservesMultilineAndUnicodePlainTextWithoutDroppingContent() {
        val body = "First line — café ☕\r\nSecond line: 日本語 и кириллица\r\nThird line."
        val payload = requireNotNull(
            ShareTextParser.parseText(
                text = "  $body  ",
                subject = "Meeting notes",
            ),
        )
        assertEquals(ShareCaptureKind.PLAIN_TEXT, payload.kind)
        assertEquals(
            "First line — café ☕\nSecond line: 日本語 и кириллица\nThird line.",
            payload.noteBody,
        )
        assertEquals("Meeting notes", payload.displayLabel)
        assertNull(payload.url)
        assertNull(payload.quote)
        assertTrue(payload.contexts.isEmpty())
    }

    @Test
    fun fallsBackToClipDataTextWhenExtraTextIsMissing() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain; charset=utf-8"
            clipData = ClipData.newPlainText("snippet", "Copied paragraph from clip data")
        }

        val payload = requireNotNull(ShareTextParser.parse(intent))
        assertEquals(ShareCaptureKind.PLAIN_TEXT, payload.kind)
        assertEquals("Copied paragraph from clip data", payload.noteBody)
    }

    @Test
    fun rejectsEmptyMalformedAndNonTextIntents() {
        assertNull(ShareTextParser.parse(null))
        assertNull(
            ShareTextParser.parse(
                Intent(Intent.ACTION_VIEW).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "hello")
                },
            ),
        )
        assertNull(
            ShareTextParser.parse(
                Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_TEXT, "ignored")
                },
            ),
        )
        assertNull(
            ShareTextParser.parse(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "   \n\t  ")
                },
            ),
        )
        assertNull(ShareTextParser.parseText(""))
        assertNull(ShareTextParser.parseText("   "))
    }

    @Test
    fun extractsReferrerPackageSafely() {
        assertEquals(
            "com.brave.browser",
            ShareTextParser.extractReferrerPackage(Uri.parse("android-app://com.brave.browser")),
        )
        assertEquals(
            "org.readera",
            ShareTextParser.extractReferrerPackage("android-app://org.readera"),
        )
        assertNull(ShareTextParser.extractReferrerPackage(Uri.parse("https://example.com/page")))
        assertNull(ShareTextParser.extractReferrerPackage("https://example.com/page"))
        assertNull(ShareTextParser.extractReferrerPackage(null as Uri?))
    }

    @Test
    fun parsesActionProcessTextCharSequenceAsSourceQuote() {
        val selected: CharSequence = SpannableString("  First line — café\r\nSecond line  ")
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            type = "text/plain; charset=utf-8"
            putExtra(Intent.EXTRA_PROCESS_TEXT, selected)
            putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
        }

        val payload = requireNotNull(
            ShareTextParser.parse(
                intent = intent,
                referrer = Uri.parse("android-app://com.example.mail"),
            ),
        )
        assertEquals(ShareCaptureKind.SOURCE_QUOTE, payload.kind)
        assertEquals("First line — café\nSecond line", payload.quote)
        assertEquals("First line — café\nSecond line", payload.rawText)
        assertNull(payload.noteBody)
        assertNull(payload.url)
        assertNull(payload.displayLabel)
        assertEquals("com.example.mail", payload.referrerPackage)
        assertEquals(
            listOf(ContextContent.Source(quote = "First line — café\nSecond line")),
            payload.contexts,
        )
    }

    @Test
    fun rejectsBlankMissingOrNonPlainTextActionProcessText() {
        assertNull(
            ShareTextParser.parse(
                Intent(Intent.ACTION_PROCESS_TEXT).apply {
                    type = "text/plain"
                },
            ),
        )
        assertNull(
            ShareTextParser.parse(
                Intent(Intent.ACTION_PROCESS_TEXT).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_PROCESS_TEXT, SpannableString(" \r\n\t "))
                },
            ),
        )
        assertNull(
            ShareTextParser.parse(
                Intent(Intent.ACTION_PROCESS_TEXT).apply {
                    type = "text/html"
                    putExtra(Intent.EXTRA_PROCESS_TEXT, "<b>hi</b>")
                },
            ),
        )
        assertNull(ShareTextParser.parseProcessText(null))
        assertNull(ShareTextParser.parseProcessText("   "))
    }
}
