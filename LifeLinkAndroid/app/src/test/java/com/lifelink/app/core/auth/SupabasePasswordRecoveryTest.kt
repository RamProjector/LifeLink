package com.lifelink.app.core.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class SupabasePasswordRecoveryTest {
    private lateinit var server: MockWebServer
    private lateinit var repository: SupabaseAuthRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("lifelink_auth_secure", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("lifelink_auth", Context.MODE_PRIVATE).edit().clear().commit()
        server = MockWebServer()
        server.start()
        repository = SupabaseAuthRepository(
            sessionStore = AuthSessionStore(ApplicationProvider.getApplicationContext<Context>(), TestSessionCipher()),
            baseUrl = server.url("/").toString(),
            publishableKey = "test-publishable-key",
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun signupConfirmationResendUsesAppRedirectAndEmailBody() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200))

        val result = repository.resendConfirmation("user@example.test")

        assertTrue(result.exceptionOrNull()?.message.orEmpty(), result.isSuccess)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/auth/v1/resend", request.requestUrl?.encodedPath)
        assertEquals("lifelink://auth/confirm", request.requestUrl?.queryParameter("redirect_to"))
        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
        assertEquals("signup", body.get("type").asString)
        assertEquals("user@example.test", body.get("email").asString)
    }

    @Test
    fun resetRedirectIsSentAsQueryParameterAndEmailAsJson() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200))

        val result = repository.requestPasswordReset("user@example.test")

        assertTrue("The successful recovery response should be accepted", result.isSuccess)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/auth/v1/recover", request.requestUrl?.encodedPath)
        assertEquals("lifelink://auth/recovery", request.requestUrl?.queryParameter("redirect_to"))
        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
        assertEquals("user@example.test", body.get("email").asString)
        assertEquals(1, body.size())
    }

    @Test
    fun invalidSupabaseApiKeyIsNotReportedAsAnInvalidEmail() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"msg":"Invalid API key"}"""))

        val result = repository.requestPasswordReset("user@example.test")

        assertEquals(
            "LifeLink could not authenticate with Supabase. Check the Supabase URL and publishable key in local.properties.",
            result.exceptionOrNull()?.message,
        )
    }

    @Test
    fun emailChangeRefreshesAnExpiredSessionAndRetriesOnlyForTheSameAccount() = runBlocking {
        val store = AuthSessionStore(
            ApplicationProvider.getApplicationContext<Context>(),
            TestSessionCipher(),
        )
        val original = AuthSession("expired-token", "refresh-token", "alice", "old@example.test")
        store.save(original)
        repository = SupabaseAuthRepository(
            sessionStore = store,
            baseUrl = server.url("/").toString(),
            publishableKey = "test-publishable-key",
        )
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"msg":"JWT expired"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"fresh-token","refresh_token":"fresh-refresh","user":{"id":"alice","email":"old@example.test"}}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"alice","email":"new@example.test"}"""))

        val result = repository.requestEmailChange("alice", "caller-token", "new@example.test")

        assertTrue(result.exceptionOrNull()?.message.orEmpty(), result.isSuccess)
        val first = server.takeRequest()
        assertEquals("PUT", first.method)
        assertEquals("/auth/v1/user", first.requestUrl?.encodedPath)
        assertEquals("Bearer expired-token", first.getHeader("Authorization"))
        assertEquals("test-publishable-key", first.getHeader("apikey"))
        assertEquals("new@example.test", JsonParser.parseString(first.body.readUtf8()).asJsonObject.get("email").asString)
        assertEquals("lifelink://auth/email-change", first.requestUrl?.queryParameter("redirect_to"))

        val refresh = server.takeRequest()
        assertEquals("POST", refresh.method)
        assertEquals("/auth/v1/token", refresh.requestUrl?.encodedPath)
        assertEquals("refresh_token", refresh.requestUrl?.queryParameter("grant_type"))
        assertEquals("refresh-token", JsonParser.parseString(refresh.body.readUtf8()).asJsonObject.get("refresh_token").asString)

        val retry = server.takeRequest()
        assertEquals("PUT", retry.method)
        assertEquals("Bearer fresh-token", retry.getHeader("Authorization"))
        assertEquals("new@example.test", JsonParser.parseString(retry.body.readUtf8()).asJsonObject.get("email").asString)
        assertEquals("fresh-token", store.session.value?.accessToken)
        assertEquals("fresh-refresh", store.session.value?.refreshToken)
        assertEquals("old@example.test", store.session.value?.email)
        store.clear()
    }

    @Test
    fun passwordChangeReauthenticatesWithoutReplacingTheActiveSession() = runBlocking {
        val store = AuthSessionStore(
            ApplicationProvider.getApplicationContext<Context>(),
            TestSessionCipher(),
        )
        store.save(AuthSession("stale-token", "old-refresh", "alice", "alice@example.test"))
        repository = SupabaseAuthRepository(
            sessionStore = store,
            baseUrl = server.url("/").toString(),
            publishableKey = "test-publishable-key",
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                    {"access_token":"verified-token","refresh_token":"verified-refresh","user":{"id":"alice","email":"alice@example.test"}}
                """.trimIndent(),
            ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"alice","email":"alice@example.test"}"""))

        val result = repository.changePassword("alice", "current-password", "new-password")

        assertTrue(result.exceptionOrNull()?.message.orEmpty(), result.isSuccess)
        val verification = server.takeRequest()
        assertEquals("POST", verification.method)
        assertEquals("/auth/v1/token", verification.requestUrl?.encodedPath)
        assertEquals("password", verification.requestUrl?.queryParameter("grant_type"))
        val credentials = JsonParser.parseString(verification.body.readUtf8()).asJsonObject
        assertEquals("alice@example.test", credentials.get("email").asString)
        assertEquals("current-password", credentials.get("password").asString)

        val update = server.takeRequest()
        assertEquals("PUT", update.method)
        assertEquals("/auth/v1/user", update.requestUrl?.encodedPath)
        assertEquals("Bearer verified-token", update.getHeader("Authorization"))
        assertEquals("new-password", JsonParser.parseString(update.body.readUtf8()).asJsonObject.get("password").asString)
        assertEquals("stale-token", store.session.value?.accessToken)
        assertEquals("old-refresh", store.session.value?.refreshToken)
        store.clear()
    }

    @Test
    fun passwordChangeRefusesAReauthenticatedDifferentAccountWithoutUpdatingIt() = runBlocking {
        val store = AuthSessionStore(
            ApplicationProvider.getApplicationContext<Context>(),
            TestSessionCipher(),
        )
        store.save(AuthSession("stale-token", "old-refresh", "alice", "alice@example.test"))
        repository = SupabaseAuthRepository(
            sessionStore = store,
            baseUrl = server.url("/").toString(),
            publishableKey = "test-publishable-key",
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"bob-token","refresh_token":"bob-refresh","user":{"id":"bob","email":"bob@example.test"}}""",
            ),
        )

        val result = repository.changePassword("alice", "current-password", "new-password")

        assertEquals("The current password did not verify this signed-in account.", result.exceptionOrNull()?.message)
        assertEquals(1, server.requestCount)
        assertEquals("alice", store.session.value?.userId)
        assertEquals("stale-token", store.session.value?.accessToken)
        store.clear()
    }

    @Test
    fun passwordChangeSucceedsWhenTheActiveSessionRefreshesDuringTheUpdate() = runBlocking {
        val store = AuthSessionStore(
            ApplicationProvider.getApplicationContext<Context>(),
            TestSessionCipher(),
        )
        store.save(AuthSession("expired-token", "refresh-token", "alice", "alice@example.test"))
        repository = SupabaseAuthRepository(
            sessionStore = store,
            baseUrl = server.url("/").toString(),
            publishableKey = "test-publishable-key",
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                    {"access_token":"verified-token","refresh_token":"verified-refresh","user":{"id":"alice","email":"alice@example.test"}}
                """.trimIndent(),
            ),
        )
        // Hold the password-update response while a parallel refresh replaces the
        // active session. The successful password update must still be reported.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"id":"alice","email":"alice@example.test"}""")
                .setBodyDelay(2, TimeUnit.SECONDS),
        )

        val passwordChange = async(Dispatchers.IO) {
            repository.changePassword("alice", "current-password", "new-password")
        }
        val verification =
            server.takeRequest(10, TimeUnit.SECONDS)
                ?: error("Timed out waiting for password verification")
        assertEquals("/auth/v1/token", verification.requestUrl?.encodedPath)
        val update =
            server.takeRequest(10, TimeUnit.SECONDS)
                ?: error("Timed out waiting for password update")
        assertEquals("/auth/v1/user", update.requestUrl?.encodedPath)
        assertEquals("Bearer verified-token", update.getHeader("Authorization"))

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                    {"access_token":"refreshed-token","refresh_token":"rotated-refresh","user":{"id":"alice","email":"alice@example.test"}}
                """.trimIndent(),
            ),
        )
        val refresh = async(Dispatchers.IO) { repository.refreshAccessToken() }
        val refreshRequest =
            server.takeRequest(10, TimeUnit.SECONDS)
                ?: error("Timed out waiting for concurrent token refresh")
        assertEquals("/auth/v1/token", refreshRequest.requestUrl?.encodedPath)
        assertEquals("refresh_token", refreshRequest.requestUrl?.queryParameter("grant_type"))
        assertEquals("refreshed-token", refresh.await())

        val result = passwordChange.await()
        assertTrue(result.exceptionOrNull()?.message.orEmpty(), result.isSuccess)
        assertEquals("refreshed-token", store.session.value?.accessToken)
        assertEquals("rotated-refresh", store.session.value?.refreshToken)
        store.clear()
    }

    @Test
    fun encryptedSessionPersistsRequiredProfileAndPhoneVerificationState() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = AuthSessionStore(context, TestSessionCipher())
        store.save(
            AuthSession(
                accessToken = "verified-access",
                refreshToken = "verified-refresh",
                userId = "alice",
                email = "alice@example.test",
                displayName = "Alice Example",
                phone = "+639171234567",
                phoneLinked = true,
                phoneVerificationRequired = true,
                phoneVerified = true,
            ),
        )

        val restored = AuthSessionStore(context, TestSessionCipher()).session.value

        assertEquals("Alice Example", restored?.displayName)
        assertEquals("+639171234567", restored?.phone)
        assertTrue(restored?.phoneLinked == true)
        assertTrue(restored?.phoneVerificationRequired == true)
        assertTrue(restored?.phoneVerified == true)
        store.clear()
    }

    @Test
    fun phoneChangeRequestsSmsAndMarksTheNumberAsLinkedButNotVerified() = runBlocking {
        val store = AuthSessionStore(
            ApplicationProvider.getApplicationContext<Context>(),
            TestSessionCipher(),
        )
        store.save(AuthSession("access-token", "refresh-token", "alice", "alice@example.test"))
        repository = SupabaseAuthRepository(
            sessionStore = store,
            baseUrl = server.url("/").toString(),
            publishableKey = "test-publishable-key",
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":"alice","email":"alice@example.test","phone":"+639171234567"}""",
            ),
        )

        val result = repository.requestPhoneVerification("+639171234567")

        assertTrue(result.exceptionOrNull()?.message.orEmpty(), result.isSuccess)
        val request = server.takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("/auth/v1/user", request.requestUrl?.encodedPath)
        assertEquals("Bearer access-token", request.getHeader("Authorization"))
        assertEquals("+639171234567", JsonParser.parseString(request.body.readUtf8()).asJsonObject.get("phone").asString)
        assertEquals("+639171234567", store.session.value?.phone)
        assertTrue(store.session.value?.phoneLinked == true)
        assertTrue(store.session.value?.phoneVerificationRequired == true)
        assertTrue(store.session.value?.phoneVerified == false)
        store.clear()
    }

    @Test
    fun phoneOtpVerificationStoresOnlyTheSupabaseConfirmedPhone() = runBlocking {
        val store = AuthSessionStore(
            ApplicationProvider.getApplicationContext<Context>(),
            TestSessionCipher(),
        )
        store.save(
            AuthSession(
                "access-token",
                "refresh-token",
                "alice",
                "alice@example.test",
                displayName = "Alice Example",
                phone = "+639171234567",
                phoneLinked = true,
                phoneVerificationRequired = true,
            ),
        )
        repository = SupabaseAuthRepository(
            sessionStore = store,
            baseUrl = server.url("/").toString(),
            publishableKey = "test-publishable-key",
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                    {"access_token":"verified-token","refresh_token":"verified-refresh","user":{
                      "id":"alice","email":"alice@example.test","phone":"+639171234567",
                      "phone_confirmed_at":"2026-12-10T04:00:00Z",
                      "user_metadata":{"display_name":"Alice Example"}
                    }}
                """.trimIndent(),
            ),
        )

        val result = repository.verifyPhone("+639171234567", "123456")

        assertTrue(result.exceptionOrNull()?.message.orEmpty(), result.isSuccess)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/auth/v1/verify", request.requestUrl?.encodedPath)
        val body = JsonParser.parseString(request.body.readUtf8()).asJsonObject
        assertEquals("phone_change", body.get("type").asString)
        assertEquals("+639171234567", body.get("phone").asString)
        assertEquals("123456", body.get("token").asString)
        assertEquals("verified-token", store.session.value?.accessToken)
        assertEquals("Alice Example", store.session.value?.displayName)
        assertEquals("+639171234567", store.session.value?.phone)
        assertTrue(store.session.value?.phoneVerified == true)
        store.clear()
    }

    @Suppress("MaxLineLength")
    @Test
    fun signInRestoresPendingPhoneFromSignupMetadataAndRequiresOtp() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                    {
                        "access_token": "access",
                        "refresh_token": "refresh",
                        "user": {
                            "id": "alice",
                            "email": "alice@example.test",
                            "user_metadata": {
                                "display_name": "Alice Example",
                                "phone_number": "+639171234567"
                            }
                        }
                    }
                    """.trimIndent(),
            ),
        )

        val result = repository.signIn("alice@example.test", "password")

        assertTrue(result.exceptionOrNull()?.message.orEmpty(), result.isSuccess)
        val authResult = result.getOrThrow()
        assertTrue(authResult is AuthResult.PhoneVerificationRequired)
        val session = (authResult as AuthResult.PhoneVerificationRequired).session
        assertEquals("Alice Example", session.displayName)
        assertEquals("+639171234567", session.phone)
        assertTrue(session.phoneVerificationRequired)
        assertTrue(!session.phoneVerified)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/auth/v1/token", request.requestUrl?.encodedPath)
        assertEquals("password", request.requestUrl?.queryParameter("grant_type"))
    }

    @Suppress("MaxLineLength")
    @Test
    fun legacyAccountWithoutPhoneMetadataDoesNotRequirePhoneOtp() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                    {
                        "access_token": "access",
                        "refresh_token": "refresh",
                        "user": {
                            "id": "legacy",
                            "email": "legacy@example.test",
                            "user_metadata": { "display_name": "Legacy User" }
                        }
                    }
                    """.trimIndent(),
            ),
        )

        val result = repository.signIn("legacy@example.test", "password")

        assertTrue(result.exceptionOrNull()?.message.orEmpty(), result.isSuccess)
        val authResult = result.getOrThrow()
        assertTrue(authResult is AuthResult.SignedIn)
        val session = (authResult as AuthResult.SignedIn).session
        assertEquals("Legacy User", session.displayName)
        assertTrue(session.phone.isBlank())
        assertTrue(!session.phoneVerificationRequired)
    }

    @Test
    fun emailFormatErrorStillExplainsThatTheEmailIsInvalid() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"msg":"Unable to validate email address: invalid format"}"""),
        )

        val result = repository.requestPasswordReset("invalid-email")

        assertEquals("Please enter a valid email address.", result.exceptionOrNull()?.message)
    }
}
