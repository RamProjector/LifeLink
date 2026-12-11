package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lifelink.app.core.location.LocalMapLibreStyleJson
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.core.ui.theme.ThemeMode
import com.lifelink.app.domain.DiscoveredDonor
import com.lifelink.app.domain.MatchedDonorLocation
import com.lifelink.app.domain.MatchedDonorMapPin
import com.lifelink.app.feature.privacy.DonorMapScreen
import com.lifelink.app.feature.privacy.MatchedDonorLocationCard
import com.lifelink.app.feature.privacy.PrivacyUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DonorMapPrivacyUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val testTheme: ThemeMode
        get() = if (InstrumentationRegistry.getArguments().getString("theme") == "dark") {
            ThemeMode.DARK
        } else {
            ThemeMode.LIGHT
        }

    @Test
    fun requesterMapDoesNotRenderApproximateAreasOrDonorVisibilityControls() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = PrivacyUiState(),
                            onAction = {},
                            onBack = {},
                            requestId = null,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("No shared donor locations").assertIsDisplayed()
        composeRule.onAllNodesWithTag("matched-donors-map-strip").assertCountEquals(0)
        composeRule.onAllNodesWithTag("donor-map-privacy-panel").assertCountEquals(0)
        composeRule.onAllNodesWithText("Donor area details").assertCountEquals(0)
        composeRule.onAllNodesWithText("Approximate donor area").assertCountEquals(0)
    }

    @Test
    @Suppress("LongMethod")
    fun individuallyAuthorizedDonorPinOpensTheSharedDonorReview() {
        val donor = DiscoveredDonor(
            donorId = "donor-1",
            displayName = "Alex Donor",
            bloodType = "O+",
            distanceKm = 2.4,
            travelMinutes = 12,
            score = 0.92,
        )
        val secondDonor = donor.copy(donorId = "donor-2", displayName = "Bea Donor")
        val pin = MatchedDonorMapPin(
            donorId = donor.donorId,
            displayName = donor.displayName,
            bloodType = donor.bloodType,
            distanceKm = donor.distanceKm,
            latitude = 11.25,
            longitude = 125.01,
        )
        val secondPin = pin.copy(
            donorId = secondDonor.donorId,
            displayName = secondDonor.displayName,
        )
        var requestedDonorId: String? = null
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = PrivacyUiState(
                                matchedDonorPins = listOf(pin, secondPin),
                                matchedDonorPinsRequestId = "request-1",
                            ),
                            onAction = {},
                            onBack = {},
                            eligibleDonors = listOf(donor, secondDonor),
                            onRequestChat = { requestedDonorId = it.donorId },
                            centerLatitude = pin.latitude,
                            centerLongitude = pin.longitude,
                            requestId = "request-1",
                        )
                    }
                }
            }
        }
        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithContentDescription("maplibre-map-rendered").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("donor-map-native-view").performTouchInput {
            click(Offset(center.x + 32f, center.y))
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Donor review").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Alex Donor").assertIsDisplayed()
        composeRule.onNodeWithText("Matched for this request").assertIsDisplayed()
        composeRule.onNodeWithText("Location shared for this request only").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-map-native-view").assertExists()
        composeRule.onNodeWithTag("matched-donor-privacy-info").performClick()
        composeRule.onNodeWithText("Location privacy").assertIsDisplayed()
        composeRule.onNodeWithText("Got it").performClick()
        composeRule.onAllNodesWithTag("matched-donor-message").assertCountEquals(1)
        composeRule.onNodeWithTag("matched-donor-message").performClick()
        composeRule.runOnIdle { assertEquals("donor-1", requestedDonorId) }
        composeRule.onNodeWithText("Back to map").performClick()
        composeRule.onNodeWithTag("donor-map-native-view").performTouchInput {
            click(Offset(center.x - 32f, center.y))
        }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Donor review").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Bea Donor").assertIsDisplayed()
        composeRule.onNodeWithText("Back to map").performClick()
        composeRule.onNodeWithText("Donor locations").assertIsDisplayed()
    }

    @Test
    fun exactLocationRequestActionOnlyAppearsWhenServerAllowsIt() {
        fun showLocation(canRequest: Boolean) {
            composeRule.activity.runOnUiThread {
                composeRule.activity.setContent {
                    LifeLinkTheme(themeMode = testTheme) {
                        MatchedDonorLocationCard(
                            state = PrivacyUiState(
                                matchedLocation = MatchedDonorLocation(
                                    requestId = "request-1",
                                    donorId = "donor-1",
                                    shared = false,
                                    canRequest = canRequest,
                                    reason = "Exact location is not currently shared.",
                                ),
                            ),
                            requestId = "request-1",
                            donorId = "donor-1",
                            onAction = {},
                        )
                    }
                }
            }
            composeRule.waitForIdle()
        }

        showLocation(canRequest = false)
        composeRule.onAllNodesWithText("Request exact location").assertCountEquals(0)

        showLocation(canRequest = true)
        composeRule.onNodeWithText("Request exact location").assertIsDisplayed()
    }
}
