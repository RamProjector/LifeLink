package com.lifelink.app.core.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.RemoteMessage
import com.lifelink.app.LifeLinkApplication
import com.lifelink.app.MainActivity
import com.lifelink.app.data.local.LifeLinkDatabase
import com.lifelink.app.data.repository.UpdatesRepository
import com.lifelink.app.domain.UpdateType
import java.security.MessageDigest

object LifeLinkNotifications {
    const val EMERGENCY_CHANNEL_ID = "lifelink_emergency_requests"

    /** Removes only the notifications belonging to the account being removed. */
    fun cancelForAccount(context: Context, ownerId: String) {
        if (ownerId.isBlank()) return
        val manager = ContextCompat.getSystemService(context, NotificationManager::class.java) ?: return
        val accountTag = notificationAccountTag(ownerId)
        manager.activeNotifications
            .filter { it.tag == accountTag }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                EMERGENCY_CHANNEL_ID,
                "Emergency blood requests",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Time-sensitive requests relevant to the donor or coordinator"
                enableVibration(true)
            },
        )
    }

    fun showRemoteMessage(context: Context, message: RemoteMessage) {
        val canPostNotification = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, "android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED
        createChannels(context)
        val data = message.data
        val rawTitle = message.notification?.title ?: data["title"] ?: "LifeLink update"
        val rawBody = message.notification?.body ?: data["body"] ?: "You have a new LifeLink notification."
        val (title, body) = privacySafeNotificationContent(data["type"], rawTitle, rawBody)
        val requestId = data["request_id"]
        val eventId = data["event_id"]?.takeIf { it.isNotBlank() }
            ?: message.messageId?.takeIf { it.isNotBlank() }
            ?: fallbackNotificationEventId(data, message.sentTime)
        val updateType = when (data["type"]?.lowercase()) {
            "donor_response" -> UpdateType.DONOR_RESPONSE
            "contact_status" -> UpdateType.CONTACT_STATUS
            "message" -> UpdateType.MESSAGE
            "contact_share" -> UpdateType.CONTACT_SHARE
            "location_share" -> UpdateType.LOCATION_SHARE
            "account" -> UpdateType.ACCOUNT
            "request_status" -> UpdateType.REQUEST_STATUS
            else -> UpdateType.SYSTEM
        }
        val ownerId = data["user_id"]?.takeIf { it.isNotBlank() } ?: return
        val app = context.applicationContext as? LifeLinkApplication ?: return
        val currentOwner = app.authRepository.session.value?.userId
        if (ownerId != currentOwner) return
        app.launchAccountWrite(ownerId) {
            // Keep both local persistence and system display inside the same
            // account-scoped critical section. A session switch between the
            // initial payload check and this coroutine must not surface a
            // previous account's notification on the newly signed-in account.
            if (app.authRepository.session.value?.userId != ownerId) return@launchAccountWrite
            UpdatesRepository(LifeLinkDatabase.getInstance(context).updateDao(), ownerId).record(
                id = eventId,
                type = updateType,
                title = title,
                body = body,
                requestId = requestId,
                actionKey = if (requestId != null) "request" else "updates",
            )
            if (!canPostNotification || app.authRepository.session.value?.userId != ownerId) {
                return@launchAccountWrite
            }
            val pendingIntent = buildNotificationIntent(context, data, requestId, eventId)
            postNotification(context, ownerId, title, body, eventId, pendingIntent)
        }
    }

    private fun buildNotificationIntent(
        context: Context,
        data: Map<String, String>,
        requestId: String?,
        eventId: String,
    ): PendingIntent {
        val conversationId = data["conversation_id"]?.takeIf { it.isNotBlank() }
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("notification_event_id", eventId)
            when {
                conversationId != null -> putExtra("conversation_id", conversationId)
                requestId != null -> putExtra("request_id", requestId)
                else -> putExtra("open_updates", true)
            }
        }
        // Each event gets its own PendingIntent, even when titles match.
        return PendingIntent.getActivity(
            context,
            eventId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun postNotification(
        context: Context,
        ownerId: String,
        title: String,
        body: String,
        eventId: String,
        pendingIntent: PendingIntent,
    ) {
        val notification = NotificationCompat.Builder(context, EMERGENCY_CHANNEL_ID)
            .setSmallIcon(com.lifelink.app.R.drawable.lifelink_icon)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        ContextCompat.getSystemService(context, NotificationManager::class.java)
            ?.notify(notificationAccountTag(ownerId), eventId.hashCode(), notification)
    }
}


internal fun notificationAccountTag(ownerId: String): String {
    require(ownerId.isNotBlank())
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(ownerId.toByteArray(Charsets.UTF_8))
    return "lifelink-account-" + digest.joinToString("") { byte -> "%02x".format(byte) }
}

internal fun privacySafeNotificationContent(type: String?, title: String, body: String): Pair<String, String> {
    val normalizedType = type?.lowercase()
    val safeTitle = when (normalizedType) {
        "message" -> "New LifeLink message"
        "contact_share" -> "Contact details shared"
        "location_share" -> "Location shared"
        "donor_response" -> "A donor responded"
        "contact_status" -> "Contact request updated"
        "request_status" -> "Request status updated"
        else -> "LifeLink update"
    }
    // Even request-status copy is fixed locally: never trust server-provided
    // notification titles or bodies to be safe for lock-screen disclosure.
    // Unknown event types fail closed until explicitly reviewed here.
    return safeTitle to "Open LifeLink to view this update."
}

internal fun fallbackNotificationEventId(data: Map<String, String>, sentTime: Long): String {
    val stableParts = listOf(
        data["type"].orEmpty(),
        data["request_id"].orEmpty(),
        data["conversation_id"].orEmpty(),
        data["message_id"].orEmpty(),
        data["share_id"].orEmpty(),
        sentTime.toString(),
    )
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(stableParts.joinToString(":").toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { byte -> "%02x".format(byte) }
}
