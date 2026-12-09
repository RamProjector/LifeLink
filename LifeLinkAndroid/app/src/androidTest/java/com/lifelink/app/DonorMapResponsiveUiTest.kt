package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lifelink.app.core.location.LocalMapLibreStyleJson
import com.lifelink.app.core.location.MapLibreMapCallbacks
import com.lifelink.app.core.location.MapLibrePrivacySafeDonorMap
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.core.ui.theme.ThemeMode
import com.lifelink.app.domain.DonorMap
import com.lifelink.app.domain.DonorMapArea
import com.lifelink.app.feature.privacy.DonorMapScreen
import com.lifelink.app.feature.privacy.PrivacyAction
import com.lifelink.app.feature.privacy.PrivacyUiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Focused visual and interaction coverage for the responsive, map-only donor map. */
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
    fun selectingDonorAreaOpensPrivacySafeDetailsAndReturnsToMap() {
        var parentBackCount = 0
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = privacySafeDonorMapState(),
                            onAction = {},
                            onBack = { parentBackCount++ },
                        )
                    }
                }
            }
        }
        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithContentDescription("Donor map rendered")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("donor-map-fullscreen").assertIsDisplayed()
        composeRule.onAllNodesWithTag("toggle-donor-map-view").assertCountEquals(0)
        composeRule.onAllNodesWithTag("donor-map-area-list").assertCountEquals(0)
        composeRule.onNodeWithTag("donor-map-native-view").performTouchInput { click() }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText("Donor area details").fetchSemanticsNodes().isNotEmpty()
        }
        assertPrivacySafeDonorAreaDetails()

        // System Back closes the detail layer without escaping the map destination.
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("donor-map-fullscreen").assertIsDisplayed()
        composeRule.runOnIdle { org.junit.Assert.assertEquals(0, parentBackCount) }

        // The visible Back control must provide the same in-destination behavior.
        composeRule.onNodeWithTag("donor-map-native-view").performTouchInput { click() }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("donor-area-back").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("donor-area-back")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .assertHasClickAction()
        composeRule.onNodeWithTag("donor-area-back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("donor-map-fullscreen").assertIsDisplayed()
    }

    private fun privacySafeDonorMapState() = PrivacyUiState(
        map = DonorMap(
            generatedAt = "2026-10-28T00:00:00Z",
            approximateOnly = true,
            areas = listOf(
                DonorMapArea(
                    areaLabel = "Approximate donor area",
                    latitude = 11.24,
                    longitude = 125.0,
                    radiusMeters = 1000,
                    bloodType = "O+",
                    availability = "available",
                    freshnessAt = "2026-10-28T00:00:00Z",
                    freshnessAgeMinutes = 2,
                    isStale = false,
                ),
            ),
        ),
    )

    private fun assertPrivacySafeDonorAreaDetails() {
        assertVisible("Donor area details")
        assertVisible("Blood type: O+")
        assertVisible(
            "Privacy protected: this view shows an approximate area only. " +
                "Donor identity, contact details, and exact coordinates are not disclosed here.",
        )
    }

    @Test
    fun syntheticMapMarkerTapSelectsTheMatchingApproximateAreaWithoutNetwork() {
        val areas = SyntheticDonorMapFixture.state.map!!.areas
        val firstArea = areas.first()
        val filteredArea = areas.last()
        val harness = SyntheticMapHarness(firstArea)
        renderSyntheticMap(harness)

        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithContentDescription("Donor map rendered")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("donor-map-native-view").assertIsDisplayed()
        tapMapAndAssertSelection(firstArea) { harness.selectedArea.value }
        capture("donor-map-synthetic-marker-selected")

        // Simulate a filter result replacing the visible marker set.
        composeRule.runOnIdle {
            harness.show(listOf(filteredArea), filteredArea)
        }
        composeRule.waitForIdle()
        tapMapAndAssertSelection(filteredArea) { harness.selectedArea.value }
        capture("donor-map-synthetic-filtered-marker-selected")

        // A refresh may change details while the approximate point stays the same.
        val refreshedArea = filteredArea.copy(
            areaLabel = "Synthetic Refreshed Test Area B",
            freshnessAgeMinutes = filteredArea.freshnessAgeMinutes + 1,
            isStale = true,
        )
        composeRule.runOnIdle {
            harness.show(listOf(refreshedArea), filteredArea)
        }
        composeRule.waitForIdle()
        tapMapAndAssertSelection(refreshedArea) { harness.selectedArea.value }
        capture("donor-map-synthetic-marker-metadata-refreshed")

        // A filtered-out marker must not remain tappable at its previous position.
        composeRule.runOnIdle {
            harness.show(listOf(refreshedArea), firstArea)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("donor-map-native-view").performTouchInput { click() }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            org.junit.Assert.assertNull(
                "The filtered-out synthetic marker must not remain on the map",
                harness.selectedArea.value,
            )
        }
    }

    private class SyntheticMapHarness(initialArea: DonorMapArea) {
        val center = mutableStateOf(initialArea)
        val areas = mutableStateOf(listOf(initialArea))
        val selectedArea = mutableStateOf<DonorMapArea?>(null)

        fun show(visibleAreas: List<DonorMapArea>, mapCenter: DonorMapArea) {
            selectedArea.value = null
            areas.value = visibleAreas
            center.value = mapCenter
        }
    }

    private fun renderSyntheticMap(harness: SyntheticMapHarness) {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    MapLibrePrivacySafeDonorMap(
                        latitude = harness.center.value.latitude,
                        longitude = harness.center.value.longitude,
                        areas = harness.areas.value,
                        styleJson = SYNTHETIC_MAP_STYLE_JSON,
                        callbacks = MapLibreMapCallbacks(
                            onAreaSelected = { harness.selectedArea.value = it },
                        ),
                    )
                }
            }
        }
    }

    private fun tapMapAndAssertSelection(
        expectedArea: DonorMapArea,
        selectedArea: () -> DonorMapArea?,
    ) {
        composeRule.onNodeWithTag("donor-map-native-view").performTouchInput { click() }
        composeRule.waitUntil(timeoutMillis = 5_000) {
            selectedArea() == expectedArea
        }
        composeRule.runOnIdle {
            org.junit.Assert.assertEquals(expectedArea, selectedArea())
        }
    }

    @Test
    fun donorMapErrorKeepsMapVisibleAndRetryable() {
        val actions = mutableListOf<com.lifelink.app.feature.privacy.PrivacyAction>()
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = PrivacyUiState(mapError = "Check your connection and try again."),
                            onAction = { actions += it },
                            onBack = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("donor-map-fullscreen").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-map-native-view").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-map-error-feedback").assertIsDisplayed()
        composeRule.onAllNodesWithTag("donor-map-screen-empty-state").assertCountEquals(0)
        composeRule.onAllNodesWithTag("donor-map-empty-state").assertCountEquals(0)
        composeRule.onNodeWithText("Couldn’t load donor areas").assertIsDisplayed()
        composeRule.onNodeWithText("Retry").performClick()
        org.junit.Assert.assertEquals(
            com.lifelink.app.feature.privacy.PrivacyAction.LoadMap,
            actions.last(),
        )
        capture("donor-map-error")
    }

    @Test
    fun emptyDonorMapKeepsMapVisibleAndOffersRefresh() {
        val actions = mutableListOf<com.lifelink.app.feature.privacy.PrivacyAction>()
        val emptyMapState = PrivacyUiState(
            map = DonorMap(
                generatedAt = "2026-10-30T00:00:00Z",
                approximateOnly = true,
                areas = emptyList(),
            ),
        )
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = testTheme) {
                    CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                        DonorMapScreen(
                            state = emptyMapState,
                            onAction = { actions += it },
                            onBack = {},
                            // A single coordinate is not a valid location pair and
                            // must not be combined with the default map fallback.
                            centerLatitude = 11.25,
                            centerLongitude = null,
                        )
                    }
                }
            }
        }
        composeRule.waitUntil(timeoutMillis = 30_000) {
            composeRule.onAllNodesWithContentDescription("Donor map rendered")
                .fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag("donor-map-fullscreen").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-map-native-view").assertIsDisplayed()
        composeRule.onNodeWithTag("donor-map-center-context")
            .assertIsDisplayed()
            .assert(hasText("General map view · not your current location", substring = false))
        composeRule.onNodeWithTag("donor-map-screen-empty-state").assertIsDisplayed()
        composeRule.onAllNodesWithTag("donor-map-empty-state").assertCountEquals(0)
        composeRule.onAllNodesWithText("No donor areas to show").assertCountEquals(0)
        composeRule.onNodeWithText("No donor areas available").assertIsDisplayed()
        composeRule.onNodeWithText("Refresh areas").assertIsDisplayed()
        capture("donor-map-empty")
    }

    private fun assertVisible(label: String) {
        composeRule.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun capture(name: String) {
        val scenario = InstrumentationRegistry.getArguments().getString("scenario", "phone")
        org.junit.Assert.assertTrue(
            "Required screenshot capture failed: $name",
            VisualEvidence.capture("lifelink-$scenario-${testTheme.name.lowercase()}-$name.png"),
        )
    }
}
