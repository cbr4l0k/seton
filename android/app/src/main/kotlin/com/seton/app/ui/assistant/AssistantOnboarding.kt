package com.seton.app.ui.assistant

import android.content.Context
import androidx.core.content.edit

/** Remembers on this phone that the setup card was put away. The first read is from disk. */
class AssistantOnboarding(private val context: Context) {
    private val preferences get() = context.getSharedPreferences("onboarding", Context.MODE_PRIVATE)

    var dismissed: Boolean
        get() = preferences.getBoolean(DISMISSED, false)
        set(value) = preferences.edit { putBoolean(DISMISSED, value) }

    private companion object {
        const val DISMISSED = "assistant_dismissed"
    }
}
