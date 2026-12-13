package com.lifelink.app.core.notifications

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.lifelink.app.LifeLinkApplication
import java.util.concurrent.TimeUnit

internal object LifeLinkNotificationWork {
    private const val NOTIFICATION_BACKOFF_SECONDS = 10L
    private const val NETWORK_BACKOFF_SECONDS = 30L

    fun enqueuePushTokenRegistration(application: LifeLinkApplication, ownerId: String, token: String) {
        if (ownerId.isBlank() || token.isBlank()) return
        val work = OneTimeWorkRequestBuilder<PushTokenRegistrationWorker>()
            .setInputData(
                workDataOf(
                    PushTokenRegistrationWorker.OWNER_ID to ownerId,
                    PushTokenRegistrationWorker.TOKEN to token,
                ),
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, NETWORK_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag("lifelink-account-$ownerId")
            .build()
        WorkManager.getInstance(application).enqueueUniqueWork(
            "lifelink-push-token-$ownerId",
            ExistingWorkPolicy.REPLACE,
            work,
        )
    }

    fun enqueueIncomingPushNotification(
        application: LifeLinkApplication,
        ownerId: String,
        eventId: String,
        type: String,
        requestId: String?,
        conversationId: String?,
    ) {
        if (ownerId.isBlank() || eventId.isBlank()) return
        val work = OneTimeWorkRequestBuilder<IncomingPushNotificationWorker>()
            .setInputData(
                workDataOf(
                    IncomingPushNotificationWorker.OWNER_ID to ownerId,
                    IncomingPushNotificationWorker.EVENT_ID to eventId,
                    IncomingPushNotificationWorker.TYPE to type,
                    IncomingPushNotificationWorker.REQUEST_ID to requestId,
                    IncomingPushNotificationWorker.CONVERSATION_ID to conversationId,
                ),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, NOTIFICATION_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag("lifelink-account-$ownerId")
            .build()
        WorkManager.getInstance(application).enqueueUniqueWork(
            "lifelink-notification-$ownerId-$eventId",
            ExistingWorkPolicy.KEEP,
            work,
        )
    }

    fun enqueuePendingNotificationReplay(application: LifeLinkApplication, ownerId: String) {
        if (ownerId.isBlank()) return
        val work = OneTimeWorkRequestBuilder<PendingNotificationReplayWorker>()
            .setInputData(workDataOf(PendingNotificationReplayWorker.OWNER_ID to ownerId))
            .addTag("lifelink-account-$ownerId")
            .build()
        WorkManager.getInstance(application).enqueueUniqueWork(
            "lifelink-pending-notification-replay-$ownerId",
            ExistingWorkPolicy.KEEP,
            work,
        )
    }

    fun enqueueNotificationInboxSync(application: LifeLinkApplication, ownerId: String) {
        if (ownerId.isBlank()) return
        val work = OneTimeWorkRequestBuilder<NotificationInboxSyncWorker>()
            .setInputData(workDataOf(NotificationInboxSyncWorker.OWNER_ID to ownerId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, NETWORK_BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag("lifelink-account-$ownerId")
            .build()
        WorkManager.getInstance(application).enqueueUniqueWork(
            "lifelink-notification-inbox-sync-$ownerId",
            ExistingWorkPolicy.KEEP,
            work,
        )
    }
}
