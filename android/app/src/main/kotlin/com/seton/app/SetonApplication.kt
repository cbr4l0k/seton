package com.seton.app

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.StrictMode
import androidx.lifecycle.ProcessLifecycleOwner
import com.seton.app.capture.assist.AssistantStatus
import com.seton.app.capture.assist.BatteryOptimizationStatus
import com.seton.app.capture.assist.SystemAssistantStatus
import com.seton.app.capture.assist.SystemBatteryOptimizationStatus
import com.seton.app.capture.media.MediaSessionStatus
import com.seton.app.capture.media.SystemMediaSessionStatus
import com.seton.app.core.NoteRepository
import com.seton.app.core.SetonCoreBridge
import com.seton.app.core.SetonCoreClient
import com.seton.app.core.SyncLifecycle
import com.seton.app.core.UniFfiCoreBridge
import com.seton.app.ui.assistant.AssistantOnboarding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

open class SetonApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            // Report disk or network use on the main thread in logcat.
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build()
            )
        }
        container = AppContainer(this, coreBridgeFactory())
        ProcessLifecycleOwner.get().lifecycle.addObserver(container.syncLifecycle)
    }

    protected open fun coreBridgeFactory(): SetonCoreBridge.Factory = UniFfiCoreBridge
}

/** The app's singletons. Creating it does no I/O. */
class AppContainer(
    context: Context,
    bridgeFactory: SetonCoreBridge.Factory = UniFfiCoreBridge,
    val assistantStatus: AssistantStatus = SystemAssistantStatus(context),
    val batteryOptimizationStatus: BatteryOptimizationStatus = SystemBatteryOptimizationStatus(context),
    val mediaSessionStatus: MediaSessionStatus = SystemMediaSessionStatus(context),
) {
    val core = SetonCoreClient(bridgeFactory) { context.filesDir }
    val notes = NoteRepository(core)
    val assistantOnboarding = AssistantOnboarding(context)
    val syncLifecycle = SyncLifecycle(core, CoroutineScope(SupervisorJob() + Dispatchers.Default))
}
