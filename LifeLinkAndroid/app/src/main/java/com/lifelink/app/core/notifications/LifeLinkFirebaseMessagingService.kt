package com.lifelink.app.core.notifications

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.lifelink.app.LifeLinkApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private const val FCM_NOTIFICATION_PROCESSING_TIMEOUT_MILLIS = 8_000L

class LifeLinkFirebaseMessagingService : FirebaseMessagingService() {
    @Suppress("DEPRECATION")
    @Deprecated("Required by the FirebaseMessagingService compatibility API.")
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val app = application as? LifeLinkApplication ?: return
        val ownerId = app.authRepository.session.value?.userId ?: return
        app.enqueuePushTokenRegistration(ownerId, token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                withTimeout(FCM_NOTIFICATION_PROCESSING_TIMEOUT_MILLIS) {
                    LifeLinkNotifications.showRemoteMessage(this@LifeLinkFirebaseMessagingService, message)
                }
            } catch (timeout: TimeoutCancellationException) {
                Log.w("LifeLinkFCM", "Notification processing exceeded its delivery window.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep provider payloads, account identifiers and message content out of logs.
                Log.w("LifeLinkFCM", "Notification processing failed.")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
