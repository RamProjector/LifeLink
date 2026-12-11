package com.lifelink.app.feature.donor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lifelink.app.core.location.MapLibreMapCallbacks
import com.lifelink.app.core.location.MapLibrePrivacySafeDonorMap
import kotlinx.coroutines.delay

/**
 * Donor-only GPS map. Every marker represents one eligible inbox request at a
 * verified facility. It never displays requester GPS or donor discovery areas.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod")
@Composable
fun DonorRequestMapScreen(
    state: DonorUiState,
    onAction: (DonorAction) -> Unit,
    onOpenRequests: (String?) -> Unit,
    onBack: () -> Unit = {},
    embeddedInShell: Boolean = true,
    initialSelectedRequestId: String? = null,
    onSelectionChanged: (String?) -> Unit = {},
) {
    var selectedRequestId by rememberSaveable(state.profile.donorId) { mutableStateOf(initialSelectedRequestId) }
    val selectRequest: (String?) -> Unit = { requestId ->
        selectedRequestId = requestId
        onSelectionChanged(requestId)
    }
    LaunchedEffect(state.profile.donorId) {
        while (true) {
            onAction(DonorAction.LoadRequestMap)
            delay(30_000)
        }
    }
    LaunchedEffect(initialSelectedRequestId) {
        selectedRequestId = initialSelectedRequestId
    }
    LaunchedEffect(state.requestMapPins, state.requestMapLoading, selectedRequestId) {
        if (!state.requestMapLoading && selectedRequestId != null &&
            state.requestMapPins.none { it.requestId == selectedRequestId }
        ) {
            selectRequest(null)
        }
    }
    val selectedPin = state.requestMapPins.firstOrNull { it.requestId == selectedRequestId }
    val centerLatitude = selectedPin?.latitude ?: state.profile.latitude ?: state.requestMapPins.firstOrNull()?.latitude
    val centerLongitude = selectedPin?.longitude ?: state.profile.longitude ?: state.requestMapPins.firstOrNull()?.longitude

    Column(
        modifier = Modifier.fillMaxSize().testTag("donor-request-map-screen"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!embeddedInShell) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("Request map", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    "${state.requestMapPins.size} mapped request${if (state.requestMapPins.size == 1) "" else "s"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(
                onClick = { selectRequest(null) },
                enabled = state.profile.latitude != null && state.profile.longitude != null,
            ) {
                Icon(Icons.Default.MyLocation, contentDescription = "Center on saved donor location")
            }
            IconButton(
                onClick = { onAction(DonorAction.LoadRequestMap) },
                enabled = !state.requestMapLoading,
            ) {
                if (state.requestMapLoading) {
                    CircularProgressIndicator()
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh request map")
                }
            }
        }

        if (centerLatitude != null && centerLongitude != null) {
            MapLibrePrivacySafeDonorMap(
                latitude = centerLatitude,
                longitude = centerLongitude,
                requestPins = state.requestMapPins,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                fullScreen = true,
                callbacks = MapLibreMapCallbacks(
                    onRequestSelected = { pin -> selectRequest(pin.requestId) },
                ),
            )
        } else {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "Complete your donor location setup to open the request map.",
                    modifier = Modifier.padding(24.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        state.requestMapError?.let { error ->
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(error, color = MaterialTheme.colorScheme.onErrorContainer)
                    OutlinedButton(onClick = { onAction(DonorAction.LoadRequestMap) }) {
                        Text("Retry")
                    }
                }
            }
        }

        if (state.requestMapPins.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.requestMapPins, key = { it.requestId }) { pin ->
                    if (pin.requestId == selectedRequestId) {
                        Button(
                            onClick = { selectRequest(pin.requestId) },
                            modifier = Modifier.testTag("donor-request-map-list-${pin.requestId}"),
                        ) {
                            Text("${pin.bloodType} · ${pin.facilityName}")
                        }
                    } else {
                        OutlinedButton(
                            onClick = { selectRequest(pin.requestId) },
                            modifier = Modifier.testTag("donor-request-map-list-${pin.requestId}"),
                        ) {
                            Text("${pin.bloodType} · ${pin.facilityName}")
                        }
                    }
                }
            }
        }

        if (selectedPin != null) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                    .testTag("donor-request-map-preview"),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${selectedPin.bloodType} · ${selectedPin.units} unit${if (selectedPin.units == 1) "" else "s"}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(selectedPin.facilityName, fontWeight = FontWeight.SemiBold)
                    Text(
                        selectedPin.urgency.replaceFirstChar { it.titlecase() } + " · " + selectedPin.status,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "${selectedPin.area} · ${"%.1f".format(selectedPin.distanceKm)} km away",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = {
                            selectRequest(selectedPin.requestId)
                            onOpenRequests(selectedPin.requestId)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Open in Available Requests")
                    }
                }
            }
        } else if (state.requestMapPins.isEmpty() && !state.requestMapLoading && state.requestMapError == null) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("No mapped requests", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Requests without a verified facility destination remain available in Available Requests.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = { onOpenRequests(null) }) {
                        Text("View Available Requests")
                    }
                }
            }
        }
    }
}
