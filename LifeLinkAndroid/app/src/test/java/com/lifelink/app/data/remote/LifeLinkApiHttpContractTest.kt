package com.lifelink.app.data.remote

import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

class LifeLinkApiHttpContractTest {
    @Test
    fun unregisterPushTokenUsesBodyEnabledDelete() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(204))
        server.start()
        try {
            val api = Retrofit.Builder()
                .baseUrl(server.url("/"))
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(LifeLinkApi::class.java)

            val response = api.unregisterPushToken(PushTokenRequest(token = "push-token"))
            val request = server.takeRequest()

            assertTrue(response.isSuccessful)
            assertEquals("DELETE", request.method)
            assertEquals("/v1/push-token", request.path)
            assertEquals(
                Gson().toJson(PushTokenRequest(token = "push-token")),
                request.body.readUtf8(),
            )
        } finally {
            server.shutdown()
        }
    }
}
