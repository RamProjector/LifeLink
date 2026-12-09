package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.domain.ActiveRequestSnapshot
import com.lifelink.app.domain.ActiveRequestStatus
import com.lifelink.app.feature.activeRequest.ActiveRequestScreen
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestAction
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestUiState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ActiveRequestScreenTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun contactActivityRetryRefreshesTheCurrentlyDisplayedRequest() {
        val actions = mutableListOf<EmergencyRequestAction>()
        composeRule.activity.setContent {
            LifeLinkTheme {
                ActiveRequestScreen(
                    state = EmergencyRequestUiState(
                        activeRequest = ActiveRequestSnapshot(
                            requestId = "active-request-retry",
                            status = ActiveRequestStatus.MATCHING,
                        ),
                        contactsError = "Could not refresh contact activity",
                    ),
                    onAction = { action -> actions.add(action) },
                    onBack = {},
                    onReviewContacts = {},
                )
            }
        }

        composeRule.onNodeWithText("Could not refresh contact activity").assertIsDisplayed()
        composeRule.onNodeWithText("Retry").performClick()

        composeRule.runOnIdle {
            assertTrue(
                actions.contains(EmergencyRequestAction.RefreshContacts("active-request-retry")),
            )
        }
    }
}
