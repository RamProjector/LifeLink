package com.lifelink.app.feature.privacy

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.lifelink.app.core.ui.LifeLinkEmptyState
import com.lifelink.app.core.ui.LifeLinkLoadingIndicator
import com.lifelink.app.core.ui.LifeLinkAdaptiveContent
import com.lifelink.app.core.ui.LifeLinkPageHeader
import com.lifelink.app.domain.Conversation
import kotlinx.coroutines.delay
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Loads conversations on entry and chooses compact navigation or expanded list-detail presentation.
 */
@Suppress("LongMethod")
@Composable
fun MessagingScreen(
    state: PrivacyUiState,
    onAction: (PrivacyAction) -> Unit,
    onOpenConversation: (String, String) -> Unit,
    currentUserId: String = "",
    useListDetailLayout: Boolean = false,
    targetConversationId: String? = null,
    targetConversationEventId: String? = null,
) {
    LaunchedEffect(currentUserId) { onAction(PrivacyAction.LoadConversations) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(currentUserId, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(15_000)
                onAction(PrivacyAction.LoadConversations)
            }
        }
    }
    var handledNotificationKey by rememberSaveable(currentUserId) { mutableStateOf<String?>(null) }
    var selectedConversationId by rememberSaveable(currentUserId) { mutableStateOf<String?>(null) }
    var notificationTargetUnavailable by rememberSaveable(currentUserId) { mutableStateOf(false) }
    LaunchedEffect(
        currentUserId,
        selectedConversationId,
        state.conversations,
        state.conversationsLoading,
        state.conversationsError,
    ) {
        val selectedStillExists = state.conversations.any {
            it.conversationId == selectedConversationId
        }
        if (
            selectedConversationId != null &&
            !selectedStillExists &&
            !state.conversationsLoading &&
            state.conversationsError == null
        ) {
            selectedConversationId = null
        }
    }
    LaunchedEffect(targetConversationId, targetConversationEventId) {
        notificationTargetUnavailable = false
    }
    MessagingNotificationEffect(
        state = MessagingNotificationEffectState(
            target = targetConversationId?.let { ConversationNotificationTarget(it, targetConversationEventId) },
            handledNotificationKey = handledNotificationKey,
            uiState = state,
            useListDetailLayout = useListDetailLayout,
        ),
        actions = MessagingNotificationEffectActions(
            onHandledNotification = { handledNotificationKey = it },
            onNotificationTargetUnavailable = { notificationTargetUnavailable = it },
            onSelectConversation = { selectedConversationId = it.conversationId },
            onOpenConversation = onOpenConversation,
        ),
    )
    Surface(
        modifier = Modifier.fillMaxSize().testTag("messaging-screen-surface"),
        color = MaterialTheme.colorScheme.background,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Account for the actual content width after the shell's navigation rail.
            val listPaneWidth = (maxWidth * 0.42f).coerceIn(280.dp, 360.dp)
            if (!useListDetailLayout) {
                ConversationListPane(
                    state = state,
                    selectedConversationId = null,
                    notificationTargetUnavailable = notificationTargetUnavailable,
                    onAction = onAction,
                    onSelectConversation = { conversation ->
                        onOpenConversation(conversation.requestId, conversation.donorId)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Row(Modifier.fillMaxSize()) {
                    ConversationListPane(
                        state = state,
                        selectedConversationId = selectedConversationId,
                        notificationTargetUnavailable = notificationTargetUnavailable,
                        onAction = onAction,
                        onSelectConversation = { selectedConversationId = it.conversationId },
                        modifier = Modifier
                            .width(listPaneWidth)
                            .fillMaxHeight()
                            .semantics { paneTitle = "Conversations" }
                            .testTag("conversation-list-pane"),
                    )
                    androidx.compose.material3.VerticalDivider()
                    ConversationDetailPane(
                        state = state,
                        selectedConversation = state.conversations.firstOrNull {
                            it.conversationId == selectedConversationId
                        },
                        currentUserId = currentUserId,
                        onAction = onAction,
                        onClearSelection = { selectedConversationId = null },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .semantics { paneTitle = "Conversation details" }
                            .testTag("conversation-detail-pane"),
                    )
                }
            }
        }
    }
}

private data class ConversationNotificationTarget(val conversationId: String, val eventId: String?)

private data class MessagingNotificationEffectState(
    val target: ConversationNotificationTarget?,
    val handledNotificationKey: String?,
    val uiState: PrivacyUiState,
    val useListDetailLayout: Boolean,
)

private data class MessagingNotificationEffectActions(
    val onHandledNotification: (String) -> Unit,
    val onNotificationTargetUnavailable: (Boolean) -> Unit,
    val onSelectConversation: (Conversation) -> Unit,
    val onOpenConversation: (String, String) -> Unit,
)

private fun shouldResolveNotificationTarget(
    notificationKey: String?,
    handledNotificationKey: String?,
    state: PrivacyUiState,
): Boolean {
    if (notificationKey == null) return false
    if (notificationKey == handledNotificationKey) return false
    if (state.conversationsLoading) return false
    return state.conversationsError == null
}

@Composable
private fun MessagingNotificationEffect(
    state: MessagingNotificationEffectState,
    actions: MessagingNotificationEffectActions,
) {
    val notificationKey = state.target?.let { "${it.conversationId}|${it.eventId.orEmpty()}" }
    LaunchedEffect(
        notificationKey,
        state.uiState.conversations,
        state.uiState.conversationsLoading,
        state.uiState.conversationsError,
        state.useListDetailLayout,
    ) {
        val resolvedNotificationKey = notificationKey ?: return@LaunchedEffect
        if (!shouldResolveNotificationTarget(resolvedNotificationKey, state.handledNotificationKey, state.uiState)) {
            return@LaunchedEffect
        }

        val conversation = state.uiState.conversations.firstOrNull {
            it.conversationId == state.target?.conversationId
        }
        if (conversation == null) {
            actions.onNotificationTargetUnavailable(true)
            return@LaunchedEffect
        }

        actions.onHandledNotification(resolvedNotificationKey)
        actions.onNotificationTargetUnavailable(false)
        if (state.useListDetailLayout) {
            actions.onSelectConversation(conversation)
        } else {
            actions.onOpenConversation(conversation.requestId, conversation.donorId)
        }
    }
}

@Suppress("LongMethod")
@Composable
private fun ConversationListPane(
    state: PrivacyUiState,
    selectedConversationId: String?,
    notificationTargetUnavailable: Boolean,
    onAction: (PrivacyAction) -> Unit,
    onSelectConversation: (Conversation) -> Unit,
    modifier: Modifier,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val query = searchQuery.trim()
    val filteredConversations = state.conversations.filter { conversation ->
        query.isBlank() ||
            conversation.participantName.contains(query, ignoreCase = true) ||
            conversation.requestId.contains(query, ignoreCase = true)
    }
    LifeLinkAdaptiveContent(modifier = modifier) { contentModifier ->
        Column(contentModifier.padding(vertical = 16.dp)) {
            LifeLinkPageHeader("Messages")
        ConversationSearchField(searchQuery) { searchQuery = it }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            if (notificationTargetUnavailable) {
                item { ConversationUnavailableNotice() }
            }
            when {
                state.conversationsLoading && state.conversations.isEmpty() -> item {
                    LifeLinkLoadingIndicator(label = "Loading conversations…")
                }
                state.conversations.isEmpty() && state.conversationsError != null -> item {
                    ConversationLoadError(state.conversationsError, onRetry = {
                        onAction(PrivacyAction.LoadConversations)
                    })
                }
                state.conversations.isEmpty() -> item {
                    LifeLinkEmptyState(
                        icon = Icons.AutoMirrored.Filled.Chat,
                        title = "No conversations yet",
                        body = "Chats appear when you request chat with a matched participant " +
                            "or receive a contact request.",
                    )
                }
                filteredConversations.isEmpty() -> {
                    if (state.conversationsError != null) {
                        item {
                            ConversationLoadError(state.conversationsError, onRetry = {
                                onAction(PrivacyAction.LoadConversations)
                            })
                        }
                    }
                    item {
                        LifeLinkEmptyState(
                            icon = Icons.AutoMirrored.Filled.Chat,
                            title = "No matching chats",
                            body = "Try another name or request reference.",
                        )
                    }
                }
                else -> {
                    if (state.conversationsError != null) {
                        item {
                            ConversationLoadError(state.conversationsError, onRetry = {
                                onAction(PrivacyAction.LoadConversations)
                            })
                        }
                    }
                    items(filteredConversations, key = { it.conversationId }) { conversation ->
                        ConversationRow(
                            conversation = conversation,
                            selected = selectedConversationId == conversation.conversationId,
                            onOpen = { onSelectConversation(conversation) },
                        )
                    }
                }
            }
        }
        }
    }
}



@Composable
private fun ConversationUnavailableNotice() {
    Card(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Assertive },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                "This conversation is no longer available. It may have been closed or your access may have changed.",
                color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun ConversationSearchField(query: String, onQueryChange: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("conversation-search"),
        placeholder = { Text("Search chats") },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Default.Close, contentDescription = "Clear search")
                }
            }
        },
        singleLine = true,
    )
}

@Composable
private fun ConversationLoadError(error: String, onRetry: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Assertive },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(error, color = MaterialTheme.colorScheme.onErrorContainer)
            Button(onClick = onRetry) { Text("Retry") }
        }
    }
}

@Composable
private fun ConversationDetailPane(
    state: PrivacyUiState,
    selectedConversation: Conversation?,
    currentUserId: String,
    onAction: (PrivacyAction) -> Unit,
    onClearSelection: () -> Unit,
    modifier: Modifier,
) {
    Box(modifier, contentAlignment = Alignment.Center) {
        if (selectedConversation == null) {
            LifeLinkEmptyState(
                icon = Icons.AutoMirrored.Filled.Chat,
                title = "Choose a conversation",
                body = "Select a chat to view messages.",
            )
        } else {
            ConversationScreen(
                state = state,
                requestId = selectedConversation.requestId,
                donorId = selectedConversation.donorId,
                currentUserId = currentUserId,
                participantName = selectedConversation.participantName,
                participantRole = if (selectedConversation.requesterId == currentUserId) "donor" else "requester",
                onAction = onAction,
                onBack = onClearSelection,
            )
        }
    }
}

/**
 * Converts API timestamps to concise device-local labels. Uses platform date APIs
 * supported by the app's API 24 minimum; invalid or legacy values get neutral copy.
 */
internal fun formatConversationTimestamp(timestamp: String, now: Date = Date()): String {
    val normalized = timestamp.replace(
        Regex("(\\.\\d{3})\\d+(?=(Z|[+-]\\d{2}:?\\d{2})$)"),
        "$1",
    )
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
    )
    val parsed = patterns.firstNotNullOfOrNull { pattern ->
        val parser = SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }
        val position = ParsePosition(0)
        parser.parse(normalized, position)?.takeIf { position.index == normalized.length }
    } ?: return "Recent message"

    val localTime = Calendar.getInstance().apply { time = parsed }
    val localNow = Calendar.getInstance().apply { time = now }
    val timeLabel = SimpleDateFormat("h:mm a", Locale.getDefault()).format(parsed)
    val sameDay = localTime.get(Calendar.ERA) == localNow.get(Calendar.ERA) &&
        localTime.get(Calendar.YEAR) == localNow.get(Calendar.YEAR) &&
        localTime.get(Calendar.DAY_OF_YEAR) == localNow.get(Calendar.DAY_OF_YEAR)
    if (sameDay) return "Today · $timeLabel"

    val yesterday = (localNow.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
    val isYesterday = localTime.get(Calendar.ERA) == yesterday.get(Calendar.ERA) &&
        localTime.get(Calendar.YEAR) == yesterday.get(Calendar.YEAR) &&
        localTime.get(Calendar.DAY_OF_YEAR) == yesterday.get(Calendar.DAY_OF_YEAR)
    if (isYesterday) return "Yesterday · $timeLabel"

    val pattern = if (localTime.get(Calendar.YEAR) == localNow.get(Calendar.YEAR)) "MMM d · h:mm a" else "MMM d, yyyy"
    return SimpleDateFormat(pattern, Locale.getDefault()).format(parsed)
}

/** A compact, full-row chat entry with identity, request context, and recency. */
@Composable
private fun ConversationRow(conversation: Conversation, selected: Boolean, onOpen: () -> Unit) {
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 72.dp)
                .clickable(onClickLabel = "Open chat", onClick = onOpen)
                .padding(vertical = 10.dp, horizontal = 4.dp)
                .testTag("conversation-row-${conversation.conversationId}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ConversationAvatar(conversation, selected)
            ConversationRowDetails(conversation, Modifier.weight(1f))
            conversation.lastMessageAt?.let { timestamp ->
                Text(
                    formatConversationTimestamp(timestamp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
            }
            if (conversation.unreadCount > 0) {
                Surface(
                    modifier = Modifier.sizeIn(minWidth = 22.dp, minHeight = 22.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primary,
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (conversation.unreadCount > 99) "99+" else conversation.unreadCount.toString(),
                            color = MaterialTheme.colorScheme.onPrimary,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }
        androidx.compose.material3.HorizontalDivider(
            modifier = Modifier.padding(start = 60.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        )
    }
}

@Composable
private fun ConversationAvatar(conversation: Conversation, selected: Boolean) {
    val initials = conversation.participantName
        .trim()
        .split(Regex("\\s+"))
        .filter { it.isNotBlank() }
        .take(2)
        .joinToString("") { it.take(1).uppercase(Locale.getDefault()) }
        .ifBlank { "LL" }
    Surface(
        modifier = Modifier.size(48.dp),
        shape = CircleShape,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                initials,
                color = if (selected) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onPrimaryContainer
                },
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun ConversationRowDetails(conversation: Conversation, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            conversation.participantName,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
        )
        Text(
            "Request #${conversation.requestId.takeLast(8)}",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
        )
        Text(
            conversation.lastMessagePreview?.takeIf { it.isNotBlank() } ?: "No messages yet",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
