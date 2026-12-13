package com.lifelink.app.core.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.media.AudioAttributes
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.RemoteMessage
import com.lifelink.app.LifeLinkApplication
import com.lifelink.app.MainActivity
import com.lifelink.app.data.local.LifeLinkDatabase
import com.lifelink.app.data.repository.UpdatesRepository
import com.lifelink.app.data.repository.safeTitle
import com.lifelink.app.domain.UpdateType
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest

internal fun isMessageForSignedInAccount(messageOwnerId: String?, currentOwnerId: String?): Boolean =
    !messageOwnerId.isNullOrBlank() && !currentOwnerId.isNullOrBlank() && messageOwnerId == currentOwnerId

internal fun privacySafeNotificationContent(
    type: UpdateType,
): Pair<String, String> = type.safeTitle() to "Open LifeLink to view this update."

internal fun fallbackNotificationEventId(data: Map<String, String>, sentTime: Long): String {
    val stableParts = listOf(
        data["type"].orEmpty(),
        data["request_id"].orEmpty(),
        data["conversation_id"].orEmpty(),
        sentTime.toString(),
    ).joinToString(":")
    return MessageDigest.getInstance("SHA-256")
        .digest(stableParts.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

object LifeLinkNotifications {
    // A new ID is required because Android keeps the sound/importance settings of
    // an existing channel and ignores attempts to change them after creation.
    const val EMERGENCY_CHANNEL_ID = "lifelink_emergency_requests_v2"
    const val CHAT_CHANNEL_ID = "lifelink_chat_messages_v2"

    internal fun notificationChannelFor(type: UpdateType): String =
        if (type == UpdateType.MESSAGE) CHAT_CHANNEL_ID else EMERGENCY_CHANNEL_ID
    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val notificationAudio = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        manager.createNotificationChannel(
            NotificationChannel(
                EMERGENCY_CHANNEL_ID,
                "LifeLink alerts",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Important request and account updates from LifeLink"
                setSound(Settings.System.DEFAULT_NOTIFICATION_URI, notificationAudio)
                enableVibration(true)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHAT_CHANNEL_ID,
                "Chat messages",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "New private messages from your LifeLink conversations"
                setSound(
                    android.net.Uri.parse("android.resource://${context.packageName}/${com.lifelink.app.R.raw.lifelink_chat_chime}"),
                    notificationAudio,
                )
                enableVibration(true)
            },
        )
    }

    internal fun notificationAccountTag(ownerId: String): String {
        require(ownerId.isNotBlank())
        return "lifelink-account-${sha256(ownerId)}"
    }

    fun cancelForAccount(context: Context, ownerId: String) {
        if (ownerId.isBlank()) return
        val manager = ContextCompat.getSystemService(context, NotificationManager::class.java) ?: return
        val accountTag = notificationAccountTag(ownerId)
        manager.activeNotifications
            .filter { it.tag == accountTag }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    /**
     * Process the received event before the Firebase service finishes its bounded
     * goAsync() window. The service awaits this function so the process cannot
     * silently outlive the callback while the notification is still being posted.
     */
    suspend fun showRemoteMessage(context: Context, message: RemoteMessage) {
        val canPostNotification =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(
                    context,
                    "android.permission.POST_NOTIFICATIONS",
                ) == PackageManager.PERMISSION_GRANTED
        createChannels(context)
        val data = message.data
        val requestId = data["request_id"]
        val conversationId = data["conversation_id"]?.takeIf { it.isNotBlank() }
        val eventId = data["event_id"]?.takeIf { it.isNotBlank() }
            ?: message.messageId?.takeIf { it.isNotBlank() }
            ?: fallbackNotificationEventId(data, message.sentTime)
        val updateType = when (data["type"]?.lowercase()) {
            "contact_request" -> UpdateType.CONTACT_STATUS
            "donor_response" -> UpdateType.DONOR_RESPONSE
            "contact_status" -> UpdateType.CONTACT_STATUS
            "message" -> UpdateType.MESSAGE
            "contact_share" -> UpdateType.CONTACT_SHARE
            "location_share" -> UpdateType.LOCATION_SHARE
            "account" -> UpdateType.ACCOUNT
            "request_status" -> UpdateType.REQUEST_STATUS
            else -> UpdateType.SYSTEM
        }
        val (safeTitle, safeBody) = privacySafeNotificationContent(updateType)
        val ownerId = data["user_id"]?.takeIf { it.isNotBlank() } ?: return
        val app = context.applicationContext as? LifeLinkApplication ?: return
        if (!isMessageForSignedInAccount(ownerId, app.authRepository.session.value?.userId)) return
        val processingJob = app.launchAccountWrite(ownerId) {
            val inserted = UpdatesRepository(
                LifeLinkDatabase.getInstance(context).updateDao(),
                ownerId,
            ).recordIfAbsent(
                id = eventId,
                type = updateType,
                requestId = requestId,
                actionKey = if (requestId != null) "request" else "updates",
            )
            // FCM may redeliver an event after a reconnect or process restart.
            // The local insert is the atomic deduplication gate for both inbox and sound.
            if (!inserted || !canPostNotification) return@launchAccountWrite
            if (shouldSuppressForegroundChatNotification(ownerId, updateType, conversationId)) {
                return@launchAccountWrite
            }
            val pendingIntent = buildNotificationIntent(context, data, requestId, eventId)
            postNotification(context, ownerId, safeTitle, safeBody, eventId, notificationChannelFor(updateType), pendingIntent)
        }
        try {
            processingJob.join()
        } catch (cancelled: CancellationException) {
            processingJob.cancel()
            throw cancelled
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
        channelId: String,
        pendingIntent: PendingIntent,
    ) {
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(com.lifelink.app.R.drawable.lifelink_icon)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(if (channelId == CHAT_CHANNEL_ID) NotificationCompat.CATEGORY_MESSAGE else NotificationCompat.CATEGORY_EVENT)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        ContextCompat.getSystemService(context, NotificationManager::class.java)
            ?.notify(notificationAccountTag(ownerId), eventId.hashCode(), notification)
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
