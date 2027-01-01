package com.seton.app.capture.media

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
class SystemMediaSessionStatusTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val status = SystemMediaSessionStatus(context)

    @Test
    fun onlySetonsOwnServiceCounts() {
        val seton = ComponentName(context, SetonMediaTokenService::class.java).flattenToString()
        val other = "org.example.watch/org.example.watch.Listener"
        assertFalse(status.isEnabled())

        setListeners(other)
        assertFalse(status.isEnabled())

        setListeners("$other:$seton")
        assertTrue(status.isEnabled())

        setListeners("")
        assertFalse(status.isEnabled())
    }

    private fun setListeners(services: String) {
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", services)
    }
}
