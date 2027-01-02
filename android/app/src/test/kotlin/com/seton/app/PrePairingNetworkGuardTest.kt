package com.seton.app

import android.Manifest
import android.app.AlarmManager
import android.app.job.JobScheduler
import android.content.pm.PackageManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.seton.app.core.ContextContent
import com.seton.app.core.DayNotes
import com.seton.app.core.NoteDetail
import com.seton.app.core.NoteSearchResult
import com.seton.app.core.RecentNote
import com.seton.app.core.SaveNoteInput
import com.seton.app.core.SetonCoreBridge
import com.seton.app.core.SetonCoreClient
import com.seton.app.core.StoredTag
import com.seton.app.core.SyncLifecycle
import com.seton.app.core.SyncState
import com.seton.app.core.TagVocabulary
import com.seton.app.core.UnreviewedNotes
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows

@RunWith(AndroidJUnit4::class)
class PrePairingNetworkGuardTest {

    @Test
    fun networkGuardBlocksOutboundConnectionAttempt() {
        val guard = RecordingBlockingProxySelector()
        withProxySelector(guard) {
            assertThrows(SecurityException::class.java) {
                URL("https://example.com/sync").openConnection().connect()
            }
        }
        assertEquals(listOf(URI.create("https://example.com/sync")), guard.attemptedUris)
    }

    @Test
    fun unpairedAppGeneratesZeroNetworkTrafficAndSchedulesNoBackgroundWork() {
        val guard = RecordingBlockingProxySelector()
        withProxySelector(guard) {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var app: SetonApplication
                scenario.onActivity { activity ->
                    app = activity.application as SetonApplication
                }

                // Network permissions are declared for optional encrypted sync, but
                // the app must remain 100% offline with zero scheduled work before pairing.
                assertEquals(
                    PackageManager.PERMISSION_GRANTED,
                    app.packageManager.checkPermission(Manifest.permission.INTERNET, app.packageName),
                )
                assertEquals(
                    PackageManager.PERMISSION_GRANTED,
                    app.packageManager.checkPermission(
                        Manifest.permission.ACCESS_NETWORK_STATE,
                        app.packageName,
                    ),
                )
                assertTrue("App must start unpaired", !app.container.syncManager.isPaired())

                // Exercise foreground/background process lifecycle and note CRUD while unpaired.
                val processOwner = ProcessLifecycleOwner.get()
                app.container.syncLifecycle.onStart(processOwner)

                runBlocking {
                    val saved = app.container.notes.saveNote(
                        SaveNoteInput(
                            body = "Offline note before pairing",
                            contexts = listOf(ContextContent.Tag("local")),
                        )
                    )
                    assertEquals("Offline note before pairing", app.container.notes.getNote(saved.id).body)
                    app.container.notes.saveNote(
                        SaveNoteInput(noteId = saved.id, body = "Edited offline note")
                    )
                    assertEquals(1, app.container.notes.listRecentNotes(10).size)
                    app.container.notes.deleteNote(saved.id)
                    assertTrue(app.container.notes.listRecentNotes(10).isEmpty())

                    // Explicitly exercise sync lifecycle hooks; both must stay dormant.
                    app.container.core.resumeSync()
                    app.container.core.pauseSync()
                }

                scenario.moveToState(Lifecycle.State.CREATED)
                app.container.syncLifecycle.onStop(processOwner)
                scenario.moveToState(Lifecycle.State.RESUMED)
                app.container.syncLifecycle.onStart(processOwner)
                app.container.syncLifecycle.onStop(processOwner)

                // Verify no background sync workers, alarms, or services were scheduled/started.
                val jobScheduler = app.getSystemService(JobScheduler::class.java)
                assertTrue(
                    "Expected no pending JobScheduler jobs while unpaired, found: ${jobScheduler.allPendingJobs}",
                    jobScheduler.allPendingJobs.isEmpty(),
                )

                val alarmManager = app.getSystemService(AlarmManager::class.java)
                assertTrue(
                    "Expected no scheduled AlarmManager alarms while unpaired",
                    Shadows.shadowOf(alarmManager).scheduledAlarms.isEmpty(),
                )

                assertNull(
                    "Expected no background Service started while unpaired",
                    Shadows.shadowOf(app).nextStartedService,
                )
            }
        }

        assertTrue(
            "Expected zero outbound network attempts while unpaired, got: ${guard.attemptedUris}",
            guard.attemptedUris.isEmpty(),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun syncLifecycleNeverStartsOrStopsSyncWhileUnpaired() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        var syncStateChecks = 0
        var startSyncCalls = 0
        var stopSyncCalls = 0

        val unpairedBridge = object : SetonCoreBridge {
            private val emptyNote = NoteDetail("id", "", Instant.EPOCH, Instant.EPOCH, emptyList())
            override suspend fun listRecentNotes(limit: Int) = emptyList<RecentNote>()
            override suspend fun listUnreviewedNotes(limit: Int) = UnreviewedNotes(emptyList(), 0)
            override suspend fun setNoteReviewed(noteId: String, reviewed: Boolean) = emptyNote
            override suspend fun getNote(noteId: String) = emptyNote
            override suspend fun saveNote(input: SaveNoteInput) = emptyNote
            override suspend fun deleteNote(noteId: String) = Unit
            override suspend fun searchNotes(query: String, tags: List<String>) = emptyList<NoteSearchResult>()
            override suspend fun countNotesByDay(from: LocalDate, to: LocalDate) = emptyMap<LocalDate, Int>()
            override suspend fun listNotesOnDay(date: LocalDate) = DayNotes(date, emptyList(), 0)
            override suspend fun tagVocabulary() = TagVocabulary()
            override suspend fun listTags() = emptyList<StoredTag>()
            override suspend fun renameTag(id: String, label: String) = Unit
            override suspend fun deleteTag(id: String) = Unit
            override suspend fun rankTags(
                query: String,
                selected: List<String>,
                vocabulary: TagVocabulary,
            ) = emptyList<String>()
            override suspend fun inlineTags(body: String) = emptyList<String>()
            override suspend fun syncState(): SyncState {
                syncStateChecks++
                return SyncState.Unpaired
            }
            override suspend fun startSync() {
                startSyncCalls++
                throw AssertionError("startSync must never be called while unpaired")
            }
            override suspend fun stopSync() {
                stopSyncCalls++
                throw AssertionError("stopSync must never be called while unpaired")
            }
            override suspend fun shutdown() = Unit
        }

        val client = SetonCoreClient(
            factory = { unpairedBridge },
            dispatcher = dispatcher,
            filesDir = { File("unused") },
        )
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val syncLifecycle = SyncLifecycle(client, scope)
            val owner = ProcessLifecycleOwner.get()

            syncLifecycle.onStart(owner)
            syncLifecycle.onStop(owner)
            syncLifecycle.onStart(owner)
            syncLifecycle.onStop(owner)

            assertEquals(
                "Expected SyncLifecycle to query syncState on each transition",
                4,
                syncStateChecks,
            )
            assertEquals(0, startSyncCalls)
            assertEquals(0, stopSyncCalls)
        } finally {
            scope.cancel()
        }
    }

    private fun withProxySelector(selector: ProxySelector, block: () -> Unit) {
        val previous = ProxySelector.getDefault()
        ProxySelector.setDefault(selector)
        try {
            block()
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    private class RecordingBlockingProxySelector : ProxySelector() {
        val attemptedUris = CopyOnWriteArrayList<URI>()

        override fun select(uri: URI): List<Proxy> {
            attemptedUris += uri
            throw SecurityException("Network access forbidden while unpaired: $uri")
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }
}
