package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.core.ui.theme.ThemeMode
import com.lifelink.app.feature.privacy.ConversationScreen
import com.lifelink.app.feature.privacy.PrivacyAction
import com.lifelink.app.feature.privacy.PrivacyUiState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConversationUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun messageComposerDisablesSendForBlankDraft() {
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                    ConversationScreen(
                        state = PrivacyUiState(conversationId = "conversation-1"),
                        requestId = "request-1",
                        donorId = "donor-1",
                        currentUserId = "requester-1",
                        onAction = {},
                        onBack = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Send message")
            .assertIsNotEnabled()
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun messageComposerSendsNonBlankDraftToActiveConversation() {
        val actions = mutableStateListOf<PrivacyAction>()
        composeRule.activity.runOnUiThread {
            composeRule.activity.setContent {
                LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                    ConversationScreen(
                        state = PrivacyUiState(conversationId = "conversation-1"),
                        requestId = "request-1",
                        donorId = "donor-1",
                        currentUserId = "requester-1",
                        onAction = { actions.add(it) },
                        onBack = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Message").performTextInput("Hello, I can help.")
        composeRule.onNodeWithContentDescription("Send message").performClick()
        composeRule.runOnIdle {
            assertTrue(actions.contains(PrivacyAction.SendMessage("Hello, I can help.")))
        }
    }
}
