package com.lifelink.app.core.location

import com.lifelink.app.domain.RequestLocationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocationProviderValidationTest {
    @Test
    fun locationSourceContractAcceptsKnownValuesAndFailsClosedToUnknown() {
        assertEquals(RequestLocationSource.GPS, RequestLocationSource.fromWire("GPS"))
        assertEquals(RequestLocationSource.MANUAL_PIN, RequestLocationSource.fromWire(" manual_pin "))
        assertEquals(RequestLocationSource.FACILITY, RequestLocationSource.fromWire("facility"))
        assertEquals(RequestLocationSource.UNKNOWN, RequestLocationSource.fromWire("vendor-provider"))
        assertEquals(RequestLocationSource.UNKNOWN, RequestLocationSource.fromWire(null))
        assertEquals("manual_coordinates", RequestLocationSource.MANUAL_COORDINATES.wireValue)
    }

    @Test
    fun acceptsValidCoordinatesAndMeasuredAccuracy() {
        val location = createDeviceLocation(
            latitude = 14.5995,
            longitude = 120.9842,
            accuracyMeters = 38.4f,
            hasAccuracy = true,
            provider = "gps",
        )

        assertEquals(14.5995, location?.latitude ?: 0.0, 0.0)
        assertEquals(120.9842, location?.longitude ?: 0.0, 0.0)
        assertEquals(38, location?.precisionMeters)
        assertEquals("gps", location?.provider)
    }

    @Test
    fun rejectsCoordinatesOutsideGeographicBounds() {
        assertNull(createDeviceLocation(90.01, 0.0, 10f, true, "gps"))
        assertNull(createDeviceLocation(0.0, -180.01, 10f, true, "gps"))
    }

    @Test
    fun rejectsNonFiniteCoordinates() {
        assertNull(createDeviceLocation(Double.NaN, 0.0, 10f, true, "gps"))
        assertNull(createDeviceLocation(0.0, Double.POSITIVE_INFINITY, 10f, true, "gps"))
    }

    @Test
    fun rejectsMissingOrInvalidMeasuredAccuracy() {
        assertNull(createDeviceLocation(0.0, 0.0, 10f, false, "gps"))
        assertNull(createDeviceLocation(0.0, 0.0, 0f, true, "gps"))
        assertNull(createDeviceLocation(0.0, 0.0, Float.NaN, true, "gps"))
        assertNull(createDeviceLocation(0.0, 0.0, Float.POSITIVE_INFINITY, true, "gps"))
    }

    @Test
    fun clampsAccuracyToSafeApiBounds() {
        val location = createDeviceLocation(0.0, 0.0, 20_000f, true, "unknown-provider")

        assertEquals(10_000, location?.precisionMeters)
        assertEquals("unknown", location?.provider)
    }

    @Test
    fun normalizesProviderWithoutExposingPlatformSpecificValues() {
        assertEquals("fused", normalizeLocationProvider(" FUSED "))
        assertEquals("network", normalizeLocationProvider("Network"))
        assertEquals("unknown", normalizeLocationProvider("vendor-custom-provider"))
        assertEquals("unknown", normalizeLocationProvider(null))
    }
}
