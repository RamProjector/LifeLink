package com.lifelink.app

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lifelink.app.core.ui.theme.LifeLinkTheme
import com.lifelink.app.data.local.ChatOutboxEntity
import com.lifelink.app.data.local.ChatOutboxStatus
import com.lifelink.app.core.ui.theme.ThemeMode
import com.lifelink.app.domain.ChatMessage
import com.lifelink.app.domain.Conversation
import com.lifelink.app.feature.privacy.ConversationScreen
import com.lifelink.app.feature.privacy.conversationLastMessageListIndex
import com.lifelink.app.feature.privacy.MessagingScreen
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
    fun conversationUsesTheSelectedLightThemeSurface() {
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
        composeRule.waitForIdle()

        val surface = composeRule.onNodeWithTag("conversation-screen-surface").fetchSemanticsNode()
        assertTrue(surface.boundsInRoot.width > 0f)
        assertTrue(surface.boundsInRoot.height > 0f)
    }

    @Test
    fun unsentMessageDraftSurvivesActivityRecreation() {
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
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Message").performTextInput("I can still help.")
        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("I can still help.").assertExists()
        composeRule.onNodeWithText("Message").assertTextEquals("I can still help.")
    }

    @Test
    fun conversationAutoScrollIndexAccountsForLoadingStatusRow() {
        val state = PrivacyUiState(
            conversationId = "conversation-1",
            chatLoading = true,
            messages = listOf(
                ChatMessage(
                    messageId = "message-1",
                    conversationId = "conversation-1",
                    senderId = "requester-1",
                    body = "Earlier message",
                    createdAt = "2026-12-09T10:00:00Z",
                ),
                ChatMessage(
                    messageId = "message-2",
                    conversationId = "conversation-1",
                    senderId = "donor-1",
                    body = "Latest message",
                    createdAt = "2026-12-09T10:01:00Z",
                ),
            ),
        )

        assertTrue(conversationLastMessageListIndex(state, "requester-1") == 2)
        assertTrue(conversationLastMessageListIndex(state.copy(chatLoading = false), "requester-1") == 1)
    }

    @Test
    fun queuedMessagesAreChronologicallyInterleavedWithServerHistory() {
        val timestamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        val queuedAt = timestamp.parse("2026-12-09T10:01:00.500Z")!!.time
        composeRule.activity.setContent {
            LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                ConversationScreen(
                    state = PrivacyUiState(
                        conversationId = "conversation-1",
                        messages = listOf(
                            ChatMessage(
                                messageId = "server-older",
                                conversationId = "conversation-1",
                                senderId = "requester-1",
                                body = "Earlier server message",
                                createdAt = "2026-12-09T12:01:00.100100+02:00",
                            ),
                            ChatMessage(
                                messageId = "server-newer",
                                conversationId = "conversation-1",
                                senderId = "requester-1",
                                body = "Later server message",
                                createdAt = "2026-12-09T12:01:00.900900+02:00",
                            ),
                        ),
                        outboxMessages = listOf(
                            ChatOutboxEntity(
                                ownerId = "requester-1",
                                localId = "queued-middle",
                                conversationId = "conversation-1",
                                body = "Queued middle message",
                                idempotencyKey = "queued-middle-key",
                                status = ChatOutboxStatus.QUEUED,
                                createdAtEpochMillis = queuedAt,
                            ),
                        ),
                    ),
                    requestId = "request-1",
                    donorId = "donor-1",
                    currentUserId = "requester-1",
                    onAction = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        val earlier = composeRule.onNodeWithText("Earlier server message").fetchSemanticsNode().boundsInRoot.top
        val queued = composeRule.onNodeWithText("Queued middle message").fetchSemanticsNode().boundsInRoot.top
        val later = composeRule.onNodeWithText("Later server message").fetchSemanticsNode().boundsInRoot.top
        assertTrue(earlier < queued)
        assertTrue(queued < later)
    }

    @Test
    fun readerScrollPositionSurvivesActivityRecreation() {
        val messages = (1..16).map { index ->
            ChatMessage(
                messageId = "message-$index",
                conversationId = "conversation-1",
                senderId = "donor-1",
                body = "Older message $index",
                createdAt = "2026-12-09T10:00:00Z",
            )
        }
        composeRule.activity.setContent {
            LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                ConversationScreen(
                    state = PrivacyUiState(conversationId = "conversation-1", messages = messages),
                    requestId = "request-1",
                    donorId = "donor-1",
                    currentUserId = "requester-1",
                    onAction = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("conversation-message-list").performScrollToIndex(0)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Older message 1").assertExists()

        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Older message 1").assertExists()
    }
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

    @Test
    fun conversationToolsStayOutsideTheMessageFeedUntilOpened() {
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
        composeRule.waitForIdle()

        assertTrue(composeRule.onAllNodesWithText("Share contact").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithContentDescription("Conversation options").performClick()
        assertTrue(composeRule.onAllNodesWithText("Share contact").fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("Report").fetchSemanticsNodes().isNotEmpty())
        assertTrue(composeRule.onAllNodesWithText("Block").fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun conversationShowsParticipantIdentityAndConfirmedSentState() {
        val sent = ChatMessage(
            messageId = "message-sent",
            conversationId = "conversation-1",
            senderId = "requester-1",
            body = "I can help with this request.",
            createdAt = "2026-12-09T10:00:00Z",
        )
        composeRule.activity.setContent {
            LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                ConversationScreen(
                    state = PrivacyUiState(
                        conversationId = "conversation-1",
                        messages = listOf(sent),
                        lastSentMessage = sent,
                    ),
                    requestId = "req-1234",
                    donorId = "donor-1",
                    currentUserId = "requester-1",
                    participantName = "Alex Donor",
                    onAction = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Chat with Alex Donor").assertExists()
        composeRule.onNodeWithText("Sent").assertExists()
        composeRule.onNodeWithText("Request #req-1234").assertExists()
        val backLeft = composeRule.onNodeWithTag("conversation-back").fetchSemanticsNode().boundsInRoot.left
        val titleLeft = composeRule.onNodeWithText("Chat with Alex Donor").fetchSemanticsNode().boundsInRoot.left
        assertTrue("Back navigation should lead the conversation header", backLeft < titleLeft)
    }

    @Test
    fun conversationMessageBubbleUsesAProportionalWidthInsteadOfFillingTheThread() {
        composeRule.activity.setContent {
            LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                ConversationScreen(
                    state = PrivacyUiState(
                        conversationId = "conversation-1",
                        messages = listOf(
                            ChatMessage(
                                messageId = "message-1",
                                conversationId = "conversation-1",
                                senderId = "donor-1",
                                body = "I can help with this request.",
                                createdAt = "2026-12-09T10:00:00Z",
                            ),
                        ),
                    ),
                    requestId = "request-1",
                    donorId = "donor-1",
                    currentUserId = "requester-1",
                    onAction = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        val rootWidth = composeRule.onRoot().fetchSemanticsNode().boundsInRoot.width
        val bubbleWidth = composeRule.onNodeWithTag("conversation-message-bubble")
            .fetchSemanticsNode().boundsInRoot.width

        assertTrue(bubbleWidth > 0f)
        assertTrue(
            "Conversation bubbles should not occupy the entire available thread width",
            bubbleWidth < rootWidth * 0.9f,
        )
    }

    @Test
    fun incomingMessageDoesNotPullReaderAwayFromOlderMessages() {
        val messages = mutableStateListOf<ChatMessage>().apply {
            repeat(25) { index ->
                add(
                    ChatMessage(
                        messageId = "message-${index + 1}",
                        conversationId = "conversation-1",
                        senderId = "donor-1",
                        body = "Message ${index + 1}",
                        createdAt = "2026-12-09T10:00:00Z",
                    ),
                )
            }
        }
        composeRule.activity.setContent {
            val currentMessages = messages.toList()
            LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                ConversationScreen(
                    state = PrivacyUiState(conversationId = "conversation-1", messages = currentMessages),
                    requestId = "request-1",
                    donorId = "donor-1",
                    currentUserId = "requester-1",
                    onAction = {},
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("conversation-message-list").performScrollToIndex(0)
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            messages.add(
                ChatMessage(
                    messageId = "message-new",
                    conversationId = "conversation-1",
                    senderId = "donor-1",
                    body = "New incoming message",
                    createdAt = "2026-12-09T10:01:00Z",
                ),
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Message 1").assertIsDisplayed()
        composeRule.onNodeWithText("New incoming message").assertExists()
    }

    @Test
    fun messageSaveActionRemainsAccessibleInsideTheMessageBubble() {
        val message = ChatMessage(
            messageId = "message-save",
            conversationId = "conversation-1",
            senderId = "donor-1",
            body = "Keep this message for later.",
            createdAt = "2026-12-09T10:00:00Z",
        )
        val actions = mutableStateListOf<PrivacyAction>()
        composeRule.activity.setContent {
            LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                ConversationScreen(
                    state = PrivacyUiState(conversationId = "conversation-1", messages = listOf(message)),
                    requestId = "request-1",
                    donorId = "donor-1",
                    currentUserId = "requester-1",
                    onAction = { actions.add(it) },
                    onBack = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Save message").performClick()
        composeRule.runOnIdle {
            assertTrue(actions.contains(PrivacyAction.ToggleSavedMessage("message-save")))
        }
    }


    @Test
    fun expandedInboxSelectionSurvivesActivityRecreation() {
        val conversations = listOf(
            Conversation(
                conversationId = "chat-expanded",
                requestId = "request-expanded-1234",
                donorId = "donor-expanded",
                requesterId = "requester-1",
                participantName = "Alex Donor",
                createdAt = "2026-12-10T09:00:00Z",
            ),
        )
        composeRule.activity.setContent {
            LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                MessagingScreen(
                    state = PrivacyUiState(conversations = conversations),
                    onAction = {},
                    onOpenConversation = { _, _ -> },
                    currentUserId = "requester-1",
                    useListDetailLayout = true,
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("conversation-row-chat-expanded").performClick()
        composeRule.onNodeWithText("Chat with Alex Donor").assertExists()

        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("conversation-list-pane").assertExists()
        composeRule.onNodeWithTag("conversation-detail-pane").assertExists()
        composeRule.onNodeWithText("Chat with Alex Donor").assertExists()
    }

    @Test
    fun messageInboxSearchFiltersChatsAndOpensTheSelectedConversation() {
        val openedConversation = mutableStateOf<Pair<String, String>?>(null)
        val conversations = listOf(
            Conversation(
                conversationId = "chat-alex",
                requestId = "request-alex-1234",
                donorId = "donor-alex",
                requesterId = "requester-1",
                participantName = "Alex Donor",
                lastMessageAt = "2026-12-10T10:00:00Z",
                createdAt = "2026-12-10T09:00:00Z",
                lastMessagePreview = "Latest message preview",
            ),
            Conversation(
                conversationId = "chat-mina",
                requestId = "request-mina-5678",
                donorId = "donor-mina",
                requesterId = "requester-1",
                participantName = "Mina Donor",
                createdAt = "2026-12-10T09:00:00Z",
            ),
        )
        composeRule.activity.setContent {
            LifeLinkTheme(themeMode = ThemeMode.LIGHT) {
                MessagingScreen(
                    state = PrivacyUiState(conversations = conversations),
                    onAction = {},
                    onOpenConversation = { requestId, donorId ->
                        openedConversation.value = requestId to donorId
                    },
                    currentUserId = "requester-1",
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("conversation-search").performTextInput("alex")
        composeRule.onNodeWithText("Alex Donor").assertIsDisplayed()
        composeRule.onNodeWithText("Latest message preview").assertIsDisplayed()
        composeRule.onNodeWithTag("conversation-row-chat-alex").assertHeightIsAtLeast(48.dp)
        assertTrue(composeRule.onAllNodesWithText("Mina Donor").fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithTag("conversation-row-chat-alex").performClick()
        composeRule.runOnIdle {
            assertTrue(openedConversation.value == ("request-alex-1234" to "donor-alex"))
        }
    }

}
