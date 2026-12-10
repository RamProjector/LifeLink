package com.lifelink.app.core.auth

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the Supabase auth wire contract.
 *
 * The release build runs R8, which renames Kotlin property names. If the auth
 * DTOs are not pinned with @SerializedName (and kept by proguard-rules.pro),
 * Gson serializes the sign-in body as {"a":...,"b":...} and Supabase answers
 * "missing email or phone" even though the form sent a valid address. These
 * tests fail loudly if that contract regresses.
 */
class AuthRequestSerializationTest {
    private val gson = Gson()

    @Test
    fun signInRequestUsesEmailAndPasswordFieldNames() {
        val json = gson.toJson(AuthRequest("user@example.test", "hunter2"))
        assertEquals("""{"email":"user@example.test","password":"hunter2"}""", json)
    }


    @Test
    fun signupRequestIncludesRequiredProfileMetadata() {
        val json = gson.toJson(
            AuthRequest(
                "user@example.test",
                "hunter2",
                mapOf("display_name" to "Test User", "phone_number" to "+639171234567"),
            ),
        )
        assertTrue(json.contains("\"display_name\":\"Test User\""))
        assertTrue(json.contains("\"phone_number\":\"+639171234567\""))
    }

    @Test
    fun phoneChangeAndVerificationRequestsUseSupabaseWireNames() {
        val update = gson.toJson(PhoneUpdateRequest("+639171234567"))
        assertEquals("""{"phone":"+639171234567"}""", update)

        val verify = gson.toJson(PhoneVerifyRequest("phone_change", "+639171234567", "123456"))
        assertEquals("""{"type":"phone_change","phone":"+639171234567","token":"123456"}""", verify)

        val resend = gson.toJson(ResendRequest(type = "phone_change", phone = "+639171234567"))
        assertEquals("""{"type":"phone_change","phone":"+639171234567"}""", resend)
    }

    @Test
    fun passwordRecoveryRequestUsesEmailFieldInJsonBody() {
        val json = gson.toJson(PasswordRecoveryRequest("user@example.test"))
        assertEquals("""{"email":"user@example.test"}""", json)
    }

    @Test
    fun resendRequestUsesTypeAndEmail() {
        val json = gson.toJson(ResendRequest("signup", "user@example.test"))
        assertTrue(json.contains("\"type\":\"signup\""))
        assertTrue(json.contains("\"email\":\"user@example.test\""))
    }

    @Test
    fun authResponseParsesSnakeCaseTokens() {
        val body = """{"access_token":"a","refresh_token":"r","user":{"id":"u1","email":"user@example.test"}}"""
        val parsed = gson.fromJson(body, SupabaseAuthResponse::class.java)
        assertEquals("a", parsed.accessToken)
        assertEquals("r", parsed.refreshToken)
        assertEquals("u1", parsed.user?.id)
        assertEquals("user@example.test", parsed.user?.email)
    }
}
