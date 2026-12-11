package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lifelink.app.core.location.LocalMapLibreStyleJson
import com.lifelink.app.core.location.MapLibreMapCallbacks
import com.lifelink.app.core.location.MapLibrePrivacySafeDonorMap
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.core.ui.theme.ThemeMode
import com.lifelink.app.domain.MatchedDonorMapPin
import org.junit.Assert.assertEquals
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Interaction coverage for separate, non-clustered, request-scoped donor pins. */
@RunWith(AndroidJUnit4::class)
class DonorMapResponsiveUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val testTheme: ThemeMode
        get() = if (InstrumentationRegistry.getArguments().getString("theme") == "dark") {
            ThemeMode.DARK
        } else {
            ThemeMode.LIGHT
        }

    @Test
    fun everyAuthorizedDonorIsRenderedAsAnIndependentSelectableMarker() {
        val first = MatchedDonorMapPin(
            donorId = "donor-1",
            displayName = "Donor One",
            bloodType = "O+",
            distanceKm = 2.0,
            latitude = 11.25,
            longitude = 125.01,
        )
        val second = MatchedDonorMapPin(
            donorId = "donor-2",
            displayName = "Donor Two",
            bloodType = "A+",
            distanceKm = 3.0,
            latitude = 11.251,
            longitude = 125.011,
        )
        val selected = CopyOnWriteArrayList<String>()
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        MapLibrePrivacySafeDonorMap(
                            latitude = first.latitude,
                            longitude = first.longitude,
                            matchedDonorPins = listOf(first, second),
                            fullScreen = true,
                            callbacks = MapLibreMapCallbacks(
                                onMatchedDonorSelected = { selected += it.donorId },
                            ),
                            styleJson = SYNTHETIC_MAP_STYLE_JSON,
                        )
                    }
                }
            }
        }
        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithContentDescription("Donor map rendered").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("donor-map-native-view").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-map-native-view").performTouchInput { click() }
        composeRule.waitUntil(timeoutMillis = 5_000) { selected.isNotEmpty() }
        org.junit.Assert.assertTrue(selected.all { it == "donor-1" || it == "donor-2" })
    }

    @Test
    fun mapNeverFallsBackToApproximateDonorAreaMarkers() {
        val actions = mutableListOf<com.lifelink.app.feature.privacy.PrivacyAction>()
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        com.lifelink.app.feature.privacy.DonorMapScreen(
                            state = com.lifelink.app.feature.privacy.PrivacyUiState(),
                            onAction = { actions += it },
                            onBack = {},
                            requestId = null,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No shared donor locations").assertIsDisplayed()
        composeRule.onAllNodesWithText("Donor area details").fetchSemanticsNodes().let { assertEquals(0, it.size) }
        assertEquals(
            com.lifelink.app.feature.privacy.PrivacyAction.ClearMatchedDonorPins,
            actions.last(),
        )
    }
}
