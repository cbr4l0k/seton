package com.seton.app.capture.assist

import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

@RunWith(AndroidJUnit4::class)
class SystemBatteryOptimizationStatusTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val power = shadowOf(context.getSystemService(PowerManager::class.java))
    private val status = SystemBatteryOptimizationStatus(context)

    @Test
    fun onlySetonsOwnExemptionCounts() {
        assertFalse(status.isUnrestricted())

        power.setIgnoringBatteryOptimizations("org.example.other", true)
        assertFalse(status.isUnrestricted())

        power.setIgnoringBatteryOptimizations(context.packageName, true)
        assertTrue(status.isUnrestricted())

        power.setIgnoringBatteryOptimizations(context.packageName, false)
        assertFalse(status.isUnrestricted())
    }
}
