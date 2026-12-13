package com.lifelink.app.core.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationManagerCompat
import com.lifelink.app.LifeLinkApplication
import com.lifelink.app.MainActivity
import com.lifelink.app.data.local.LifeLinkDatabase
import com.lifelink.app.data.local.UpdateDao
import com.lifelink.app.data.local.UpdateEntity
import com.lifelink.app.data.repository.safeTitle
import com.lifelink.app.domain.UpdateType
import java.io.IOException
import java.security.MessageDigest

internal fun privacySafeNotificationContent(
    type: UpdateType,
): Pair<String, String> = type.safeTitle() to "Open LifeLink to view this update."

internal fun resolveNotificationEventId(
    data: Map<String, String>,
    messageId: String?,
    sentTime: Long,
): String = data["event_id"]?.takeIf { it.isNotBlank() }
    ?: messageId?.takeIf { it.isNotBlank() }
    ?: fallbackNotificationEventId(data, sentTime)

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

internal enum class NotificationDeliveryDecision {
    POST,
    MARK_HANDLED,
    KEEP_PENDING,
    ALREADY_HANDLED,
}

internal fun notificationDeliveryDecision(
    alreadyPosted: Boolean,
    notificationsAllowed: Boolean,
    suppressForForeground: Boolean,
): NotificationDeliveryDecision = when {
    alreadyPosted -> NotificationDeliveryDecision.ALREADY_HANDLED
    !notificationsAllowed -> NotificationDeliveryDecision.KEEP_PENDING
    suppressForForeground -> NotificationDeliveryDecision.MARK_HANDLED
    else -> NotificationDeliveryDecision.POST
}

internal fun notificationIntentUri(eventId: String): Uri {
    require(eventId.isNotBlank())
    return Uri.Builder()
        .scheme("lifelink")
        .authority("notification")
        .appendPath(eventId)
        .build()
}

private data class NotificationDetails(
    val ownerId: String,
    val eventId: String,
    val type: UpdateType,
    val title: String,
    val body: String,
    val requestId: String?,
    val conversationId: String?,
)

object LifeLinkNotifications {
    private const val NOTIFICATION_REPLAY_WINDOW_MILLIS = 86_400_000L
    private const val NOTIFICATION_REPLAY_BATCH_SIZE = 50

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

    internal fun notificationEventTag(ownerId: String, eventId: String): String {
        require(eventId.isNotBlank())
        return "${notificationAccountTag(ownerId)}-${sha256(eventId)}"
    }

    internal fun belongsToNotificationAccount(tag: String?, ownerId: String): Boolean {
        if (tag == null || ownerId.isBlank()) return false
        val accountTag = notificationAccountTag(ownerId)
        return tag == accountTag || tag.startsWith("$accountTag-")
    }

    fun cancelForAccount(context: Context, ownerId: String) {
        if (ownerId.isBlank()) return
        val manager = ContextCompat.getSystemService(context, NotificationManager::class.java) ?: return
        manager.activeNotifications
            .filter { belongsToNotificationAccount(it.tag, ownerId) }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    internal suspend fun processRemoteEvent(
        context: Context,
        ownerId: String,
        eventId: String,
        rawType: String,
        requestId: String?,
        conversationId: String?,
    ): Boolean {
        val app = context.applicationContext as? LifeLinkApplication ?: return false
        val type = updateTypeFor(rawType)
        val (title, body) = privacySafeNotificationContent(type)
        return app.runForActiveAccount(ownerId) {
            val dao = LifeLinkDatabase.getInstance(context).updateDao()
            val update = ensureNotificationRecord(dao, ownerId, eventId, type, title, body, requestId)
            when (
                notificationDeliveryDecision(
                    alreadyPosted = update.notificationPosted,
                    notificationsAllowed = canPostNotification(context, type),
                    suppressForForeground = shouldSuppressForegroundChatNotification(ownerId, type, conversationId),
                )
            ) {
                NotificationDeliveryDecision.ALREADY_HANDLED,
                NotificationDeliveryDecision.KEEP_PENDING -> return@runForActiveAccount
                NotificationDeliveryDecision.MARK_HANDLED -> {
                    dao.markNotificationPosted(ownerId, eventId)
                    return@runForActiveAccount
                }
                NotificationDeliveryDecision.POST -> postNotificationIfMissing(
                    context,
                    dao,
                    NotificationDetails(ownerId, eventId, type, title, body, requestId, conversationId),
                )
            }
        }
    }

    internal suspend fun replayPendingNotifications(context: Context, ownerId: String): Boolean {
        val app = context.applicationContext as? LifeLinkApplication ?: return false
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return false
        }
        val manager = ContextCompat.getSystemService(context, NotificationManager::class.java) ?: return false
        val dao = LifeLinkDatabase.getInstance(context).updateDao()
        return app.runForActiveAccount(ownerId) {
            val cutoff = System.currentTimeMillis() - NOTIFICATION_REPLAY_WINDOW_MILLIS
            var cursorCreatedAt: Long? = null
            var cursorId: String? = null
            do {
                val batch = dao.findPendingNotifications(ownerId, cutoff, cursorCreatedAt, cursorId)
                batch.forEach { update ->
                    val type = runCatching { UpdateType.valueOf(update.type) }.getOrDefault(UpdateType.SYSTEM)
                    val channelId = notificationChannelFor(type)
                    if (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                        manager.getNotificationChannel(channelId)?.importance == NotificationManager.IMPORTANCE_NONE
                    ) {
                        return@forEach
                    }
                    when (
                        notificationDeliveryDecision(
                            alreadyPosted = update.notificationPosted,
                            notificationsAllowed = canPostNotification(context, type),
                            suppressForForeground = shouldSuppressForegroundChatReplay(ownerId, type),
                        )
                    ) {
                        NotificationDeliveryDecision.ALREADY_HANDLED,
                        NotificationDeliveryDecision.KEEP_PENDING -> return@forEach
                        NotificationDeliveryDecision.MARK_HANDLED -> dao.markNotificationPosted(ownerId, update.id)
                        NotificationDeliveryDecision.POST -> postNotificationIfMissing(
                            context,
                            dao,
                            NotificationDetails(
                                ownerId = ownerId,
                                eventId = update.id,
                                type = type,
                                title = update.title,
                                body = update.body,
                                requestId = update.requestId,
                                conversationId = null,
                            ),
                        )
                    }
                }
                val last = batch.lastOrNull()
                cursorCreatedAt = last?.createdAtEpochMillis
                cursorId = last?.id
            } while (batch.size == NOTIFICATION_REPLAY_BATCH_SIZE)
        }
    }

    private fun updateTypeFor(rawType: String): UpdateType = when (rawType.lowercase()) {
        "contact_request", "contact_status" -> UpdateType.CONTACT_STATUS
        "donor_response" -> UpdateType.DONOR_RESPONSE
        "message" -> UpdateType.MESSAGE
        "contact_share" -> UpdateType.CONTACT_SHARE
        "location_share" -> UpdateType.LOCATION_SHARE
        "account" -> UpdateType.ACCOUNT
        "request_status" -> UpdateType.REQUEST_STATUS
        else -> UpdateType.SYSTEM
    }

    private suspend fun ensureNotificationRecord(
        dao: UpdateDao,
        ownerId: String,
        eventId: String,
        type: UpdateType,
        title: String,
        body: String,
        requestId: String?,
    ): UpdateEntity {
        dao.findById(ownerId, eventId)?.let { return it }
        dao.insertIfAbsent(
            UpdateEntity(
                ownerId = ownerId,
                id = eventId,
                type = type.name,
                title = title,
                body = body,
                createdAtEpochMillis = System.currentTimeMillis(),
                requestId = requestId,
                actionKey = if (requestId != null) "request" else "updates",
                isRead = false,
                notificationPosted = false,
            ),
        )
        return dao.findById(ownerId, eventId)
            ?: throw IOException("Notification inbox write did not persist.")
    }

    private fun canPostNotification(context: Context, type: UpdateType): Boolean {
        val appNotificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val runtimePermissionGranted =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        val channelEnabled =
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                true
            } else {
                val manager = ContextCompat.getSystemService(context, NotificationManager::class.java)
                manager?.getNotificationChannel(notificationChannelFor(type))?.importance
                    ?.let { it != NotificationManager.IMPORTANCE_NONE } ?: false
            }
        return appNotificationsEnabled && runtimePermissionGranted && channelEnabled
    }

    private suspend fun postNotificationIfMissing(
        context: Context,
        dao: UpdateDao,
        details: NotificationDetails,
    ) {
        val manager = ContextCompat.getSystemService(context, NotificationManager::class.java)
            ?: throw IOException("Android notification service is unavailable.")
        val tag = notificationEventTag(details.ownerId, details.eventId)
        val notificationId = 0
        val alreadyVisible = manager.activeNotifications.any { it.tag == tag && it.id == notificationId }
        if (!alreadyVisible) {
            val pendingIntent = buildNotificationIntent(
                context,
                details.requestId,
                details.conversationId,
                details.eventId,
            )
            val channelId = notificationChannelFor(details.type)
            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(com.lifelink.app.R.drawable.lifelink_icon)
                .setContentTitle(details.title)
                .setContentText(details.body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(details.body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(
                    if (details.type == UpdateType.MESSAGE) NotificationCompat.CATEGORY_MESSAGE
                    else NotificationCompat.CATEGORY_EVENT,
                )
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()
            notifyAccountNotification(manager, tag, notificationId, notification)
        }
        // If the process dies after notify(), a retry sees the active notification
        // and completes this marker without emitting a second alert.
        dao.markNotificationPosted(details.ownerId, details.eventId)
    }

    private fun notifyAccountNotification(
        manager: NotificationManager,
        notificationTag: String,
        notificationId: Int,
        notification: android.app.Notification,
    ) {
        manager.notify(notificationTag, notificationId, notification)
    }

    private fun buildNotificationIntent(
        context: Context,
        requestId: String?,
        conversationId: String?,
        eventId: String,
    ): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            data = notificationIntentUri(eventId)
            putExtra("notification_event_id", eventId)
            when {
                !conversationId.isNullOrBlank() -> putExtra("conversation_id", conversationId)
                !requestId.isNullOrBlank() -> putExtra("request_id", requestId)
                else -> putExtra("open_updates", true)
            }
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
