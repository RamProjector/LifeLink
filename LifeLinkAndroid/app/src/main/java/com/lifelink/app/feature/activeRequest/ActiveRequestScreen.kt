@file:Suppress("TooManyFunctions")

package com.lifelink.app.feature.activeRequest

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VolunteerActivism
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lifelink.app.core.ui.LifeLinkAdaptiveContent
import com.lifelink.app.core.ui.LifeLinkEmptyState
import com.lifelink.app.core.ui.LifeLinkLoadingIndicator
import com.lifelink.app.domain.ActiveRequestSnapshot
import com.lifelink.app.domain.ActiveRequestStatus
import com.lifelink.app.domain.BloodType
import com.lifelink.app.domain.EmergencyRequestDraft
import com.lifelink.app.domain.RequestHistoryItem
import com.lifelink.app.domain.Urgency
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestAction
import com.lifelink.app.feature.emergencyrequest.EmergencyRequestUiState

/**
 * Live status of the requester's active request: current status, response metrics,
 * donor contact activity, and the fulfil/cancel lifecycle actions.
 */
@Composable
fun ActiveRequestScreen(
    state: EmergencyRequestUiState,
    requestDetails: RequestHistoryItem? = null,
    onAction: (EmergencyRequestAction) -> Unit,
    onBack: () -> Unit,
    onReviewContacts: () -> Unit,
) {
    val active = state.activeRequest
    if (active == null) {
        NoActiveRequestScreen(onBack = onBack)
        return
    }
    ActiveRequestContent(
        state = state,
        active = active,
        requestDetails = requestDetails,
        onAction = onAction,
        onBack = onBack,
        onReviewContacts = onReviewContacts,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NoActiveRequestScreen(onBack: () -> Unit) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Active request", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        LifeLinkAdaptiveContent(
            modifier = Modifier.fillMaxSize().padding(padding),
            compactMaxWidth = 640.dp,
            expandedMaxWidth = 760.dp,
        ) { contentModifier ->
            Column(
                contentModifier.padding(vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    Icons.Default.HourglassEmpty,
                    contentDescription = null,
                    modifier = Modifier.size(44.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.size(16.dp))
                Text(
                    "No active request found",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    "This request may have been completed, cancelled, or is no longer available. " +
                        "Return to Home to check your request history or start a new request.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.size(20.dp))
                Button(onClick = onBack) { Text("Return to Home") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActiveRequestContent(
    state: EmergencyRequestUiState,
    active: ActiveRequestSnapshot,
    requestDetails: RequestHistoryItem?,
    onAction: (EmergencyRequestAction) -> Unit,
    onBack: () -> Unit,
    onReviewContacts: () -> Unit,
) {
    LaunchedEffect(active.requestId) {
        onAction(EmergencyRequestAction.RefreshContacts(active.requestId))
    }
    LaunchedEffect(state.cancelCompleted) {
        if (state.cancelCompleted) {
            onAction(EmergencyRequestAction.CancelHandled)
            onBack()
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text("Active request", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                actions = {
                    IconButton(
                        onClick = { onAction(EmergencyRequestAction.RefreshStatus) },
                        enabled = !state.statusRefreshing,
                    ) {
                        Icon(Icons.Default.Refresh, "Refresh status")
                    }
                },
            )
        },
    ) { padding ->
        LifeLinkAdaptiveContent(
            modifier = Modifier.fillMaxSize().padding(padding),
            compactMaxWidth = 760.dp,
            expandedMaxWidth = 960.dp,
        ) { contentModifier ->
            ActiveRequestBody(
                state = state,
                active = active,
                requestDetails = requestDetails,
                onAction = onAction,
                onReviewContacts = onReviewContacts,
                modifier = contentModifier,
            )
        }
    }
}

@Composable
private fun ActiveRequestBody(
    state: EmergencyRequestUiState,
    active: ActiveRequestSnapshot,
    requestDetails: RequestHistoryItem?,
    onAction: (EmergencyRequestAction) -> Unit,
    onReviewContacts: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val contactedDonors = when {
        state.contacts.isNotEmpty() -> state.contacts.size
        state.contactsRefreshing || state.contactsError != null -> null
        else -> 0
    }
    BoxWithConstraints(modifier.fillMaxSize()) {
        // Classify the live app window, not the physical device model. Short
        // landscape/split windows stay in one scrollable column.
        val compactHeight = activeRequestIsCompactHeight(maxHeight)
        val pageModifier = Modifier
            .align(Alignment.TopCenter)
            .widthIn(max = 1_120.dp)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(
                horizontal = activeRequestHorizontalGutter(maxWidth),
                vertical = activeRequestVerticalPadding(maxHeight),
            )
        if (activeRequestUsesTwoColumns(maxWidth, maxHeight)) {
            ActiveRequestExpandedColumns(
                modifier = pageModifier,
                state = state,
                active = active,
                requestDetails = requestDetails,
                contactedDonors = contactedDonors,
                onAction = onAction,
                onReviewContacts = onReviewContacts,
            )
        } else {
            ActiveRequestCompactColumn(
                modifier = pageModifier,
                content = ActiveRequestCompactContent(state, active, requestDetails, contactedDonors),
                onAction = onAction,
                onReviewContacts = onReviewContacts,
                compactHeight = compactHeight,
            )
        }
    }
}

private fun activeRequestHorizontalGutter(width: Dp): Dp = when {
    width < 360.dp -> 12.dp
    width < 600.dp -> 16.dp
    else -> 24.dp
}

private fun activeRequestIsCompactHeight(height: Dp): Boolean = height < 480.dp

private fun activeRequestUsesTwoColumns(width: Dp, height: Dp): Boolean =
    width >= 840.dp && !activeRequestIsCompactHeight(height)

private fun activeRequestVerticalPadding(height: Dp): Dp =
    if (activeRequestIsCompactHeight(height)) 12.dp else 20.dp

private data class ActiveRequestCompactContent(
    val state: EmergencyRequestUiState,
    val active: ActiveRequestSnapshot,
    val requestDetails: RequestHistoryItem?,
    val contactedDonors: Int?,
)

@Composable
private fun ActiveRequestCompactColumn(
    modifier: Modifier,
    content: ActiveRequestCompactContent,
    onAction: (EmergencyRequestAction) -> Unit,
    onReviewContacts: () -> Unit,
    compactHeight: Boolean,
) {
    val state = content.state
    val active = content.active
    Column(
        modifier.testTag("active-request-compact-layout"),
        verticalArrangement = Arrangement.spacedBy(if (compactHeight) 12.dp else 16.dp),
    ) {
        StatusCard(active)
        content.requestDetails?.let { RequestDetailsCard(it) }
        ProgressCard(active, content.contactedDonors)
        ContactActivityCard(state, active, onAction, onReviewContacts)
        PendingRequestEditControls(state, active, onAction)
        if (active.status == ActiveRequestStatus.MANUAL_BROADCAST) ManualReviewPendingCard()
        if (!active.isTerminal) ActiveRequestActions(state = state, onAction = onAction)
        RequestUpdateFootnote(active)
    }
}

@Composable
private fun ActiveRequestExpandedColumns(
    modifier: Modifier,
    state: EmergencyRequestUiState,
    active: ActiveRequestSnapshot,
    requestDetails: RequestHistoryItem?,
    contactedDonors: Int?,
    onAction: (EmergencyRequestAction) -> Unit,
    onReviewContacts: () -> Unit,
) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            Modifier.weight(1.1f).testTag("active-request-expanded-primary"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            StatusCard(active)
            requestDetails?.let { RequestDetailsCard(it) }
            ProgressCard(active, contactedDonors)
        }
        Column(
            Modifier.weight(0.9f).testTag("active-request-expanded-secondary"),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ContactActivityCard(state, active, onAction, onReviewContacts)
            PendingRequestEditControls(state, active, onAction)
            if (active.status == ActiveRequestStatus.MANUAL_BROADCAST) ManualReviewPendingCard()
            if (!active.isTerminal) ActiveRequestActions(state = state, onAction = onAction)
            RequestUpdateFootnote(active)
        }
    }
}

@Composable
private fun RequestUpdateFootnote(active: ActiveRequestSnapshot) {
    Text(
        "Request ${active.requestId.take(12)} · Updates automatically while active.",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun PendingRequestEditControls(
    state: EmergencyRequestUiState,
    active: ActiveRequestSnapshot,
    onAction: (EmergencyRequestAction) -> Unit,
) {
    if (active.status in setOf(ActiveRequestStatus.MATCHING, ActiveRequestStatus.AWAITING_RESPONSES)) {
        OutlinedButton(
            onClick = { onAction(EmergencyRequestAction.PrepareEditRequest) },
            enabled = !state.editLoading && !state.editSaving,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (state.editLoading) "Loading request…" else "Edit pending request")
        }
    }
    if (state.editDraft == null) {
        state.editError?.let { error ->
            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    } else {
        EditPendingRequestDialog(
            draft = state.editDraft,
            saving = state.editSaving,
            error = state.editError,
            onUpdate = { update -> onAction(EmergencyRequestAction.UpdateEditDraft(update)) },
            onSave = { onAction(EmergencyRequestAction.SaveEditRequest) },
            onDismiss = { onAction(EmergencyRequestAction.DismissEditRequest) },
        )
    }
}

@Composable
private fun ManualReviewPendingCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Manual review pending", fontWeight = FontWeight.SemiBold)
            Text(
                "Automatic matching could not be completed. This status does not send donor " +
                    "notifications; donor contact is a separate, explicit action. Follow your " +
                    "official blood-service coordination process for urgent assistance.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun ActiveRequestActions(
    state: EmergencyRequestUiState,
    onAction: (EmergencyRequestAction) -> Unit,
) {
    var showCancelConfirmation by remember { mutableStateOf(false) }
    var showFulfillConfirmation by remember { mutableStateOf(false) }

    Button(
        onClick = { showFulfillConfirmation = true },
        enabled = !state.statusRefreshing,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(Icons.Default.CheckCircle, contentDescription = null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text("Mark request fulfilled")
    }
    OutlinedButton(
        onClick = { showCancelConfirmation = true },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text("Cancel request")
    }

    if (showFulfillConfirmation) {
        AlertDialog(
            onDismissRequest = { showFulfillConfirmation = false },
            title = { Text("Mark request as fulfilled?") },
            text = {
                Text(
                    "Only continue if the request has been met. This closes the active request " +
                        "and stops further matching.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showFulfillConfirmation = false
                        onAction(EmergencyRequestAction.FulfillRequest)
                    },
                ) { Text("Confirm fulfillment") }
            },
            dismissButton = {
                TextButton(onClick = { showFulfillConfirmation = false }) { Text("Not yet") }
            },
        )
    }
    if (showCancelConfirmation) {
        AlertDialog(
            onDismissRequest = { showCancelConfirmation = false },
            title = { Text("Cancel this request?") },
            text = { Text("Donor alerts will stop and this request will be marked cancelled. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    showCancelConfirmation = false
                    onAction(EmergencyRequestAction.CancelRequest)
                }) { Text("Cancel request") }
            },
            dismissButton = { TextButton(onClick = { showCancelConfirmation = false }) { Text("Keep active") } },
        )
    }
}

/** Shows the requester's own blood need and facility details alongside live status. */
@Composable
private fun RequestDetailsCard(request: RequestHistoryItem) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Request details", fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
            request.bloodType?.let { DetailRow("Blood type", it) }
            request.units?.let { DetailRow("Units", "$it") }
            request.urgency?.let { DetailRow("Urgency", it) }
            request.facilityName?.let { DetailRow("Facility", it) }
            request.area?.let { DetailRow("Area", it) }
            if (request.bloodType == null && request.facilityName == null) {
                Text("Detailed request information is still loading.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.8f),
        )
        Text(
            value,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1.2f),
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
        )
    }
}

/** Hero card: the current status, its reason, and what happens next. */
@Composable
private fun StatusCard(active: ActiveRequestSnapshot) {
    Card(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    modifier = Modifier.size(40.dp),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.primary,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (active.isTerminal) Icons.Default.CheckCircle else Icons.Default.HourglassEmpty,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Text(
                    "Current status",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Text(
                active.status.label,
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            active.reason?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Text(
                if (active.isTerminal) {
                    "This request is no longer accepting responses."
                } else {
                    "Eligible donors are notified according to the matching rules."
                },
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

/** Two metric tiles summarizing how many donors were notified and how many responded. */
@Composable
private fun ProgressCard(active: ActiveRequestSnapshot, contactedDonors: Int?) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Response activity", fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MetricTile("Contacted donors", contactedDonors?.toString() ?: "—", Modifier.weight(1f))
                MetricTile("Donor responses", active.matchesResponded.toString(), Modifier.weight(1f))
            }
            Text(
                "Contacted donors are counted from saved contact requests. Notification delivery is tracked separately.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** A single metric rendered as a tonal tile so the two counts read as a pair. */
@Composable
private fun MetricTile(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.semantics { contentDescription = "$label: $value" },
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(value, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Donor contact activity with loading, empty, error, and populated states. */
@Composable
private fun ContactActivityCard(
    state: EmergencyRequestUiState,
    active: ActiveRequestSnapshot,
    onAction: (EmergencyRequestAction) -> Unit,
    onReviewContacts: () -> Unit,
) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Donor contact activity", fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
            when {
                state.contactsRefreshing && state.contacts.isEmpty() ->
                    LifeLinkLoadingIndicator(label = "Refreshing contact activity\u2026")
                state.contacts.isEmpty() && state.contactsError == null ->
                    LifeLinkEmptyState(
                        icon = Icons.Default.VolunteerActivism,
                        title = "No contact activity yet",
                        body = "Selected donors and their responses will appear here.",
                    )
                state.contacts.isNotEmpty() -> {
                    state.contacts.forEachIndexed { index, contact ->
                        if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        ContactActivityRow(contact)
                    }
                }
            }
            state.contactsError?.let { error ->
                ContactActivityError(
                    error = error,
                    onRetry = { onAction(EmergencyRequestAction.RefreshContacts(active.requestId)) },
                )
            }
            Button(onClick = onReviewContacts, modifier = Modifier.fillMaxWidth()) {
                Text("Review matches and contacts")
            }
        }
    }
}

@Composable
private fun EditPendingRequestDialog(
    draft: EmergencyRequestDraft,
    saving: Boolean,
    error: String?,
    onUpdate: ((EmergencyRequestDraft) -> EmergencyRequestDraft) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    var unitsText by remember(draft.id) { mutableStateOf(draft.units.toString()) }
    var noteText by remember(draft.id) { mutableStateOf(draft.note) }
    var bloodType by remember(draft.id) { mutableStateOf(if (draft.typeUnknown) null else draft.bloodType) }
    var urgency by remember(draft.id) { mutableStateOf(draft.urgency) }
    val units = unitsText.toIntOrNull()

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("Edit pending request") },
        text = {
            EditPendingRequestForm(
                state = EditPendingRequestFormState(
                    draft = draft,
                    bloodType = bloodType,
                    urgency = urgency,
                    unitsText = unitsText,
                    noteText = noteText,
                    units = units,
                    error = error,
                    saving = saving,
                ),
                actions = EditPendingRequestFormActions(
                    onBloodTypeChange = { bloodType = it },
                    onUrgencyChange = { urgency = it },
                    onUnitsChange = { unitsText = it.filter(Char::isDigit).take(2) },
                    onNoteChange = { noteText = it.take(180) },
                ),
            )
        },
        confirmButton = {
            TextButton(
                enabled = !saving && units != null && units in 1..20,
                onClick = {
                    onUpdate { current ->
                        current.copy(
                            bloodType = bloodType,
                            typeUnknown = bloodType == null,
                            units = requireNotNull(units),
                            urgency = urgency,
                            note = noteText,
                        )
                    }
                    onSave()
                },
            ) {
                Text(if (saving) "Saving…" else "Save changes")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text("Cancel") }
        },
    )
}

private data class EditPendingRequestFormState(
    val draft: EmergencyRequestDraft,
    val bloodType: BloodType?,
    val urgency: Urgency,
    val unitsText: String,
    val noteText: String,
    val units: Int?,
    val error: String?,
    val saving: Boolean,
)

private data class EditPendingRequestFormActions(
    val onBloodTypeChange: (BloodType?) -> Unit,
    val onUrgencyChange: (Urgency) -> Unit,
    val onUnitsChange: (String) -> Unit,
    val onNoteChange: (String) -> Unit,
)

@Composable
private fun EditPendingRequestForm(
    state: EditPendingRequestFormState,
    actions: EditPendingRequestFormActions,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "Saved location: ${state.draft.facility?.name ?: "Current requester location"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        EditRequestBloodTypeSelector(state.bloodType, state.saving, actions.onBloodTypeChange)
        OutlinedTextField(
            value = state.unitsText,
            onValueChange = actions.onUnitsChange,
            label = { Text("Units (1–20)") },
            singleLine = true,
            enabled = !state.saving,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        EditRequestUrgencySelector(state.urgency, state.saving, actions.onUrgencyChange)
        OutlinedTextField(
            value = state.noteText,
            onValueChange = actions.onNoteChange,
            label = { Text("Additional note (optional)") },
            enabled = !state.saving,
            maxLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "The saved location, response deadline, contact method, and consent settings remain unchanged.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (state.units != null && state.units !in 1..20) {
            Text("Enter between 1 and 20 units.", color = MaterialTheme.colorScheme.error)
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun EditRequestBloodTypeSelector(
    bloodType: BloodType?,
    saving: Boolean,
    onBloodTypeChange: (BloodType?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, enabled = !saving) {
            Text("Blood type: ${bloodType?.label ?: "Unknown — manual review"}")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("Unknown — manual review") },
                onClick = {
                    onBloodTypeChange(null)
                    expanded = false
                },
            )
            BloodType.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        onBloodTypeChange(option)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun EditRequestUrgencySelector(
    urgency: Urgency,
    saving: Boolean,
    onUrgencyChange: (Urgency) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, enabled = !saving) {
            Text("Urgency: ${urgency.label}")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            Urgency.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.label) },
                    onClick = {
                        onUrgencyChange(option)
                        expanded = false
                    },
                )
            }
        }
    }
}
