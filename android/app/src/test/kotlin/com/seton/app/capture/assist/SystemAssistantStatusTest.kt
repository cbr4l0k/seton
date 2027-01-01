package com.seton.app.capture.assist

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SystemAssistantStatusTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val status = SystemAssistantStatus(context)

    @Test
    fun onlySetonsOwnServiceCounts() {
        assertFalse(status.isActive())

        setAssistant(ComponentName(context, SetonVoiceInteractionService::class.java).flattenToShortString())
        assertTrue(status.isActive())

        setAssistant("org.example.assistant/.AssistantService")
        assertFalse(status.isActive())

        // What Android stores when the user chooses no assistant.
        setAssistant("")
        assertFalse(status.isActive())
    }

    private fun setAssistant(service: String) {
        Settings.Secure.putString(context.contentResolver, "voice_interaction_service", service)
    }
}
