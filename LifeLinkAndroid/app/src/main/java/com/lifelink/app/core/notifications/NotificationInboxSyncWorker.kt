package com.lifelink.app.core.notifications

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.lifelink.app.LifeLinkApplication
import kotlinx.coroutines.CancellationException

class NotificationInboxSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ownerId = inputData.getString(OWNER_ID)?.takeIf { it.isNotBlank() } ?: return Result.failure()
        val application = applicationContext as? LifeLinkApplication ?: return Result.failure()
        return try {
            application.runForActiveAccount(ownerId) {
                application.accountContainer(ownerId).updatesRepository.sync()
            }
            // A deleted-message callback can restore inbox rows without a matching
            // onMessageReceived callback. Replay newly recovered recent alerts now.
            LifeLinkNotifications.replayPendingNotifications(application, ownerId)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val OWNER_ID = "owner_id"
    }
}
