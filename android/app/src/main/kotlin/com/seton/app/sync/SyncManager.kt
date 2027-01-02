package com.seton.app.sync

import android.util.Log
import androidx.work.ListenableWorker
import com.seton.app.core.NoteRepository
import com.seton.app.core.ParsedPairingPayload
import com.seton.app.core.SetonCoreClient
import com.seton.app.core.SetonCoreException
import com.seton.app.core.SyncConfig
import com.seton.app.core.SyncStatusInfo
import com.seton.app.core.SyncTickResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates encrypted sync configuration, WorkManager scheduling, and core sync ticks.
 *
 * Strictly inert before pairing: performs zero network requests and schedules zero
 * WorkManager jobs until [pair] is explicitly called.
 */
class SyncManager(
    private val core: SetonCoreClient,
    private val notes: NoteRepository,
    private val configStore: SyncConfigStore,
    private val scheduler: SyncScheduler,
) {
    private val configLock = Mutex()
    @Volatile
    private var coreConfigured = false

    fun isPaired(): Boolean = configStore.isPaired()

    suspend fun parsePairingPayload(raw: String): ParsedPairingPayload =
        core.parsePairingPayload(raw)

    /**
     * Validates and configures sync in `seton-core`, stores credentials encrypted via
     * [SyncConfigStore], and schedules periodic + immediate WorkManager sync.
     */
    suspend fun pair(config: SyncConfig): SyncStatusInfo {
        val status = configLock.withLock {
            val result = core.configureSync(config)
            configStore.save(config)
            coreConfigured = true
            result
        }
        scheduler.schedulePeriodicSync()
        scheduler.enqueueOnSaveSync()
        return status
    }

    /**
     * Cancels all scheduled WorkManager sync jobs, resets core sync state/outbox,
     * and wipes encrypted secrets + Keystore key.
     */
    suspend fun unpair() {
        scheduler.cancelAllSyncWork()
        configLock.withLock {
            coreConfigured = false
            configStore.clear()
            core.unpairSync()
        }
    }

    suspend fun status(): SyncStatusInfo {
        ensureConfiguredIfPaired()
        return core.getSyncStatus()
    }

    /**
     * Runs one explicit sync tick immediately and refreshes [NoteRepository] if remote
     * changes were pulled.
     */
    suspend fun syncNow(): SyncTickResult {
        if (!ensureConfiguredIfPaired()) {
            throw SetonCoreException.Invalid("Sync is not configured")
        }
        val result = core.syncNow()
        if (result.pulled > 0L) {
            notes.notifyRemoteChanges()
        }
        return result
    }

    /**
     * Called after a persisted local note/tag mutation. Does nothing while unpaired.
     */
    fun onLocalMutation() {
        if (!configStore.isPaired()) return
        scheduler.enqueueOnSaveSync()
    }

    /**
     * Called when the app enters the foreground. Does nothing while unpaired.
     */
    suspend fun onForeground() {
        if (!ensureConfiguredIfPaired()) return
        scheduler.schedulePeriodicSync()
        scheduler.enqueueOnSaveSync()
    }

    /**
     * Executes a background WorkManager tick.
     *
     * - Skips cleanly with [ListenableWorker.Result.success] if unpaired.
     * - Refreshes [NoteRepository] when remote changes are pulled.
     * - Returns [ListenableWorker.Result.retry] on transient errors so WorkManager
     *   applies exponential backoff.
     * - Returns [ListenableWorker.Result.failure] on auth or permanent configuration errors.
     */
    suspend fun runSyncWorkerTick(): ListenableWorker.Result {
        if (!configStore.isPaired()) {
            return ListenableWorker.Result.success()
        }
        if (!ensureConfiguredIfPaired()) {
            return ListenableWorker.Result.success()
        }
        return try {
            val result = core.syncNow()
            if (result.pulled > 0L) {
                notes.notifyRemoteChanges()
            }
            ListenableWorker.Result.success()
        } catch (e: SetonCoreException.SyncTransient) {
            Log.w(TAG, "Transient sync failure; scheduling retry")
            ListenableWorker.Result.retry()
        } catch (e: SetonCoreException.SyncUnauthorized) {
            Log.w(TAG, "Sync authentication failed")
            ListenableWorker.Result.failure()
        } catch (e: SetonCoreException.SyncPermanent) {
            Log.w(TAG, "Permanent sync failure")
            ListenableWorker.Result.failure()
        } catch (e: SetonCoreException.Invalid) {
            Log.w(TAG, "Invalid sync configuration")
            ListenableWorker.Result.failure()
        } catch (e: SetonCoreException.Internal) {
            Log.w(TAG, "Internal sync error; scheduling retry")
            ListenableWorker.Result.retry()
        }
    }

    private suspend fun ensureConfiguredIfPaired(): Boolean {
        if (!configStore.isPaired()) return false
        if (coreConfigured) return true
        return configLock.withLock {
            if (!configStore.isPaired()) return@withLock false
            if (coreConfigured) return@withLock true
            val config = configStore.load() ?: return@withLock false
            core.configureSync(config)
            coreConfigured = true
            true
        }
    }

    companion object {
        private const val TAG = "SyncManager"
    }
}
