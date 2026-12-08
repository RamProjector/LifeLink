package com.lifelink.app

import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lifelink.app.core.location.MAPLIBRE_DONOR_MAP_VIEW_TAG
import com.lifelink.app.core.location.MapLibrePrivacySafeDonorMap
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.core.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.maps.MapView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class DonorMapCameraIntegrationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun initialCameraTargetsTheCenterProvidedByTheDonorMapScreen() {
        val expectedLatitude = 10.3157
        val expectedLongitude = 123.8854

        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                    MapLibrePrivacySafeDonorMap(
                        latitude = expectedLatitude,
                        longitude = expectedLongitude,
                        areas = emptyList(),
                        fullScreen = true,
                        styleJson = SYNTHETIC_MAP_STYLE_JSON,
                    )
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithContentDescription("Donor map rendered")
                .fetchSemanticsNodes().isNotEmpty()
        }

        val content = composeRule.activity.findViewById<ViewGroup>(android.R.id.content)
        val mapView = content.findViewWithTag<MapView>(MAPLIBRE_DONOR_MAP_VIEW_TAG)
        assertNotNull("The native MapLibre view should be attached", mapView)

        val camera = AtomicReference<CameraPosition>()
        val cameraReady = CountDownLatch(1)
        mapView.getMapAsync { map ->
            camera.set(map.cameraPosition)
            cameraReady.countDown()
        }

        assertTrue("MapLibre did not provide its camera position", cameraReady.await(5, TimeUnit.SECONDS))
        assertEquals(expectedLatitude, camera.get().target.latitude, 0.0001)
        assertEquals(expectedLongitude, camera.get().target.longitude, 0.0001)
    }
}
