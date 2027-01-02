package com.seton.app.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** Runs on Robolectric for Android's own certificate parser. */
@RunWith(AndroidJUnit4::class)
class TrustTest {
    private val der = Base64.getMimeDecoder().decode(CA_PEM.lines().filterNot { it.startsWith("-----") }.joinToString(""))

    @Test
    fun readsPemAndDer() {
        val ca = PrivateCa.parse(CA_PEM.toByteArray())!!
        assertEquals("Home Lab Root CA", ca.name)
        assertEquals("2126-12-09T10:15:31Z", ca.expires.toString())
        assertEquals(CA_PEM, ca.pem)
        assertEquals(ca, PrivateCa.parse(der))
        assertEquals(CA_PEM + CA_PEM, PrivateCa.parse((CA_PEM + CA_PEM).toByteArray())!!.pem)
    }

    @Test
    fun keepsOnlyTheCertificates() {
        val key = "-----BEGIN PRIVATE KEY-----\nc2VjcmV0\n-----END PRIVATE KEY-----\n"
        assertEquals(CA_PEM, PrivateCa.parse("Home CA\r\n$key${CA_PEM.replace("\n", "\r\n")}".toByteArray())!!.pem)
        assertNull(PrivateCa.parse(key.toByteArray()))
    }

    @Test
    fun refusesDamagedCertificates() {
        listOf("", "hello", CA_PEM.replace("MIIB", "AAAA"), CA_PEM.replace("MIIB", "!!!!")).forEach {
            assertNull(it, PrivateCa.parse(it.toByteArray()))
        }
        assertNull(PrivateCa.parse(der.copyOf(40)))
        assertNull(PrivateCa.parse(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun readsFingerprintsAsToolsPrintThem() {
        val bytes = Base64.getUrlDecoder().decode(PIN)
        val hex = bytes.map { "%02X".format(it) }
        listOf(
            PIN,
            " $PIN\n",
            Base64.getEncoder().encodeToString(bytes),
            "sha256/" + Base64.getEncoder().encodeToString(bytes),
            hex.joinToString(":"),
            "SHA256:" + hex.joinToString("").lowercase(),
        ).forEach { assertEquals(it, PIN, normalizeSpkiPin(it)) }
        listOf("", "abc", PIN.dropLast(1), PIN + "A", hex.drop(1).joinToString(":"), "ñ".repeat(43)).forEach {
            assertNull(it, normalizeSpkiPin(it))
        }
    }
}
