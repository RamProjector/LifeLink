package com.lifelink.app.core.notifications

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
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
            val synchronized = application.runForActiveAccount(ownerId) {
                application.accountContainer(ownerId).updatesRepository.sync()
            }
            if (synchronized) Result.success() else Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val OWNER_ID = "owner_id"

        fun constraints(): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
    }
}
