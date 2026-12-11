package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lifelink.app.core.location.LocalMapLibreStyleJson
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.core.ui.theme.ThemeMode
import com.lifelink.app.domain.DonorProfile
import com.lifelink.app.domain.DonorRequestMapPin
import com.lifelink.app.feature.donor.DonorAction
import com.lifelink.app.feature.donor.DonorRequestMapScreen
import com.lifelink.app.feature.donor.DonorUiState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DonorRequestMapUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Suppress("LongMethod")
    fun eachRequestHasItsOwnSelectableMapListEntryAndOpensAvailableRequests() {
        val first = DonorRequestMapPin(
            requestId = "request-1",
            bloodType = "O+",
            units = 2,
            urgency = "urgent",
            facilityName = "Verified Hospital One",
            area = "Tacloban",
            distanceKm = 2.4,
            status = "notified",
            latitude = 11.25,
            longitude = 125.01,
            source = "verified_facility",
        )
        val second = first.copy(
            requestId = "request-2",
            bloodType = "A+",
            facilityName = "Verified Hospital Two",
            latitude = 11.251,
            longitude = 125.011,
        )
        var openedRequest: String? = null
        var selectedRequest: String? = null
        val actions = mutableListOf<DonorAction>()
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorRequestMapScreen(
                            state = DonorUiState(
                                profile = DonorProfile(
                                    donorId = "donor-1",
                                    latitude = 11.24,
                                    longitude = 125.0,
                                ),
                                requestMapPins = listOf(first, second),
                                requestMapOwnerId = "donor-1",
                                requestMapLoaded = true,
                            ),
                            onAction = { actions += it },
                            onOpenRequests = { openedRequest = it },
                            onSelectionChanged = { selectedRequest = it },
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Requests (2)").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Mapped requests").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-request-drawer-list").assertIsDisplayed()
        composeRule.onAllNodesWithTag("donor-request-map-list-request-1").assertCountEquals(1)
        composeRule.onAllNodesWithTag("donor-request-map-list-request-2").assertCountEquals(1)
        composeRule.onNodeWithTag("donor-request-map-list-request-2").performClick()
        composeRule.onAllNodesWithText("Mapped requests").assertCountEquals(0)
        composeRule.onNodeWithTag("donor-request-map-preview").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals("request-2", selectedRequest) }
        composeRule.onNodeWithText("A+ · 2 units").assertIsDisplayed()
        composeRule.onNodeWithText("Verified Hospital Two").assertIsDisplayed()
        composeRule.onNodeWithText("Review request").performClick()
        composeRule.runOnIdle { assertEquals("request-2", openedRequest) }
        composeRule.runOnIdle {
            assertEquals(DonorAction.LoadRequestMap, actions.first())
        }
    }
}
