package com.seton.app.capture.share

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.seton.app.core.ContextContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29, 36])
class ShareCaptureActivityTest {

    @Test
    fun manifestResolvesActionSendTextPlainToShareCaptureActivity() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val pm = app.packageManager

        val textSend = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            addCategory(Intent.CATEGORY_DEFAULT)
            setPackage(app.packageName)
        }
        val resolved = pm.resolveActivity(textSend, 0)
        assertNotNull("Expected ShareCaptureActivity to resolve ACTION_SEND text/plain", resolved)
        val info = requireNotNull(resolved).activityInfo
        assertEquals(ShareCaptureActivity::class.java.name, info.name)
        assertTrue(info.exported)
        assertTrue((info.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS) != 0)

        val imageSend = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            addCategory(Intent.CATEGORY_DEFAULT)
            setPackage(app.packageName)
        }
        assertEquals(info.name, pm.resolveActivity(imageSend, 0)?.activityInfo?.name)
        imageSend.action = Intent.ACTION_SEND_MULTIPLE
        assertEquals(info.name, pm.resolveActivity(imageSend, 0)?.activityInfo?.name)
    }

    @Test
    fun readEraShareExposesParsedPayloadAndStaysOpenUntilDismissed() {
        val quote = "Finally, we come to sophistication—AIs taking more factors into consideration"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, quote)
            putExtra(Intent.EXTRA_SUBJECT, "Quote from the book Rewiring Democracy")
        }

        val controller = Robolectric.buildActivity(ShareCaptureActivity::class.java, intent).setup()
        val activity = controller.get()

        assertFalse(activity.isFinishing)
        val state = activity.captureState.value
        assertTrue(state is ShareCaptureState.TextReady)
        val payload = requireNotNull(activity.capturedPayload)
        assertEquals(ShareCaptureKind.SOURCE_QUOTE, payload.kind)
        assertEquals(quote, payload.quote)
        assertEquals("Rewiring Democracy", payload.displayLabel)

        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isFinishing)
        assertEquals(Activity.RESULT_CANCELED, Shadows.shadowOf(activity).resultCode)
    }

    @Test
    fun braveScrollToTextShareExposesQuoteAndDeepLink() {
        val quote = "This was my hobby, perhaps"
        val deepLink = "https://pointlessramblings.com/post#:~:text=This%20was%20my%20hobby%2C%20perhaps"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "\"$quote\"\n $deepLink")
            putExtra(Intent.EXTRA_SUBJECT, "Including link: https://pointlessramblings.com/")
            putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://com.brave.browser"))
        }

        val activity = Robolectric.buildActivity(ShareCaptureActivity::class.java, intent)
            .setup()
            .get()

        assertFalse(activity.isFinishing)
        val payload = requireNotNull(activity.capturedPayload)
        assertEquals(ShareCaptureKind.WEB_QUOTE, payload.kind)
        assertEquals(
            ContextContent.Url(url = deepLink, displayLabel = null, quote = quote),
            payload.primaryContext,
        )
        assertEquals("com.brave.browser", payload.referrerPackage)
    }

    @Test
    fun emptyOrUnsupportedIntentFinishesCleanlyWithoutStickingInRecents() {
        val emptyIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "   ")
        }
        val emptyActivity = Robolectric.buildActivity(ShareCaptureActivity::class.java, emptyIntent)
            .setup()
            .get()
        assertTrue(emptyActivity.isFinishing)
        assertEquals(ShareCaptureState.Unsupported, emptyActivity.captureState.value)
        assertNull(emptyActivity.capturedPayload)
        assertEquals(Activity.RESULT_CANCELED, Shadows.shadowOf(emptyActivity).resultCode)

        val imageIntent = Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
        }
        val imageActivity = Robolectric.buildActivity(ShareCaptureActivity::class.java, imageIntent)
            .setup()
            .get()
        assertTrue(imageActivity.isFinishing)
        assertEquals(ShareCaptureState.Unsupported, imageActivity.captureState.value)
    }

    @Test
    fun onNewIntentUpdatesCapturedPayload() {
        val initial = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Initial note")
        }
        val controller = Robolectric.buildActivity(ShareCaptureActivity::class.java, initial).setup()
        val activity = controller.get()
        assertEquals("Initial note", activity.capturedPayload?.noteBody)

        val updated = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "https://youtu.be/qmS4HGf2nkg")
        }
        controller.newIntent(updated)
        assertEquals(ShareCaptureKind.URL, activity.capturedPayload?.kind)
        assertEquals("https://youtu.be/qmS4HGf2nkg", activity.capturedPayload?.url)
    }
}
