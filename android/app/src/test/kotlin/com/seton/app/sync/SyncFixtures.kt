package com.seton.app.sync

import com.seton.app.TestSetonApplication
import com.seton.app.core.SetonCoreBridge
import com.seton.app.core.SetonCoreException
import com.seton.app.core.SyncStatusInfo
import com.seton.app.core.SyncTickResult
import com.seton.app.core.UniFfiCoreBridge
import java.io.File
import java.time.Instant

internal const val MAILBOX = "9f8c4e21a7b35d60c1e2f3049586a7b8"
internal const val SYNC_KEY = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"
internal const val PIN = "qCTSvpaFgEPpdoeNoWraInOK_-XlwvKw2dXJcmaNRCc"
internal const val RELAY_CODE =
    "seton-sync://v1?b=relay&u=https%3A%2F%2Frelay.example.com%2F&m=$MAILBOX&s=$SYNC_KEY&e=1"
internal const val WEBDAV_CODE =
    "seton-sync://v1?b=webdav&u=https%3A%2F%2Fcloud.home.example%2Fremote.php%2Fdav%2Ffiles%2Fana%2F" +
        "&m=$MAILBOX&s=$SYNC_KEY&e=2&fp=$PIN"

/** Self-signed for these tests, as "Home Lab Root CA", until 2126. [PIN] is its key. */
internal val CA_PEM = """
    -----BEGIN CERTIFICATE-----
    MIIBijCCATCgAwIBAgIUG5RHCh7j5uB63eYlh/aj3RV38SAwCgYIKoZIzj0EAwIw
    KjENMAsGA1UECgwESG9tZTEZMBcGA1UEAwwQSG9tZSBMYWIgUm9vdCBDQTAgFw0y
    NzAxMDIxMDE1MzFaGA8yMTI2MTIwOTEwMTUzMVowKjENMAsGA1UECgwESG9tZTEZ
    MBcGA1UEAwwQSG9tZSBMYWIgUm9vdCBDQTBZMBMGByqGSM49AgEGCCqGSM49AwEH
    A0IABLD5OrasBc9U+gSOh2yu8qA+mDBX/8ubVePzEO6NYilgRdIXNfiUV9P9cW2i
    5/lxak0tgNrHfFzkRx6I+Pml31ujMjAwMB0GA1UdDgQWBBRQnipZl4N0x4NJOxQm
    4SZZy0KReTAPBgNVHRMBAf8EBTADAQH/MAoGCCqGSM49BAMCA0gAMEUCIBVUlsaU
    IXK11hUOapU6kgFOlbBsgv3IAQIU2WDT4a1RAiEAnQEiB6Ju5fyMv8AtAPNNR+IV
    oaGbAuSkQmcrHMpAt7g=
    -----END CERTIFICATE-----
""".trimIndent() + "\n"

/** The real seton-core, built for this computer, except that syncing answers without a server. */
internal class OfflineSyncBridge(private val core: SetonCoreBridge) : SetonCoreBridge by core {
    /** Thrown by every sync until cleared. */
    @Volatile var failure: SetonCoreException? = null

    /** Called in the middle of each sync. */
    @Volatile var onSync: suspend () -> Unit = {}
    @Volatile var syncs = 0

    /** Waiting changes to report instead of the real number. */
    @Volatile var waiting: Long? = null

    override suspend fun syncNow(): SyncTickResult {
        syncs++
        onSync()
        failure?.let { throw it }
        return SyncTickResult(pushed = 1, pulled = 0, conflicts = 0, trimmed = 0, lastSyncedAt = Instant.now().toString())
    }

    override suspend fun getSyncStatus(): SyncStatusInfo =
        core.getSyncStatus().let { it.copy(pendingOutboxCount = waiting ?: it.pendingOutboxCount) }

    companion object {
        suspend fun open(filesDir: File) = OfflineSyncBridge(UniFfiCoreBridge.open(filesDir))
    }
}

/** For UI tests that pair. */
internal class SyncTestApplication : TestSetonApplication() {
    lateinit var bridge: OfflineSyncBridge
        private set

    /** Syncs run only when a test says so. */
    override fun createSyncScheduler() = object : SyncScheduler {
        override fun schedulePeriodicSync() = Unit
        override fun enqueueOnSaveSync() = Unit
        override fun cancelAllSyncWork() = Unit
    }

    override fun coreBridgeFactory() = SetonCoreBridge.Factory { dir ->
        OfflineSyncBridge.open(dir).also { bridge = it }
    }
}
