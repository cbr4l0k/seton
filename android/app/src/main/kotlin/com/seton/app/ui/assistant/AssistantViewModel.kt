package com.seton.app.ui.assistant

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.seton.app.capture.assist.AssistantStatus
import com.seton.app.capture.assist.BatteryOptimizationStatus
import com.seton.app.ui.container
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AssistantViewModel(
    private val status: AssistantStatus,
    private val battery: BatteryOptimizationStatus,
    private val onboarding: AssistantOnboarding,
    io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _active = MutableStateFlow(status.isActive())
    val active: StateFlow<Boolean> = _active.asStateFlow()

    private val _batteryUnrestricted = MutableStateFlow(battery.isUnrestricted())
    val batteryUnrestricted: StateFlow<Boolean> = _batteryUnrestricted.asStateFlow()

    private val _showCard = MutableStateFlow<Boolean?>(null)

    /** Null until it is known whether the card was dismissed. */
    val showCard: StateFlow<Boolean?> = _showCard.asStateFlow()

    init {
        viewModelScope.launch { _showCard.value = !withContext(io) { onboarding.dismissed } }
    }

    /** Android doesn't announce either change, so this runs each time a screen is resumed. */
    fun refresh() {
        _active.value = status.isActive()
        _batteryUnrestricted.value = battery.isUnrestricted()
    }

    fun dismissCard() {
        onboarding.dismissed = true
        _showCard.value = false
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                AssistantViewModel(
                    container.assistantStatus,
                    container.batteryOptimizationStatus,
                    container.assistantOnboarding,
                )
            }
        }
    }
}
