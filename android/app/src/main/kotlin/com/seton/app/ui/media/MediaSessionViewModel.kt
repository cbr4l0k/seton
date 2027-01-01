package com.seton.app.ui.media

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.seton.app.capture.media.MediaSessionStatus
import com.seton.app.ui.container
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MediaSessionViewModel(private val status: MediaSessionStatus) : ViewModel() {
    private val _enabled = MutableStateFlow(status.isEnabled())
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    /** Android doesn't announce the change, so this runs each time the screen is resumed. */
    fun refresh() {
        _enabled.value = status.isEnabled()
    }

    companion object {
        val Factory = viewModelFactory {
            initializer { MediaSessionViewModel(container.mediaSessionStatus) }
        }
    }
}
