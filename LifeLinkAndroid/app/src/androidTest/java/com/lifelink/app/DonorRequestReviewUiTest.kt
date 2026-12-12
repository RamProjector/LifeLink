package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.domain.BloodType
import com.lifelink.app.domain.DonorAvailability
import com.lifelink.app.domain.DonorProfile
import com.lifelink.app.domain.DonorRequest
import com.lifelink.app.domain.DonorRequestMapPin
import com.lifelink.app.domain.DonorResponse
import com.lifelink.app.feature.donor.DonorAction
import com.lifelink.app.feature.donor.DonorScreen
import com.lifelink.app.feature.donor.DonorUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DonorRequestReviewUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val profile = DonorProfile(
        donorId = "donor-1",
        displayName = "Alex Donor",
        bloodType = BloodType.O_POS,
        area = "Tacloban",
        serviceRadiusKm = 15,
        availability = DonorAvailability.AVAILABLE,
        verified = true,
        latitude = 11.24,
        longitude = 125.0,
    )

    private val request = DonorRequest(
        requestId = "request-1",
        bloodType = "O+",
        units = 2,
        urgency = "urgent",
        facilityName = "Verified Hospital",
        area = "Downtown",
        distanceKm = 2.4,
    )

    @Test
    fun tappingRequestCardOpensReviewAndLocationActionOpensMap() {
        var openedMapRequestId: String? = null
        val actions = mutableListOf<DonorAction>()
        composeRule.activity.setContent {
            LifeLinkTheme {
                DonorScreen(
                    state = DonorUiState(
                        profile = profile,
                        requests = listOf(request),
                        requestMapPins = listOf(
                            DonorRequestMapPin(
                                requestId = "request-1",
                                bloodType = "O+",
                                units = 2,
                                urgency = "urgent",
                                facilityName = "Verified Hospital",
                                area = "Downtown",
                                distanceKm = 2.4,
                                status = "notified",
                                latitude = 11.25,
                                longitude = 125.01,
                                source = "verified_facility",
                            ),
                        ),
                        requestMapOwnerId = "donor-1",
                    ),
                    onAction = { actions += it },
                    onBack = {},
                    selectedTabKey = "REQUESTS",
                    embeddedInShell = true,
                    onOpenRequestMap = { openedMapRequestId = it },
                )
            }
        }

        composeRule.onNodeWithTag("donor-request-card-request-1").performClick()
        composeRule.onNodeWithTag("donor-request-review").assertIsDisplayed()
        composeRule.onNodeWithText("Verified Hospital").assertIsDisplayed()
        composeRule.onNodeWithText("2.4 km").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-request-review-location").performClick()
        composeRule.runOnIdle { assertEquals("request-1", openedMapRequestId) }
    }

    @Test
    fun requestWithoutVerifiedMapPinUsesSharedLocationFallback() {
        val actions = mutableListOf<DonorAction>()
        composeRule.activity.setContent {
            LifeLinkTheme {
                DonorScreen(
                    state = DonorUiState(
                        profile = profile,
                        requests = listOf(request),
                        requestMapOwnerId = "donor-1",
                        requestMapLoaded = true,
                    ),
                    onAction = { actions += it },
                    onBack = {},
                    selectedTabKey = "REQUESTS",
                    embeddedInShell = true,
                )
            }
        }

        composeRule.onNodeWithTag("donor-request-card-request-1").performClick()
        composeRule.onNodeWithText("Open shared location").assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertTrue(actions.contains(DonorAction.ShowRequestLocation("request-1")))
        }
    }

    @Test
    fun acceptedRequestReviewProvidesRequesterChatAction() {
        var conversationRequestId: String? = null
        var conversationDonorId: String? = null
        composeRule.activity.setContent {
            LifeLinkTheme {
                DonorScreen(
                    state = DonorUiState(
                        profile = profile,
                        requests = listOf(request.copy(response = DonorResponse.ACCEPTED)),
                    ),
                    onAction = {},
                    onBack = {},
                    onOpenConversation = { requestId, donorId ->
                        conversationRequestId = requestId
                        conversationDonorId = donorId
                    },
                    selectedTabKey = "REQUESTS",
                    embeddedInShell = true,
                )
            }
        }

        composeRule.onNodeWithTag("donor-request-card-request-1").performClick()
        composeRule.onNodeWithTag("donor-request-review-message").assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals("request-1", conversationRequestId)
            assertEquals("donor-1", conversationDonorId)
        }
    }
    @Test
    fun donorRequestReviewKeepsItsActionsInTheAdaptiveContentPane() {
        composeRule.activity.setContent {
            LifeLinkTheme {
                com.lifelink.app.feature.donor.DonorRequestReviewScreen(
                    request = request,
                    onBack = {},
                    onOpenMap = {},
                    onShowSharedLocation = {},
                    onAccept = {},
                    onDecline = {},
                    onMessageRequester = {},
                    saving = false,
                    locationLoading = false,
                    canOpenMap = true,
                )
            }
        }

        composeRule.onNodeWithTag("donor-request-review").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-request-review-location").assertIsDisplayed()
        val widthDp = composeRule.activity.resources.configuration.screenWidthDp
        val heightDp = composeRule.activity.resources.configuration.screenHeightDp
        if (widthDp >= 840 && heightDp >= 600) {
            composeRule.onNodeWithTag("donor-request-review-details-pane").assertIsDisplayed()
            composeRule.onNodeWithTag("donor-request-review-actions-pane").assertIsDisplayed()
        } else {
            assertTrue(
                composeRule.onAllNodesWithTag("donor-request-review-details-pane")
                    .fetchSemanticsNodes().isEmpty(),
            )
            assertTrue(
                composeRule.onAllNodesWithTag("donor-request-review-actions-pane")
                    .fetchSemanticsNodes().isEmpty(),
            )
        }
    }

    @Test
    fun donorHomeShowsUsefulSummaryAndOpensAvailableRequests() {
        var openedRequests = false
        composeRule.activity.setContent {
            LifeLinkTheme {
                DonorScreen(
                    state = DonorUiState(profile = profile, requests = listOf(request)),
                    onAction = {},
                    onBack = {},
                    selectedTabKey = "HOME",
                    embeddedInShell = true,
                    onOpenRequests = { openedRequests = true },
                )
            }
        }

        composeRule.onNodeWithText("Donor overview").assertIsDisplayed()
        composeRule.onNodeWithText("Inbox requests").assertIsDisplayed()
        composeRule.onNodeWithText("15 km").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-home-open-requests").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertTrue(openedRequests) }
    }

    @Test
    fun requestCardKeepsResponseActionsInsideTheReviewScreen() {
        composeRule.activity.setContent {
            LifeLinkTheme {
                DonorScreen(
                    state = DonorUiState(profile = profile, requests = listOf(request)),
                    onAction = {},
                    onBack = {},
                    selectedTabKey = "REQUESTS",
                    embeddedInShell = true,
                )
            }
        }

        composeRule.onNodeWithTag("donor-request-card-request-1").assertIsDisplayed()
        composeRule.onNodeWithText("Review details  ›").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Accept").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Decline").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Show location").fetchSemanticsNodes().isEmpty())
    }

}
