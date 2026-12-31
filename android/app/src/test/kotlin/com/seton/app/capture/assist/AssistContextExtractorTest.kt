package com.seton.app.capture.assist

import android.app.Application
import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.app.assist.AssistStructure.ViewNode
import android.app.assist.AssistStructure.WindowNode
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.service.voice.VoiceInteractionService
import androidx.test.core.app.ApplicationProvider
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29, 36])
class AssistContextExtractorTest {
    @Test
    @Suppress("DEPRECATION")
    fun assistantResolvesToProtectedServicesWithKeyguardDisabled() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = app.packageManager
        val intent = Intent(VoiceInteractionService.SERVICE_INTERFACE).setPackage(app.packageName)
        val service = requireNotNull(pm.resolveService(intent, PackageManager.GET_META_DATA)).serviceInfo
        assertEquals(SetonVoiceInteractionService::class.java.name, service.name)
        assertEquals("android.permission.BIND_VOICE_INTERACTION", service.permission)
        requireNotNull(service.loadXmlMetaData(pm, "android.voice_interaction")).use { xml ->
            while (xml.next() != XmlPullParser.START_TAG) {
                check(xml.eventType != XmlPullParser.END_DOCUMENT)
            }
            assertEquals("voice-interaction-service", xml.name)
            val ns = "http://schemas.android.com/apk/res/android"
            assertTrue(xml.getAttributeBooleanValue(ns, "supportsAssist", false))
            assertFalse(xml.getAttributeBooleanValue(ns, "supportsLaunchVoiceAssistFromKeyguard", true))
            val session = xml.getAttributeValue(ns, "sessionService")
            assertEquals(SetonVoiceInteractionSessionService::class.java.name, session)
            assertEquals(service.permission, pm.getServiceInfo(ComponentName(app, session), 0).permission)
            val recognition = xml.getAttributeValue(ns, "recognitionService")
            assertFalse(pm.getServiceInfo(ComponentName(app, recognition), 0).exported)
        }
    }

    @Test
    fun bravePreservesDomOrderUrlAndExactUtf16Selection() {
        val content = AssistContent().apply {
            webUri = Uri.parse("https://example.org/a?q=1#section")
            structuredData = """{"name":"Article"}"""
        }
        val activity = "org.chromium.chrome.browser.ChromeTabbedActivity"
        val root = node(children = arrayOf(
            node("Heading"),
            node(children = arrayOf(node("📖  quote  here", 3, 10), node("End"))),
        ))
        val result = AssistContextExtractor.extract(
            structure("com.brave.browser", activity, root, node("Other window")), content,
        )
        assertEquals("com.brave.browser", result.packageName)
        assertEquals(activity, result.activityClass)
        assertEquals("https://example.org/a?q=1#section", result.webUri)
        assertTrue(result.isAppProvidedWebUri)
        assertEquals(content.structuredData, result.structuredData)
        assertEquals(listOf("Heading", "📖  quote  here", "End", "Other window"), result.nodes.map { it.text })
        assertEquals(" quote ", result.selectedSubstring)
        assertFalse(result.needsScreenshotOcrFallback)
    }

    @Test
    fun mjPdfRetainsFileAndToolbarHintsButRequestsOcr() {
        val uri = "content://media/external_primary/file/123"
        val content = AssistContent().apply {
            intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), "application/pdf")
        }
        for (labels in listOf(listOf("report (1)"), listOf("Copy", "Share", "Add note", "report (1)"))) {
            val root = node(children = labels.map { node(it) }.toTypedArray())
            val result = AssistContextExtractor.extract(
                structure("com.gitlab.mudlej.MjPdfReader", "MainActivity", root), content,
            )
            assertEquals(labels, result.nodes.map { it.text })
            assertEquals(uri, result.intentData)
            assertEquals(Intent.ACTION_VIEW, result.intentAction)
            assertEquals("application/pdf", result.intentType)
            assertNull(result.webUri)
            assertFalse(result.isAppProvidedWebUri)
            assertTrue(result.needsScreenshotOcrFallback)
        }
    }

    @Test
    fun emptyReadersAndMissingStructureKeepAvailableMetadata() {
        val content = AssistContent().apply {
            intent = Intent(Intent.ACTION_VIEW, Uri.parse("content://reader.private/books/2"))
        }
        for (tree in listOf(null, structure("org.readera", "Reader", node()))) {
            val result = AssistContextExtractor.extract(tree, content)
            assertEquals("content://reader.private/books/2", result.intentData)
            assertTrue(result.nodes.isEmpty())
            assertTrue(result.needsScreenshotOcrFallback)
        }
        val chat = AssistContextExtractor.extract(structure("com.whatsapp", "Conversation"), null)
        assertTrue(chat.needsScreenshotOcrFallback)
        assertTrue(AssistContextExtractor.extract(null, null).needsScreenshotOcrFallback)
    }

    @Test
    fun ignoresHiddenSubtreesAndBlankText() {
        val hidden = node("secret", 0, 6, node("hidden child")).apply {
            ReflectionHelpers.setField(this, "mFlags", View.GONE)
        }
        val result = AssistContextExtractor.extract(structure("app", "Screen", hidden, node("  ")), null)
        assertTrue(result.nodes.isEmpty())
        assertTrue(result.needsScreenshotOcrFallback)
    }

    @Test
    fun invalidInvertedAndCollapsedRangesNeverSelectOrClamp() {
        for ((start, end) in listOf(-1 to 2, 0 to -1, 2 to 1, 1 to 1, 0 to 4, 4 to Int.MAX_VALUE)) {
            val tree = structure("app", "Screen", node("abc", start, end))
            val result = AssistContextExtractor.extract(tree, null)
            assertNull(result.nodes.single().selectedSubstring)
            assertNull(result.selectedSubstring)
        }
        val full = structure("app", "Screen", node("abc", 0, 3))
        assertEquals("abc", AssistContextExtractor.extract(full, null).selectedSubstring)
    }

    @Test
    fun unselectedBodyInDeepHierarchyDoesNotNeedOcr() {
        var root = node("First paragraph\nSecond paragraph")
        repeat(2000) { root = node(children = arrayOf(root)) }
        val result = AssistContextExtractor.extract(structure("app", "Screen", root), null)
        assertFalse(result.needsScreenshotOcrFallback)
        assertNull(result.selectedSubstring)
    }

    // Android exposes no public builders for windows or text selection fields.
    private fun structure(pkg: String, activity: String, vararg roots: ViewNode) =
        AssistStructure().apply {
            ReflectionHelpers.setField(this, "mHaveData", true)
            ReflectionHelpers.setField(this, "mActivityComponent", ComponentName(pkg, activity))
            val windows = roots.mapTo(ArrayList()) { root ->
                ReflectionHelpers.newInstance(WindowNode::class.java).apply {
                    ReflectionHelpers.setField(this, "mRoot", root)
                }
            }
            ReflectionHelpers.setField(this, "mWindowNodes", windows)
        }

    private fun node(text: String? = null, start: Int = -1, end: Int = -1, vararg children: ViewNode) =
        ReflectionHelpers.callConstructor(ViewNode::class.java).apply {
            ReflectionHelpers.setField(this, "mChildren", children)
            if (text != null) {
                val value = ReflectionHelpers.callConstructor(ViewNode::class.java.getDeclaredField("mText").type)
                ReflectionHelpers.setField(value, "mText", text)
                ReflectionHelpers.setField(value, "mTextSelectionStart", start)
                ReflectionHelpers.setField(value, "mTextSelectionEnd", end)
                ReflectionHelpers.setField(this, "mText", value)
            }
        }
}
