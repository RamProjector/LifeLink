package com.lifelink.app.feature.privacy

import com.lifelink.app.domain.DonorMapArea
import org.junit.Assert.assertEquals
import org.junit.Test

class DonorMapCenterPolicyTest {
    @Test
    fun usesSavedRequestCenterOnlyWhenBothCoordinatesAreValid() {
        val center = resolveDonorMapCenter(11.25, 125.0, listOf(donorArea()))

        assertEquals(11.25, center.latitude, 0.0)
        assertEquals(125.0, center.longitude, 0.0)
        assertEquals("Map opens near your saved request location", center.description)
    }

    @Test
    fun ignoresLatitudeOnlyAndUsesDonorArea() {
        val center = resolveDonorMapCenter(11.25, null, listOf(donorArea()))

        assertEquals(10.5, center.latitude, 0.0)
        assertEquals(124.8, center.longitude, 0.0)
        assertEquals("Map opens near an approximate donor area", center.description)
    }

    @Test
    fun ignoresLongitudeOnlyAndUsesDonorArea() {
        val center = resolveDonorMapCenter(null, 125.0, listOf(donorArea()))

        assertEquals(10.5, center.latitude, 0.0)
        assertEquals(124.8, center.longitude, 0.0)
    }

    @Test
    fun skipsInvalidDonorAreasInsteadOfUsingTheirCoordinates() {
        val invalid = donorArea(latitude = Double.NaN, longitude = 124.0)
        val center = resolveDonorMapCenter(null, null, listOf(invalid, donorArea()))

        assertEquals(10.5, center.latitude, 0.0)
        assertEquals(124.8, center.longitude, 0.0)
    }

    @Test
    fun choosesTheSameInitialCenterRegardlessOfBackendRowOrdering() {
        val northern = donorArea(latitude = 11.0, longitude = 125.0)
        val southern = donorArea(latitude = 10.5, longitude = 124.8)

        val forward = resolveDonorMapCenter(null, null, listOf(northern, southern))
        val reversed = resolveDonorMapCenter(null, null, listOf(southern, northern))

        assertEquals(forward, reversed)
        assertEquals(10.5, forward.latitude, 0.0)
        assertEquals(124.8, forward.longitude, 0.0)
    }

    @Test
    fun rejectsNonFiniteRequestCoordinates() {
        val center = resolveDonorMapCenter(
            requestLatitude = Double.NaN,
            requestLongitude = Double.POSITIVE_INFINITY,
            donorAreas = listOf(donorArea()),
        )

        assertEquals(10.5, center.latitude, 0.0)
        assertEquals(124.8, center.longitude, 0.0)
        assertEquals("Map opens near an approximate donor area", center.description)
    }

    @Test
    fun rejectsNonFiniteDonorAreaCoordinates() {
        val invalidAreas = listOf(
            donorArea(latitude = Double.NEGATIVE_INFINITY, longitude = 124.8),
            donorArea(latitude = 10.5, longitude = Double.NaN),
        )
        val center = resolveDonorMapCenter(null, null, invalidAreas)

        assertEquals(14.5995, center.latitude, 0.0)
        assertEquals(120.9842, center.longitude, 0.0)
    }

    @Test
    fun fallsBackToNeutralDefaultWhenNoValidCenterExists() {
        val center = resolveDonorMapCenter(
            requestLatitude = 91.0,
            requestLongitude = 181.0,
            donorAreas = listOf(donorArea(latitude = -91.0, longitude = 0.0)),
        )

        assertEquals(14.5995, center.latitude, 0.0)
        assertEquals(120.9842, center.longitude, 0.0)
        assertEquals("General map view · not your current location", center.description)
    }

    private fun donorArea(latitude: Double = 10.5, longitude: Double = 124.8) =
        DonorMapArea(
            areaLabel = "Approximate test area",
            latitude = latitude,
            longitude = longitude,
            radiusMeters = 1000,
            bloodType = "O+",
            availability = "available",
            freshnessAt = "2026-12-09T00:00:00Z",
            freshnessAgeMinutes = 1,
            isStale = false,
        )
}
