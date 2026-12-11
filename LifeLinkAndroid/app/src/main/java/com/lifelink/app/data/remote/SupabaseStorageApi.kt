package com.lifelink.app.data.remote

import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import java.util.concurrent.TimeUnit
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.HTTP
import retrofit2.http.Header
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path

interface SupabaseStorageApi {
    @POST("storage/v1/object/{bucket}/{objectPath}")
    @Headers("Cache-Control: no-store")
    suspend fun upload(
        @Path("bucket") bucket: String,
        @Path(value = "objectPath", encoded = true) objectPath: String,
        @Header("Authorization") authorization: String,
        @Header("apikey") publishableKey: String,
        @Header("x-upsert") upsert: String = "false",
        @Body image: RequestBody,
    ): Response<ResponseBody>

    @GET("storage/v1/object/authenticated/{bucket}/{objectPath}")
    suspend fun download(
        @Path("bucket") bucket: String,
        @Path(value = "objectPath", encoded = true) objectPath: String,
        @Header("Authorization") authorization: String,
        @Header("apikey") publishableKey: String,
    ): Response<ResponseBody>

    @HTTP(method = "DELETE", path = "storage/v1/object/{bucket}", hasBody = true)
    suspend fun delete(
        @Path("bucket") bucket: String,
        @Header("Authorization") authorization: String,
        @Header("apikey") publishableKey: String,
        @Body request: StorageDeleteRequest,
    ): Response<ResponseBody>
}

data class StorageDeleteRequest(val prefixes: List<String>)

object SupabaseStorageApiFactory {
    fun create(baseUrl: String): SupabaseStorageApi {
        val normalized = if (baseUrl.endsWith('/')) baseUrl else "$baseUrl/"
        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
        return Retrofit.Builder()
            .baseUrl(normalized)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(SupabaseStorageApi::class.java)
    }
}
