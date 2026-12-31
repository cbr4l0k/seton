package com.seton.app.capture.media

import android.service.notification.NotificationListenerService

/**
 * Minimal [NotificationListenerService] used strictly as a component token for
 * [android.media.session.MediaSessionManager.getActiveSessions].
 *
 * Intentionally does not override `onNotificationPosted` or `onNotificationRemoved`
 * and never reads, inspects, or stores notification payloads.
 */
class SetonMediaTokenService : NotificationListenerService()
