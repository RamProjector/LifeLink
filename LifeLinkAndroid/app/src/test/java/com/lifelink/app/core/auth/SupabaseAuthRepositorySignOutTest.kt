package com.lifelink.app.core.auth

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class SupabaseAuthRepositorySignOutTest {
    private class TestCipher : SessionCipher {
        override fun encrypt(plaintext: ByteArray) =
            EncryptedSessionPayload(byteArrayOf(1, 2, 3), plaintext.copyOf())

        override fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray = ciphertext.copyOf()

        override fun deleteKey() = Unit
    }

    private fun newSessionStore(): AuthSessionStore {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("lifelink_auth_secure", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("lifelink_auth", Context.MODE_PRIVATE).edit().clear().commit()
        return AuthSessionStore(context, TestCipher())
    }

    @Test
    fun pushRevocationRunsBeforeLocalSessionIsCleared() = runBlocking {
        val store = newSessionStore()
        val activeSession = AuthSession(
            accessToken = "access-token",
            refreshToken = "refresh-token",
            userId = "user-1",
            email = "user@example.invalid",
        )
        store.save(activeSession)
        var sessionSeenDuringRevocation: AuthSession? = null
        val repository = SupabaseAuthRepository(
            sessionStore = store,
            baseUrl = "",
            publishableKey = "",
            revokePushRegistration = {
                sessionSeenDuringRevocation = store.session.value
            },
        )

        val result = repository.signOut()

        assertEquals(activeSession, sessionSeenDuringRevocation)
        assertFalse(result.isSuccess)
        assertNull(store.session.value)
    }

    @Test
    fun cancellationDuringPushRevocationPropagatesAndStillClearsLocalSession() = runBlocking {
        val store = newSessionStore()
        val activeSession = AuthSession(
            accessToken = "access-token",
            refreshToken = "refresh-token",
            userId = "user-2",
            email = "user@example.invalid",
        )
        store.save(activeSession)
        val repository = SupabaseAuthRepository(
            sessionStore = store,
            baseUrl = "",
            publishableKey = "",
            revokePushRegistration = {
                assertEquals(activeSession, store.session.value)
                throw CancellationException("cancel sign-out")
            },
        )

        var cancellationPropagated = false
        try {
            repository.signOut()
        } catch (_: CancellationException) {
            cancellationPropagated = true
        }

        assertTrue(cancellationPropagated)
        assertNull(store.session.value)
    }

    @Test
    fun sameUserReLoginDuringPushRevocationIsNotSignedOutByPreviousOperation() = runBlocking {
        val store = newSessionStore()
        val originalSession = AuthSession(
            accessToken = "old-access-token",
            refreshToken = "old-refresh-token",
            userId = "same-user",
            email = "user@example.invalid",
        )
        store.save(originalSession)
        val newSession = AuthSession(
            accessToken = "new-access-token",
            refreshToken = "new-refresh-token",
            userId = "same-user",
            email = "user@example.invalid",
        )
        val repository = SupabaseAuthRepository(
            sessionStore = store,
            baseUrl = "",
            publishableKey = "",
            revokePushRegistration = {
                store.save(newSession)
            },
        )

        val result = repository.signOut()

        assertFalse(result.isSuccess)
        assertEquals(newSession, store.session.value)
        assertEquals("new-access-token", store.accessToken())
    }

    @Test
    fun remoteSignOutUsesTheAccessTokenRefreshedDuringPushRevocation() = runBlocking {
        val store = newSessionStore()
        val activeSession = AuthSession(
            accessToken = "expired-access-token",
            refreshToken = "refresh-token",
            userId = "user-3",
            email = "user@example.invalid",
        )
        val refreshedSession = activeSession.copy(
            accessToken = "refreshed-access-token",
            refreshToken = "rotated-refresh-token",
        )
        store.save(activeSession)
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(204))
        server.start()
        try {
            val repository = SupabaseAuthRepository(
                sessionStore = store,
                baseUrl = server.url("/").toString(),
                publishableKey = "publishable-key",
                revokePushRegistration = {
                    store.save(refreshedSession)
                },
            )

            val result = repository.signOut()
            val request = server.takeRequest()

            assertTrue(result.isSuccess)
            assertEquals("Bearer refreshed-access-token", request.getHeader("Authorization"))
            assertNull(store.session.value)
        } finally {
            server.shutdown()
        }
    }
}
