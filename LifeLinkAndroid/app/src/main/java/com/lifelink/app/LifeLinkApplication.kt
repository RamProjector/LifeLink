package com.lifelink.app

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import com.google.firebase.messaging.FirebaseMessaging
import com.lifelink.app.core.auth.AccountDataCoordinator
import com.lifelink.app.core.auth.AuthSessionStore
import com.lifelink.app.core.auth.matchesAccountSession
import com.lifelink.app.core.auth.SupabaseAuthRepository
import com.lifelink.app.core.location.LocationCaptureResult
import com.lifelink.app.core.location.LocationProvider
import com.lifelink.app.core.location.shouldRefreshDonorPresence
import com.lifelink.app.core.notifications.LifeLinkNotifications
import com.lifelink.app.core.notifications.IncomingPushNotificationWorker
import com.lifelink.app.core.notifications.PushTokenRegistrationWorker
import com.lifelink.app.data.local.ChatOutboxRepository
import com.lifelink.app.data.local.LifeLinkDatabase
import com.lifelink.app.data.local.enqueueChatAttachmentRecovery
import com.lifelink.app.data.remote.DonorPresenceRequest
import com.lifelink.app.data.remote.PushTokenRequest
import com.lifelink.app.data.remote.LifeLinkApi
import com.lifelink.app.data.remote.RetrofitProvider
import com.lifelink.app.data.remote.SupabaseStorageApiFactory
import com.lifelink.app.data.realtime.ChatRealtimeClient
import com.lifelink.app.data.repository.ChatAttachmentNetworkDependencies
import com.lifelink.app.data.repository.ChatAttachmentRepositoryImpl
import com.lifelink.app.data.repository.runCatchingCancellable
import com.lifelink.app.data.repository.ChatAttachmentUploadDependencies
import com.lifelink.app.data.repository.DonorProfileRepositoryImpl
import com.lifelink.app.data.repository.DonorRepositoryImpl
import com.lifelink.app.data.repository.EmergencyRequestRepositoryImpl
import com.lifelink.app.data.repository.LifeLinkAccountContainer
import com.lifelink.app.data.repository.PrivacyRepositoryImpl
import com.lifelink.app.data.repository.UpdatesRepository
import com.lifelink.app.data.repository.chatAttachmentCacheDirectory
import com.lifelink.app.data.repository.chatAttachmentStagingDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit

private const val DONOR_PRESENCE_INTERVAL_MILLIS = 5 * 60 * 1000L
private const val MIN_DONOR_LOCATION_PRECISION_METERS = 1
private const val MAX_DONOR_LOCATION_PRECISION_METERS = 10_000

class LifeLinkApplication : Application() {
    private val applicationScope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
            DebugFileLogger.error("application-coroutine", "Unhandled application coroutine exception", throwable)
        },
    )
    lateinit var authRepository: SupabaseAuthRepository
        private set

    internal var chatRealtimeClient: ChatRealtimeClient? = null
        private set

    private val accountData = AccountDataCoordinator { authRepository.session.value?.userId }
    private var startedActivityCount = 0
    private var donorPresenceJob: Job? = null

    internal fun launchAccountWrite(ownerId: String, block: suspend () -> Unit) =
        applicationScope.launch { accountData.runForOwner(ownerId, block) }

    internal fun enqueueNotificationInboxSync(ownerId: String) {
        if (ownerId.isBlank()) return
        val work = OneTimeWorkRequestBuilder<NotificationInboxSyncWorker>()
            .setInputData(workDataOf(NotificationInboxSyncWorker.OWNER_ID to ownerId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag("lifelink-account-$ownerId")
            .build()
        applicationScope.launch {
            WorkManager.getInstance(this@LifeLinkApplication).enqueueUniqueWork(
                "lifelink-notification-inbox-sync-$ownerId",
                ExistingWorkPolicy.KEEP,
                work,
            ).await()
        }
    }

    internal fun enqueueIncomingPushNotification(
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
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .addTag("lifelink-account-$ownerId")
            .build()
        applicationScope.launch {
            WorkManager.getInstance(this@LifeLinkApplication).enqueueUniqueWork(
                "lifelink-notification-$ownerId-$eventId",
                ExistingWorkPolicy.KEEP,
                work,
            ).await()
        }
    }

    internal fun enqueuePushTokenRegistration(ownerId: String, token: String) {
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
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag("lifelink-account-$ownerId")
            .build()
        launchAccountWrite(ownerId) {
            // Finish scheduling under the cleanup lock before sign-out can cancel this work.
            WorkManager.getInstance(this@LifeLinkApplication).enqueueUniqueWork(
                "lifelink-push-token-$ownerId",
                ExistingWorkPolicy.REPLACE,
                work,
            ).await()
        }
    }

    // Catch unexpected JSON/provider runtime failures at this background boundary.
    // Cancellation is rethrown below; other failures must not terminate the app process.
    @Suppress("TooGenericExceptionCaught")
    private fun startDonorPresenceHeartbeat() {
        if (donorPresenceJob?.isActive == true) return
        donorPresenceJob = applicationScope.launch {
            while (isActive) {
                try {
                    refreshDonorPresenceIfEligible()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // Malformed API responses and provider failures must not crash the app or
                    // leak exception messages into logcat/downloadable diagnostics.
                    val message = "Donor presence refresh failed (${error.javaClass.simpleName}); it will retry."
                    Log.w("LifeLinkPresence", message)
                    DebugFileLogger.warning("donor-presence", message)
                }
                delay(DONOR_PRESENCE_INTERVAL_MILLIS)
            }
        }
    }

    private fun stopDonorPresenceHeartbeat() {
        donorPresenceJob?.cancel()
        donorPresenceJob = null
    }

    private suspend fun refreshDonorPresenceIfEligible() {
        val session = authRepository.session.value ?: return
        if (
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        refreshDonorPresenceForAccount(session.userId)
    }

    private suspend fun refreshDonorPresenceForAccount(ownerId: String) {
        val api = accountContainer(ownerId).api
        val profileResponse = api.getDonorProfileMe()
        when {
            profileResponse.code() == HttpURLConnection.HTTP_NOT_FOUND ->
                refreshLegacyDonorPresence(ownerId)
            !profileResponse.isSuccessful ->
                logPresenceFailure("Donor profile refresh returned HTTP ${profileResponse.code()}.")
            else -> profileResponse.body()?.let { profile ->
                refreshPresenceIfEligible(
                    verified = profile.verified,
                    availability = profile.availabilityStatus,
                ) { request -> api.recordDonorPresence(request) }
            } ?: logPresenceFailure("Donor profile refresh returned an empty response.")
        }
    }

    private suspend fun refreshLegacyDonorPresence(ownerId: String) {
        val api = accountContainer(ownerId).api
        val profileResponse = api.getDonorProfile(ownerId)
        when {
            !profileResponse.isSuccessful ->
                logPresenceFailure("Legacy donor profile refresh returned HTTP ${profileResponse.code()}.")
            else -> profileResponse.body()?.let { profile ->
                refreshPresenceIfEligible(
                    verified = profile.verified,
                    availability = profile.availability,
                ) { request -> api.recordLegacyDonorPresence(ownerId, request) }
            } ?: logPresenceFailure("Legacy donor profile refresh returned an empty response.")
        }
    }

    private suspend fun refreshPresenceIfEligible(
        verified: Boolean,
        availability: String,
        recordPresence: suspend (DonorPresenceRequest) -> retrofit2.Response<*>,
    ) {
        if (!shouldRefreshDonorPresence(verified, availability)) return
        val request = capturePresenceRequest() ?: return
        val response = recordPresence(request)
        if (!response.isSuccessful) {
            logPresenceFailure("Donor presence update returned HTTP ${response.code()}.")
        }
    }

    private suspend fun capturePresenceRequest(): DonorPresenceRequest? {
        val location = (LocationProvider(this).currentLocationResult() as? LocationCaptureResult.Success)
            ?.location ?: return null
        return DonorPresenceRequest(
            latitude = location.latitude,
            longitude = location.longitude,
            precisionMeters = location.precisionMeters.coerceIn(
                MIN_DONOR_LOCATION_PRECISION_METERS,
                MAX_DONOR_LOCATION_PRECISION_METERS,
            ),
            provider = location.provider,
        )
    }

    private fun logPresenceFailure(message: String) {
        Log.w("LifeLinkPresence", message)
        DebugFileLogger.warning("donor-presence", message)
    }

    private suspend fun clearLocalAccountData(ownerId: String) = accountData.cleanup {
        WorkManager.getInstance(this).cancelAllWorkByTag("lifelink-account-$ownerId").await()
        // Remove only this account's tagged lock-screen entries during account replacement.
        LifeLinkNotifications.cancelForAccount(this, ownerId)
        LifeLinkDatabase.getInstance(this).clearLocalAccountData(ownerId)
        chatAttachmentCacheDirectory(this, ownerId).deleteRecursively()
        chatAttachmentStagingDirectory(this, ownerId).deleteRecursively()
    }

    private fun initializeChatRealtimeClient() {
        chatRealtimeClient = if (BuildConfig.LIFELINK_FAKE_BACKEND) {
            null
        } else {
            ChatRealtimeClient(
                supabaseUrl = BuildConfig.SUPABASE_URL,
                publishableKey = BuildConfig.SUPABASE_PUBLISHABLE_KEY,
                sessionFlow = authRepository.session,
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        DemoBackendRuntime.startIfEnabled(this)
        DebugFileLogger.install(this)
        LifeLinkNotifications.createChannels(this)
        authRepository = SupabaseAuthRepository(
            AuthSessionStore(this) { ownerId ->
                // Session removal triggers cleanup even when no Activity is composed.
                applicationScope.launch { clearLocalAccountData(ownerId) }
            },
            revokePushRegistration = { activeSession ->
                // Stop queued sends/uploads before pruning this account's unsent remote images.
                WorkManager.getInstance(this).cancelAllWorkByTag(
                    "lifelink-account-${activeSession.userId}",
                ).await()
                val cleanupAttempt = runCatchingCancellable {
                    accountContainer(activeSession.userId)
                        .chatAttachmentRepository
                        .cleanupPendingUnsentAttachments()
                }
                val attachmentCleanupFailure = cleanupAttempt.fold(
                    onSuccess = { it.exceptionOrNull() },
                    onFailure = { it },
                )

                // Device-token revocation still runs when a private attachment could not be pruned.
                val deviceToken = FirebaseMessaging.getInstance().token.await()
                val response = RetrofitProvider.create(
                    tokenProvider = { activeSession.accessToken },
                    onUnauthorized = { authRepository.refreshAccessToken() },
                ).unregisterPushToken(PushTokenRequest(deviceToken))
                if (!response.isSuccessful) {
                    val failure = IOException("Push registration revocation returned HTTP ${response.code()}.")
                    attachmentCleanupFailure?.let(failure::addSuppressed)
                    throw failure
                }
                attachmentCleanupFailure?.let {
                    throw IOException("Some unsent chat images could not be removed before sign-out.", it)
                }
            },
        )
        initializeChatRealtimeClient()
        applicationScope.launch {
            // Resume staged attachment uploads after the account session is restored.
            authRepository.session
                .map { it?.userId }
                .distinctUntilChanged()
                .collect { ownerId ->
                    ownerId?.let { enqueueChatAttachmentRecovery(this@LifeLinkApplication, it) }
                }
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedActivityCount += 1
                if (startedActivityCount == 1 && !BuildConfig.LIFELINK_FAKE_BACKEND) startDonorPresenceHeartbeat()
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivityCount = (startedActivityCount - 1).coerceAtLeast(0)
                if (startedActivityCount == 0) stopDonorPresenceHeartbeat()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        applicationScope.launch {
            // Warm the public health endpoint without binding startup work to an account.
            runCatching { RetrofitProvider.create(tokenProvider = { null }).health() }
        }
    }

    fun accountContainer(ownerId: String): LifeLinkAccountContainer {
        require(ownerId.isNotBlank())
        val sessionIdentity = accountSessionIdentity(ownerId)
        val database = LifeLinkDatabase.getInstance(this)
        val workManager = WorkManager.getInstance(this)
        val api = createAccountApi(ownerId, sessionIdentity)
        val chatOutbox = ChatOutboxRepository(ownerId, database.chatOutboxDao(), workManager)
        val chatAttachments = createChatAttachmentRepository(
            ownerId,
            sessionIdentity,
            database,
            api,
            chatOutbox,
        )
        return LifeLinkAccountContainer(
            api = api,
            emergencyRequestRepository = createEmergencyRequestRepository(ownerId, database, api, workManager),
            donorRepository = DonorRepositoryImpl(database.donorDao(), api, { ownerId }),
            donorProfileRepository = DonorProfileRepositoryImpl(api),
            updatesRepository = UpdatesRepository(database.updateDao(), ownerId, api),
            privacyRepository = PrivacyRepositoryImpl(api, { ownerId }),
            chatOutboxRepository = chatOutbox,
            chatAttachmentRepository = chatAttachments,
        )
    }

    private fun accountSessionIdentity(ownerId: String): String =
        authRepository.session.value
            ?.takeIf { it.userId == ownerId }
            ?.sessionIdentity
            ?: throw IOException("The signed-in account has changed.")

    private fun createAccountApi(ownerId: String, sessionIdentity: String): LifeLinkApi =
        RetrofitProvider.create(
            tokenProvider = {
                authRepository.session.value
                    ?.takeIf { matchesAccountSession(ownerId, sessionIdentity, it) }
                    ?.accessToken
                    ?: throw IOException("The signed-in account has changed.")
            },
            onUnauthorized = {
                if (matchesAccountSession(ownerId, sessionIdentity, authRepository.session.value)) {
                    authRepository.refreshAccessToken()
                        ?.takeIf {
                            matchesAccountSession(ownerId, sessionIdentity, authRepository.session.value)
                        }
                } else {
                    null
                }
            },
        )

    private fun createChatAttachmentRepository(
        ownerId: String,
        sessionIdentity: String,
        database: LifeLinkDatabase,
        api: LifeLinkApi,
        chatOutbox: ChatOutboxRepository,
    ): ChatAttachmentRepositoryImpl {
        val storageApi = SupabaseStorageApiFactory.create(BuildConfig.SUPABASE_URL)
        return ChatAttachmentRepositoryImpl(
            network = ChatAttachmentNetworkDependencies(
                context = this,
                api = api,
                storageApi = storageApi,
                publishableKey = BuildConfig.SUPABASE_PUBLISHABLE_KEY,
                accessTokenProvider = {
                    authRepository.session.value
                        ?.takeIf { matchesAccountSession(ownerId, sessionIdentity, it) }
                        ?.accessToken
                },
            ),
            upload = ChatAttachmentUploadDependencies(
                ownerId = ownerId,
                journalDao = database.chatAttachmentUploadJournalDao(),
                chatOutbox = chatOutbox,
                runAccountWrite = { block -> executeAccountWrite(ownerId, sessionIdentity, block) },
            ),
        )
    }

    internal suspend fun runForActiveAccount(
        ownerId: String,
        block: suspend () -> Unit,
    ): Boolean {
        val sessionIdentity = authRepository.session.value
            ?.takeIf { it.userId == ownerId }
            ?.sessionIdentity
            ?: return false
        return executeAccountWrite(ownerId, sessionIdentity, block)
    }

    internal suspend fun registerPushTokenForAccount(
        ownerId: String,
        token: String,
    ): retrofit2.Response<Unit>? {
        val sessionIdentity = authRepository.session.value
            ?.takeIf { it.userId == ownerId }
            ?.sessionIdentity
            ?: return null
        var response: retrofit2.Response<Unit>? = null
        val executed = executeAccountWrite(ownerId, sessionIdentity) {
            response = accountContainer(ownerId).api.registerPushToken(PushTokenRequest(token))
        }
        return response.takeIf { executed }
    }

    private suspend fun executeAccountWrite(
        ownerId: String,
        sessionIdentity: String,
        block: suspend () -> Unit,
    ): Boolean {
        var executed = false
        accountData.runForOwner(ownerId) {
            if (matchesAccountSession(ownerId, sessionIdentity, authRepository.session.value)) {
                block()
                executed = true
            }
        }
        return executed
    }

    private fun createEmergencyRequestRepository(
        ownerId: String,
        database: LifeLinkDatabase,
        api: LifeLinkApi,
        workManager: WorkManager,
    ): EmergencyRequestRepositoryImpl = EmergencyRequestRepositoryImpl(
        draftDao = database.emergencyRequestDraftDao(),
        pendingSubmissionDao = database.pendingSubmissionDao(),
        activeRequestDao = database.activeRequestDao(),
        api = api,
        workManager = workManager,
        requesterIdProvider = { ownerId },
        networkAvailable = {
            val connectivity = getSystemService(ConnectivityManager::class.java)
            connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
                ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        },
    )

}
