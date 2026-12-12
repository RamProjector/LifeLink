package com.lifelink.app.feature.donor

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lifelink.app.domain.DonorRequest
import com.lifelink.app.domain.DonorResponse

/** Focused review of one eligible request, with actions kept separate from its details. */
@Suppress("LongMethod", "LongParameterList")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DonorRequestReviewScreen(
    request: DonorRequest,
    onBack: () -> Unit,
    onOpenMap: () -> Unit,
    onShowSharedLocation: () -> Unit,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onMessageRequester: () -> Unit,
    saving: Boolean,
    locationLoading: Boolean,
    canOpenMap: Boolean,
) {
    BackHandler(onBack = onBack)
    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("donor-request-review"),
        topBar = {
            TopAppBar(
                title = { Text("Request review") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            val availableWidth = maxWidth
            val horizontalGutter = donorReviewHorizontalGutter(availableWidth)
            val compactHeight = maxHeight < 480.dp
            val expandedLayout = availableWidth >= 840.dp && !compactHeight
            Column(
                Modifier.align(androidx.compose.ui.Alignment.TopCenter)
                    .widthIn(max = if (expandedLayout) 960.dp else 680.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(
                        horizontal = horizontalGutter,
                        vertical = if (compactHeight) 12.dp else 16.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(if (compactHeight) 12.dp else 16.dp),
            ) {
                if (expandedLayout) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        Column(
                            Modifier.weight(1f).testTag("donor-request-review-details-pane"),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            DonorRequestReviewSummary(request)
                            DonorRequestReviewDetails(request)
                        }
                        Column(
                            Modifier.weight(1f).testTag("donor-request-review-actions-pane"),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            DonorRequestReviewLocation(
                                canOpenMap = canOpenMap,
                                locationLoading = locationLoading,
                                onOpenMap = onOpenMap,
                                onShowSharedLocation = onShowSharedLocation,
                            )
                            DonorRequestResponseActions(
                                response = request.response,
                                width = availableWidth,
                                saving = saving,
                                onAccept = onAccept,
                                onDecline = onDecline,
                                onMessageRequester = onMessageRequester,
                            )
                        }
                    }
                } else {
                    DonorRequestReviewSummary(request)
                    DonorRequestReviewDetails(request)
                    DonorRequestReviewLocation(
                        canOpenMap = canOpenMap,
                        locationLoading = locationLoading,
                        onOpenMap = onOpenMap,
                        onShowSharedLocation = onShowSharedLocation,
                    )
                    DonorRequestResponseActions(
                        response = request.response,
                        width = availableWidth,
                        saving = saving,
                        onAccept = onAccept,
                        onDecline = onDecline,
                        onMessageRequester = onMessageRequester,
                    )
                }
            }
        }
    }
}

@Composable
private fun DonorRequestReviewSummary(request: DonorRequest) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "${request.bloodType} · ${request.units} unit${if (request.units == 1) "" else "s"}",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            request.urgency.replaceFirstChar { it.titlecase() },
            style = MaterialTheme.typography.labelLarge,
            color = when (request.urgency.lowercase()) {
                "critical" -> MaterialTheme.colorScheme.error
                "urgent" -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.primary
            },
        )
    }
}

@Composable
private fun DonorRequestReviewDetails(request: DonorRequest) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                "Request details",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() },
            )
            DetailRow("Facility", request.facilityName)
            DetailRow("Area", request.area)
            DetailRow("Distance", "${"%.1f".format(request.distanceKm)} km")
            DetailRow("Your response", request.response?.label ?: "Not responded")
        }
    }
}

@Composable
private fun DonorRequestReviewLocation(
    canOpenMap: Boolean,
    locationLoading: Boolean,
    onOpenMap: () -> Unit,
    onShowSharedLocation: () -> Unit,
) {
    OutlinedButton(
        onClick = if (canOpenMap) onOpenMap else onShowSharedLocation,
        enabled = !locationLoading,
        modifier = Modifier.fillMaxWidth().testTag("donor-request-review-location"),
        contentPadding = PaddingValues(vertical = 12.dp),
    ) {
        Icon(Icons.Default.LocationOn, contentDescription = null)
        Text(
            when {
                locationLoading -> "Loading location…"
                canOpenMap -> "View on map"
                else -> "Open shared location"
            },
            Modifier.padding(start = 8.dp),
        )
    }
}

private fun donorReviewHorizontalGutter(width: Dp): Dp = when {
    width < 360.dp -> 12.dp
    width < 600.dp -> 16.dp
    else -> 24.dp
}

@Composable
private fun DonorRequestResponseActions(
    response: DonorResponse?,
    width: Dp,
    saving: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onMessageRequester: () -> Unit,
) {
    when (response) {
        null -> {
            if (width < 380.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onAccept,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth().testTag("donor-request-review-accept"),
                    ) { Text("Accept") }
                    OutlinedButton(
                        onClick = onDecline,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth().testTag("donor-request-review-decline"),
                    ) { Text("Decline") }
                }
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = onAccept,
                        enabled = !saving,
                        modifier = Modifier.weight(1f).testTag("donor-request-review-accept"),
                    ) { Text("Accept") }
                    OutlinedButton(
                        onClick = onDecline,
                        enabled = !saving,
                        modifier = Modifier.weight(1f).testTag("donor-request-review-decline"),
                    ) { Text("Decline") }
                }
            }
        }
        DonorResponse.ACCEPTED, DonorResponse.ARRIVED -> Button(
            onClick = onMessageRequester,
            modifier = Modifier.fillMaxWidth().testTag("donor-request-review-message"),
        ) { Text("Message requester") }
        DonorResponse.DECLINED -> Text(
            "You declined this request.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}
