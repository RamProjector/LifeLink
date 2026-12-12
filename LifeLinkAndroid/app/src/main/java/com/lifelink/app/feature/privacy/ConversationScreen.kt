@file:Suppress("TooManyFunctions")

package com.lifelink.app.feature.privacy

import com.lifelink.app.LifeLinkApplication
import com.lifelink.app.core.notifications.ForegroundConversationTracker
import com.lifelink.app.data.realtime.ChatRealtimeClient
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.core.content.FileProvider
import com.lifelink.app.data.local.toChatAttachment
import com.lifelink.app.domain.ChatAttachment
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.rememberUpdatedState


import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.BookmarkBorder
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.lifelink.app.core.ui.LifeLinkAdaptiveContent
import com.lifelink.app.data.local.ChatOutboxStatus
import com.lifelink.app.domain.ChatMessage
import com.lifelink.app.domain.ContactShare
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Formats a local outbox timestamp as UTC ISO-8601 without requiring Android API 26.
 */
internal fun formatOutboxTimestamp(epochMillis: Long): String =
    java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
        timeZone = java.util.TimeZone.getTimeZone("UTC")
    }.format(java.util.Date(epochMillis))

/**
 * Polls while the conversation is resumed and stops automatically in the background.
 */
@Composable
private fun ConversationRefreshEffect(
    conversationId: String?,
    onAction: (PrivacyAction) -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val currentOnAction by rememberUpdatedState(onAction)
    val refreshAfterReconnect = {
        currentOnAction(PrivacyAction.RefreshConversation)
        currentOnAction(PrivacyAction.LoadConversations)
    }
    LaunchedEffect(conversationId, lifecycleOwner) {
        if (conversationId.isNullOrBlank()) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Refresh immediately on resume, then keep a bounded polling fallback.
            refreshAfterReconnect()
            while (true) {
                delay(8_000)
                currentOnAction(PrivacyAction.RefreshConversation)
            }
        }
    }
    DisposableEffect(conversationId, context, lifecycleOwner) {
        if (conversationId.isNullOrBlank()) {
            onDispose { }
        } else {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            var registered = false
            val callback = object : ConnectivityManager.NetworkCallback() {
                @Volatile
                private var hasValidatedNetwork = false

                private fun refreshIfValidated(capabilities: NetworkCapabilities) {
                    val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    if (!validated) {
                        hasValidatedNetwork = false
                        return
                    }
                    if (
                        !hasValidatedNetwork &&
                        lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    ) {
                        hasValidatedNetwork = true
                        refreshAfterReconnect()
                    }
                }

                override fun onAvailable(network: Network) {
                    connectivity.getNetworkCapabilities(network)?.let(::refreshIfValidated)
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    refreshIfValidated(capabilities)
                }

                override fun onLost(network: Network) {
                    hasValidatedNetwork = false
                }
            }
            try {
                connectivity.registerDefaultNetworkCallback(callback)
                registered = true
            } catch (_: SecurityException) {
                // Polling remains active if the platform denies connectivity callbacks.
            }
            onDispose {
                if (registered) runCatching { connectivity.unregisterNetworkCallback(callback) }
            }
        }
    }
}

/**
 * Private Realtime events only wake the existing server-history refresh. The
 * lifecycle-scoped flow is removed when the thread leaves the resumed state.
 */
@Composable
private fun ConversationRealtimeEffect(
    conversationId: String?,
    realtimeClient: ChatRealtimeClient?,
    onAction: (PrivacyAction) -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnAction by rememberUpdatedState(onAction)
    LaunchedEffect(conversationId, realtimeClient, lifecycleOwner) {
        if (conversationId.isNullOrBlank() || realtimeClient == null) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            realtimeClient.observeConversation(conversationId).collect {
                currentOnAction(PrivacyAction.RefreshConversation)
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
    shouldReset: Boolean,
    onReset: () -> Unit,
    onOpened: () -> Unit,
    onAction: (PrivacyAction) -> Unit,
) {
    LaunchedEffect(requestId, donorId) {
        if (shouldReset) onReset()
        onOpened()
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
private fun ConversationTypingEffects(
    conversationId: String?,
    isTypingLocally: Boolean,
    onAction: (PrivacyAction) -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(conversationId, isTypingLocally, lifecycleOwner) {
        if (conversationId.isNullOrBlank()) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!isTypingLocally) {
                onAction(PrivacyAction.UpdateTyping(conversationId, false))
            } else {
                while (true) {
                    onAction(PrivacyAction.UpdateTyping(conversationId, true))
                    delay(4_000)
                }
            }
        }
    }
    LaunchedEffect(conversationId, lifecycleOwner) {
        if (conversationId.isNullOrBlank()) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                onAction(PrivacyAction.RefreshTyping(conversationId))
                delay(3_000)
            }
        }
    }
    DisposableEffect(conversationId) {
        onDispose {
            conversationId?.takeIf { it.isNotBlank() }?.let {
                onAction(PrivacyAction.UpdateTyping(it, false))
            }
        }
    }
}

@Composable
private fun ConversationReadCursorEffect(
    conversationId: String?,
    latestMessageId: String?,
    listState: LazyListState,
    onAction: (PrivacyAction) -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(conversationId, latestMessageId, listState, lifecycleOwner) {
        if (conversationId.isNullOrBlank() || latestMessageId.isNullOrBlank()) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                val layout = listState.layoutInfo
                val lastIndex = layout.totalItemsCount - 1
                lastIndex >= 0 && layout.visibleItemsInfo.any { it.index == lastIndex }
            }.distinctUntilChanged().collectLatest { atBottom ->
                if (atBottom) {
                    while (true) {
                        onAction(PrivacyAction.MarkConversationRead(latestMessageId))
                        delay(8_000)
                    }
                }
            }
        }
    }
}

private fun hasConversationStatusRow(state: PrivacyUiState): Boolean =
    state.chatLoading ||
        state.conversationId == null ||
        (state.messages.isEmpty() && state.outboxMessages.isEmpty())

internal fun conversationLastMessageListIndex(
    state: PrivacyUiState,
    currentUserId: String,
): Int {
    val timelineSize = conversationTimeline(state, currentUserId).size
    val statusItemCount = if (hasConversationStatusRow(state)) 1 else 0
    return statusItemCount + timelineSize - 1
}

@Composable
private fun ConversationAutoScrollEffect(
    state: PrivacyUiState,
    currentUserId: String,
    listState: LazyListState,
) {
    var didInitialScroll by rememberSaveable(state.conversationId) { mutableStateOf(false) }
    val timeline = conversationTimeline(state, currentUserId)
    val lastMessageIndex = conversationLastMessageListIndex(state, currentUserId)
    LaunchedEffect(
        state.conversationId,
        timeline.size,
        timeline.lastOrNull()?.message?.messageId,
        state.chatLoading,
    ) {
        if (timeline.isEmpty()) return@LaunchedEffect
        if (!didInitialScroll) {
            listState.scrollToItem(lastMessageIndex)
            didInitialScroll = true
            return@LaunchedEffect
        }
        val layout = listState.layoutInfo
        val lastVisibleIndex = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
        val readerIsNearBottom = lastVisibleIndex >= layout.totalItemsCount - 2
        if (readerIsNearBottom) listState.animateScrollToItem(lastMessageIndex)
    }
}

@Composable
private fun ActiveConversationNotificationEffect(
    ownerId: String,
    conversationId: String?,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(ownerId, conversationId, lifecycleOwner) {
        if (ownerId.isBlank() || conversationId.isNullOrBlank()) {
            onDispose { }
        } else {
            val deactivate = {
                ForegroundConversationTracker.deactivate(ownerId, conversationId)
            }
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME ->
                        ForegroundConversationTracker.activate(ownerId, conversationId)
                    Lifecycle.Event.ON_PAUSE,
                    Lifecycle.Event.ON_STOP,
                    Lifecycle.Event.ON_DESTROY -> deactivate()
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                ForegroundConversationTracker.activate(ownerId, conversationId)
            }
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                deactivate()
            }
        }
    }
}

/**
 * In-app conversation between the requester and donor of one request. Messages
 * are stored server-side and readable only by those two users. Phone and email
 * stay hidden until either participant explicitly shares them. [participantRole]
 * is resolved by the caller from the authenticated participant's request role.
 */
@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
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
    var draft by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf("") }
    var initializedConversationKey by rememberSaveable(currentUserId) { mutableStateOf<String?>(null) }
    val conversationKey = "$requestId:$donorId"
    val context = LocalContext.current
    val realtimeClient = (context.applicationContext as? LifeLinkApplication)?.chatRealtimeClient
    ActiveConversationNotificationEffect(
        currentUserId,
        state.conversationId.takeIf { initializedConversationKey == conversationKey },
    )
    val attachmentPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { onAction(PrivacyAction.SendAttachment(it)) }
    }
    var isTypingLocally by remember { mutableStateOf(false) }
    var draftRevision by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf(0) }
    var submittedDraftRevision by rememberSaveable(requestId, donorId, currentUserId) {
        mutableStateOf<Int?>(null)
    }
    ConversationOpenEffect(
        requestId = requestId,
        donorId = donorId,
        shouldReset = initializedConversationKey != conversationKey,
        onReset = {
            draft = ""
            isTypingLocally = false
            draftRevision += 1
            submittedDraftRevision = null
        },
        onOpened = { initializedConversationKey = conversationKey },
        onAction = onAction,
    )
    ConversationRefreshEffect(state.conversationId, onAction)
    ConversationRealtimeEffect(state.conversationId, realtimeClient, onAction)
    LaunchedEffect(state.downloadedAttachment) {
        val downloaded = state.downloadedAttachment ?: return@LaunchedEffect
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.files",
                downloaded.file,
            )
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, downloaded.mimeType)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(intent, "Open image"))
        } catch (_: ActivityNotFoundException) {
            // Keep the verified cache file; the user can open it after installing a viewer.
        } finally {
            onAction(PrivacyAction.ClearDownloadedAttachment)
        }
    }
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
    var contactField by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf("phone") }
    var contactValue by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf("") }
    ConversationContactShareEffect(
        lastSharedContact = state.lastSharedContact,
        currentUserId = currentUserId,
        contactField = contactField,
        contactValue = contactValue,
        onClearValue = { contactValue = "" },
    )
    var showReport by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf(false) }
    var reportReason by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf("") }
    var showBlockConfirm by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf(false) }
    var showConversationOptions by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf(false) }
    var showSavedMessages by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf(false) }
    var showSharedContacts by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf(false) }
    var showShareContact by rememberSaveable(requestId, donorId, currentUserId) { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val chatReady = !state.chatLoading && state.conversationId != null
    // Keep the newest message in view as the thread grows.
    ConversationAutoScrollEffect(state, currentUserId, listState)
    ConversationReadCursorEffect(state.conversationId, state.messages.lastOrNull()?.messageId, listState, onAction)
    LaunchedEffect(draftRevision, state.conversationId) {
        if (draft.isBlank()) {
            isTypingLocally = false
        } else {
            isTypingLocally = true
            delay(5_000)
            isTypingLocally = false
        }
    }
    ConversationTypingEffects(state.conversationId, isTypingLocally, onAction)

    Surface(
        modifier = Modifier.fillMaxSize().testTag("conversation-screen-surface"),
        color = MaterialTheme.colorScheme.background,
    ) {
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
                    .padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onBack, modifier = Modifier.testTag("conversation-back")) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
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
                if (state.otherTyping) {
                    Text(
                        "Typing…",
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .semantics {
                                contentDescription = "The other participant is typing"
                                liveRegion = LiveRegionMode.Polite
                            },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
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
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive },
                        )
                    }
                    MessageComposer(
                        state = MessageComposerState(
                            draft = draft,
                            sending = state.sending,
                            sendFailed = state.messageSendFailed && state.pendingMessageBody == draft,
                            enabled = chatReady,
                            uploadingAttachment = state.uploadingAttachment,
                        ),
                        actions = MessageComposerActions(
                            onPickAttachment = {
                                attachmentPicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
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
                                    isTypingLocally = false
                                    onAction(PrivacyAction.SendMessage(draft))
                                }
                            },
                        ),
                    )
                }
            }
        }
    }

    if (showConversationOptions) {
        ConversationOptionsDialog(
            savedMessagesAvailable = state.savedMessages.isNotEmpty(),
            sharedContactsAvailable = state.contactShares.isNotEmpty(),
            onDismiss = { showConversationOptions = false },
            onSavedMessages = {
                showConversationOptions = false
                showSavedMessages = true
            },
            onSharedContacts = {
                showConversationOptions = false
                showSharedContacts = true
            },
            onShareContact = {
                showConversationOptions = false
                showShareContact = true
            },
            onReport = {
                showConversationOptions = false
                showReport = true
            },
            onBlock = {
                showConversationOptions = false
                showBlockConfirm = true
            },
        )
    }

    if (showSavedMessages) {
        AlertDialog(
            onDismissRequest = { showSavedMessages = false },
            title = { Text("Saved messages") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.savedMessages.forEach { saved ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (saved.body != "Image attachment") {
                                Text(saved.body, style = MaterialTheme.typography.bodyMedium)
                            }
                            saved.attachment?.let { attachment ->
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(Icons.Filled.AttachFile, contentDescription = null)
                                    Text(
                                        attachment.fileName,
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 2,
                                    )
                                    TextButton(
                                        onClick = { onAction(PrivacyAction.DownloadAttachment(attachment)) },
                                        enabled = state.downloadingAttachmentId == null,
                                    ) {
                                        if (state.downloadingAttachmentId == attachment.attachmentId) {
                                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                        } else {
                                            Text("Open")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSavedMessages = false }) { Text("Close") } },
        )
    }
    if (showSharedContacts) {
        AlertDialog(
            onDismissRequest = { showSharedContacts = false },
            title = { Text("Shared contacts") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.contactShares.forEach { share ->
                        Text("${share.field.replaceFirstChar { it.uppercase() }}: ${share.value}")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSharedContacts = false }) { Text("Close") } },
        )
    }
    if (showShareContact) {
        AlertDialog(
            onDismissRequest = { showShareContact = false },
            title = { Text("Share contact") },
            text = {
                ShareContactCard(
                    contactField = contactField,
                    contactValue = contactValue,
                    enabled = chatReady && !state.sharingContact,
                    onFieldChange = { contactField = it },
                    onValueChange = { if (it.length <= MAX_CONTACT_VALUE_LENGTH) contactValue = it },
                    onShare = {
                        onAction(PrivacyAction.ShareContact(contactField, contactValue))
                        showShareContact = false
                    },
                )
            },
            confirmButton = { TextButton(onClick = { showShareContact = false }) { Text("Close") } },
        )
    }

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

@Suppress("LongParameterList")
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

@Composable
private fun ConversationMessagesList(params: ConversationMessagesListParams) {
    LazyColumn(
        params.modifier.testTag("conversation-message-list"),
        state = params.listState,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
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
        state.messages.isEmpty() && state.outboxMessages.isEmpty() -> item {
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

@Suppress("CyclomaticComplexMethod")
internal fun chatMessageDeliveryStatus(message: ChatMessage, mine: Boolean): String? =
    when {
        !mine -> null
        message.isReadByRecipient -> "Read"
        else -> "Sent"
    }

internal data class ConversationTimelineEntry(
    val message: ChatMessage,
    val deliveryStatus: String?,
    val outboxRow: com.lifelink.app.data.local.ChatOutboxEntity? = null,
)

internal fun conversationTimeline(
    state: PrivacyUiState,
    currentUserId: String,
): List<ConversationTimelineEntry> {
    val remoteIds = state.messages.mapTo(mutableSetOf()) { it.messageId }
    val remoteEntries = state.messages.map { message ->
        ConversationTimelineEntry(
            message = message,
            deliveryStatus = chatMessageDeliveryStatus(message, message.senderId == currentUserId),
        )
    }
    val localEntries = state.outboxMessages
        .filterNot { row -> row.serverMessageId != null && row.serverMessageId in remoteIds }
        .map { row ->
            val delivery = when (row.status) {
                ChatOutboxStatus.QUEUED -> "Queued"
                ChatOutboxStatus.SENDING -> "Sending"
                ChatOutboxStatus.FAILED -> "Not sent"
                ChatOutboxStatus.ACKNOWLEDGED -> "Sent · syncing"
                else -> "Queued"
            }
            ConversationTimelineEntry(
                message = ChatMessage(
                    messageId = "local:${row.localId}",
                    conversationId = row.conversationId,
                    senderId = currentUserId,
                    body = row.body,
                    createdAt = row.serverCreatedAt ?: formatOutboxTimestamp(row.createdAtEpochMillis),
                    attachment = row.toChatAttachment(),
                ),
                deliveryStatus = delivery,
                outboxRow = row,
            )
        }
    return (remoteEntries + localEntries).sortedWith(
        compareBy<ConversationTimelineEntry> { conversationTimestampMillis(it.message.createdAt) }
            .thenBy { it.message.messageId },
    )
}

private fun conversationTimestampMillis(value: String): Long {
    val normalized = normalizeConversationTimestampFraction(value)
    val formats = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSXX",
        "yyyy-MM-dd'T'HH:mm:ssXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSX",
        "yyyy-MM-dd'T'HH:mm:ssX",
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
    )
    return formats.firstNotNullOfOrNull { pattern ->
        runCatching {
            val parser = java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
                isLenient = false
            }
            val position = java.text.ParsePosition(0)
            parser.parse(normalized, position)?.takeIf { position.index == normalized.length }?.time
        }.getOrNull()
    } ?: 0L
}

private fun normalizeConversationTimestampFraction(value: String): String {
    val match = Regex("""\.(\d+)(?=Z|[+-]\d{2}:?\d{2}$)""").find(value) ?: return value
    val milliseconds = match.groupValues[1].padEnd(ISO_TIMESTAMP_MILLISECOND_DIGITS, '0').take(ISO_TIMESTAMP_MILLISECOND_DIGITS)
    return value.replaceRange(match.range, ".$milliseconds")
}

private fun LazyListScope.conversationMessageItems(
    state: PrivacyUiState,
    currentUserId: String,
    chatReady: Boolean,
    onAction: (PrivacyAction) -> Unit,
) {
    items(
        conversationTimeline(state, currentUserId),
        key = { it.message.messageId },
    ) { entry ->
        val message = entry.message
        val outboxRow = entry.outboxRow
        val mine = message.senderId == currentUserId
        MessageBubble(
            message = message,
            mine = mine,
            deliveryStatus = entry.deliveryStatus,
            actions = MessageBubbleActions(
                onToggleSaved = {
                    if (outboxRow == null) onAction(PrivacyAction.ToggleSavedMessage(message.messageId))
                },
                saveActionEnabled = chatReady && outboxRow == null,
                onDownloadAttachment = { onAction(PrivacyAction.DownloadAttachment(it)) },
                downloadingAttachmentId = state.downloadingAttachmentId,
                onRetry = if (outboxRow?.status == ChatOutboxStatus.FAILED) {
                    { onAction(PrivacyAction.RetryQueuedMessage(outboxRow.localId)) }
                } else {
                    null
                },
            ),
        )
    }
}

// Field length limits for the message composer and the contact-share input.
private const val ISO_TIMESTAMP_MILLISECOND_DIGITS = 3
private const val MAX_MESSAGE_LENGTH = 2000
private const val MAX_CONTACT_VALUE_LENGTH = 320

private data class MessageComposerState(
    val draft: String,
    val sending: Boolean,
    val sendFailed: Boolean,
    val enabled: Boolean,
    val uploadingAttachment: Boolean,
)

private data class MessageComposerActions(
    val onPickAttachment: () -> Unit,
    val onDraftChange: (String) -> Unit,
    val onSend: () -> Unit,
)

/** Message input row with an IME send action and a send button that shows progress while sending. */
@Composable
private fun MessageComposer(
    state: MessageComposerState,
    actions: MessageComposerActions,
) {
    val canSend = state.draft.isNotBlank() && !state.sending && state.enabled
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        IconButton(
            onClick = actions.onPickAttachment,
            enabled = state.enabled && !state.sending && !state.uploadingAttachment,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
        ) {
            if (state.uploadingAttachment) {
                CircularProgressIndicator(
                    Modifier.size(18.dp).semantics { contentDescription = "Uploading image" },
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(Icons.Filled.AttachFile, contentDescription = "Attach an image")
            }
        }
        OutlinedTextField(
            value = state.draft,
            onValueChange = actions.onDraftChange,
            enabled = state.enabled,
            placeholder = { Text("Write a message…") },
            maxLines = 4,
            minLines = 1,
            shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier.weight(1f).testTag("conversation-message-input"),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { if (canSend) actions.onSend() }),
        )
        Button(
            onClick = actions.onSend,
            enabled = canSend,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
        ) {
            if (state.sending) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = if (state.sendFailed) "Retry message" else "Send message",
                    modifier = Modifier.size(18.dp),
                )
                if (state.sendFailed) Text("Retry")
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

private data class MessageBubbleActions(
    val onToggleSaved: () -> Unit,
    val saveActionEnabled: Boolean,
    val onRetry: (() -> Unit)? = null,
    val onDownloadAttachment: ((ChatAttachment) -> Unit)? = null,
    val downloadingAttachmentId: String? = null,
)

@Composable
private fun MessageAttachmentRow(
    attachment: ChatAttachment,
    actions: MessageBubbleActions,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Filled.AttachFile, contentDescription = null)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(attachment.fileName, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
            Text(
                "${(attachment.sizeBytes / 1024).coerceAtLeast(1)} KB · ${attachment.mimeType}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(
            onClick = { actions.onDownloadAttachment?.invoke(attachment) },
            enabled = actions.onDownloadAttachment != null && actions.downloadingAttachmentId == null,
        ) {
            if (actions.downloadingAttachmentId == attachment.attachmentId) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                Text("Open")
            }
        }
    }
}

@Composable
private fun MessageBubble(
    message: ChatMessage,
    mine: Boolean,
    deliveryStatus: String? = null,
    actions: MessageBubbleActions,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Card(
            modifier = Modifier.fillMaxWidth(0.82f).widthIn(max = 560.dp).testTag("conversation-message-bubble"),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomEnd = if (mine) 6.dp else 18.dp,
                bottomStart = if (mine) 18.dp else 6.dp,
            ),
            colors = CardDefaults.cardColors(
                containerColor = if (mine) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                },
            ),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                message.attachment?.let { attachment ->
                    MessageAttachmentRow(attachment, actions)
                }
                if (message.body != "Image attachment") Text(message.body)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            formatConversationTimestamp(message.createdAt),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        deliveryStatus?.let {
                            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    IconButton(
                        onClick = actions.onToggleSaved,
                        enabled = actions.saveActionEnabled,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = if (message.isSaved) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                            contentDescription = if (message.isSaved) "Remove saved message" else "Save message",
                        )
                    }
                }
                actions.onRetry?.let { retry ->
                    TextButton(onClick = retry, modifier = Modifier.align(Alignment.End)) {
                        Text("Retry")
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
