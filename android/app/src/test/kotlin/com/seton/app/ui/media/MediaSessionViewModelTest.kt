package com.seton.app.ui.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSessionViewModelTest {
    @Test
    fun refreshFollowsTheSystemBothWays() {
        var system = false
        val model = MediaSessionViewModel { system }
        assertFalse(model.enabled.value)

        system = true
        assertFalse(model.enabled.value)
        model.refresh()
        assertTrue(model.enabled.value)

        system = false
        model.refresh()
        assertFalse(model.enabled.value)
    }
}
