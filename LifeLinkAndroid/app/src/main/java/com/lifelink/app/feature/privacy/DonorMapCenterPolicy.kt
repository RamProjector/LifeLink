@file:Suppress("MatchingDeclarationName")

package com.lifelink.app.feature.privacy

import com.lifelink.app.domain.DonorMapArea

internal data class DonorMapCenter(val latitude: Double, val longitude: Double, val description: String)

internal const val DEFAULT_MAP_LATITUDE = 14.5995
internal const val DEFAULT_MAP_LONGITUDE = 120.9842

private const val MIN_MAP_LATITUDE = -90.0
private const val MAX_MAP_LATITUDE = 90.0
private const val MIN_MAP_LONGITUDE = -180.0
private const val MAX_MAP_LONGITUDE = 180.0

private fun isValidMapCoordinate(latitude: Double, longitude: Double): Boolean =
    latitude.isFinite() &&
        longitude.isFinite() &&
        latitude in MIN_MAP_LATITUDE..MAX_MAP_LATITUDE &&
        longitude in MIN_MAP_LONGITUDE..MAX_MAP_LONGITUDE

internal fun resolveDonorMapCenter(
    requestLatitude: Double?,
    requestLongitude: Double?,
    donorAreas: List<DonorMapArea>,
): DonorMapCenter {
    if (requestLatitude != null &&
        requestLongitude != null &&
        isValidMapCoordinate(requestLatitude, requestLongitude)
    ) {
        return DonorMapCenter(
            latitude = requestLatitude,
            longitude = requestLongitude,
            description = "Map opens near your saved request location",
        )
    }

    // The backend does not promise row ordering. Pick a stable valid area so
    // refreshing the same result set cannot move the initial camera randomly.
    val validDonorArea = donorAreas
        .asSequence()
        .filter { isValidMapCoordinate(it.latitude, it.longitude) }
        .minWithOrNull(compareBy<DonorMapArea> { it.latitude }.thenBy { it.longitude })
    if (validDonorArea != null) {
        return DonorMapCenter(
            latitude = validDonorArea.latitude,
            longitude = validDonorArea.longitude,
            description = "Map opens near an approximate donor area",
        )
    }

    return DonorMapCenter(
        latitude = DEFAULT_MAP_LATITUDE,
        longitude = DEFAULT_MAP_LONGITUDE,
        description = "General map view · not your current location",
    )
}
