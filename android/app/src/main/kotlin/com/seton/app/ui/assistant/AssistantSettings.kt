package com.seton.app.ui.assistant

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.seton.app.R
import com.seton.app.ui.settings.appInfo
import com.seton.app.ui.settings.openFirst

/** Opens the closest settings screen this phone has to choosing a digital assistant. */
internal fun Context.openAssistantSettings() = openFirst(
    R.string.assistant_settings_failed,
    // Some phones leave out the more specific screens.
    Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
    Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
    Intent(Settings.ACTION_SETTINGS),
)

/** Opens Seton's App info, which has both battery and autostart, or the closest screen to it. */
internal fun Context.openBackgroundSettings() = openFirst(
    R.string.app_info_failed,
    appInfo(),
    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
    Intent(Settings.ACTION_SETTINGS),
)
