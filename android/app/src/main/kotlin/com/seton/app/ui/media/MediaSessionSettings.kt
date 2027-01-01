package com.seton.app.ui.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.seton.app.R
import com.seton.app.ui.settings.openFirst

/** Opens the list of apps with notification access, or Android's main settings page. */
internal fun Context.openNotificationAccess() = openFirst(
    R.string.media_settings_failed,
    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
    Intent(Settings.ACTION_SETTINGS),
)

/** Opens Seton's App info, where Android keeps "Allow restricted settings". */
internal fun Context.openAppInfo() = openFirst(
    R.string.media_app_info_failed,
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
    Intent(Settings.ACTION_SETTINGS),
)
