package com.seton.app.sync

import com.seton.app.core.ParsedPairingPayload
import com.seton.app.core.SetonCoreBridge
import com.seton.app.core.SetonCoreException
import com.seton.app.core.SyncBackend
import com.seton.app.core.UniFfiCoreBridge
import com.seton.app.ui.sync.QrDecoder
import com.seton.app.ui.sync.qrFrame
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Pairing codes as seton-core reads them, which is how the desktop app writes them. */
class PairingPayloadTest {
    @get:Rule val files = TemporaryFolder()

    private lateinit var core: SetonCoreBridge

    @Before
    fun open() {
        core = runBlocking { UniFfiCoreBridge.open(files.root) }
    }

    @After
    fun close() = runBlocking { core.shutdown() }

    @Test
    fun readsEveryField() {
        assertEquals(
            ParsedPairingPayload(SyncBackend.Relay, "https://relay.example.com/", MAILBOX, SYNC_KEY, 1),
            parse(RELAY_CODE),
        )
        assertEquals(
            ParsedPairingPayload(
                SyncBackend.WebDav,
                "https://cloud.home.example/remote.php/dav/files/ana/",
                MAILBOX,
                SYNC_KEY,
                2,
                PIN,
            ),
            parse(WEBDAV_CODE),
        )
    }

    @Test
    fun readsTheSameFromAScannedCode() {
        val frame = qrFrame(WEBDAV_CODE)
        val text = QrDecoder().decode(frame.luminance, frame.rowStride, frame.width, frame.height)
        assertEquals(parse(WEBDAV_CODE), parse(text!!))
    }

    @Test
    fun refusesAnythingElse() {
        listOf(
            "",
            "https://relay.example.com",
            RELAY_CODE.replace("://v1", "://v2"),
            RELAY_CODE.replace("b=relay", "b=ftp"),
            RELAY_CODE.replace("https%3A", "http%3A"),
            RELAY_CODE.replace("%2F%2Frelay", "%2F%2Fana:pw@relay"),
            RELAY_CODE.replace(MAILBOX, MAILBOX.uppercase()),
            RELAY_CODE.replace(SYNC_KEY, SYNC_KEY.dropLast(1)),
            RELAY_CODE.replace("e=1", "e=0"),
            RELAY_CODE.substringBefore("&e="),
            "$RELAY_CODE&e=1",
            "$RELAY_CODE&password=secret",
        ).forEach { code ->
            assertThrows(code, SetonCoreException.Invalid::class.java) { parse(code) }
        }
    }

    @Test
    fun neverPrintsTheKey() {
        val parsed = parse(RELAY_CODE)
        assertFalse(SYNC_KEY in parsed.toString())
        assertFalse(SYNC_KEY in PairingForm.from(parsed).toString())
    }

    private fun parse(code: String) = runBlocking { core.parsePairingPayload(code) }
}
