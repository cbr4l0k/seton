package com.seton.app.ui.assistant

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import com.seton.app.R

/** Best first. Some phones leave out the more specific screens. */
private val SCREENS = listOf(
    Settings.ACTION_VOICE_INPUT_SETTINGS,
    Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
    Settings.ACTION_SETTINGS,
)

/** Opens the closest settings screen this phone has to choosing a digital assistant. */
internal fun Context.openAssistantSettings() {
    // Trying is the only sure test: Android can hide from Seton that a screen exists.
    val opened = SCREENS.any { action ->
        try {
            startActivity(Intent(action))
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
    if (!opened) Toast.makeText(this, R.string.assistant_settings_failed, Toast.LENGTH_LONG).show()
}
