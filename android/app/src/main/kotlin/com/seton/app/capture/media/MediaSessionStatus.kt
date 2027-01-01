package com.seton.app.capture.media

import android.content.Context

/** Whether Android lets Seton ask what is playing. */
fun interface MediaSessionStatus {
    fun isEnabled(): Boolean
}

/** Android ties this to notification access for [SetonMediaTokenService], which reads no notifications. */
class SystemMediaSessionStatus(private val context: Context) : MediaSessionStatus {
    override fun isEnabled(): Boolean = MediaContextExtractor.isNotificationListenerEnabled(context)
}
