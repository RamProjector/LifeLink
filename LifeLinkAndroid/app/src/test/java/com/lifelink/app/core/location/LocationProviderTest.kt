package com.lifelink.app.core.location

import com.google.android.gms.location.Priority
import org.junit.Assert.assertEquals
import org.junit.Test

class LocationProviderTest {
    @Test
    fun approximatePermissionUsesBalancedPowerAccuracy() {
        assertEquals(
            Priority.PRIORITY_BALANCED_POWER_ACCURACY,
            locationPriority(precise = false),
        )
    }

    @Test
    fun precisePermissionUsesHighAccuracy() {
        assertEquals(
            Priority.PRIORITY_HIGH_ACCURACY,
            locationPriority(precise = true),
        )
    }
}
