package com.seton.app.capture.assist

import android.content.Context
import android.os.PowerManager

/** Whether the user lifted Android's battery limits for Seton. */
fun interface BatteryOptimizationStatus {
    fun isUnrestricted(): Boolean
}

/** Needs no permission, unlike asking Android to lift the limits. */
class SystemBatteryOptimizationStatus(private val context: Context) : BatteryOptimizationStatus {
    override fun isUnrestricted(): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
}
