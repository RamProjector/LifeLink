package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lifelink.app.core.location.LocalMapLibreStyleJson
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.core.ui.theme.ThemeMode
import com.lifelink.app.domain.DiscoveredDonor
import com.lifelink.app.domain.DonorMapVisibility
import com.lifelink.app.domain.MatchedDonorLocation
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
    fun donorMapDoesNotRequireVisibilityOptInAndExactShareControlMeetsTouchTarget() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = PrivacyUiState(
                                visibility = DonorMapVisibility(
                                    mapVisible = true,
                                    exactLocationSharingEnabled = false,
                                ),
                                visibilityAvailable = true,
                            ),
                            onAction = {},
                            onBack = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Map privacy controls").performClick()
        composeRule.onNodeWithTag("donor-map-privacy-panel")
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.PaneTitle,
                    "Donor map privacy controls",
                ),
            )
        composeRule.onAllNodesWithTag("donor-visibility-map-row").assertCountEquals(0)
        composeRule.onNodeWithText("Show my exact location to matched requesters").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-visibility-exact-row").assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun exactLocationSharingSaveShowsProgressAndDisablesTheControl() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = PrivacyUiState(
                                visibility = DonorMapVisibility(
                                    mapVisible = true,
                                    exactLocationSharingEnabled = true,
                                ),
                                visibilityAvailable = true,
                                visibilitySaving = true,
                            ),
                            onAction = {},
                            onBack = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Map privacy controls").performClick()

        composeRule.onNodeWithTag("donor-visibility-save-progress").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-visibility-exact-row").assertIsNotEnabled()
    }

    @Test
    fun donorVisibilitySaveFailureIsShownAsInlineError() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = PrivacyUiState(
                                visibility = DonorMapVisibility(
                                    mapVisible = true,
                                    exactLocationSharingEnabled = true,
                                ),
                                visibilityAvailable = true,
                                visibilitySaveError = "Exact-location sharing preference could not be updated.",
                            ),
                            onAction = {},
                            onBack = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Map privacy controls").performClick()

        composeRule.onNodeWithTag("donor-visibility-save-error")
            .assertIsDisplayed()
        composeRule.onNodeWithText("Map visibility could not be updated.")
            .assertIsDisplayed()
    }

    @Test
    fun nonDonorDoesNotSeeInactiveDonorPrivacySwitches() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = PrivacyUiState(visibilityAvailable = false),
                            onAction = {},
                            onBack = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Map privacy controls").performClick()
        composeRule.onNodeWithText(
            "Create a donor profile to manage exact-location sharing.",
        ).assertIsDisplayed()
        composeRule.onAllNodesWithTag("donor-visibility-map-row").assertCountEquals(0)
        composeRule.onAllNodesWithTag("donor-visibility-exact-row").assertCountEquals(0)
    }

    @Test
    fun eligibleDonorProfileCanOpenTheMatchedRequestConversation() {
        val donor = DiscoveredDonor(
            donorId = "donor-1",
            displayName = "Alex Donor",
            bloodType = "O+",
            distanceKm = 2.4,
            travelMinutes = 12,
            score = 0.92,
            explanation = listOf("Available for this request"),
        )
        var requestedDonorId: String? = null

        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = PrivacyUiState(),
                            onAction = {},
                            onBack = {},
                            eligibleDonors = listOf(donor),
                            onRequestChat = { requestedDonorId = it.donorId },
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("toggle-donor-map-view").assertCountEquals(0)
        composeRule.onAllNodesWithTag("donor-map-area-list").assertCountEquals(0)
        composeRule.onNodeWithTag("matched-donors-map-strip").assertIsDisplayed()
        composeRule.onNodeWithTag("matched-donor-map-donor-1").performClick()
        composeRule.onNodeWithText("Alex Donor").assertIsDisplayed()
        composeRule.onNodeWithTag("matched-donor-message")
            .assertIsDisplayed()
            .assert(!SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled))
            .performClick()
        composeRule.runOnIdle {
            assertEquals("donor-1", requestedDonorId)
        }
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

    @Test
    fun donorMapRefreshShowsProgressAndDisablesRepeatedRequests() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = PrivacyUiState(mapLoading = true),
                            onAction = {},
                            onBack = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("refresh-donor-map")
            .assertIsDisplayed()
            .assertIsNotEnabled()
        composeRule.onNodeWithTag("donor-map-loading-indicator").assertIsDisplayed()
    }

    @Test
    fun donorMapPanelsDoNotStackAndBackDismissesTheOpenPanel() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = PrivacyUiState(),
                            onAction = {},
                            onBack = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Show map filters").performClick()
        composeRule.onNodeWithTag("donor-map-filter-panel").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Map privacy controls").performClick()
        composeRule.onAllNodesWithTag("donor-map-filter-panel").assertCountEquals(0)
        composeRule.onNodeWithTag("donor-map-privacy-panel").assertIsDisplayed()

        composeRule.runOnIdle {
            composeRule.activity.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.onAllNodesWithTag("donor-map-privacy-panel").assertCountEquals(0)
    }
}
