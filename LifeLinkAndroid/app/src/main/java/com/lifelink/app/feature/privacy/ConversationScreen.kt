package com.lifelink.app.feature.privacy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.lifelink.app.core.ui.LifeLinkAdaptiveContent
import com.lifelink.app.domain.ChatMessage
import com.lifelink.app.domain.ContactShare
import kotlinx.coroutines.delay

/**
 * Polls while the conversation is resumed and stops automatically in the background.
 */
@Composable
private fun ConversationRefreshEffect(
    conversationId: String?,
    onAction: (PrivacyAction) -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(conversationId, lifecycleOwner) {
        if (conversationId.isNullOrBlank()) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(8_000)
                onAction(PrivacyAction.RefreshConversation)
            }
        }
    }
}

private data class ConversationDraftAcknowledgementState(
    val sentMessage: ChatMessage?,
    val sending: Boolean,
    val message: String?,
    val currentUserId: String,
    val draft: String,
    val draftRevision: Int,
    val submittedDraftRevision: Int?,
)

private data class ConversationDraftAcknowledgementActions(val onClearDraft: () -> Unit, val onClearSubmittedRevision: () -> Unit)

private data class ConversationMessagesListParams(
    val modifier: Modifier,
    val listState: LazyListState,
    val state: PrivacyUiState,
    val currentUserId: String,
    val chatReady: Boolean,
    val onAction: (PrivacyAction) -> Unit,
)

private data class ConversationDialogState(val showReport: Boolean, val reportReason: String, val showBlockConfirm: Boolean)

private data class ConversationDialogActions(
    val onReportReasonChange: (String) -> Unit,
    val onDismissReport: () -> Unit,
    val onDismissBlock: () -> Unit,
    val onAction: (PrivacyAction) -> Unit,
    val onReportSubmitted: () -> Unit,
)

@Composable
private fun ConversationOpenEffect(
    requestId: String,
    donorId: String,
    onReset: () -> Unit,
    onAction: (PrivacyAction) -> Unit,
) {
    LaunchedEffect(requestId, donorId) {
        onReset()
        onAction(PrivacyAction.OpenConversation(requestId, donorId))
    }
}

@Composable
private fun ConversationDraftAcknowledgementEffect(
    state: ConversationDraftAcknowledgementState,
    actions: ConversationDraftAcknowledgementActions,
) {
    LaunchedEffect(state.sentMessage?.messageId, state.sending, state.message) {
        if (state.sentMessage?.senderId == state.currentUserId && state.submittedDraftRevision != null) {
            if (state.draftRevision == state.submittedDraftRevision && state.draft.trim() == state.sentMessage.body) {
                actions.onClearDraft()
            }
            actions.onClearSubmittedRevision()
        } else if (!state.sending && state.message != null) {
            actions.onClearSubmittedRevision()
        }
    }
}

@Composable
private fun ConversationContactShareEffect(
    lastSharedContact: ContactShare?,
    currentUserId: String,
    contactField: String,
    contactValue: String,
    onClearValue: () -> Unit,
) {
    LaunchedEffect(lastSharedContact?.shareId) {
        if (
            lastSharedContact?.sharedBy == currentUserId &&
            lastSharedContact.field == contactField &&
            lastSharedContact.value == contactValue
        ) {
            onClearValue()
        }
    }
}

@Composable
private fun ConversationAutoScrollEffect(messages: List<ChatMessage>, listState: LazyListState) {
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }
}

/**
 * In-app conversation between the requester and donor of one request. Messages
 * are stored server-side and readable only by those two users. Phone and email
 * stay hidden until either participant explicitly shares them. [participantRole]
 * is resolved by the caller from the authenticated participant's request role.
 */
@Suppress("LongMethod", "LongParameterList")
@Composable
fun ConversationScreen(
    state: PrivacyUiState,
    requestId: String,
    donorId: String,
    currentUserId: String,
    participantName: String = "",
    participantRole: String = if (currentUserId == donorId) "requester" else "donor",
    onAction: (PrivacyAction) -> Unit,
    onBack: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    var draftRevision by remember { mutableStateOf(0) }
    var submittedDraftRevision by remember { mutableStateOf<Int?>(null) }
    ConversationOpenEffect(
        requestId = requestId,
        donorId = donorId,
        onReset = {
            draft = ""
            draftRevision += 1
            submittedDraftRevision = null
        },
        onAction = onAction,
    )
    ConversationRefreshEffect(state.conversationId, onAction)
    // Clear only the unchanged draft version acknowledged by the server.
    ConversationDraftAcknowledgementEffect(
        state = ConversationDraftAcknowledgementState(
            sentMessage = state.lastSentMessage,
            sending = state.sending,
            message = state.message,
            currentUserId = currentUserId,
            draft = draft,
            draftRevision = draftRevision,
            submittedDraftRevision = submittedDraftRevision,
        ),
        actions = ConversationDraftAcknowledgementActions(
            onClearDraft = {
                draft = ""
                draftRevision += 1
            },
            onClearSubmittedRevision = { submittedDraftRevision = null },
        ),
    )
    var contactField by remember { mutableStateOf("phone") }
    var contactValue by remember { mutableStateOf("") }
    ConversationContactShareEffect(
        lastSharedContact = state.lastSharedContact,
        currentUserId = currentUserId,
        contactField = contactField,
        contactValue = contactValue,
        onClearValue = { contactValue = "" },
    )
    var showReport by remember { mutableStateOf(false) }
    var reportReason by remember { mutableStateOf("") }
    var showBlockConfirm by remember { mutableStateOf(false) }
    var showConversationOptions by remember { mutableStateOf(false) }
    var showSavedMessages by remember { mutableStateOf(false) }
    var showSharedContacts by remember { mutableStateOf(false) }
    var showShareContact by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val chatReady = !state.chatLoading && state.conversationId != null
    // Keep the newest message in view as the thread grows.
    ConversationAutoScrollEffect(state.messages, listState)

    LifeLinkAdaptiveContent(
        modifier = Modifier.fillMaxSize(),
        compactMaxWidth = 760.dp,
        expandedMaxWidth = 960.dp,
    ) { contentModifier ->
        Column(
            contentModifier
                .imePadding()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        if (participantName.isNotBlank()) "Chat with $participantName" else "Chat with $participantRole",
                        Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        "Request #${requestId.takeLast(8)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { showConversationOptions = true }, enabled = chatReady) {
                    Icon(Icons.Default.MoreVert, contentDescription = "Conversation options")
                }
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
            state.message?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            state.conversationRefreshError?.let { refreshError ->
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            refreshError,
                            Modifier.weight(1f),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = { onAction(PrivacyAction.RefreshConversation) }) {
                            Text("Retry")
                        }
                    }
                }
            }

            ConversationMessagesList(
                ConversationMessagesListParams(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    listState = listState,
                    state = state,
                    currentUserId = currentUserId,
                    chatReady = chatReady,
                    onAction = onAction,
                ),
            )

            ConversationComposerSection(
                params = ConversationComposerParams(
                    state = state,
                requestId = requestId,
                donorId = donorId,
                draft = draft,
                chatReady = chatReady,
                onDraftChange = {
                    if (it.length <= MAX_MESSAGE_LENGTH) {
                        if (state.messageSendFailed && it != state.pendingMessageBody) {
                            onAction(PrivacyAction.ClearMessage)
                        }
                        draft = it
                        draftRevision += 1
                    }
                },
                onSend = {
                    if (chatReady) {
                        submittedDraftRevision = draftRevision
                        onAction(PrivacyAction.SendMessage(draft))
                    }
                },
                    onAction = onAction,
                ),
            )
        }
    }

    ConversationDialogs(
        state = state,
        chatReady = chatReady,
        contactField = contactField,
        contactValue = contactValue,
        showConversationOptions = showConversationOptions,
        showSavedMessages = showSavedMessages,
        showSharedContacts = showSharedContacts,
        showShareContact = showShareContact,
        onDismissOptions = { showConversationOptions = false },
        onSavedMessages = { showConversationOptions = false; showSavedMessages = true },
        onSharedContacts = { showConversationOptions = false; showSharedContacts = true },
        onShareContact = { showConversationOptions = false; showShareContact = true },
        onReport = { showConversationOptions = false; showReport = true },
        onBlock = { showConversationOptions = false; showBlockConfirm = true },
        onDismissSavedMessages = { showSavedMessages = false },
        onDismissSharedContacts = { showSharedContacts = false },
        onDismissShareContact = { showShareContact = false },
        onContactFieldChange = { contactField = it },
        onContactValueChange = { if (it.length <= MAX_CONTACT_VALUE_LENGTH) contactValue = it },
        onAction = onAction,
    )
    ConversationSafetyDialogs(
        conversationId = state.conversationId.orEmpty(),
        dialogState = ConversationDialogState(
            showReport = showReport,
            reportReason = reportReason,
            showBlockConfirm = showBlockConfirm,
        ),
        actions = ConversationDialogActions(
            onReportReasonChange = { reportReason = it },
            onDismissReport = { showReport = false },
            onDismissBlock = { showBlockConfirm = false },
            onAction = onAction,
            onReportSubmitted = {
                reportReason = ""
                showReport = false
            },
        ),
    )
}

            if (state.conversationId == null && !state.chatLoading) {
                Button(
                    onClick = { onAction(PrivacyAction.OpenConversation(requestId, donorId)) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Try again")
                }
            } else {
                if (state.messageSendFailed) {
                    Text(
                        "Message not sent. Tap Retry to safely try again.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                MessageComposer(
                    draft = draft,
                    sending = state.sending,
                    sendFailed = state.messageSendFailed,
                    enabled = chatReady,
                    onDraftChange = {
                        if (it.length <= MAX_MESSAGE_LENGTH) {
                            if (state.messageSendFailed && it != state.pendingMessageBody) {
                                onAction(PrivacyAction.ClearMessage)
                            }
                            draft = it
                            draftRevision += 1
                        }
                    },
                    onSend = {
                        if (chatReady) {
                            submittedDraftRevision = draftRevision
                            onAction(PrivacyAction.SendMessage(draft))
                        }
                    },
                )
            }
@Composable
private fun ConversationOptionsDialog(
    savedMessagesAvailable: Boolean,
    sharedContactsAvailable: Boolean,
    onDismiss: () -> Unit,
    onSavedMessages: () -> Unit,
    onSharedContacts: () -> Unit,
    onShareContact: () -> Unit,
    onReport: () -> Unit,
    onBlock: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Conversation options") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onSavedMessages, enabled = savedMessagesAvailable, modifier = Modifier.fillMaxWidth()) {
                    Text("Saved messages", modifier = Modifier.fillMaxWidth())
                }
                TextButton(onClick = onSharedContacts, enabled = sharedContactsAvailable, modifier = Modifier.fillMaxWidth()) {
                    Text("Shared contacts", modifier = Modifier.fillMaxWidth())
                }
                TextButton(onClick = onShareContact, modifier = Modifier.fillMaxWidth()) {
                    Text("Share contact", modifier = Modifier.fillMaxWidth())
                }
                TextButton(onClick = onReport, modifier = Modifier.fillMaxWidth()) {
                    Text("Report", modifier = Modifier.fillMaxWidth())
                }
                TextButton(onClick = onBlock, modifier = Modifier.fillMaxWidth()) {
                    Text("Block", modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

private data class ConversationComposerParams(
    val state: PrivacyUiState,
    val requestId: String,
    val donorId: String,
    val draft: String,
    val chatReady: Boolean,
    val onDraftChange: (String) -> Unit,
    val onSend: () -> Unit,
    val onAction: (PrivacyAction) -> Unit,
)

@Composable
private fun ConversationComposerSection(params: ConversationComposerParams) {
    if (params.state.conversationId == null && !params.state.chatLoading) {
        Button(
            onClick = { params.onAction(PrivacyAction.OpenConversation(params.requestId, params.donorId)) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Try again")
        }
    } else {
        if (params.state.messageSendFailed) {
            Text(
                "Message not sent. Tap Retry to safely try again.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        MessageComposer(
            draft = params.draft,
            sending = params.state.sending,
            sendFailed = params.state.messageSendFailed,
            enabled = params.chatReady,
            onDraftChange = params.onDraftChange,
            onSend = params.onSend,
        )
    }
}

@Suppress("LongParameterList")
@Composable
private fun ConversationDialogs(
    state: PrivacyUiState,
    chatReady: Boolean,
    contactField: String,
    contactValue: String,
    showConversationOptions: Boolean,
    showSavedMessages: Boolean,
    showSharedContacts: Boolean,
    showShareContact: Boolean,
    onDismissOptions: () -> Unit,
    onSavedMessages: () -> Unit,
    onSharedContacts: () -> Unit,
    onShareContact: () -> Unit,
    onReport: () -> Unit,
    onBlock: () -> Unit,
    onDismissSavedMessages: () -> Unit,
    onDismissSharedContacts: () -> Unit,
    onDismissShareContact: () -> Unit,
    onContactFieldChange: (String) -> Unit,
    onContactValueChange: (String) -> Unit,
    onAction: (PrivacyAction) -> Unit,
) {
    if (showConversationOptions) {
        ConversationOptionsDialog(
            savedMessagesAvailable = state.savedMessages.isNotEmpty(),
            sharedContactsAvailable = state.contactShares.isNotEmpty(),
            onDismiss = onDismissOptions,
            onSavedMessages = onSavedMessages,
            onSharedContacts = onSharedContacts,
            onShareContact = onShareContact,
            onReport = onReport,
            onBlock = onBlock,
        )
    }
    if (showSavedMessages) {
        AlertDialog(
            onDismissRequest = onDismissSavedMessages,
            title = { Text("Saved messages") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.savedMessages.forEach { Text(it.body, style = MaterialTheme.typography.bodyMedium) }
                }
            },
            confirmButton = { TextButton(onClick = onDismissSavedMessages) { Text("Close") } },
        )
    }
    if (showSharedContacts) {
        AlertDialog(
            onDismissRequest = onDismissSharedContacts,
            title = { Text("Shared contacts") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.contactShares.forEach { share ->
                        Text("${share.field.replaceFirstChar { it.uppercase() }}: ${share.value}")
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismissSharedContacts) { Text("Close") } },
        )
    }
    if (showShareContact) {
        AlertDialog(
            onDismissRequest = onDismissShareContact,
            title = { Text("Share contact") },
            text = {
                ShareContactCard(
                    contactField = contactField,
                    contactValue = contactValue,
                    enabled = chatReady && !state.sharingContact,
                    onFieldChange = onContactFieldChange,
                    onValueChange = onContactValueChange,
                    onShare = {
                        onAction(PrivacyAction.ShareContact(contactField, contactValue))
                        onDismissShareContact()
                    },
                )
            },
            confirmButton = { TextButton(onClick = onDismissShareContact) { Text("Close") } },
        )
    }
}

@Composable
private fun ConversationMessagesList(params: ConversationMessagesListParams) {
    LazyColumn(
        params.modifier,
        state = params.listState,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        conversationStatusItems(params.state)
        conversationMessageItems(params.state, params.currentUserId, params.chatReady, params.onAction)
    }
}

private fun LazyListScope.conversationStatusItems(state: PrivacyUiState) {
    when {
        state.chatLoading -> item {
            Column(
                Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(Modifier.size(28.dp))
                Text("Loading conversation…", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        state.conversationId == null -> item {
            ConversationInlineEmptyState(
                title = "Conversation unavailable",
                body = "This conversation could not be opened. Go back and try again.",
            )
        }
        state.messages.isEmpty() -> item {
            ConversationInlineEmptyState(
                title = "No messages yet",
                body = "Say hello to start the conversation.",
            )
        }
    }
}

@Composable
private fun ConversationInlineEmptyState(title: String, body: String) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            Icons.AutoMirrored.Filled.Chat,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(
            body,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

private fun LazyListScope.conversationMessageItems(
    state: PrivacyUiState,
    currentUserId: String,
    chatReady: Boolean,
    onAction: (PrivacyAction) -> Unit,
) {
    items(state.messages, key = { it.messageId }) { message ->
        val mine = message.senderId == currentUserId
        Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
            MessageBubble(
                message,
                mine,
                deliveryStatus = if (mine && state.lastSentMessage?.messageId == message.messageId) "Sent" else null,
            )
            TextButton(
                onClick = { onAction(PrivacyAction.ToggleSavedMessage(message.messageId)) },
                enabled = chatReady,
            ) {
                Text(if (message.isSaved) "Remove saved message" else "Save message")
            }
        }
    }
}

// Field length limits for the message composer and the contact-share input.
private const val MAX_MESSAGE_LENGTH = 2000
private const val MAX_CONTACT_VALUE_LENGTH = 320

/** Message input row with an IME send action and a send button that shows progress while sending. */
@Composable
private fun MessageComposer(
    draft: String,
    sending: Boolean,
    sendFailed: Boolean,
    enabled: Boolean,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
) {
    val canSend = draft.isNotBlank() && !sending && enabled
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = draft,
            onValueChange = onDraftChange,
            enabled = enabled,
            modifier = Modifier.weight(1f),
            label = { Text("Message") },
            maxLines = 4,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
        )
        Button(
            onClick = onSend,
            enabled = canSend,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 16.dp),
        ) {
            if (sending) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = if (sendFailed) "Retry message" else "Send message",
                    modifier = Modifier.size(18.dp),
                )
                if (sendFailed) Text("Retry")
            }
        }
    }
}

/** Card letting a participant share one contact field (phone or email) with the other. */
@Composable
private fun ShareContactCard(
    contactField: String,
    contactValue: String,
    enabled: Boolean,
    onFieldChange: (String) -> Unit,
    onValueChange: (String) -> Unit,
    onShare: () -> Unit,
) {
    val isPhone = contactField == "phone"
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Share contact details", fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onFieldChange("phone") }, enabled = enabled && !isPhone) { Text("Phone") }
                OutlinedButton(onClick = { onFieldChange("email") }, enabled = enabled && isPhone) { Text("Email") }
            }
            OutlinedTextField(
                value = contactValue,
                onValueChange = onValueChange,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(if (isPhone) "Phone number" else "Email address") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = if (isPhone) KeyboardType.Phone else KeyboardType.Email),
            )
            Button(onClick = onShare, enabled = enabled && contactValue.isNotBlank()) { Text("Share $contactField") }
            Text(
                "Sharing is recorded in an audit log. You can share each field separately.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage, mine: Boolean, deliveryStatus: String? = null) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Card(
            modifier = Modifier.fillMaxWidth(0.82f).widthIn(max = 560.dp).testTag("conversation-message-bubble"),
            colors =
            CardDefaults.cardColors(
                containerColor =
                if (mine) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                },
            ),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(message.body)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        formatConversationTimestamp(message.createdAt),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    deliveryStatus?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/** Keeps report and block confirmation behavior isolated and easy to regression-test. */
@Composable
private fun ConversationSafetyDialogs(
    conversationId: String,
    dialogState: ConversationDialogState,
    actions: ConversationDialogActions,
) {
    if (dialogState.showReport) {
        AlertDialog(
            onDismissRequest = actions.onDismissReport,
            title = { Text("Report this person") },
            text = {
                OutlinedTextField(
                    value = dialogState.reportReason,
                    onValueChange = { if (it.length <= 500) actions.onReportReasonChange(it) },
                    label = { Text("What happened? (optional)") },
                    minLines = 2,
                    maxLines = 4,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    actions.onAction(PrivacyAction.ReportParticipant(conversationId, dialogState.reportReason))
                    actions.onReportSubmitted()
                }) { Text("Submit report") }
            },
            dismissButton = { TextButton(onClick = actions.onDismissReport) { Text("Cancel") } },
        )
    }
    if (dialogState.showBlockConfirm) {
        AlertDialog(
            onDismissRequest = actions.onDismissBlock,
            title = { Text("Block this person?") },
            text = { Text("They will no longer be able to contact you through LifeLink.") },
            confirmButton = {
                TextButton(onClick = {
                    actions.onAction(PrivacyAction.BlockParticipant(conversationId))
                    actions.onDismissBlock()
                }) { Text("Block") }
            },
            dismissButton = { TextButton(onClick = actions.onDismissBlock) { Text("Cancel") } },
        )
    }
}

