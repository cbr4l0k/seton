package com.seton.app.capture.assist

import android.app.Application
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.view.MotionEvent
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [29, 36])
class AssistSessionLifecycleTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val dialog = Dialog(app)
    private var hides = 0
    private val session = object : SetonVoiceInteractionSession(app) {
        override fun getWindow() = dialog
        override fun finish() { hides++ }
    }
    private val controller = session.lifecycle
    private fun bitmap() = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)

    @Test
    fun repeatedExitsHideOnceAndCancelBeforeFrameworkAcknowledgement() {
        repeat(18) { index ->
            session.onShow(null, 0)
            val id = requireNotNull(controller.invocationId)
            assertEquals(index + 1L, id)
            val job = requireNotNull(controller.launch(id) { awaitCancellation() })
            session.onHandleScreenshot(bitmap())
            when (index % 9) {
                0 -> session.onSaved(id)
                1 -> session.onCancel(id)
                2 -> session.onBackPressed()
                3 -> session.onLockscreenShown()
                4 -> session.onTaskFinished(Intent(), 1)
                5 -> session.onCloseSystemDialogs()
                6 -> controller.handleAssist(id) { error("extraction failed") }
                7 -> controller.launch(id) { error("OCR failed") }
                else -> {
                    val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
                    dialog.window!!.decorView.dispatchTouchEvent(event)
                    event.recycle()
                }
            }
            session.onCancel(id)
            assertEquals(index + 1, hides)
            assertTrue(job.isCancelled)
            assertNull(controller.currentScreenshot.value)
            assertNull(controller.invocationId)
            session.onHide()
        }
    }

    @Test
    fun acceptsEachInputOnceInEitherOrderAndRejectsOldCallbacks() {
        val result = AssistContextExtractor.extract(null, null)
        var old = controller.show()
        repeat(2) { index ->
            val id = controller.show()
            session.onSaved(old)
            controller.handleAssist(old) { error("stale") }
            controller.handleScreenshot(old, bitmap())
            val first = bitmap()
            if (index == 0) controller.handleScreenshot(id, first)
            controller.handleAssist(id) { result }
            if (index == 1) controller.handleScreenshot(id, first)
            controller.handleAssist(id) { error("duplicate") }
            controller.handleScreenshot(id, bitmap())
            assertSame(result, session.currentCapture.value)
            assertSame(first, controller.currentScreenshot.value)
            val job = requireNotNull(controller.launch(id) { awaitCancellation() })
            session.onHide()
            assertTrue(job.isCancelled)
            session.onHandleScreenshot(bitmap())
            assertNull(session.currentCapture.value)
            assertNull(controller.currentScreenshot.value)
            old = id
        }
        assertEquals(0, hides)
    }

    @Test
    fun lateExtractionCannotPublishIntoReplacementShow() {
        val id = controller.show()
        lateinit var pending: Continuation<Unit>
        controller.handleAssist(id) {
            withContext(NonCancellable) {
                suspendCancellableCoroutine { pending = it }
            }
            AssistContextExtractor.extract(null, null)
        }
        val replacement = controller.show()
        pending.resume(Unit)
        assertNull(session.currentCapture.value)
        assertEquals(replacement, controller.invocationId)
        val job = requireNotNull(controller.launch(replacement) { awaitCancellation() })
        session.onDestroy()
        assertTrue(job.isCancelled)
        assertNull(controller.invocationId)
    }
}
