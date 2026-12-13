package com.lifelink.app.core.notifications

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.lifelink.app.LifeLinkApplication

@Suppress("DEPRECATION")
class LifeLinkFirebaseMessagingService : FirebaseMessagingService() {
    @Suppress("DEPRECATION")
    @Deprecated("Required by the FirebaseMessagingService compatibility API.")
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val app = application as? LifeLinkApplication ?: return
        val ownerId = app.authRepository.session.value?.userId ?: return
        LifeLinkNotificationWork.enqueuePushTokenRegistration(app, ownerId, token)
    }

    override fun onDeletedMessages() {
        super.onDeletedMessages()
        val app = application as? LifeLinkApplication ?: return
        val ownerId = app.authRepository.session.value?.userId ?: return
        LifeLinkNotificationWork.enqueueNotificationInboxSync(app, ownerId)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val app = application as? LifeLinkApplication ?: return
        val data = message.data
        val ownerId = data["user_id"]?.takeIf { it.isNotBlank() } ?: return
        val eventId = data["event_id"]?.takeIf { it.isNotBlank() }
            ?: message.messageId?.takeIf { it.isNotBlank() }
            ?: fallbackNotificationEventId(data, message.sentTime)
        LifeLinkNotificationWork.enqueueIncomingPushNotification(
            application = app,
            ownerId = ownerId,
            eventId = eventId,
            type = data["type"].orEmpty(),
            requestId = data["request_id"],
            conversationId = data["conversation_id"],
        )
    }
}
