package com.seton.app.sync

import com.seton.app.core.SyncBackend
import com.seton.app.core.SyncConfig
import com.seton.app.core.WebDavAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingFormTest {
    private val relay = PairingForm(server = "relay.example.com", mailboxId = MAILBOX, syncKey = SYNC_KEY)
    private val webDav = relay.copy(backend = SyncBackend.WebDav, username = "ana", secret = "app-password")
    private val saved = SyncConfig(
        backend = SyncBackend.WebDav,
        serverUrl = "https://cloud.home.example/dav/",
        mailboxId = MAILBOX,
        secretB64u = SYNC_KEY,
        keyEpoch = 3,
        webDavAuth = WebDavAuth.Basic("ana", "app-password"),
        customRootCaPem = CA_PEM,
        spkiPinB64u = PIN,
    )

    @Test
    fun anEmptyFormNeedsEverythingButWhatHasADefault() {
        assertEquals(
            mapOf(
                PairingField.Server to PairingProblem.Missing,
                PairingField.Mailbox to PairingProblem.Missing,
                PairingField.SyncKey to PairingProblem.Missing,
            ),
            PairingForm().problems(),
        )
    }

    @Test
    fun fillsInHttpsAndCleansUpTheMailbox() {
        val config = relay.copy(mailboxId = " 9F8C4E21-A7B35D60 C1E2F304-9586A7B8 ").also {
            assertEquals(emptyMap<PairingField, PairingProblem>(), it.problems())
        }.toConfig()
        assertEquals(SyncConfig(SyncBackend.Relay, "https://relay.example.com", MAILBOX, SYNC_KEY), config)
    }

    @Test
    fun checksTheAddress() {
        mapOf(
            "http://relay.example.com" to PairingProblem.NotHttps,
            "ftp://relay.example.com" to PairingProblem.Invalid,
            "https://" to PairingProblem.Invalid,
            "relay example com" to PairingProblem.Invalid,
            "https://ana:pw@relay.example.com" to PairingProblem.Invalid,
            "https://relay.example.com?a=b" to PairingProblem.Invalid,
            "https://relay.example.com#a" to PairingProblem.Invalid,
            "https://192.168.1.20:8443/seton" to null,
            "https://[fd00::1]:8443" to null,
            "nas.local:8443" to null,
            "https://my_nas.lan" to null,
        ).forEach { (address, problem) ->
            assertEquals(address, problem, relay.copy(server = address).problems()[PairingField.Server])
        }
    }

    @Test
    fun checksTheKeys() {
        assertEquals(
            setOf(PairingField.Mailbox, PairingField.SyncKey, PairingField.KeyEpoch),
            relay.copy(mailboxId = "xyz", syncKey = SYNC_KEY.drop(1), keyEpoch = "0").problems().keys,
        )
    }

    @Test
    fun onlyWebDavNeedsASignIn() {
        assertEquals(WebDavAuth.Basic("ana", "app-password"), webDav.toConfig().webDavAuth)
        assertEquals(
            setOf(PairingField.Username, PairingField.Secret),
            webDav.copy(username = "", secret = "").problems().keys,
        )
        val token = webDav.copy(signIn = SignIn.Token, username = "", secret = "t0ken")
        assertTrue(token.problems().isEmpty())
        assertEquals(WebDavAuth.Bearer("t0ken"), token.toConfig().webDavAuth)
        val open = webDav.copy(signIn = SignIn.None, secret = "")
        assertTrue(open.problems().isEmpty())
        assertEquals(WebDavAuth.None, open.toConfig().webDavAuth)
        // Left over from choosing WebDAV first. A relay must never be sent it.
        assertEquals(WebDavAuth.None, webDav.copy(backend = SyncBackend.Relay).toConfig().webDavAuth)
    }

    @Test
    fun takesACertificateAndAFingerprint() {
        val config = relay.copy(certificate = CA_PEM, pin = PIN).toConfig()
        assertEquals(CA_PEM, config.customRootCaPem)
        assertEquals(PIN, config.spkiPinB64u)
        assertNull(relay.toConfig().customRootCaPem)
        assertNull(relay.toConfig().spkiPinB64u)
        assertEquals(
            setOf(PairingField.Certificate, PairingField.Pin),
            relay.copy(certificate = "not a certificate", pin = "abc").problems().keys,
        )
    }

    @Test
    fun savingWithoutChangesKeepsThePassword() {
        val form = PairingForm.from(saved)
        assertEquals("", form.secret)
        assertTrue(form.keepsSecret)
        assertTrue(form.problems().isEmpty())
        assertEquals(saved, form.toConfig())
        assertEquals("new", (form.copy(secret = "new").toConfig().webDavAuth as WebDavAuth.Basic).password)
    }

    @Test
    fun anotherServerGetsNeitherThePasswordNorTheTrust() {
        val moved = PairingForm.from(saved).withServer("https://other.example/dav/")
        assertEquals(setOf(PairingField.Secret), moved.problems().keys)
        assertTrue(moved.trustDropped)
        val config = moved.copy(secret = "other").toConfig()
        assertNull(config.customRootCaPem)
        assertNull(config.spkiPinB64u)

        // Trust set up for the new server is kept while its address is being finished.
        assertEquals(CA_PEM + "\n", moved.copy(certificate = CA_PEM + "\n").withServer("other.example").certificate)

        // Typing the old address again brings everything back.
        val back = moved.withServer("cloud.home.example/dav")
        assertFalse(back.trustDropped)
        assertTrue(back.keepsSecret)
        assertEquals(CA_PEM, back.certificate)
        assertEquals(PIN, back.pin)
    }
}
