package com.lifelink.app.core.location

import android.annotation.SuppressLint
import android.content.Context
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationSettingsRequest
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.roundToInt

class LocationProvider(context: Context) {
    private val client = LocationServices.getFusedLocationProviderClient(context)
    private val settingsClient = LocationServices.getSettingsClient(context)

    fun checkLocationSettings(
        onReady: () -> Unit,
        onNeedsResolution: (ResolvableApiException) -> Unit,
        onFailure: () -> Unit,
        precise: Boolean = true,
    ) {
        val request = LocationRequest.Builder(locationPriority(precise), LOCATION_TIMEOUT_MILLIS)
            .setDurationMillis(LOCATION_TIMEOUT_MILLIS)
            .setWaitForAccurateLocation(precise)
            .build()
        val settings = LocationSettingsRequest.Builder()
            .addLocationRequest(request)
            .build()
        settingsClient.checkLocationSettings(settings)
            .addOnSuccessListener { onReady() }
            .addOnFailureListener { error ->
                if (error is ResolvableApiException) onNeedsResolution(error) else onFailure()
            }
    }

    @SuppressLint("MissingPermission")
    suspend fun currentLocationResult(precise: Boolean = true): LocationCaptureResult =
        suspendCancellableCoroutine { continuation ->
            val cancellation = CancellationTokenSource()
            val request = CurrentLocationRequest.Builder()
                .setPriority(locationPriority(precise))
                .setMaxUpdateAgeMillis(MAX_CACHED_LOCATION_AGE_MILLIS)
                .setDurationMillis(LOCATION_TIMEOUT_MILLIS)
                .build()
            continuation.invokeOnCancellation { cancellation.cancel() }
            try {
                client.getCurrentLocation(request, cancellation.token)
                    .addOnSuccessListener { location ->
                        if (!continuation.isActive) return@addOnSuccessListener
                        val result = when {
                            location == null -> LocationCaptureResult.TimedOut
                            else -> location.toDeviceLocation()
                                ?.let { LocationCaptureResult.Success(it) }
                                ?: LocationCaptureResult.InvalidFix
                        }
                        continuation.resume(result)
                    }
                    .addOnFailureListener { error ->
                        if (continuation.isActive) {
                            val result = if (error is SecurityException) {
                                LocationCaptureResult.PermissionDenied
                            } else {
                                LocationCaptureResult.Unavailable
                            }
                            continuation.resume(result)
                        }
                    }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                if (continuation.isActive) continuation.resume(LocationCaptureResult.PermissionDenied)
            } catch (_: Exception) {
                if (continuation.isActive) continuation.resume(LocationCaptureResult.Unavailable)
            }
        }

    private fun android.location.Location.toDeviceLocation(): DeviceLocation? =
        createDeviceLocation(
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = accuracy,
            hasAccuracy = hasAccuracy(),
            provider = provider,
        )

    private companion object {
        const val LOCATION_TIMEOUT_MILLIS = 15_000L
        const val MAX_CACHED_LOCATION_AGE_MILLIS = 30_000L
    }
}

internal fun locationPriority(precise: Boolean): Int =
    if (precise) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY

private const val MIN_LATITUDE = -90.0
private const val MAX_LATITUDE = 90.0
private const val MIN_LONGITUDE = -180.0
private const val MAX_LONGITUDE = 180.0
private const val MIN_ACCURACY_METERS = 1
private const val MAX_ACCURACY_METERS = 10_000

private fun hasValidCoordinates(latitude: Double, longitude: Double): Boolean =
    latitude.isFinite() &&
        latitude in MIN_LATITUDE..MAX_LATITUDE &&
        longitude.isFinite() &&
        longitude in MIN_LONGITUDE..MAX_LONGITUDE

private fun hasValidAccuracy(accuracyMeters: Float): Boolean =
    accuracyMeters.isFinite() && accuracyMeters > 0f

/** Validates platform coordinates and measured accuracy before they can influence matching. */
internal fun createDeviceLocation(
    latitude: Double,
    longitude: Double,
    accuracyMeters: Float,
    hasAccuracy: Boolean,
    provider: String?,
): DeviceLocation? {
    if (!hasValidCoordinates(latitude, longitude)) return null
    if (!hasAccuracy || !hasValidAccuracy(accuracyMeters)) return null
    return DeviceLocation(
        latitude = latitude,
        longitude = longitude,
        precisionMeters = accuracyMeters.roundToInt().coerceIn(MIN_ACCURACY_METERS, MAX_ACCURACY_METERS),
        provider = normalizeLocationProvider(provider),
    )
}

/** Maps platform-specific provider text into the API's bounded attribution vocabulary. */
internal fun normalizeLocationProvider(provider: String?): String =
    when (provider?.trim()?.lowercase()) {
        "fused" -> "fused"
        "gps" -> "gps"
        "network" -> "network"
        "passive" -> "passive"
        else -> "unknown"
    }

sealed interface LocationCaptureResult {
    data class Success(val location: DeviceLocation) : LocationCaptureResult
    data object TimedOut : LocationCaptureResult
    data object InvalidFix : LocationCaptureResult
    data object PermissionDenied : LocationCaptureResult
    data object Unavailable : LocationCaptureResult
}

data class DeviceLocation(val latitude: Double, val longitude: Double, val precisionMeters: Int, val provider: String)
