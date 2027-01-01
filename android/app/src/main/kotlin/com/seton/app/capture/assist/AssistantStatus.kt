package com.seton.app.capture.assist

import android.content.ComponentName
import android.content.Context
import android.service.voice.VoiceInteractionService

/** Whether Seton is the phone's digital assistant. */
fun interface AssistantStatus {
    fun isActive(): Boolean
}

/**
 * Asks about the service itself rather than the assistant role, because Android only
 * hands over what is on screen once the service is active.
 */
class SystemAssistantStatus(private val context: Context) : AssistantStatus {
    override fun isActive(): Boolean = VoiceInteractionService.isActiveService(
        context,
        ComponentName(context, SetonVoiceInteractionService::class.java),
    )
}
