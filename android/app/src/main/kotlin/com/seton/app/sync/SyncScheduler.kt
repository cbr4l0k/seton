package com.seton.app.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import java.util.concurrent.TimeUnit

/**
 * Schedules and cancels background sync jobs. Never invoked while the device is unpaired.
 */
interface SyncScheduler {
    fun schedulePeriodicSync()
    fun enqueueOnSaveSync()
    fun cancelAllSyncWork()
}

class WorkManagerSyncScheduler(
    private val context: Context,
) : SyncScheduler {
    private val appContext = context.applicationContext

    private fun workManager(): WorkManager = WorkManager.getInstance(appContext)

    private fun connectedConstraints(): Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    override fun schedulePeriodicSync() {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(
            PERIODIC_INTERVAL_MINUTES,
            TimeUnit.MINUTES,
        )
            .setConstraints(connectedConstraints())
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS,
            )
            .addTag(SYNC_WORK_TAG)
            .build()

        workManager().enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    override fun enqueueOnSaveSync() {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(connectedConstraints())
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                WorkRequest.MIN_BACKOFF_MILLIS,
                TimeUnit.MILLISECONDS,
            )
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(SYNC_WORK_TAG)
            .build()

        workManager().enqueueUniqueWork(
            ON_SAVE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    override fun cancelAllSyncWork() {
        val wm = workManager()
        wm.cancelUniqueWork(PERIODIC_WORK_NAME)
        wm.cancelUniqueWork(ON_SAVE_WORK_NAME)
    }

    companion object {
        const val PERIODIC_WORK_NAME = "seton_sync_periodic"
        const val ON_SAVE_WORK_NAME = "seton_sync_on_save"
        const val SYNC_WORK_TAG = "seton_sync"
        private const val PERIODIC_INTERVAL_MINUTES = 15L
    }
}
