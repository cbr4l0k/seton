package com.seton.app.ui.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.annotation.StringRes

/** Opens the first of [screens] this phone has, best first, or shows [failed] if it has none. */
internal fun Context.openFirst(@StringRes failed: Int, vararg screens: Intent) {
    // Trying is the only sure test: Android can hide from Seton that a screen exists.
    val opened = screens.any { screen ->
        try {
            startActivity(screen)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
    if (!opened) Toast.makeText(this, failed, Toast.LENGTH_LONG).show()
}
