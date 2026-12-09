package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.domain.DiscoveredDonor
import com.lifelink.app.feature.privacy.MatchedDonorProfileScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MatchedDonorProfileResponsiveUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val donor = DiscoveredDonor(
        donorId = "responsive-donor",
        displayName = "Sample donor",
        bloodType = "O+",
        distanceKm = 2.4,
        travelMinutes = 12,
        score = 0.92,
        explanation = listOf("Blood type matches the request."),
    )

    @Test
    fun matchedDonorProfileUsesSingleColumnOnCompactWindows() {
        composeRule.activity.setContent {
            LifeLinkTheme {
                MatchedDonorProfileScreen(
                    donor = donor,
                    onBack = {},
                    onRequestChat = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("matched-donor-profile-compact").assertCountEquals(1)
        composeRule.onAllNodesWithTag("matched-donor-profile-expanded").assertCountEquals(0)
        composeRule.onAllNodesWithTag("matched-donor-message").assertCountEquals(1)
    }

    @Test
    fun matchedDonorProfileUsesTwoColumnsOnExpandedWindows() {
        composeRule.activity.setContent {
            LifeLinkTheme {
                Box(Modifier.requiredWidth(1000.dp).height(900.dp)) {
                    MatchedDonorProfileScreen(
                        donor = donor,
                        onBack = {},
                        onRequestChat = {},
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("matched-donor-profile-expanded").assertCountEquals(1)
        composeRule.onAllNodesWithTag("matched-donor-profile-compact").assertCountEquals(0)
        composeRule.onAllNodesWithTag("matched-donor-message").assertCountEquals(1)
    }
}
