package com.lifelink.app.core.auth

import android.net.Uri
import com.google.gson.annotations.SerializedName
import com.lifelink.app.BuildConfig
import com.lifelink.app.core.legal.LIFELINK_PRIVACY_VERSION
import com.lifelink.app.core.legal.LIFELINK_TERMS_VERSION
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Query

private const val MIN_PHONE_OTP_LENGTH = 4
private const val MAX_PHONE_OTP_LENGTH = 10

class PushRegistrationRevocationException(cause: Throwable) :
    IllegalStateException("You are signed out, but this device notification registration could not be revoked.", cause)

class SupabaseAuthRepository(
    private val sessionStore: AuthSessionStore,
    baseUrl: String = BuildConfig.SUPABASE_URL,
    private val publishableKey: String = BuildConfig.SUPABASE_PUBLISHABLE_KEY,
    private val revokePushRegistration: suspend (AuthSession) -> Unit = {},
) {
    private val refreshMutex = Mutex()
    private val _sessionExpired = MutableStateFlow(false)
    val sessionExpired = _sessionExpired.asStateFlow()
    private val api: SupabaseAuthApi? =
        baseUrl.takeIf { it.isNotBlank() }?.let { baseUrl ->
            Retrofit
                .Builder()
                .baseUrl(if (baseUrl.endsWith('/')) baseUrl else "$baseUrl/")
                .client(OkHttpClient.Builder().build())
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(SupabaseAuthApi::class.java)
        }

    val session = sessionStore.session

    /**
     * Registers an account with the current privacy and terms versions and a client acceptance timestamp
     * in milliseconds since the Unix epoch, sent as a string in user metadata.
     *
     * The caller must obtain agreement before invoking this method. Returns the authentication result,
     * which may require email confirmation, and persists a session when Supabase supplies one.
     * Configuration, HTTP, response-decoding, and session-storage errors are returned as failures.
     * Coroutine cancellation can still propagate to the caller.
     */
    suspend fun signUp(displayName: String, phone: String, email: String, password: String): Result<AuthResult> =
        authenticate {
            api?.signUp(
                publishableKey,
                AuthRequest(
                    email = email,
                    password = password,
                    data =
                    mapOf(
                        "privacy_policy_version" to LIFELINK_PRIVACY_VERSION,
                        "terms_version" to LIFELINK_TERMS_VERSION,
                        "accepted_at_epoch_ms" to System.currentTimeMillis().toString(),
                        "display_name" to displayName.trim(),
                        "phone_number" to phone.trim(),
                    ),
                ),
                SIGNUP_REDIRECT_URI,
            )
                ?: error("Supabase URL is not configured")
        }

    suspend fun signIn(email: String, password: String): Result<AuthResult> =
        authenticate {
            api?.signIn(publishableKey, AuthRequest(email, password))
                ?: error("Supabase URL is not configured")
        }

    suspend fun requestPhoneVerification(phone: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            cancellableResult {
                val normalizedPhone = phone.trim()
                require(E164_PHONE_PATTERN.matches(normalizedPhone)) {
                    "Enter a phone number in international format, such as +639171234567."
                }
                if (publishableKey.isBlank()) error("Add the Supabase URL and publishable key to the Android build")
                val current = sessionStore.session.value ?: error("Sign in again before verifying your phone.")
                val authApi = api ?: error("Supabase URL is not configured")
                var token = current.accessToken
                val alreadyLinked = current.phoneLinked && current.phone == normalizedPhone
                suspend fun send(): Response<*> =
                    if (alreadyLinked) {
                        authApi.resend(
                            publishableKey,
                            ResendRequest(type = "phone_change", phone = normalizedPhone),
                        )
                    } else {
                        authApi.updatePhone(
                            publishableKey,
                            "Bearer $token",
                            PhoneUpdateRequest(normalizedPhone),
                        )
                    }
                var response = send()
                if (response.code() == 401) {
                    token = refreshAccessToken()
                        ?.takeIf { sessionStore.session.value?.userId == current.userId }
                        ?: error("Your session expired. Please sign in again and retry.")
                    response = send()
                }
                require(sessionStore.session.value?.userId == current.userId) {
                    "Your signed-in account changed. Please try again."
                }
                if (!response.isSuccessful) {
                    error(readableAuthError(response.errorBody()?.string().orEmpty(), response.code()))
                }
                if (!alreadyLinked) {
                    val latest = sessionStore.session.value
                        ?.takeIf { it.userId == current.userId }
                        ?: error("Your signed-in account changed. Please try again.")
                    sessionStore.replace(
                        latest,
                        latest.copy(
                            phone = normalizedPhone,
                            phoneLinked = true,
                            phoneVerificationRequired = true,
                        ),
                    )
                }
            }
        }

    suspend fun verifyPhone(phone: String, token: String): Result<AuthSession> =
        withContext(Dispatchers.IO) {
            cancellableResult {
                val normalizedPhone = phone.trim()
                val code = token.trim()
                require(E164_PHONE_PATTERN.matches(normalizedPhone)) {
                    "Enter a phone number in international format, such as +639171234567."
                }
                require(
                    code.length in MIN_PHONE_OTP_LENGTH..MAX_PHONE_OTP_LENGTH &&
                        code.all(Char::isDigit),
                ) {
                    "Enter the verification code from your SMS."
                }
                if (publishableKey.isBlank()) error("Add the Supabase URL and publishable key to the Android build")
                val current = sessionStore.session.value ?: error("Sign in again before verifying your phone.")
                val authApi = api ?: error("Supabase URL is not configured")
                val response = authApi.verifyPhone(
                    publishableKey,
                    PhoneVerifyRequest(type = "phone_change", phone = normalizedPhone, token = code),
                )
                if (!response.isSuccessful) {
                    error(readableAuthError(response.errorBody()?.string().orEmpty(), response.code()))
                }
                require(sessionStore.session.value?.sessionIdentity == current.sessionIdentity) {
                    "Your signed-in session changed. Please sign in again."
                }
                val body = response.body() ?: error("Supabase returned an empty phone-verification response")
                val user = body.user ?: error("Supabase did not return the verified account")
                require(user.id == current.userId) {
                    "This verification code belongs to a different account. Please sign in again."
                }
                require(!user.phoneConfirmedAt.isNullOrBlank()) {
                    "Supabase has not confirmed this phone number yet. Check the code and try again."
                }
                val verifiedToken = body.accessToken?.takeIf { it.isNotBlank() }
                    ?: error("Supabase did not return a verified session. Please sign in again.")
                AuthSession(
                    accessToken = verifiedToken,
                    refreshToken = body.refreshToken?.takeIf { it.isNotBlank() } ?: current.refreshToken,
                    userId = user.id,
                    email = user.email ?: current.email,
                    displayName = user.userMetadata?.get("display_name")?.takeIf { it.isNotBlank() }
                        ?: current.displayName,
                    phone = user.phone?.takeIf { it.isNotBlank() } ?: normalizedPhone,
                    phoneLinked = true,
                    phoneVerificationRequired = true,
                    phoneVerified = true,
                ).also {
                    sessionStore.save(it)
                    _sessionExpired.value = false
                }
            }
        }

    suspend fun requestPasswordReset(email: String): Result<Unit> =
        simpleAuthAction {
            api?.recover(publishableKey, RECOVERY_REDIRECT_URI, PasswordRecoveryRequest(email))
                ?: error("Supabase URL is not configured")
        }

    suspend fun completeEmailConfirmation(callback: AuthCallback): Result<AuthSession> =
        withContext(Dispatchers.IO) {
            cancellableResult {
                val response =
                    api?.getUser(
                        publishableKey,
                        "Bearer ${callback.accessToken}",
                    ) ?: error("Supabase URL is not configured")
                if (!response.isSuccessful) error("Email confirmation could not be completed. Please sign in.")
                val user = response.body() ?: error("Supabase returned an empty account")
                val existingSession = sessionStore.session.value
                if (callback.kind == AuthCallbackKind.EMAIL_CHANGE && existingSession != null) {
                    require(existingSession.userId == user.id) {
                        "This email confirmation belongs to a different signed-in account. " +
                            "Sign in to the account that requested the change and retry."
                    }
                }
                AuthSession(
                    accessToken = callback.accessToken,
                    refreshToken = callback.refreshToken.orEmpty(),
                    userId = user.id,
                    email = user.email.orEmpty(),
                    displayName = user.userMetadata?.get("display_name").orEmpty(),
                    phone = user.phone?.takeIf { it.isNotBlank() }
                        ?: user.userMetadata?.get("phone_number").orEmpty(),
                    phoneLinked = !user.phone.isNullOrBlank(),
                    phoneVerificationRequired = user.requiresPhoneVerification(),
                    phoneVerified = !user.phoneConfirmedAt.isNullOrBlank(),
                ).also {
                    sessionStore.save(it)
                    _sessionExpired.value = false
                }
            }
        }

    fun parseAuthCallback(uri: Uri): Result<AuthCallback> =
        runCatching {
            require(uri.scheme == "lifelink" && uri.host == "auth") { "This is not a LifeLink authentication link." }
            val type = uri.getQueryParameter("type") ?: uri.getFragmentParameter("type")
            val accessToken = uri.getQueryParameter("access_token") ?: uri.getFragmentParameter("access_token")
            val path = uri.path.orEmpty().trimEnd('/')
            if (path == "/email-change") {
                val message = uri.getQueryParameter("message") ?: uri.getFragmentParameter("message")
                if (message?.replace("+", " ") == EMAIL_CHANGE_FIRST_CONFIRMATION_MESSAGE) {
                    return@runCatching AuthCallback(
                        kind = AuthCallbackKind.EMAIL_CHANGE_PENDING,
                        email = null,
                        accessToken = "",
                        refreshToken = null,
                    )
                }
                require(type == "email_change") { "This link is not an email-change confirmation link." }
            }
            require(!accessToken.isNullOrBlank()) { "The authentication link is missing its confirmation token." }
            val kind =
                when (path) {
                    "/recovery" -> {
                        require(type == "recovery") { "This link is not a password-reset link." }
                        AuthCallbackKind.RECOVERY
                    }
                    "/confirm" -> {
                        require(type == "signup" || type == "email") { "This link is not an account-confirmation link." }
                        AuthCallbackKind.CONFIRMATION
                    }
                    "/email-change" -> AuthCallbackKind.EMAIL_CHANGE
                    else -> error("This LifeLink authentication link is no longer supported.")
                }
            AuthCallback(
                kind = kind,
                email = uri.getQueryParameter("email"),
                accessToken = accessToken,
                refreshToken = uri.getQueryParameter("refresh_token") ?: uri.getFragmentParameter("refresh_token"),
            )
        }

    suspend fun requestEmailChange(userId: String, accessToken: String, email: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            cancellableResult {
                require(userId.isNotBlank()) { "Sign in again before changing your email." }
                require(accessToken.isNotBlank()) { "Sign in again before changing your email." }
                require(EMAIL_PATTERN.matches(email.trim())) { "Enter a valid email address." }
                if (publishableKey.isBlank()) error("Add the Supabase URL and publishable key to the Android build")
                val currentSession = sessionStore.session.value
                    ?.takeIf { it.userId == userId }
                    ?: error("Your signed-in account changed. Please try again.")
                require(email.trim().lowercase() != currentSession.email.trim().lowercase()) {
                    "That email address is already on this account."
                }
                val authApi = api ?: error("Supabase URL is not configured")
                var token = currentSession.accessToken.ifBlank { accessToken }
                var response = authApi.updateEmail(
                    publishableKey,
                    "Bearer $token",
                    EmailUpdateRequest(email.trim()),
                    EMAIL_CHANGE_REDIRECT_URI,
                )
                if (response.code() == 401) {
                    token = refreshAccessToken()
                        ?.takeIf { sessionStore.session.value?.userId == userId }
                        ?: error("Your session expired. Please sign in again and retry.")
                    response = authApi.updateEmail(
                        publishableKey,
                        "Bearer $token",
                        EmailUpdateRequest(email.trim()),
                        EMAIL_CHANGE_REDIRECT_URI,
                    )
                }
                require(sessionStore.session.value?.userId == userId) {
                    "Your signed-in account changed. Please try again."
                }
                if (!response.isSuccessful) {
                    error(readableAuthError(response.errorBody()?.string().orEmpty(), response.code()))
                }
            }
        }

    suspend fun changePassword(userId: String, currentPassword: String, newPassword: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            cancellableResult {
                require(userId.isNotBlank()) { "Sign in again before changing your password." }
                require(currentPassword.isNotBlank()) { "Enter your current password." }
                require(newPassword.length >= MIN_PASSWORD_LENGTH) { "Use a password with at least 6 characters." }
                require(newPassword != currentPassword) { "Choose a new password that differs from your current password." }
                val currentSession = sessionStore.session.value
                    ?.takeIf { it.userId == userId }
                    ?: error("Your signed-in account changed. Please try again.")
                require(currentSession.email.isNotBlank()) {
                    "Your account email is unavailable. Sign in again before changing your password."
                }
                if (publishableKey.isBlank()) error("Add the Supabase URL and publishable key to the Android build")
                val authApi = api ?: error("Supabase URL is not configured")
                val verification = authApi.signIn(
                    publishableKey,
                    AuthRequest(currentSession.email, currentPassword),
                )
                if (!verification.isSuccessful) {
                    error(readableAuthError(verification.errorBody()?.string().orEmpty(), verification.code()))
                }
                val verified = verification.body() ?: error("Supabase returned an empty sign-in response")
                require(verified.user?.id == userId) {
                    "The current password did not verify this signed-in account."
                }
                val verifiedToken = verified.accessToken?.takeIf { it.isNotBlank() }
                    ?: error("Supabase did not return a verified session. Please sign in again.")
                require(sessionStore.session.value?.sessionIdentity == currentSession.sessionIdentity) {
                    "Your signed-in session changed. Please sign in again."
                }
                val response = authApi.updateUser(
                    publishableKey,
                    "Bearer $verifiedToken",
                    PasswordUpdateRequest(newPassword),
                )
                if (!response.isSuccessful) {
                    error(readableAuthError(response.errorBody()?.string().orEmpty(), response.code()))
                }
                // Supabase has committed the password change at this point. A concurrent
                // refresh or same-user re-login must not turn that success into failure
                // or overwrite the newer local session with the reauthentication response.
                Unit
            }
        }

    suspend fun updatePassword(accessToken: String, password: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            cancellableResult {
                if (publishableKey.isBlank()) error("Add the Supabase URL and publishable key to the Android build")
                val response =
                    api?.updateUser(
                        publishableKey,
                        "Bearer $accessToken",
                        PasswordUpdateRequest(password),
                    ) ?: error("Supabase URL is not configured")
                if (!response.isSuccessful) error(readableAuthError(response.errorBody()?.string().orEmpty(), response.code()))
            }
        }

    suspend fun resendConfirmation(email: String): Result<Unit> =
        simpleAuthAction {
            api?.resend(publishableKey, ResendRequest("signup", email), SIGNUP_REDIRECT_URI)
                ?: error("Supabase URL is not configured")
        }

    suspend fun refreshAccessToken(): String? =
        withContext(Dispatchers.IO) {
            val requestedSession = sessionStore.session.value ?: return@withContext null
            refreshMutex.withLock {
                val current = sessionStore.session.value ?: return@withLock null
                if (current != requestedSession) {
                    return@withLock current.accessToken.takeIf { current.userId == requestedSession.userId }
                }
                if (current.refreshToken.isBlank()) return@withLock null
                try {
                    val response =
                        api?.refresh(publishableKey, RefreshRequest(current.refreshToken))
                            ?: return@withLock null
                    if (sessionStore.session.value != current) return@withLock null
                    if (!response.isSuccessful) {
                        if (response.code() == 400 || response.code() == 401 || response.code() == 403) {
                            if (sessionStore.replace(current, null)) _sessionExpired.value = true
                        }
                        return@withLock null
                    }
                    val body = response.body() ?: return@withLock null
                    val accessToken = body.accessToken?.takeIf { it.isNotBlank() } ?: return@withLock null
                    if (body.user != null && body.user.id != current.userId) return@withLock null
                    val refreshed =
                        current.copy(
                            accessToken = accessToken,
                            refreshToken = body.refreshToken?.takeIf { it.isNotBlank() } ?: current.refreshToken,
                            email = body.user?.email ?: current.email,
                            displayName = body.user?.userMetadata?.get("display_name")
                                ?.takeIf { it.isNotBlank() } ?: current.displayName,
                            phone = body.user?.phone?.takeIf { it.isNotBlank() } ?: current.phone,
                            phoneLinked = body.user?.phone?.isNotBlank() ?: current.phoneLinked,
                            phoneVerified = body.user?.phoneConfirmedAt?.let { it.isNotBlank() } ?: current.phoneVerified,
                        )
                    accessToken.takeIf { sessionStore.replace(current, refreshed) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: java.io.IOException) {
                    null
                }
            }
        }

    @Suppress("TooGenericExceptionCaught")
    suspend fun signOut(): Result<Unit> {
        val activeSession = sessionStore.session.value
        if (activeSession == null) return Result.success(Unit)
        var sessionForSignOut = activeSession
        return try {
            withContext(Dispatchers.IO) {
                var pushRevocationFailure: Throwable? = null
                try {
                    try {
                        revokePushRegistration(activeSession)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        pushRevocationFailure = error
                    }
                } finally {
                    // Keep the session available during revocation so an expired access
                    // token can be refreshed. Use its refreshed token for Supabase logout.
                    sessionForSignOut = sessionStore.session.value
                        ?.takeIf { it.sessionIdentity == activeSession.sessionIdentity }
                        ?: activeSession
                    // Identity survives refreshes but changes on a new sign-in, even
                    // when the same account signs in again. Never clear that new session.
                    sessionStore.replace(sessionForSignOut, null)
                }
                try {
                    val response = api?.signOut(
                        publishableKey,
                        "Bearer ${sessionForSignOut.accessToken}",
                        "local",
                    ) ?: error("Supabase URL is not configured")
                    if (!response.isSuccessful) {
                        error(readableAuthError(response.errorBody()?.string().orEmpty(), response.code()))
                    }
                    if (pushRevocationFailure != null) {
                        Result.failure(PushRegistrationRevocationException(pushRevocationFailure))
                    } else {
                        Result.success(Unit)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.failure(error)
                }
            }
        } finally {
            // Also clear on cancellation, but never erase a session saved by a newer sign-in.
            sessionStore.replace(sessionForSignOut, null)
        }
    }

    private suspend fun authenticate(call: suspend () -> Response<SupabaseAuthResponse>): Result<AuthResult> =
        withContext(Dispatchers.IO) {
            cancellableResult {
                if (publishableKey.isBlank()) {
                    error("Add the Supabase URL and publishable key to the Android build")
                }
                val response = call()
                if (!response.isSuccessful) {
                    error(readableAuthError(response.errorBody()?.string().orEmpty(), response.code()))
                }
                val body = response.body() ?: error("Supabase returned an empty response")
                val user = body.user
                val accessToken = body.accessToken?.takeIf { it.isNotBlank() }
                if (user == null || accessToken == null) {
                    AuthResult.EmailConfirmationRequired
                } else {
                    val newSession = AuthSession(
                        accessToken = accessToken,
                        refreshToken = body.refreshToken.orEmpty(),
                        userId = user.id,
                        email = user.email.orEmpty(),
                        displayName = user.userMetadata?.get("display_name").orEmpty(),
                        phone = user.phone?.takeIf { it.isNotBlank() }
                            ?: user.userMetadata?.get("phone_number").orEmpty(),
                        phoneLinked = !user.phone.isNullOrBlank(),
                        phoneVerificationRequired = user.requiresPhoneVerification(),
                        phoneVerified = !user.phoneConfirmedAt.isNullOrBlank(),
                    )
                    sessionStore.save(newSession)
                    _sessionExpired.value = false
                    if (newSession.phoneVerificationRequired && !newSession.phoneVerified) {
                        AuthResult.PhoneVerificationRequired(sessionStore.session.value!!)
                    } else {
                        AuthResult.SignedIn(sessionStore.session.value!!)
                    }
                }
            }
        }

    @Suppress("TooGenericExceptionCaught") // Normalize API and secure-store failures while allowing coroutine cancellation to propagate.
    private suspend fun <T> cancellableResult(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }

    private suspend fun simpleAuthAction(call: suspend () -> Response<Unit>): Result<Unit> =
        withContext(Dispatchers.IO) {
            cancellableResult {
                if (publishableKey.isBlank()) error("Add the Supabase URL and publishable key to the Android build")
                val response = call()
                if (!response.isSuccessful) error(readableAuthError(response.errorBody()?.string().orEmpty(), response.code()))
            }
        }

    private fun readableAuthError(raw: String, statusCode: Int): String {
        val message =
            Regex("\\\"msg\\\"\\s*:\\s*\\\"([^\\\"]+)").find(raw)?.groupValues?.get(1)
                ?: Regex("\\\"message\\\"\\s*:\\s*\\\"([^\\\"]+)").find(raw)?.groupValues?.get(1)
        return when {
            statusCode == 429 -> "Too many attempts. Please wait a few minutes and try again."
            message?.contains("sms", ignoreCase = true) == true &&
                (message.contains("provider", ignoreCase = true) || message.contains("not configured", ignoreCase = true)) ->
                "Phone verification is not available yet because the SMS provider is not configured for LifeLink. Please try again later."
            message?.contains("already registered", ignoreCase = true) == true -> "This email already has an account. Select Sign in."
            message?.contains("api key", ignoreCase = true) == true || message?.contains("apikey", ignoreCase = true) == true ->
                "LifeLink could not authenticate with Supabase. Check the Supabase URL and publishable key in local.properties."
            message?.contains("email", ignoreCase = true) == true && message.contains("invalid", ignoreCase = true) ->
                "Please enter a valid email address."
            else -> message ?: "Authentication failed ($statusCode). Please try again."
        }
    }

    private fun Uri.getFragmentParameter(name: String): String? =
        fragment
            ?.split('&')
            ?.mapNotNull { part -> part.split('=', limit = 2).takeIf { it.size == 2 } }
            ?.firstOrNull { it[0] == name }
            ?.get(1)
            ?.let(Uri::decode)

    private companion object {
        const val RECOVERY_REDIRECT_URI = "lifelink://auth/recovery"
        const val SIGNUP_REDIRECT_URI = "lifelink://auth/confirm"
        const val EMAIL_CHANGE_REDIRECT_URI = "lifelink://auth/email-change"
        const val EMAIL_CHANGE_FIRST_CONFIRMATION_MESSAGE =
            "Confirmation link accepted. Please proceed to confirm link sent to the other email"
        const val MIN_PASSWORD_LENGTH = 6
        const val MIN_PHONE_OTP_LENGTH = 4
        const val MAX_PHONE_OTP_LENGTH = 10
        val EMAIL_PATTERN = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")
        val E164_PHONE_PATTERN = Regex("^\\+[1-9]\\d{7,14}$")
    }
}

sealed interface AuthResult {
    data class SignedIn(val session: AuthSession) : AuthResult

    data object EmailConfirmationRequired : AuthResult

    data class PhoneVerificationRequired(val session: AuthSession) : AuthResult
}

private interface SupabaseAuthApi {
    @POST("auth/v1/signup")
    suspend fun signUp(
        @Header("apikey") publishableKey: String,
        @Body request: AuthRequest,
        @Query("redirect_to") redirectTo: String,
    ): Response<SupabaseAuthResponse>

    @POST("auth/v1/token")
    suspend fun signIn(
        @Header("apikey") publishableKey: String,
        @Body request: AuthRequest,
        @Query("grant_type") grantType: String = "password",
    ): Response<SupabaseAuthResponse>

    @POST("auth/v1/token")
    suspend fun refresh(
        @Header("apikey") publishableKey: String,
        @Body request: RefreshRequest,
        @Query("grant_type") grantType: String = "refresh_token",
    ): Response<SupabaseAuthResponse>

    @POST("auth/v1/recover")
    suspend fun recover(
        @Header("apikey") publishableKey: String,
        @Query("redirect_to") redirectTo: String,
        @Body request: PasswordRecoveryRequest,
    ): Response<Unit>

    @POST("auth/v1/resend")
    suspend fun resend(
        @Header("apikey") publishableKey: String,
        @Body request: ResendRequest,
        @Query("redirect_to") redirectTo: String? = null,
    ): Response<Unit>

    @PUT("auth/v1/user")
    suspend fun updatePhone(
        @Header("apikey") publishableKey: String,
        @Header("Authorization") authorization: String,
        @Body request: PhoneUpdateRequest,
    ): Response<SupabaseUser>

    @POST("auth/v1/verify")
    suspend fun verifyPhone(
        @Header("apikey") publishableKey: String,
        @Body request: PhoneVerifyRequest,
    ): Response<SupabaseAuthResponse>

    @POST("auth/v1/logout")
    suspend fun signOut(
        @Header("apikey") publishableKey: String,
        @Header("Authorization") authorization: String,
        @Query("scope") scope: String = "local",
    ): Response<Unit>

    @GET("auth/v1/user")
    suspend fun getUser(
        @Header("apikey") publishableKey: String,
        @Header("Authorization") authorization: String,
    ): Response<SupabaseUser>

    @PUT("auth/v1/user")
    suspend fun updateUser(
        @Header("apikey") publishableKey: String,
        @Header("Authorization") authorization: String,
        @Body request: PasswordUpdateRequest,
    ): Response<SupabaseUser>

    @PUT("auth/v1/user")
    suspend fun updateEmail(
        @Header("apikey") publishableKey: String,
        @Header("Authorization") authorization: String,
        @Body request: EmailUpdateRequest,
        @Query("redirect_to") redirectTo: String,
    ): Response<SupabaseUser>
}

// Every field that crosses the Supabase wire is pinned with an explicit
// @SerializedName. R8/ProGuard renames Kotlin property names in the release
// build, and Gson would then serialize the request as {"a":...,"b":...} instead
// of {"email":...,"password":...}. Supabase rejects that with "missing email or
// phone" even though the form sent a valid address. The explicit names make the
// wire contract independent of the obfuscated property names (and the
// proguard-rules.pro keep rule for this package is the second line of defence).
data class AuthRequest(
    @SerializedName("email") val email: String,
    @SerializedName("password") val password: String,
    @SerializedName("data") val data: Map<String, String>? = null,
)

data class RefreshRequest(@SerializedName("refresh_token") val refreshToken: String)

data class PasswordRecoveryRequest(@SerializedName("email") val email: String)

data class ResendRequest(
    @SerializedName("type") val type: String,
    @SerializedName("email") val email: String? = null,
    @SerializedName("phone") val phone: String? = null,
)

enum class AuthCallbackKind { RECOVERY, CONFIRMATION, EMAIL_CHANGE, EMAIL_CHANGE_PENDING }

data class AuthCallback(val kind: AuthCallbackKind, val email: String?, val accessToken: String, val refreshToken: String?)

data class PasswordUpdateRequest(@SerializedName("password") val password: String)

data class EmailUpdateRequest(@SerializedName("email") val email: String)

data class PhoneUpdateRequest(@SerializedName("phone") val phone: String)

data class PhoneVerifyRequest(
    @SerializedName("type") val type: String,
    @SerializedName("phone") val phone: String,
    @SerializedName("token") val token: String,
)

data class SupabaseAuthResponse(
    @SerializedName("access_token") val accessToken: String?,
    @SerializedName("refresh_token") val refreshToken: String?,
    @SerializedName("user") val user: SupabaseUser?,
)

data class SupabaseUser(
    @SerializedName("id") val id: String,
    @SerializedName("email") val email: String?,
    @SerializedName("phone") val phone: String? = null,
    @SerializedName("phone_confirmed_at") val phoneConfirmedAt: String? = null,
    @SerializedName("user_metadata") val userMetadata: Map<String, String>? = null,
    @SerializedName("app_metadata") val appMetadata: Map<String, Any>? = null,
)

private fun SupabaseUser.requiresPhoneVerification(): Boolean {
    val serverRequired = appMetadata
        ?.get("lifelink_phone_verification_required")
        ?.toString()
        ?.equals("true", ignoreCase = true) == true
    return serverRequired || !phone.isNullOrBlank() ||
        !userMetadata?.get("phone_number").isNullOrBlank()
}
