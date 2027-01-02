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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What sync is doing, whoever started it. [failure] is why the last attempt failed, if it did. */
data class SyncActivity(val syncing: Boolean = false, val failure: SetonCoreException? = null)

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

    /** Held while syncing, so that the mailbox never changes under a running sync. */
    private val tickLock = Mutex()
    private val _activity = MutableStateFlow(SyncActivity())
    val activity: StateFlow<SyncActivity> = _activity.asStateFlow()

    @Volatile
    private var coreConfigured = false

    fun isPaired(): Boolean = configStore.isPaired()

    suspend fun parsePairingPayload(raw: String): ParsedPairingPayload =
        core.parsePairingPayload(raw)

    /**
     * Validates and configures sync in `seton-core`, stores credentials encrypted via
     * [SyncConfigStore], and schedules periodic + immediate WorkManager sync.
     *
     * Also changes the server of a paired phone. The core keeps its place in one mailbox, so
     * a different one starts over: notes stay, and are merged again on the next sync. If
     * [config] is refused, the phone stays paired as it was.
     */
    suspend fun pair(config: SyncConfig): SyncStatusInfo = withContext(Dispatchers.IO) {
        if (configStore.isPaired()) scheduler.cancelAllSyncWork()
        val status = try {
            tickLock.withLock {
                configLock.withLock {
                    var result = core.configureSync(config)
                    val moved = configStore.isPaired() && configStore.load()?.sameMailboxAs(config) != true
                    if (moved || result.mailboxId != config.mailboxId) {
                        coreConfigured = false
                        core.unpairSync()
                        result = core.configureSync(config)
                        configStore.setLastSyncedAt(null)
                    }
                    configStore.save(config)
                    coreConfigured = true
                    _activity.value = SyncActivity()
                    result
                }
            }
        } finally {
            // Also when refused: the old pairing still has to sync.
            if (configStore.isPaired()) {
                scheduler.schedulePeriodicSync()
                scheduler.enqueueOnSaveSync()
            }
        }
        status
    }

    /**
     * Cancels all scheduled WorkManager sync jobs, resets core sync state/outbox,
     * and wipes encrypted secrets + Keystore key.
     */
    suspend fun unpair() = withContext(Dispatchers.IO) {
        scheduler.cancelAllSyncWork()
        tickLock.withLock {
            configLock.withLock {
                coreConfigured = false
                configStore.clear()
                core.unpairSync()
                _activity.value = SyncActivity()
            }
        }
    }

    suspend fun status(): SyncStatusInfo = withContext(Dispatchers.IO) {
        ensureConfiguredIfPaired()
        val status = core.getSyncStatus()
        if (status.paired) status.copy(lastSyncedAt = status.lastSyncedAt ?: configStore.lastSyncedAt()) else status
    }

    /** The stored configuration, or null if there is none or its secrets can't be read any more. */
    suspend fun savedConfig(): SyncConfig? = withContext(Dispatchers.IO) { configStore.load() }

    /**
     * Runs one explicit sync tick immediately and refreshes [NoteRepository] if remote
     * changes were pulled.
     */
    suspend fun syncNow(): SyncTickResult = withContext(Dispatchers.IO) {
        if (!ensureConfiguredIfPaired()) {
            throw SetonCoreException.Invalid("Sync is not configured")
        }
        tick()
    }

    private suspend fun tick(): SyncTickResult = tickLock.withLock {
        _activity.update { it.copy(syncing = true) }
        var failure: SetonCoreException? = null
        try {
            val result = core.syncNow()
            configStore.setLastSyncedAt(result.lastSyncedAt)
            if (result.pulled > 0L) {
                notes.notifyRemoteChanges()
            }
            result
        } catch (e: SetonCoreException) {
            failure = e
            throw e
        } finally {
            _activity.value = SyncActivity(failure = failure)
        }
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
            tick()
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

    private fun SyncConfig.sameMailboxAs(other: SyncConfig) =
        backend == other.backend && serverUrl == other.serverUrl &&
            mailboxId == other.mailboxId && secretB64u == other.secretB64u && keyEpoch == other.keyEpoch

    companion object {
        private const val TAG = "SyncManager"
    }
}
