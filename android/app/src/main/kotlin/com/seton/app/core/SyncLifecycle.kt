package com.seton.app.core

import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch

/** Runs sync only while the app is in the foreground, and only once paired. */
class SyncLifecycle(
    private val core: SetonCoreClient,
    scope: CoroutineScope,
    private val onForeground: suspend () -> Unit = {},
) : DefaultLifecycleObserver {
    private val foreground = MutableStateFlow<Boolean?>(null)

    init {
        // One collector, so a quick stop and start can't be applied out of order.
        scope.launch {
            foreground.filterNotNull().collect { visible ->
                try {
                    if (visible) {
                        core.resumeSync()
                        onForeground()
                    } else {
                        core.pauseSync()
                    }
                } catch (e: SetonCoreException) {
                    Log.w("SyncLifecycle", "could not change sync state", e)
                }
            }
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        foreground.value = true
    }

    override fun onStop(owner: LifecycleOwner) {
        foreground.value = false
    }
}
