package com.lifelink.app.feature.privacy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lifelink.app.core.location.LocalMapLibreStyleJson
import com.lifelink.app.core.location.MapLibreMapCallbacks
import com.lifelink.app.core.location.MapLibrePrivacySafeDonorMap
import com.lifelink.app.domain.DiscoveredDonor
import kotlinx.coroutines.delay

/**
 * Requester map: one separate marker per donor whose live, request-scoped
 * location share is authorized by the server. No approximate donor areas,
 * clustering, heatmaps, or public donor-directory data are used here.
 */
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@Composable
fun DonorMapScreen(
    state: PrivacyUiState,
    onAction: (PrivacyAction) -> Unit,
    onBack: (() -> Unit)? = null,
    eligibleDonors: List<DiscoveredDonor> = emptyList(),
    onRequestChat: ((DiscoveredDonor) -> Unit)? = null,
    centerLatitude: Double? = null,
    centerLongitude: Double? = null,
    requestId: String? = null,
) {
    val donorIds = remember(eligibleDonors) { eligibleDonors.map { it.donorId } }
    LaunchedEffect(requestId, donorIds) {
        if (requestId.isNullOrBlank()) {
            onAction(PrivacyAction.ClearMatchedDonorPins)
        } else {
            while (true) {
                onAction(PrivacyAction.LoadMatchedDonorPins(requestId, eligibleDonors))
                delay(30_000)
            }
        }
    }
    var selectedDonorId by rememberSaveable(requestId) { mutableStateOf<String?>(null) }
    val selectedDonor = eligibleDonors.firstOrNull { it.donorId == selectedDonorId }

    val pins = if (state.matchedDonorPinsRequestId == requestId) {
        state.matchedDonorPins.filter { pin -> eligibleDonors.any { it.donorId == pin.donorId } }
    } else {
        emptyList()
    }
    val validCenter = centerLatitude != null && centerLongitude != null &&
        centerLatitude.isFinite() && centerLongitude.isFinite() &&
        centerLatitude in -90.0..90.0 && centerLongitude in -180.0..180.0
    val latitude = if (validCenter) centerLatitude!! else pins.firstOrNull()?.latitude
    val longitude = if (validCenter) centerLongitude!! else pins.firstOrNull()?.longitude
    val mapStyleJson = LocalMapLibreStyleJson.current

    BoxWithConstraints(Modifier.fillMaxSize().testTag("requester-donor-map")) {
        val compactHeight = maxHeight < 480.dp
        val horizontalGutter = if (maxWidth < 360.dp) 12.dp else 16.dp
        if (latitude != null && longitude != null) {
            MapLibrePrivacySafeDonorMap(
                latitude = latitude,
                longitude = longitude,
                areas = emptyList(),
                matchedDonorPins = pins,
                modifier = Modifier.fillMaxSize(),
                fullScreen = true,
                callbacks = MapLibreMapCallbacks(
                    onMatchedDonorSelected = { pin -> selectedDonorId = pin.donorId },
                ),
                styleJson = mapStyleJson,
            )
        } else {
            Surface(
                Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    "A request location is needed to position this map.",
                    Modifier.align(Alignment.Center).padding(24.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Row(
            Modifier.align(Alignment.TopCenter)
                .fillMaxWidth()
                .widthIn(max = 1_120.dp)
                .statusBarsPadding()
                .padding(horizontal = horizontalGutter, vertical = if (compactHeight) 6.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            onBack?.let { back ->
                IconButton(onClick = back) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
            Surface(
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shadowElevation = 3.dp,
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(
                        "Donor locations",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        "${pins.size} individually shared location${if (pins.size == 1) "" else "s"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(
                onClick = {
                    if (requestId.isNullOrBlank()) {
                        onAction(PrivacyAction.ClearMatchedDonorPins)
                    } else {
                        onAction(PrivacyAction.LoadMatchedDonorPins(requestId, eligibleDonors))
                    }
                },
                enabled = !state.matchedDonorPinsLoading,
                modifier = Modifier.testTag("refresh-authorized-donor-pins"),
            ) {
                if (state.matchedDonorPinsLoading && pins.isEmpty()) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh shared donor locations")
                }
            }
        }

        if (state.matchedDonorPinsLoading) {
            Card(
                Modifier.align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(
                        horizontal = 16.dp,
                        vertical = if (compactHeight) 8.dp else 16.dp,
                    ),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                Row(
                    Modifier.padding(14.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("Checking shared donor locations…")
                }
            }
        } else if (pins.isEmpty()) {
            Card(
                Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = if (compactHeight) 8.dp else 16.dp).widthIn(max = 420.dp)
                    .testTag("no-authorized-donor-locations"),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(Icons.Default.LocationOn, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(
                        if (state.matchedDonorPinsError != null) "Donor locations unavailable" else "No shared donor locations",
                        fontWeight = FontWeight.SemiBold,
                    )
                    val emptyStateMessage = state.matchedDonorPinsError
                        ?: (
                            "Donors appear here only while they share their location for this request. " +
                                "You can still review eligible donors from Requests."
                            )
                    Text(
                        emptyStateMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (state.matchedDonorPinsError != null) {
                        OutlinedButton(
                            onClick = {
                                requestId?.let { onAction(PrivacyAction.LoadMatchedDonorPins(it, eligibleDonors)) }
                            },
                        ) { Text("Retry") }
                    }
                }
            }
        }

        selectedDonor?.let { donor ->
            Surface(Modifier.fillMaxSize()) {
                MatchedDonorProfileScreen(
                    donor = donor,
                    onBack = { selectedDonorId = null },
                    onRequestChat = onRequestChat?.let { callback -> { callback(donor) } },
                )
            }
        }
    }
}
