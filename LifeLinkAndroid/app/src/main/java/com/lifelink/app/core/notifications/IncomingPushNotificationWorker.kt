package com.lifelink.app.core.notifications

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.lifelink.app.LifeLinkApplication
import kotlinx.coroutines.CancellationException

class IncomingPushNotificationWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ownerId = inputData.getString(OWNER_ID)?.takeIf { it.isNotBlank() } ?: return Result.failure()
        val eventId = inputData.getString(EVENT_ID)?.takeIf { it.isNotBlank() } ?: return Result.failure()
        if (applicationContext !is LifeLinkApplication) return Result.failure()
        return try {
            LifeLinkNotifications.processRemoteEvent(
                context = applicationContext,
                ownerId = ownerId,
                eventId = eventId,
                rawType = inputData.getString(TYPE).orEmpty(),
                requestId = inputData.getString(REQUEST_ID),
                conversationId = inputData.getString(CONVERSATION_ID),
            )
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val OWNER_ID = "owner_id"
        const val EVENT_ID = "event_id"
        const val TYPE = "type"
        const val REQUEST_ID = "request_id"
        const val CONVERSATION_ID = "conversation_id"
    }
}
