package com.seton.app

import com.seton.app.core.LocalCoreBridge
import com.seton.app.core.SetonCoreBridge
import com.seton.app.sync.InMemoryAesGcmSecretCipher
import com.seton.app.sync.SecretCipher

/**
 * Robolectric test application that uses [LocalCoreBridge] on the JVM where
 * Android native `.so` libraries are not loaded.
 */
open class TestSetonApplication : SetonApplication() {
    override fun coreBridgeFactory(): SetonCoreBridge.Factory = LocalCoreBridge
    override fun secretCipher(): SecretCipher = InMemoryAesGcmSecretCipher()
}
