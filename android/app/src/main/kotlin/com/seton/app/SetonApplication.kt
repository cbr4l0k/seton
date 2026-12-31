package com.seton.app

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.StrictMode
import androidx.lifecycle.ProcessLifecycleOwner
import com.seton.app.core.LocalCoreBridge
import com.seton.app.core.NoteRepository
import com.seton.app.core.SetonCoreClient
import com.seton.app.core.SyncLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class SetonApplication : Application() {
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
        container = AppContainer(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(container.syncLifecycle)
    }
}

/** The app's singletons. Creating it does no I/O. */
class AppContainer(context: Context) {
    // #62: replace LocalCoreBridge with the UniFFI factory.
    val core = SetonCoreClient(LocalCoreBridge) { context.filesDir }
    val notes = NoteRepository(core)
    val syncLifecycle = SyncLifecycle(core, CoroutineScope(SupervisorJob() + Dispatchers.Default))
}
