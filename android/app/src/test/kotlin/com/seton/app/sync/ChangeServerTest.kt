package com.seton.app.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.core.NoteRepository
import com.seton.app.core.SaveNoteInput
import com.seton.app.core.SetonCoreClient
import com.seton.app.core.SetonCoreException
import com.seton.app.core.SyncBackend
import com.seton.app.core.SyncConfig
import com.seton.app.core.WebDavAuth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** Pairing, moving and unlinking against the real seton-core. */
@RunWith(AndroidJUnit4::class)
class ChangeServerTest {
    @get:Rule val files = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val scheduler = CountingScheduler()
    private val store = EncryptedSyncConfigStore(context, InMemoryAesGcmSecretCipher())
    private lateinit var bridge: OfflineSyncBridge
    private lateinit var client: SetonCoreClient
    private lateinit var notes: NoteRepository
    private lateinit var manager: SyncManager

    private val first = SyncConfig(SyncBackend.Relay, "https://relay.example.com", MAILBOX, SYNC_KEY)
    private val second = SyncConfig(
        SyncBackend.WebDav,
        "https://cloud.home.example/dav",
        MAILBOX.reversed(),
        SYNC_KEY,
        webDavAuth = WebDavAuth.Basic("ana", "app-password"),
        customRootCaPem = CA_PEM,
        spkiPinB64u = PIN,
    )

    @Before
    fun setUp() {
        store.clear()
        client = SetonCoreClient({ dir -> OfflineSyncBridge.open(dir).also { bridge = it } }) { files.root }
        notes = NoteRepository(client) { manager.onLocalMutation() }
        manager = SyncManager(client, notes, store, scheduler)
    }

    @After
    fun tearDown() = runBlocking {
        client.shutdown()
        store.clear()
    }

    @Test
    fun aNewServerStartsOverAndKeepsTheNotes() = runBlocking {
        manager.pair(first)
        val note = notes.saveNote(SaveNoteInput(body = "Kept"))
        assertEquals(1, manager.status().pendingOutboxCount)
        manager.syncNow()
        assertNotNull(manager.status().lastSyncedAt)

        val status = manager.pair(second)
        assertEquals(second, store.load())
        assertEquals("https://cloud.home.example/dav", status.serverUrl)
        assertEquals(second.mailboxId, status.mailboxId)
        assertTrue(status.enabled)
        // What waited for the old mailbox goes to the new one in its first snapshot.
        assertEquals(0, status.pendingOutboxCount)
        assertNull(manager.status().lastSyncedAt)
        assertEquals("Kept", notes.getNote(note.id).body)
        assertEquals(1, scheduler.cancelled)
        assertEquals(2, scheduler.periodic)
    }

    @Test
    fun aNewPasswordKeepsThePlaceInTheMailbox() = runBlocking {
        manager.pair(second)
        notes.saveNote(SaveNoteInput(body = "Waiting"))
        manager.syncNow()
        val synced = manager.status().lastSyncedAt
        manager.pair(second.copy(webDavAuth = WebDavAuth.Basic("ana", "new")))
        assertEquals(1, manager.status().pendingOutboxCount)
        assertEquals(synced, manager.status().lastSyncedAt)
    }

    @Test
    fun refusedDetailsLeaveThePairingAsItWas() = runBlocking {
        manager.pair(first)
        notes.saveNote(SaveNoteInput(body = "Waiting"))
        listOf(
            second.copy(serverUrl = "http://cloud.home.example"),
            second.copy(customRootCaPem = "nothing"),
            second.copy(spkiPinB64u = "short"),
        ).forEach { refused ->
            assertThrows(SetonCoreException.Invalid::class.java) { runBlocking { manager.pair(refused) } }
        }
        assertEquals(first, store.load())
        val status = manager.status()
        assertEquals(first.serverUrl, status.serverUrl)
        assertEquals(1, status.pendingOutboxCount)
        // Background sync was paused for each try, and is back.
        assertEquals(scheduler.cancelled + 1, scheduler.periodic)
    }

    @Test
    fun remembersTheLastSyncAfterARestart() = runBlocking {
        manager.pair(first)
        val at = manager.syncNow().lastSyncedAt
        client.shutdown()
        assertEquals(at, SyncManager(client, notes, store, scheduler).status().lastSyncedAt)
    }

    @Test
    fun unlinkingWaitsForARunningSyncThenForgetsEverything() = runBlocking {
        manager.pair(first)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        bridge.onSync = {
            started.complete(Unit)
            finish.await()
        }
        val sync = async { manager.syncNow() }
        started.await()
        assertTrue(manager.activity.value.syncing)
        val unlink = async { manager.unpair() }
        yield()
        assertFalse(unlink.isCompleted)
        finish.complete(Unit)
        sync.await()
        unlink.await()

        assertFalse(manager.isPaired())
        assertNull(store.load())
        assertNull(store.lastSyncedAt())
        assertEquals(SyncActivity(), manager.activity.value)
        assertFalse(manager.status().paired)
        assertThrows(SetonCoreException.Invalid::class.java) { runBlocking { manager.syncNow() } }
        assertEquals(1, bridge.syncs)
    }

    @Test
    fun saysWhyASyncFailedUntilOneWorks() = runBlocking {
        manager.pair(first)
        bridge.failure = SetonCoreException.SyncUnauthorized("HTTP 401")
        manager.runSyncWorkerTick()
        val failure = manager.activity.value.failure
        assertTrue("$failure", failure is SetonCoreException.SyncUnauthorized)
        assertEquals("HTTP 401", failure!!.message)
        bridge.failure = null
        manager.syncNow()
        assertEquals(SyncActivity(), manager.activity.value)
    }

    private class CountingScheduler : SyncScheduler {
        var periodic = 0
        var cancelled = 0

        override fun schedulePeriodicSync() {
            periodic++
        }

        override fun enqueueOnSaveSync() = Unit

        override fun cancelAllSyncWork() {
            cancelled++
        }
    }
}
