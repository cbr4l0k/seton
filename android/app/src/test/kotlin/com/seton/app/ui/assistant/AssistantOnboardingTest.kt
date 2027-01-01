package com.seton.app.ui.assistant

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.provider.Settings
import androidx.compose.ui.test.ExperimentalTestApi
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
import com.seton.app.core.ContextContent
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
class AssistantOnboardingTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = compose.activity.application as SetonApplication

    @Test
    fun comingBackFromSettingsUpdatesTheCard() {
        waitForStatus(INACTIVE)
        compose.onNodeWithText(ENABLE).performClick()
        assertEquals(Settings.ACTION_VOICE_INPUT_SETTINGS, shadowOf(app).nextStartedActivity.action)

        whileAway { setAssistant(seton = true) }
        waitForStatus(ACTIVE)
        compose.onNodeWithText(ENABLE).assertDoesNotExist()

        whileAway { setAssistant(seton = false) }
        waitForStatus(INACTIVE)
        compose.onNodeWithText(ENABLE).assertExists()
    }

    @Test
    fun comingBackFromSettingsUpdatesTheSettingsScreen() {
        openSettings()
        waitForStatus(INACTIVE)
        compose.onNodeWithText(ENABLE).performScrollTo().performClick()
        assertEquals(Settings.ACTION_VOICE_INPUT_SETTINGS, shadowOf(app).nextStartedActivity.action)

        whileAway { setAssistant(seton = true) }
        waitForStatus(ACTIVE)
        compose.onNodeWithText("Change digital assistant").performScrollTo().performClick()
        assertEquals(Settings.ACTION_VOICE_INPUT_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun notNowStaysDismissedAndSettingsStillHasIt() {
        runBlocking { app.container.notes.saveNote(SaveNoteInput(body = "Already here")) }
        waitFor("Already here")
        compose.onNodeWithText("Not now").performClick()
        compose.waitUntilDoesNotExist(hasText(ENABLE), TIMEOUT)
        compose.onNodeWithText("Already here").assertExists()

        // A new screen reads what was stored.
        compose.activityRule.scenario.recreate()
        waitFor("Already here")
        compose.onNodeWithText(ENABLE).assertDoesNotExist()

        openSettings()
        waitForStatus(INACTIVE)
        compose.onNodeWithText(ENABLE).assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        waitFor("Already here")
    }

    @Test
    fun theCardIsOnlyInRecent() {
        waitFor(ENABLE)
        waitFor("No notes yet")
        compose.onNodeWithText("Unreviewed").performClick()
        waitFor("Nothing to review")
        compose.onNodeWithText(ENABLE).assertDoesNotExist()
    }

    @Test
    fun missingSettingsScreensFallBack() {
        // From here on, starting an activity that isn't installed fails as on a phone.
        shadowOf(app).checkActivities(true)

        compose.activity.openAssistantSettings()
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(1, ShadowToast.shownToastCount())

        install(Settings.ACTION_SETTINGS)
        assertEquals(Settings.ACTION_SETTINGS, openedScreen())
        install(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        assertEquals(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS, openedScreen())
        install(Settings.ACTION_VOICE_INPUT_SETTINGS)
        assertEquals(Settings.ACTION_VOICE_INPUT_SETTINGS, openedScreen())
        assertEquals(1, ShadowToast.shownToastCount())
    }

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp-night-420dpi")
    fun darkScreenshots() = screenshots("dark")

    @Test
    @Config(sdk = [36], qualifiers = "w411dp-h891dp-notnight-420dpi")
    fun lightScreenshots() = screenshots("light")

    /** Writes the images behind `android/docs/assistant-onboarding.png`. */
    private fun screenshots(theme: String) {
        add("Ferry times: last boat back is 18:40 on Sundays", ContextContent.Tag("travel"))
        add(
            "The choosing, not the woods.",
            ContextContent.Tag("reading"),
            ContextContent.Url("https://example.org/essay", "On paths", "Two roads diverged in a yellow wood."),
        )
        waitFor(ENABLE)
        waitFor("The choosing, not the woods.")
        write("card-$theme")
        openSettings()
        waitForStatus(INACTIVE)
        write("inactive-$theme")
        whileAway { setAssistant(seton = true) }
        waitForStatus(ACTIVE)
        write("active-$theme")
    }

    private fun add(body: String, vararg contexts: ContextContent) = runBlocking {
        app.container.notes.saveNote(SaveNoteInput(body = body, contexts = contexts.toList()))
    }

    private fun openSettings() {
        compose.onNodeWithContentDescription("Settings").performClick()
        waitFor("Web addresses")
    }

    private fun setAssistant(seton: Boolean) {
        val service = ComponentName(app, SetonVoiceInteractionService::class.java).flattenToShortString()
        Settings.Secure.putString(app.contentResolver, "voice_interaction_service", if (seton) service else "")
    }

    /** Pauses the app, as another screen on top of it does, and comes back. */
    private fun whileAway(change: () -> Unit) {
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        change()
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    private fun install(action: String) {
        val screen = ComponentName("com.android.settings", action)
        shadowOf(app.packageManager).run {
            addActivityIfNotPresent(screen)
            addIntentFilterForActivity(
                screen,
                IntentFilter(action).apply { addCategory(Intent.CATEGORY_DEFAULT) },
            )
        }
    }

    private fun openedScreen(): String? {
        compose.activity.openAssistantSettings()
        return shadowOf(app).nextStartedActivity?.action
    }

    private fun waitForStatus(status: String) =
        compose.waitUntilExactlyOneExists(hasContentDescription("Seton as digital assistant: $status"), TIMEOUT)

    private fun waitFor(text: String) = compose.waitUntilExactlyOneExists(hasText(text), TIMEOUT)

    private fun write(name: String) {
        val file = File("build/outputs/screenshots/assistant-$name.png")
        file.parentFile!!.mkdirs()
        compose.waitForIdle()
        val image = compose.activity.window.decorView.drawToBitmap()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TIMEOUT = 10_000L
        const val ENABLE = "Enable Digital Assistant"
        const val ACTIVE = "Active"
        const val INACTIVE = "Not active"
    }
}
