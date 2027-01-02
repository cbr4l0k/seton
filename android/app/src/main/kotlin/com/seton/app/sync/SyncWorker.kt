package com.seton.app.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.seton.app.SetonApplication

/**
 * WorkManager worker that runs one encrypted sync tick via [SyncManager].
 * Skips cleanly when unpaired and returns `Result.retry()` on transient errors.
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? SetonApplication ?: return Result.success()
        return app.container.syncManager.runSyncWorkerTick()
    }
}
