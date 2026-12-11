package com.lifelink.app.data.remote

import com.lifelink.app.BuildConfig
import com.lifelink.app.DemoBackendRuntime
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

object RetrofitProvider {
    private const val DEFAULT_BASE_URL = "http://10.0.2.2:8000/"

    /**
     * Account-scoped callers must inject the signed-in Supabase access token.
     * Never bake a shared development identity or bearer token into the APK.
     */
    fun create(
        baseUrl: String = DemoBackendRuntime.resolveBaseUrl(BuildConfig.LIFELINK_API_BASE_URL.ifBlank { DEFAULT_BASE_URL }),
        tokenProvider: () -> String? = { null },
        onUnauthorized: (suspend () -> String?)? = null,
    ): LifeLinkApi {
        val logging = HttpLoggingInterceptor().apply {
            level = if (BuildConfig.DEBUG) HttpLoggingInterceptor.Level.BASIC else HttpLoggingInterceptor.Level.NONE
        }
        val authInterceptor = Interceptor { chain ->
            val request = chain.request().newBuilder().apply {
                BuildConfig.SUPABASE_PUBLISHABLE_KEY.takeIf { it.isNotBlank() }?.let { header("apikey", it) }
                tokenProvider()?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") }
            }.build()
            val response = chain.proceed(request)
            if (response.code != 401 || onUnauthorized == null) return@Interceptor response
            val refreshedToken = runBlocking { onUnauthorized.invoke() }
                ?.takeIf { it.isNotBlank() }
                ?: return@Interceptor response
            response.close()
            chain.proceed(
                chain.request().newBuilder()
                    .header("Authorization", "Bearer $refreshedToken")
                    .build(),
            )
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(authInterceptor)
            .addInterceptor(logging)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        return Retrofit.Builder()
            .baseUrl(if (baseUrl.endsWith('/')) baseUrl else "$baseUrl/")
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(LifeLinkApi::class.java)
    }
}
