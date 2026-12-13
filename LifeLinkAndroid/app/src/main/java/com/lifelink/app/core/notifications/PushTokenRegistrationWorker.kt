package com.lifelink.app.core.notifications

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker.Result as WorkResult
import androidx.work.WorkerParameters
import com.google.firebase.messaging.FirebaseMessaging
import com.lifelink.app.LifeLinkApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import retrofit2.Response
import java.io.IOException

class PushTokenRegistrationWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val application = applicationContext as? LifeLinkApplication ?: return Result.failure()
        return PushTokenRegistrationProcessor(
            currentUserId = { application.authRepository.session.value?.userId },
            fetchToken = { FirebaseMessaging.getInstance().token.await() },
            register = { ownerId, token ->
                application.registerPushTokenForAccount(ownerId, token)
                    ?: Response.success(Unit)
            },
        ).process(
            ownerId = inputData.getString(OWNER_ID),
            token = inputData.getString(TOKEN),
        )
    }

    companion object {
        const val OWNER_ID = "owner_id"
        const val TOKEN = "token"
    }
}

internal class PushTokenRegistrationProcessor(
    private val currentUserId: () -> String?,
    private val fetchToken: suspend () -> String,
    private val register: suspend (ownerId: String, token: String) -> Response<Unit>,
) {
    suspend fun process(ownerId: String?, token: String?): WorkResult {
        val accountId = ownerId?.takeIf { it.isNotBlank() } ?: return WorkResult.failure()
        if (!isCurrentAccount(accountId)) return WorkResult.success()
        val resolvedToken = resolveToken(token) ?: return WorkResult.retry()
        if (!isCurrentAccount(accountId)) return WorkResult.success()
        return registerToken(accountId, resolvedToken)
    }

    private fun isCurrentAccount(ownerId: String): Boolean = currentUserId() == ownerId

    private suspend fun resolveToken(token: String?): String? {
        token?.takeIf { it.isNotBlank() }?.let { return it }
        return try {
            fetchToken().takeIf { it.isNotBlank() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun registerToken(ownerId: String, token: String): WorkResult =
        try {
            val response = register(ownerId, token)
            when {
                response.isSuccessful -> WorkResult.success()
                response.code() == 408 || response.code() == 429 || response.code() >= 500 -> WorkResult.retry()
                else -> WorkResult.failure()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            WorkResult.retry()
        } catch (_: Exception) {
            WorkResult.failure()
        }
}
