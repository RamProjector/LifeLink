package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lifelink.app.core.auth.UserRole
import com.lifelink.app.core.location.LocalMapLibreStyleJson
import com.lifelink.app.core.navigation.LifeLinkShell
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.core.ui.theme.ThemeMode
import com.lifelink.app.domain.BloodType
import com.lifelink.app.domain.DonorProfile
import com.lifelink.app.domain.DonorRequest
import com.lifelink.app.domain.DonorResponse
import com.lifelink.app.domain.RequestStep
import com.lifelink.app.domain.RequesterContact
import com.lifelink.app.feature.donor.DonorScreen
import com.lifelink.app.feature.donor.DonorUiState
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestScreen
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestUiState
import com.lifelink.app.feature.emergencyrequest.SubmissionState
import com.lifelink.app.feature.privacy.DonorMapScreen
import com.lifelink.app.feature.privacy.PrivacyAction
import com.lifelink.app.feature.privacy.PrivacyUiState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise the new navigation paths and screen callbacks through real Compose interactions. */
@RunWith(AndroidJUnit4::class)
open class ConversationNavigationTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val actions = mutableListOf<PrivacyAction>()
    private val profile =
        DonorProfile(
            donorId = "donor-42",
            displayName = "Alex Donor",
            bloodType = BloodType.O_POS,
            latitude = 14.6,
            longitude = 121.0,
        )
    private val request = DonorRequest("request-42", "O+", 1, "urgent", "Test Hospital", "Test area", 2.0)

    /** Removes the synthetic account's welcome preference so it cannot affect later tests. */
    @After
    fun clearWelcomePreference() {
        composeRule.activity.getSharedPreferences("lifelink_welcome", 0)
            .edit()
            .remove("seen_conversation-test")
            .commit()
    }

    /** Checks requester chat navigation, state restoration, and return to the accepted contact results. */
    @Test
    fun requester_can_open_chat_restore_it_and_return_to_contact_results() {
        val restoration = StateRestorationTester(composeRule)
        renderShell(restoration, UserRole.REQUESTER)
        composeRule.onNodeWithText("Create emergency request").performScrollTo().performClick()
        composeRule.onNodeWithText("Message Alex Donor").performScrollTo().performClick()

        composeRule.onAllNodesWithText("Chat with donor").assertIsDisplayed()
        assertOpenedTimes(1)
        restoration.emulateSavedInstanceStateRestore()
        composeRule.onAllNodesWithText("Chat with donor").assertIsDisplayed()
        assertOpenedTimes(2)

        composeRule.onNodeWithText("Back", substring = false).performClick()
        composeRule.onAllNodesWithText("Chat with donor").assertCountEquals(0)
        composeRule.onNodeWithText("Message Alex Donor").performScrollTo().assertIsDisplayed()
        assertOpenedTimes(2)
    }

    /** Checks that a donor opens chat once and system Back returns to the donor workspace. */
    @Test
    fun donor_can_open_chat_and_system_back_returns_to_the_donor_workspace() {
        renderShell(StateRestorationTester(composeRule), UserRole.DONOR)
        composeRule.onAllNodesWithTag("open-profile").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Profile, notifications, privacy, safety, and app preferences.").assertIsDisplayed()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("open-donor-workspace").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("open-donor-workspace").performScrollTo().assertIsDisplayed().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("donor-workspace-screen").fetchSemanticsNodes().isNotEmpty()
        }
        // Capture the actual destination before asserting so a regression leaves a useful
        // screenshot in the CI artifact rather than only a line-number failure.
        assertTrue(VisualEvidence.capture("lifelink-donor-workspace-after-open.png"))
        composeRule.onNodeWithTag("donor-workspace-screen").assertIsDisplayed()
        composeRule.onNodeWithText("Ready to help", substring = false).assertIsDisplayed()
        composeRule.onAllNodesWithTag("donor-tab-REQUESTS").assertCountEquals(0)
        composeRule.onNodeWithTag("nav-REQUESTS").performClick()
        composeRule.onNodeWithText("Available Requests", substring = false).assertIsDisplayed()
        composeRule.onAllNodesWithText("Message requester").performScrollTo().performClick()

        composeRule.onAllNodesWithText("Chat with requester").assertIsDisplayed()
        assertOpenedTimes(1)
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }

        composeRule.onAllNodesWithText("Chat with requester").assertCountEquals(0)
        composeRule.onNodeWithTag("nav-REQUESTS").assertIsDisplayed().assertIsSelected()
        composeRule.onAllNodesWithText("Message requester").performScrollTo().assertIsDisplayed()
        assertOpenedTimes(1)
    }

    /** Settings subsection back affordance and Android system Back both return to the settings list. */
    @Test
    fun settings_subpage_back_button_and_system_back_return_to_settings_list() {
        renderShell(StateRestorationTester(composeRule), UserRole.REQUESTER)
        composeRule.onAllNodesWithTag("open-profile").performClick()

        composeRule.onNodeWithTag("settings-ACCOUNT").assertIsDisplayed().performClick()
        composeRule.onAllNodesWithContentDescription("Back to all settings")
            .assertIsDisplayed()
            .performClick()
        composeRule.onNodeWithTag("settings-ACCOUNT").assertIsDisplayed()

        composeRule.onNodeWithTag("settings-ACCOUNT").performClick()
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.onAllNodesWithContentDescription("Back to all settings").assertCountEquals(0)
        composeRule.onNodeWithTag("settings-ACCOUNT").assertIsDisplayed()

        val sections = listOf(
            "NOTIFICATIONS" to "Notifications",
            "PRIVACY" to "Privacy, Safety & Legal",
            "THEME" to "Appearance",
            "HELP" to "Help & FAQ",
        )
        sections.forEach { (tag, heading) ->
            composeRule.onNodeWithTag("settings-$tag").performClick()
            composeRule.onNodeWithText(heading, substring = false).assertIsDisplayed()
            composeRule.onAllNodesWithContentDescription("Back to all settings").assertIsDisplayed()
            composeRule.onAllNodesWithContentDescription("Back to all settings").performClick()
            composeRule.onNodeWithTag("settings-$tag").assertIsDisplayed()
        }
    }

    /** Checks donor message-button visibility and callback IDs across unanswered, declined, and accepted states. */
    @Test
    fun donor_message_action_is_available_only_for_accepted_or_arrived_requests() {
        val state = mutableStateOf(DonorUiState(profile = profile, requests = listOf(request)))
        val opened = mutableListOf<Pair<String, String>>()
        composeRule.setContent {
            LifeLinkTheme {
                DonorScreen(state.value, onAction = {}, onBack = {}, onOpenConversation = { requestId, donorId ->
                    opened += requestId to donorId
                })
            }
        }
        composeRule.onNodeWithText("Requests", substring = false).performClick()

        for (response in listOf(null, DonorResponse.DECLINED, DonorResponse.ACCEPTED, DonorResponse.ARRIVED)) {
            composeRule.runOnIdle { state.value = state.value.copy(requests = listOf(request.copy(response = response))) }
            composeRule.onNodeWithText("Test Hospital").performScrollTo().assertIsDisplayed()
            if (response == DonorResponse.ACCEPTED || response == DonorResponse.ARRIVED) {
                composeRule.onAllNodesWithText("Message requester").performScrollTo().performClick()
            } else {
                composeRule.onAllNodesWithText("Message requester").assertCountEquals(0)
            }
        }
        composeRule.runOnIdle { assertEquals(List(2) { "request-42" to "donor-42" }, opened) }
    }

    /** Donor contact actions stay in request management, not in the creation wizard. */
    @Test
    fun request_wizard_does_not_render_donor_contact_results() {
        val state = EmergencyRequestUiState(
            step = RequestStep.REVIEW,
            contacts = listOf(RequesterContact("donor-42", "Alex Donor", "accepted")),
        )
        composeRule.setContent {
            LifeLinkTheme {
                EmergencyRequestScreen(state, onAction = {})
            }
        }
        composeRule.onAllNodesWithText("Alex Donor", substring = false).assertCountEquals(0)
        composeRule.onAllNodesWithText("Message Alex Donor", substring = false).assertCountEquals(0)
    }

    /** Verifies unsaved radius and GPS-only controls survive full-screen editor transitions. */
    @Test
    fun unsaved_profile_radius_and_gps_controls_survive_full_screen_transitions() {
        composeRule.setContent {
            LifeLinkTheme {
                DonorScreen(DonorUiState(profile = profile), onAction = {}, onBack = {})
            }
        }
        composeRule.onNodeWithText("Edit donor profile").performScrollTo().performClick()
        replaceField("Service radius (km)", "27")
        composeRule.onNodeWithText("Update current location").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Open profile in full screen").performClick()

        assertEditorValues()
        composeRule.onNodeWithText("Exit full screen", substring = false).performClick()
        assertEditorValues()
    }

    /** Scrolls the labeled input into view and replaces its text through Compose test semantics. */
    private fun replaceField(label: String, value: String) {
        composeRule.onNodeWithText(label).performScrollTo().performTextReplacement(value)
    }

    /** Asserts the unsaved radius and GPS-only location control remain available. */
    private fun assertEditorValues() {
        composeRule.onNodeWithText("Service radius (km)").performScrollTo().assertTextContains("27")
        composeRule.onNodeWithText("Update current location").performScrollTo().assertIsDisplayed()
    }

    /** Checks on the idle UI thread that every recorded action opens the expected request and donor pair. */
    private fun assertOpenedTimes(count: Int) {
        composeRule.runOnIdle {
            assertEquals(List(count) { PrivacyAction.OpenConversation("request-42", "donor-42") }, actions)
        }
    }

    /** Verifies that the donor map is a labelled top-level destination and navigation remains available. */
    @Test
    fun donor_map_is_a_labeled_top_level_destination_and_navigation_remains_available() {
        renderShell(StateRestorationTester(composeRule), UserRole.REQUESTER)

        composeRule.onNodeWithTag("nav-MAP").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Find donors", substring = false).assertIsDisplayed()
        composeRule.onNodeWithTag("nav-MAP").assertIsSelected()
        composeRule.onNodeWithTag("nav-HOME").assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription("Close donor map").assertCountEquals(0)

        composeRule.onNodeWithTag("nav-HOME").performClick()
        composeRule.onNodeWithText("LifeLink", substring = false).assertIsDisplayed()
    }

    /** Ensures map users can still reach notifications and Profile without restoring the full app bar. */
    @Test
    fun donor_map_shell_shortcuts_open_notifications_and_profile() {
        renderShell(StateRestorationTester(composeRule), UserRole.REQUESTER)
        composeRule.onNodeWithTag("nav-MAP").performClick()
        composeRule.onAllNodesWithTag("open-notifications").assertCountEquals(0)
        composeRule.onAllNodesWithTag("open-profile").assertCountEquals(0)
        composeRule.onNodeWithText("Find donors", substring = false).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("More map options").assertIsDisplayed()
        composeRule.onNodeWithTag("map-shell-shortcuts").performClick()
        composeRule.onAllNodesWithTag("map-open-notifications").assertIsDisplayed()
        composeRule.onNodeWithText("Notifications", substring = false).assertIsDisplayed()
        composeRule.onNodeWithText("Profile", substring = false).assertIsDisplayed()
        composeRule.runOnIdle { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.onAllNodesWithTag("map-open-notifications").assertCountEquals(0)

        composeRule.onNodeWithTag("map-shell-shortcuts").performClick()
        composeRule.onAllNodesWithTag("map-open-notifications").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Activity", substring = false).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Back").performClick()
        // Notifications are a temporary destination; closing them must restore the map.
        composeRule.onNodeWithText("Find donors", substring = false).assertIsDisplayed()
        composeRule.onNodeWithTag("nav-MAP").assertIsSelected()

        composeRule.onNodeWithTag("nav-MAP").performClick()
        composeRule.onNodeWithContentDescription("Show map filters").performClick()
        composeRule.onNodeWithText("O+", substring = false).performClick()
        composeRule.onNodeWithContentDescription("Hide map filters, 1 active filter").assertIsDisplayed()

        composeRule.onNodeWithTag("map-shell-shortcuts").performClick()
        composeRule.onNodeWithTag("map-open-profile").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Profile, notifications, privacy, safety, and app preferences.").assertIsDisplayed()
        composeRule.onNodeWithTag("nav-MAP").performClick()
        composeRule.onNodeWithText("Find donors", substring = false).assertIsDisplayed()
        // Returning from Profile must restore the map's open filter panel and selection.
        composeRule.onNodeWithContentDescription("Hide map filters, 1 active filter").assertIsDisplayed()
    }

    /** Verifies that request-history filters expose their active count and can be cleared together. */
    @Test
    fun request_history_filter_summary_can_clear_filter_and_search() {
        renderShell(StateRestorationTester(composeRule), UserRole.REQUESTER)
        composeRule.onNodeWithTag("nav-REQUESTS").performClick()
        composeRule.onNodeWithTag("request-history-filters")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Request history filters"))
        composeRule.onNodeWithTag("request-history-result-count")
            .assertIsDisplayed()
            .assertTextContains("0 requests found")
        composeRule.onNodeWithTag("request-filter-active").performClick()
        composeRule.onAllNodesWithTag("request-history-filter-summary")
            .assertIsDisplayed()
            .assertTextContains("1 active filter")
        composeRule.onNodeWithTag("request-history-search").performTextReplacement("hospital")
        composeRule.onNodeWithTag("clear-request-history-search")
            .assertIsDisplayed()
            .performClick()
        composeRule.onAllNodesWithTag("request-history-filter-summary")
            .assertTextContains("1 active filter")
        composeRule.onNodeWithText("Clear filters", substring = false).performClick()
        composeRule.onAllNodesWithTag("request-history-filter-summary").assertCountEquals(0)
        composeRule.onNodeWithTag("request-history-search").assertTextContains("")
    }

    /** Verifies that map loading, errors, and empty results are mutually exclusive and truthful. */
    @Test
    fun donor_map_shows_the_correct_loading_error_and_empty_state() {
        val state = mutableStateOf(PrivacyUiState(mapLoading = true))
        composeRule.setContent {
            LifeLinkTheme {
                CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                    DonorMapScreen(state.value, onAction = {}, onBack = {})
                }
            }
        }

        // Shell shortcuts belong only to the embedded map; standalone map flows keep their own chrome.
        assertTrue(composeRule.onAllNodesWithTag("map-shell-shortcuts").fetchSemanticsNodes().isEmpty())

        composeRule.onNodeWithText("Loading donor areas…").assertIsDisplayed()
        composeRule.onAllNodesWithText("No donor areas available").assertCountEquals(0)
        composeRule.onAllNodesWithText("0 areas").assertCountEquals(0)
        composeRule.waitForIdle()
        assertTrue(VisualEvidence.capture("lifelink-phone-light-donor-map-loading-state.png"))

        composeRule.runOnIdle { state.value = PrivacyUiState(mapError = "Could not load donor areas.") }
        composeRule.onNodeWithText("Could not load donor areas.").assertIsDisplayed()
        composeRule.onAllNodesWithText("No donor areas available").assertCountEquals(0)
        composeRule.onAllNodesWithText("0 areas").assertCountEquals(0)

        composeRule.runOnIdle { state.value = PrivacyUiState() }
        composeRule.onAllNodesWithText("No donor areas available").assertIsDisplayed()
    }

    /** Uses a local fixture to verify map-only navigation and donor-map filters without live data. */
    @Test
    fun donor_map_synthetic_fixture_filters_areas_without_live_data() {
        composeRule.setContent {
            LifeLinkTheme {
                CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                    DonorMapScreen(
                        state = SyntheticDonorMapFixture.state,
                        onAction = {},
                        onBack = {},
                    )
                }
            }
        }

        composeRule.onNodeWithTag("donor-map-fullscreen").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("toggle-donor-map-view").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("donor-map-area-list").fetchSemanticsNodes().isEmpty())
        assertTrue(VisualEvidence.capture("lifelink-phone-light-donor-map-synthetic-map-only.png"))

        composeRule.onNodeWithContentDescription("Show map filters").performClick()
        composeRule.onNodeWithText("O+", substring = false).performClick()
        composeRule.onNodeWithContentDescription("Hide map filters, 1 active filter").assertIsDisplayed()
        composeRule.onNodeWithText("1 matching area", substring = false).assertIsDisplayed()
        assertTrue(VisualEvidence.capture("lifelink-phone-light-donor-map-synthetic-blood-filter.png"))

        composeRule.onNodeWithText("Clear filters", substring = false).performClick()
        composeRule.onNodeWithText("Available now", substring = false).performClick()
        composeRule.onNodeWithText("1 matching area", substring = false).assertIsDisplayed()
        assertTrue(VisualEvidence.capture("lifelink-phone-light-donor-map-synthetic-available-filter.png"))

        // Combining blood type and availability must produce a truthful zero-match state.
        composeRule.onNodeWithText("A+", substring = false).performClick()
        composeRule.onNodeWithText("0 matching areas", substring = false).assertIsDisplayed()
        composeRule.onNodeWithText("No areas match these filters", substring = false).assertIsDisplayed()
        composeRule.onNodeWithTag("donor-map-screen-empty-state").assertIsDisplayed()
        assertTrue(VisualEvidence.capture("lifelink-phone-light-donor-map-synthetic-no-matches.png"))

        composeRule.onNodeWithContentDescription("Hide map filters, 2 active filters").performClick()
        composeRule.onNodeWithText("Clear filters", substring = false).performClick()
        composeRule.onNodeWithContentDescription("Show map filters").performClick()
        composeRule.onNodeWithText("2 matching areas", substring = false).assertIsDisplayed()
        assertTrue(VisualEvidence.capture("lifelink-phone-light-donor-map-synthetic-filters-cleared.png"))
    }

    /** Renders a restorable shell for the supplied role, skips welcome, and records privacy actions. */
    private fun renderShell(restoration: StateRestorationTester, role: UserRole) {
        composeRule.activity.getSharedPreferences("lifelink_welcome", 0)
            .edit()
            .putBoolean("seen_conversation-test", true)
            .commit()
        restoration.setContent {
            LifeLinkTheme {
                CompositionLocalProvider(LocalMapLibreStyleJson provides SYNTHETIC_MAP_STYLE_JSON) {
                    LifeLinkShell(
                        state = EmergencyRequestUiState(),
                        onAction = {},
                        donorState = DonorUiState(profile = profile, requests = listOf(request.copy(response = DonorResponse.ACCEPTED))),
                        onDonorAction = {},
                        becomeDonorState = com.lifelink.app.feature.donor.BecomeDonorUiState(loading = false),
                        onBecomeDonorAction = {},
                        privacyState = PrivacyUiState(),
                        onPrivacyAction = { actions += it },
                        role = role,
                        onSwitchRole = {},
                        accountEmail = "conversation@example.invalid",
                        accountUserId = "conversation-test",
                        accountDisplayName = "Test User",
                        profileSaving = false,
                        profileMessage = null,
                        onSaveProfile = {},
                        themeMode = ThemeMode.LIGHT,
                        onThemeModeChange = {},
                        onRequestPasswordReset = {},
                        onSignOut = {},
                        updates = emptyList(),
                        onUpdateRead = {},
                        onMarkAllUpdatesRead = {},
                    )
                }
            }
        }
    }
}
