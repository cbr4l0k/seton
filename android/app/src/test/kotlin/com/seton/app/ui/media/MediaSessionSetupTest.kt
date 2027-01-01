package com.seton.app.ui.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.core.view.drawToBitmap
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.MainActivity
import com.seton.app.SetonApplication
import com.seton.app.capture.media.SetonMediaTokenService
import com.seton.app.core.SaveNoteInput
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-420dpi")
class MediaSessionSetupTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as SetonApplication

    @Test
    fun comingBackFromSettingsUpdatesTheCard() {
        openSettings()
        waitForStatus(OFF)
        compose.onNodeWithText(PRIVACY).assertExists()
        compose.onNodeWithText(OPEN).performScrollTo().performClick()
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, shadowOf(app).nextStartedActivity.action)

        whileAway { setAccess(true) }
        waitForStatus(ENABLED)
        compose.onNodeWithText(PRIVACY).assertExists()
        compose.onNodeWithText(OPEN).assertDoesNotExist()
        compose.onNodeWithText(GUIDE).assertDoesNotExist()
        compose.onNodeWithText("Manage notification access").performScrollTo().performClick()
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, shadowOf(app).nextStartedActivity.action)

        whileAway { setAccess(false) }
        waitForStatus(OFF)
        compose.onNodeWithText(OPEN).assertExists()
    }

    @Test
    fun theGuideOpensAppInfoAndCloses() {
        openSettings()
        compose.onNodeWithText(APP_INFO).assertDoesNotExist()
        compose.onNodeWithText(GUIDE).assert(isInState("Collapsed")).performScrollTo().performClick()
        waitFor(APP_INFO)
        compose.onNodeWithText(GUIDE).assert(isInState("Expanded"))
        compose.onNodeWithText("Allow restricted settings", substring = true).assertExists()

        compose.onNodeWithText(APP_INFO).performScrollTo().performClick()
        val opened = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, opened.action)
        assertEquals("package:${app.packageName}", opened.dataString)

        // Still open after following the steps, even if Android closed Seton meanwhile.
        compose.activityRule.scenario.recreate()
        waitFor(APP_INFO)

        compose.onNodeWithText(GUIDE).performScrollTo().performClick()
        compose.waitUntilDoesNotExist(hasText(APP_INFO), TIMEOUT)
    }

    @Test
    fun theNotesNeverMentionIt() {
        runBlocking { app.container.notes.saveNote(SaveNoteInput(body = "Already here")) }
        waitFor("Already here")
        assertNoPrompt()
        compose.onNodeWithText("Unreviewed").performClick()
        waitFor("Already here")
        assertNoPrompt()

        // Nor after looking at the card and leaving it off.
        openSettings()
        waitForStatus(OFF)
        compose.onNodeWithContentDescription("Back").performClick()
        waitFor("Already here")
        assertNoPrompt()
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun missingSettingsScreensFallBack() {
        // From here on, starting an activity that isn't installed fails as on a phone.
        shadowOf(app).checkActivities(true)

        assertNull(opened { openNotificationAccess() })
        assertEquals(1, ShadowToast.shownToastCount())
        assertNull(opened { openAppInfo() })
        assertEquals(2, ShadowToast.shownToastCount())

        install(Settings.ACTION_SETTINGS)
        assertEquals(Settings.ACTION_SETTINGS, opened { openNotificationAccess() })
        assertEquals(Settings.ACTION_SETTINGS, opened { openAppInfo() })

        install(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, opened { openNotificationAccess() })
        install(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, scheme = "package")
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, opened { openAppInfo() })
        assertEquals(2, ShadowToast.shownToastCount())
    }

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp-night-420dpi")
    fun darkScreenshots() = screenshots("dark")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp-notnight-420dpi")
    fun lightScreenshots() = screenshots("light")

    /** Writes the images behind `android/docs/media-session-settings.png`. */
    private fun screenshots(theme: String) {
        openSettings()
        compose.onNodeWithText(GUIDE).performScrollTo().performClick()
        waitFor(APP_INFO)
        write("off-$theme")
        whileAway { setAccess(true) }
        waitForStatus(ENABLED)
        write("enabled-$theme")
    }

    private fun openSettings() {
        compose.onNodeWithContentDescription("Settings").performClick()
        waitFor("Media timestamps")
    }

    private fun assertNoPrompt() {
        listOf("notification", "media", "restricted").forEach {
            compose.onNodeWithText(it, substring = true, ignoreCase = true).assertDoesNotExist()
        }
    }

    private fun setAccess(seton: Boolean) {
        val service = ComponentName(app, SetonMediaTokenService::class.java).flattenToString()
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", if (seton) service else "")
    }

    /** Pauses the app, as another screen on top of it does, and comes back. */
    private fun whileAway(change: () -> Unit) {
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        change()
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    private fun install(action: String, scheme: String? = null) {
        val screen = ComponentName("com.android.settings", action)
        shadowOf(app.packageManager).run {
            addActivityIfNotPresent(screen)
            addIntentFilterForActivity(
                screen,
                IntentFilter(action).apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                    scheme?.let(::addDataScheme)
                },
            )
        }
    }

    private fun opened(open: Context.() -> Unit): String? {
        compose.activity.open()
        return shadowOf(app).nextStartedActivity?.action
    }

    private fun isInState(state: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state)

    private fun waitForStatus(status: String) =
        compose.waitUntilExactlyOneExists(hasContentDescription("Media timestamp capture: $status"), TIMEOUT)

    private fun waitFor(text: String) = compose.waitUntilExactlyOneExists(hasText(text), TIMEOUT)

    /** Scrolls to the end, where the card is, before drawing. */
    private fun write(name: String) {
        compose.waitForIdle()
        compose.onRoot().performTouchInput { swipeUp() }
        compose.waitForIdle()
        val file = File("build/outputs/screenshots/media-session-$name.png")
        file.parentFile!!.mkdirs()
        val image = compose.activity.window.decorView.drawToBitmap()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val ENABLED = "Enabled"
        const val OFF = "Off"
        const val OPEN = "Open notification access"
        const val GUIDE = "Sideloaded APK? How to allow restricted settings"
        const val APP_INFO = "Open App info"
        const val PRIVACY = "Seton never reads, stores, or inspects your notifications — Android only uses this " +
            "permission as a token to query the currently playing media title and timestamp."
    }
}
