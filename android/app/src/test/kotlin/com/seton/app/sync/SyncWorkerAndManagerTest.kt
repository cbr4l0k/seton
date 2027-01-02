package com.seton.app.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.seton.app.SetonApplication
import com.seton.app.core.DayNotes
import com.seton.app.core.NoteDetail
import com.seton.app.core.NoteRepository
import com.seton.app.core.NoteSearchResult
import com.seton.app.core.RecentNote
import com.seton.app.core.SaveNoteInput
import com.seton.app.core.SetonCoreBridge
import com.seton.app.core.SetonCoreClient
import com.seton.app.core.SetonCoreException
import com.seton.app.core.StoredTag
import com.seton.app.core.SyncBackend
import com.seton.app.core.SyncConfig
import com.seton.app.core.SyncState
import com.seton.app.core.SyncStatusInfo
import com.seton.app.core.SyncTickResult
import com.seton.app.core.TagVocabulary
import com.seton.app.core.UnreviewedNotes
import java.io.File
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncWorkerAndManagerTest {
    private lateinit var context: Context

    private val sampleConfig = SyncConfig(
        backend = SyncBackend.Relay,
        serverUrl = "https://relay.example.com",
        mailboxId = "0123456789abcdef0123456789abcdef",
        secretB64u = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
        keyEpoch = 1,
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences(EncryptedSyncConfigStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun syncWorkerSkipsCleanlyWhenUnpaired() = runBlocking {
        val app = context.applicationContext as SetonApplication
        assertFalse(app.container.syncManager.isPaired())

        val worker = TestListenableWorkerBuilder<SyncWorker>(context).build()
        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.success(), result)

        val workInfos = WorkManager.getInstance(context)
            .getWorkInfosByTag(WorkManagerSyncScheduler.SYNC_WORK_TAG)
            .get()
        assertTrue("Expected zero WorkManager jobs before pairing", workInfos.isEmpty())
    }

    @Test
    fun pairingSchedulesWorkManagerWithConnectedConstraintAndUnpairCancelsAll() = runBlocking {
        val bridge = FakeSyncBridge()
        val harness = createHarness(bridge)

        // Saving a note while unpaired must NOT schedule any WorkManager jobs.
        harness.notes.saveNote(SaveNoteInput(body = "Offline note"))
        assertTrue(scheduledWorkInfos().isEmpty())

        // Pair -> schedules periodic + immediate one-time work with CONNECTED network constraint.
        val status = harness.manager.pair(sampleConfig)
        assertTrue(status.paired)
        assertEquals(1, bridge.configureCalls)

        val periodic = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(WorkManagerSyncScheduler.PERIODIC_WORK_NAME)
            .get()
        assertEquals(1, periodic.size)
        assertEquals(WorkInfo.State.ENQUEUED, periodic.single().state)
        assertEquals(NetworkType.CONNECTED, periodic.single().constraints.requiredNetworkType)

        val onSave = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(WorkManagerSyncScheduler.ON_SAVE_WORK_NAME)
            .get()
        assertEquals(1, onSave.size)
        assertEquals(WorkInfo.State.ENQUEUED, onSave.single().state)
        assertEquals(NetworkType.CONNECTED, onSave.single().constraints.requiredNetworkType)

        // Unpair -> cancels all scheduled WorkManager jobs and wipes secrets.
        harness.manager.unpair()
        assertFalse(harness.manager.isPaired())
        assertEquals(1, bridge.unpairCalls)
        assertFalse(harness.cipher.hasKey)

        val afterUnpair = scheduledWorkInfos()
        assertTrue(
            "Expected all sync jobs cancelled after unpair, got: $afterUnpair",
            afterUnpair.all { it.state == WorkInfo.State.CANCELLED },
        )
    }

    @Test
    fun workerRunsSyncRefreshesNotesOnPullAndRetriesOnTransientError() = runBlocking {
        val bridge = FakeSyncBridge()
        val harness = createHarness(bridge)
        harness.manager.pair(sampleConfig)

        val initialRevision = harness.notes.changes.first()

        // 1. Successful sync with pulled remote changes refreshes NoteRepository.
        bridge.nextTick = SyncTickResult(pushed = 1, pulled = 2, conflicts = 0, trimmed = 0, lastSyncedAt = "2026-01-02T00:00:00Z")
        assertEquals(ListenableWorker.Result.success(), harness.manager.runSyncWorkerTick())
        assertEquals(1, bridge.syncNowCalls)
        assertTrue(
            "Expected NoteRepository.changes revision to advance when pulled > 0",
            harness.notes.changes.first() != initialRevision,
        )

        // 2. Transient error -> Result.retry() (WorkManager applies exponential backoff).
        bridge.nextError = SetonCoreException.SyncTransient("network timeout")
        assertEquals(ListenableWorker.Result.retry(), harness.manager.runSyncWorkerTick())
        assertEquals(2, bridge.syncNowCalls)

        // 3. Unauthorized error -> Result.failure() (no infinite retry loop).
        bridge.nextError = SetonCoreException.SyncUnauthorized("revoked key")
        assertEquals(ListenableWorker.Result.failure(), harness.manager.runSyncWorkerTick())
        assertEquals(3, bridge.syncNowCalls)

        // 4. Permanent error -> Result.failure().
        bridge.nextError = SetonCoreException.SyncPermanent("corrupt mailbox")
        assertEquals(ListenableWorker.Result.failure(), harness.manager.runSyncWorkerTick())
        assertEquals(4, bridge.syncNowCalls)
    }

    @Test
    fun onlySavedNotesTriggerSyncWhileUnsavedDraftsDoNot() = runBlocking {
        val bridge = FakeSyncBridge()
        val recordingScheduler = RecordingSyncScheduler()
        val store = EncryptedSyncConfigStore(context, InMemoryAesGcmSecretCipher())
        val client = SetonCoreClient({ bridge }) { File("unused") }
        lateinit var manager: SyncManager
        val notes = NoteRepository(client) { manager.onLocalMutation() }
        manager = SyncManager(client, notes, store, recordingScheduler)

        // While unpaired: saving a note does not enqueue sync.
        notes.saveNote(SaveNoteInput(body = "Unpaired save"))
        assertEquals(0, recordingScheduler.onSaveCount)

        // Pair device (enqueues 1 initial sync).
        manager.pair(sampleConfig)
        assertEquals(1, recordingScheduler.periodicCount)
        assertEquals(1, recordingScheduler.onSaveCount)

        // Reading vocabulary / inline tags (like an in-progress Quick-Capture draft or discarded
        // screenshot that never calls saveNote) must NOT enqueue sync.
        notes.tagVocabulary()
        notes.inlineTags("draft #idea without saving")
        notes.listRecentNotes(10)
        assertEquals(1, recordingScheduler.onSaveCount)

        // Explicitly saving a note while paired DOES enqueue sync work.
        notes.saveNote(SaveNoteInput(body = "Saved capture note"))
        assertEquals(2, recordingScheduler.onSaveCount)
    }

    private fun scheduledWorkInfos(): List<WorkInfo> =
        WorkManager.getInstance(context)
            .getWorkInfosByTag(WorkManagerSyncScheduler.SYNC_WORK_TAG)
            .get()

    private class Harness(
        val notes: NoteRepository,
        val manager: SyncManager,
        val cipher: InMemoryAesGcmSecretCipher,
    )

    private fun createHarness(bridge: FakeSyncBridge): Harness {
        val cipher = InMemoryAesGcmSecretCipher()
        val store = EncryptedSyncConfigStore(context, cipher)
        val scheduler = WorkManagerSyncScheduler(context)
        val client = SetonCoreClient({ bridge }) { File("unused") }
        lateinit var manager: SyncManager
        val notes = NoteRepository(client) { manager.onLocalMutation() }
        manager = SyncManager(client, notes, store, scheduler)
        return Harness(notes, manager, cipher)
    }

    private class RecordingSyncScheduler : SyncScheduler {
        var periodicCount = 0
        var onSaveCount = 0
        var cancelCount = 0

        override fun schedulePeriodicSync() {
            periodicCount++
        }

        override fun enqueueOnSaveSync() {
            onSaveCount++
        }

        override fun cancelAllSyncWork() {
            cancelCount++
        }
    }

    private class FakeSyncBridge : SetonCoreBridge {
        var configureCalls = 0
        var syncNowCalls = 0
        var unpairCalls = 0
        var nextTick = SyncTickResult(0, 0, 0, 0, "2026-01-02T00:00:00Z")
        var nextError: SetonCoreException? = null
        private var configured: SyncConfig? = null
        private val note = NoteDetail("n1", "body", Instant.EPOCH, Instant.EPOCH, emptyList())

        override suspend fun listRecentNotes(limit: Int) = emptyList<RecentNote>()
        override suspend fun listUnreviewedNotes(limit: Int) = UnreviewedNotes(emptyList(), 0)
        override suspend fun setNoteReviewed(noteId: String, reviewed: Boolean) = note
        override suspend fun getNote(noteId: String) = note
        override suspend fun saveNote(input: SaveNoteInput) = note.copy(body = input.body)
        override suspend fun deleteNote(noteId: String) = Unit
        override suspend fun searchNotes(query: String, tags: List<String>) = emptyList<NoteSearchResult>()
        override suspend fun countNotesByDay(from: LocalDate, to: LocalDate) = emptyMap<LocalDate, Int>()
        override suspend fun listNotesOnDay(date: LocalDate) = DayNotes(date, emptyList(), 0)
        override suspend fun tagVocabulary() = TagVocabulary()
        override suspend fun listTags() = emptyList<StoredTag>()
        override suspend fun renameTag(id: String, label: String) = Unit
        override suspend fun deleteTag(id: String) = Unit
        override suspend fun rankTags(query: String, selected: List<String>, vocabulary: TagVocabulary) = emptyList<String>()
        override suspend fun inlineTags(body: String) = emptyList<String>()
        override suspend fun syncState() = if (configured != null) SyncState.Running else SyncState.Unpaired
        override suspend fun startSync() = Unit
        override suspend fun stopSync() = Unit
        override suspend fun configureSync(config: SyncConfig): SyncStatusInfo {
            configureCalls++
            configured = config
            return getSyncStatus()
        }
        override suspend fun syncNow(): SyncTickResult {
            syncNowCalls++
            nextError?.let {
                nextError = null
                throw it
            }
            return nextTick
        }
        override suspend fun getSyncStatus(): SyncStatusInfo = SyncStatusInfo(
            state = if (configured != null) SyncState.Running else SyncState.Unpaired,
            paired = configured != null,
            enabled = configured != null,
            deviceId = "device-test",
            mailboxId = configured?.mailboxId,
            backend = configured?.backend,
            serverUrl = configured?.serverUrl,
            pendingOutboxCount = 0,
            unresolvedConflictCount = 0,
            lastSyncedAt = null,
            lastError = null,
        )
        override suspend fun unpairSync() {
            unpairCalls++
            configured = null
        }
        override suspend fun shutdown() = Unit
    }
}
