package com.seton.app.ui.sync

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.seton.app.sync.WEBDAV_CODE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The brightness plane of a camera frame. */
internal class Frame(val luminance: ByteArray, val rowStride: Int, val width: Int, val height: Int)

/** A 1280 × 720 frame with [text] as a QR code in the middle, and rows padded as cameras do. */
internal fun qrFrame(text: String, dark: Int = 40, light: Int = 210): Frame {
    val (width, height, stride) = Triple(1280, 720, 1344)
    val side = 420
    val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, side, side)
    val (left, top) = (width - side) / 2 to (height - side) / 2
    // CameraX leaves out the padding of the last row.
    val luminance = ByteArray(stride * (height - 1) + width) { light.toByte() }
    for (y in 0 until side) for (x in 0 until side) {
        if (code[x, y]) luminance[(top + y) * stride + left + x] = dark.toByte()
    }
    return Frame(luminance, stride, width, height)
}

class QrDecoderTest {
    private val decoder = QrDecoder()

    @Test
    fun readsAPairingCode() = assertEquals(WEBDAV_CODE, decoder.decode(qrFrame(WEBDAV_CODE)))

    @Test
    fun readsLightOnDark() =
        assertEquals(WEBDAV_CODE, decoder.decode(qrFrame(WEBDAV_CODE, dark = 210, light = 40)))

    @Test
    fun readsAPhoneHeldSideways() {
        val frame = qrFrame(WEBDAV_CODE)
        val turned = ByteArray(frame.width * frame.height)
        for (y in 0 until frame.height) for (x in 0 until frame.width) {
            turned[x * frame.height + frame.height - 1 - y] = frame.luminance[y * frame.rowStride + x]
        }
        assertEquals(WEBDAV_CODE, decoder.decode(turned, frame.height, frame.height, frame.width))
    }

    @Test
    fun findsNothingInAnEmptyFrame() {
        assertNull(decoder.decode(ByteArray(640 * 480), 640, 640, 480))
        // And still reads the next one.
        readsAPairingCode()
    }

    private fun QrDecoder.decode(frame: Frame) =
        decode(frame.luminance, frame.rowStride, frame.width, frame.height)
}
