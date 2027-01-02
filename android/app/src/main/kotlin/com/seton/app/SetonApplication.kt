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
import com.seton.app.sync.AndroidKeyStoreSecretCipher
import com.seton.app.sync.EncryptedSyncConfigStore
import com.seton.app.sync.SecretCipher
import com.seton.app.sync.SyncConfigStore
import com.seton.app.sync.SyncManager
import com.seton.app.sync.SyncScheduler
import com.seton.app.sync.WorkManagerSyncScheduler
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
        container = AppContainer(
            context = this,
            bridgeFactory = coreBridgeFactory(),
            syncConfigStore = createSyncConfigStore(),
            syncScheduler = createSyncScheduler(),
        )
        ProcessLifecycleOwner.get().lifecycle.addObserver(container.syncLifecycle)
    }

    protected open fun coreBridgeFactory(): SetonCoreBridge.Factory = UniFfiCoreBridge

    protected open fun secretCipher(): SecretCipher = AndroidKeyStoreSecretCipher()

    protected open fun createSyncConfigStore(): SyncConfigStore =
        EncryptedSyncConfigStore(this, secretCipher())

    protected open fun createSyncScheduler(): SyncScheduler =
        WorkManagerSyncScheduler(this)
}

/** The app's singletons. Creating it does no I/O. */
class AppContainer(
    context: Context,
    bridgeFactory: SetonCoreBridge.Factory = UniFfiCoreBridge,
    val assistantStatus: AssistantStatus = SystemAssistantStatus(context),
    val batteryOptimizationStatus: BatteryOptimizationStatus = SystemBatteryOptimizationStatus(context),
    val mediaSessionStatus: MediaSessionStatus = SystemMediaSessionStatus(context),
    val syncConfigStore: SyncConfigStore = EncryptedSyncConfigStore(context),
    val syncScheduler: SyncScheduler = WorkManagerSyncScheduler(context),
) {
    val core = SetonCoreClient(bridgeFactory) { context.filesDir }
    val notes: NoteRepository = NoteRepository(core) { syncManager.onLocalMutation() }
    val syncManager: SyncManager = SyncManager(core, notes, syncConfigStore, syncScheduler)
    val assistantOnboarding = AssistantOnboarding(context)
    val syncLifecycle = SyncLifecycle(
        core = core,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        onForeground = { syncManager.onForeground() },
    )
}
