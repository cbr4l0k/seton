package com.seton.app.ui.assistant

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.PowerManager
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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.view.drawToBitmap
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.MainActivity
import com.seton.app.SetonApplication
import com.seton.app.capture.assist.SetonVoiceInteractionService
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
class BackgroundGuideTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as SetonApplication

    @Test
    fun comingBackFromAppInfoUpdatesTheGuide() {
        openSettings()
        compose.onNodeWithText(GUIDE).assert(hasText(RESTRICTED)).performScrollTo().performClick()
        waitFor(APP_INFO)
        compose.onNodeWithText(BATTERY_STEP, substring = true).assertExists()
        compose.onNodeWithText(BATTERY_DONE).assertDoesNotExist()

        whileAway { setUnrestricted(true) }
        waitFor(BATTERY_DONE)
        compose.onNodeWithText(BATTERY_DONE).assert(hasContentDescription("Done"))
        compose.onNodeWithText(GUIDE).assert(hasText(UNRESTRICTED)).assert(isInState("Expanded"))
        compose.onNodeWithText(BATTERY_STEP, substring = true).assertDoesNotExist()
        // Android doesn't say whether this one is done.
        compose.onNodeWithText("Background autostart", substring = true).assertExists()

        whileAway { setUnrestricted(false) }
        waitFor(RESTRICTED)
        compose.onNodeWithText(BATTERY_STEP, substring = true).assertExists()
    }

    @Test
    fun theGuideOpensAppInfoAndCloses() {
        openSettings()
        compose.onNodeWithText(APP_INFO).assertDoesNotExist()
        compose.onNodeWithText(GUIDE).assert(isInState("Collapsed")).performScrollTo().performClick()
        waitFor(APP_INFO)
        compose.onNodeWithText(GUIDE).assert(isInState("Expanded"))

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
    fun theGuideIsThereWhetherOrNotSetonIsTheAssistant() {
        openSettings()
        compose.onNodeWithText("Enable Digital Assistant").assertExists()
        compose.onNodeWithText(GUIDE).assertExists()

        whileAway { makeAssistant() }
        waitFor("Change digital assistant")
        compose.onNodeWithText(GUIDE).assertExists()
    }

    @Test
    fun theNotesNeverMentionIt() {
        runBlocking { app.container.notes.saveNote(SaveNoteInput(body = "Already here")) }
        // The setup card is above the notes here, and doesn't bring this up either.
        waitFor("Enable Digital Assistant")
        waitFor("Already here")
        assertNoPrompt()

        whileAway { makeAssistant() }
        waitFor("Got it")
        assertNoPrompt()
        compose.onNodeWithText("Unreviewed").performClick()
        waitFor("Already here")
        assertNoPrompt()

        // Nor after looking at the guide and leaving the battery limited.
        openSettings()
        compose.onNodeWithText(GUIDE).performScrollTo().performClick()
        waitFor(APP_INFO)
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

        assertNull(openedScreen())
        assertEquals(1, ShadowToast.shownToastCount())

        install(Settings.ACTION_SETTINGS)
        assertEquals(Settings.ACTION_SETTINGS, openedScreen())
        install(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, openedScreen())
        install(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, scheme = "package")
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, openedScreen())
        assertEquals(1, ShadowToast.shownToastCount())
    }

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h1200dp-night-420dpi")
    fun darkScreenshots() = screenshots("dark")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h1200dp-notnight-420dpi")
    fun lightScreenshots() = screenshots("light")

    /** Writes the images behind `android/docs/assistant-background.png`, tall enough for the whole card. */
    private fun screenshots(theme: String) {
        openSettings()
        whileAway { makeAssistant() }
        waitFor("Change digital assistant")
        compose.onNodeWithText(GUIDE).performScrollTo().performClick()
        waitFor(APP_INFO)
        write("restricted-$theme")
        whileAway { setUnrestricted(true) }
        waitFor(BATTERY_DONE)
        write("unrestricted-$theme")
    }

    private fun openSettings() {
        compose.onNodeWithContentDescription("Settings").performClick()
        waitFor(GUIDE)
    }

    private fun assertNoPrompt() {
        listOf("background", "battery", "autostart", "app info").forEach {
            compose.onNodeWithText(it, substring = true, ignoreCase = true).assertDoesNotExist()
        }
    }

    private fun setUnrestricted(unrestricted: Boolean) =
        shadowOf(app.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(app.packageName, unrestricted)

    private fun makeAssistant() {
        val service = ComponentName(app, SetonVoiceInteractionService::class.java).flattenToShortString()
        Settings.Secure.putString(app.contentResolver, "voice_interaction_service", service)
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

    private fun openedScreen(): String? {
        compose.activity.openBackgroundSettings()
        return shadowOf(app).nextStartedActivity?.action
    }

    private fun isInState(state: String) =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state)

    private fun waitFor(text: String) = compose.waitUntilExactlyOneExists(hasText(text), TIMEOUT)

    private fun write(name: String) {
        compose.waitForIdle()
        val file = File("build/outputs/screenshots/assistant-background-$name.png")
        file.parentFile!!.mkdirs()
        val image = compose.activity.window.decorView.drawToBitmap()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val GUIDE = "Assistant not opening in the background?"
        const val RESTRICTED = "Battery: limited by Android"
        const val UNRESTRICTED = "Battery: no restrictions"
        const val BATTERY_STEP = "Open App info, tap Battery"
        const val BATTERY_DONE = "Battery is set to “No restrictions”."
        const val APP_INFO = "Open App info"
    }
}
