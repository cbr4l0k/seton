package com.seton.app.ui.assistant

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class AssistantViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private var systemActive = false
    private var systemUnrestricted = false

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    // A new store each time, as after the app restarts.
    private fun open() = AssistantViewModel(
        { systemActive },
        { systemUnrestricted },
        AssistantOnboarding(ApplicationProvider.getApplicationContext<Context>()),
        dispatcher,
    )

    @Test
    fun refreshFollowsTheSystemBothWays() = runTest(dispatcher) {
        val model = open()
        assertFalse(model.active.value)

        systemActive = true
        assertFalse(model.active.value)
        model.refresh()
        assertTrue(model.active.value)

        systemActive = false
        model.refresh()
        assertFalse(model.active.value)
    }

    @Test
    fun refreshFollowsTheBatterySettingBothWays() = runTest(dispatcher) {
        val model = open()
        assertFalse(model.batteryUnrestricted.value)

        systemUnrestricted = true
        assertFalse(model.batteryUnrestricted.value)
        model.refresh()
        assertTrue(model.batteryUnrestricted.value)
        assertFalse(model.active.value)

        systemUnrestricted = false
        model.refresh()
        assertFalse(model.batteryUnrestricted.value)
    }

    @Test
    fun aDismissedCardStaysAwayAfterARestart() = runTest(dispatcher) {
        val model = open()
        assertNull(model.showCard.value)
        runCurrent()
        assertEquals(true, model.showCard.value)

        model.dismissCard()
        assertEquals(false, model.showCard.value)

        val restarted = open()
        runCurrent()
        assertEquals(false, restarted.showCard.value)
    }
}
