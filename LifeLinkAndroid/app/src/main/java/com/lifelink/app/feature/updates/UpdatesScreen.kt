package com.lifelink.app.feature.updates

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lifelink.app.core.ui.LifeLinkEmptyState
import com.lifelink.app.core.ui.LifeLinkPageHeader
import com.lifelink.app.domain.UpdateItem

/**
 * Displays activity and its unread count, or an empty state when [updates] is empty.
 * Delegates opening an item to [onOpen] and marking all items read to [onMarkAllRead].
 */
@Composable
fun UpdatesScreen(
    updates: List<UpdateItem>,
    onOpen: (UpdateItem) -> Unit,
    onMarkAllRead: () -> Unit,
    onBack: () -> Unit = {},
    state: UpdatesUiState = UpdatesUiState(),
    onRetry: () -> Unit = {},
) {
    val unread = updates.count { !it.isRead }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val horizontalGutter = when {
            maxWidth < 360.dp -> 12.dp
            maxWidth < 600.dp -> 16.dp
            else -> 24.dp
        }
        LazyColumn(
            modifier = Modifier.align(Alignment.TopCenter).widthIn(max = 760.dp)
                .fillMaxSize().statusBarsPadding().padding(horizontal = horizontalGutter),
            contentPadding = PaddingValues(top = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { UpdatesHeader(unread, state.actionInProgress, onBack, onMarkAllRead) }
            if (state.errorMessage != null) {
                item { ActivitySyncFeedback(state, onRetry) }
            } else if (state.isRefreshing && updates.isEmpty()) {
                item { ActivityLoadingState() }
            }
            if (updates.isEmpty() && state.errorMessage == null && !state.isRefreshing) {
                item { ActivityEmptyState() }
            } else {
                items(updates, key = { it.id }) { update -> UpdateRow(update, onOpen) }
            }
        }
    }
}

@Composable
private fun UpdatesHeader(
    unread: Int,
    actionInProgress: Boolean,
    onBack: () -> Unit,
    onMarkAllRead: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.material3.IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            LifeLinkPageHeader("Activity")
            Text(
                if (unread == 0) "You’re up to date." else "$unread item${if (unread == 1) "" else "s"} need your attention.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (unread > 0) {
            TextButton(onClick = onMarkAllRead, enabled = !actionInProgress) {
                Text(if (actionInProgress) "Saving…" else "Mark all read")
            }
        }
    }
}

@Composable
private fun ActivitySyncFeedback(state: UpdatesUiState, onRetry: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            state.errorMessage.orEmpty(),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
        TextButton(onClick = onRetry, enabled = !state.isRefreshing) {
            Text(if (state.isRefreshing) "Refreshing…" else "Retry")
        }
    }
}

@Composable
private fun ActivityLoadingState() {
    Text(
        "Loading activity…",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun ActivityEmptyState() {
    LifeLinkEmptyState(
        icon = Icons.Default.CheckCircle,
        title = "Nothing needs your attention",
        body = "Request changes, donor responses, and account notices will appear here when something changes.",
    )
}

/** Displays [update] with unread emphasis, a leading status icon, and a relative timestamp. */
@Composable
private fun UpdateRow(update: UpdateItem, onOpen: (UpdateItem) -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                onClickLabel = if (update.requestId != null) "Open request activity" else "Open activity",
                onClick = { onOpen(update) },
            ),
        colors = CardDefaults.cardColors(
            containerColor = if (update.isRead) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.primaryContainer,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (update.isRead) 1.dp else 2.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            UpdateStatusIcon(update)
            UpdateContent(update)
        }
    }
}

/** Keeps the status marker visually distinct from the activity text. */
@Composable
private fun UpdateStatusIcon(update: UpdateItem) {
    Surface(
        modifier = Modifier.size(36.dp),
        shape = MaterialTheme.shapes.medium,
        color = if (update.isRead) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.primary,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                Icons.Default.NotificationsNone,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = if (update.isRead) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onPrimary,
            )
        }
    }
}

/** Shows the activity title, time, preview, and request destination hint. */
@Composable
private fun RowScope.UpdateContent(update: UpdateItem) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            update.title,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            DateUtils.getRelativeTimeSpanString(
                update.createdAtEpochMillis,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS,
            ).toString(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            update.body,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (update.requestId != null) {
            Text(
                "Tap to open request",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
