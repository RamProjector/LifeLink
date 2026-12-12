package com.lifelink.app.feature.donor

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
 * verified facility. The request drawer lists requests only, never donor profiles.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod")
@OptIn(ExperimentalMaterial3Api::class)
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
    var showRequestDrawer by rememberSaveable(state.profile.donorId) { mutableStateOf(false) }
    val selectRequest: (String?) -> Unit = { requestId ->
        selectedRequestId = requestId
        onSelectionChanged(requestId)
    }
    val requestPins = if (state.requestMapOwnerId == state.profile.donorId) state.requestMapPins else emptyList()
    LaunchedEffect(state.profile.donorId) {
        while (true) {
            onAction(DonorAction.LoadRequestMap)
            delay(30_000)
        }
    }
    LaunchedEffect(initialSelectedRequestId) {
        selectedRequestId = initialSelectedRequestId
    }
    LaunchedEffect(requestPins, state.requestMapLoading, state.requestMapLoaded, selectedRequestId) {
        if (state.requestMapLoaded && !state.requestMapLoading) {
            selectedRequestId?.let { selectedId ->
                if (requestPins.none { it.requestId == selectedId }) {
                    selectRequest(null)
                }
            }
        }
    }
    val selectedPin = requestPins.firstOrNull { it.requestId == selectedRequestId }
    val showNoMappedRequests = selectedPin == null &&
        requestPins.isEmpty() &&
        !state.requestMapLoading &&
        state.requestMapError == null
    val centerLatitude = selectedPin?.latitude ?: state.profile.latitude ?: requestPins.firstOrNull()?.latitude
    val centerLongitude = selectedPin?.longitude ?: state.profile.longitude ?: requestPins.firstOrNull()?.longitude

    Column(
        modifier = Modifier.fillMaxSize().testTag("donor-request-map-screen"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compactHeader = maxWidth < 400.dp
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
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
                            "${requestPins.size} mapped request${if (requestPins.size == 1) "" else "s"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!compactHeader) {
                        DonorRequestMapActions(
                            requestCount = requestPins.size,
                            hasSavedLocation = state.profile.latitude != null && state.profile.longitude != null,
                            loading = state.requestMapLoading,
                            onOpenRequests = { showRequestDrawer = true },
                            onCenter = { selectRequest(null) },
                            onRefresh = { onAction(DonorAction.LoadRequestMap) },
                        )
                    }
                }
                if (compactHeader) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        DonorRequestMapActions(
                            requestCount = requestPins.size,
                            hasSavedLocation = state.profile.latitude != null && state.profile.longitude != null,
                            loading = state.requestMapLoading,
                            onOpenRequests = { showRequestDrawer = true },
                            onCenter = { selectRequest(null) },
                            onRefresh = { onAction(DonorAction.LoadRequestMap) },
                        )
                    }
                }
            }
        }

        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val compactMapHeight = maxHeight < 480.dp
            if (centerLatitude != null && centerLongitude != null) {
                MapLibrePrivacySafeDonorMap(
                    latitude = centerLatitude,
                    longitude = centerLongitude,
                    requestPins = requestPins,
                    modifier = Modifier.fillMaxSize(),
                    fullScreen = true,
                    callbacks = MapLibreMapCallbacks(
                        onRequestSelected = { pin -> selectRequest(pin.requestId) },
                    ),
                )
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "Complete your donor location setup to open the request map.",
                        modifier = Modifier.padding(24.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            selectedPin?.let { pin ->
                Card(
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = if (compactMapHeight) 6.dp else 12.dp)
                        .testTag("donor-request-map-preview"),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    if (compactMapHeight) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    "${pin.bloodType} · ${pin.units} unit${if (pin.units == 1) "" else "s"}" +
                                        " · ${pin.urgency.replaceFirstChar { it.titlecase() }}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(pin.facilityName, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    "${pin.area} · ${"%.1f".format(pin.distanceKm)} km",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Button(
                                onClick = {
                                    selectRequest(pin.requestId)
                                    onOpenRequests(pin.requestId)
                                },
                            ) { Text("Review") }
                        }
                    } else {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    "${pin.bloodType} · ${pin.units} unit${if (pin.units == 1) "" else "s"}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    pin.urgency.replaceFirstChar { it.titlecase() },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (pin.urgency.equals("critical", ignoreCase = true)) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.tertiary
                                    },
                                )
                            }
                            Text(pin.facilityName, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${pin.area} · ${"%.1f".format(pin.distanceKm)} km away",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Button(
                                onClick = {
                                    selectRequest(pin.requestId)
                                    onOpenRequests(pin.requestId)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Review request")
                            }
                        }
                    }
                }
            }

            if (showNoMappedRequests) {
                Card(
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    Column(
                        Modifier.padding(if (compactMapHeight) 12.dp else 16.dp),
                        verticalArrangement = Arrangement.spacedBy(if (compactMapHeight) 4.dp else 6.dp),
                    ) {
                        Text("No mapped requests", fontWeight = FontWeight.SemiBold)
                        if (!compactMapHeight) {
                            Text(
                                "Requests without a verified facility destination remain available in Available Requests.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        OutlinedButton(onClick = { onOpenRequests(null) }) {
                            Text("View available requests")
                        }
                    }
                }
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
    }

    if (showRequestDrawer) {
        ModalBottomSheet(onDismissRequest = { showRequestDrawer = false }) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Mapped requests", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    "Only eligible requests with verified facility locations appear here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).testTag("donor-request-drawer-list"),
                ) {
                    items(requestPins, key = { it.requestId }) { pin ->
                        ListItem(
                            headlineContent = {
                                Text("${pin.bloodType} · ${pin.units} unit${if (pin.units == 1) "" else "s"}")
                            },
                            supportingContent = {
                                Text("${pin.facilityName} · ${"%.1f".format(pin.distanceKm)} km")
                            },
                            trailingContent = {
                                Text(
                                    pin.urgency.replaceFirstChar { it.titlecase() },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            modifier = Modifier.fillMaxWidth()
                                .clickable {
                                    selectRequest(pin.requestId)
                                    showRequestDrawer = false
                                }
                                .testTag("donor-request-map-list-${pin.requestId}"),
                        )
                    }
                }
            }
        }
    }
}
@Composable
private fun DonorRequestMapActions(
    requestCount: Int,
    hasSavedLocation: Boolean,
    loading: Boolean,
    onOpenRequests: () -> Unit,
    onCenter: () -> Unit,
    onRefresh: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedButton(
            onClick = onOpenRequests,
            enabled = requestCount > 0,
            modifier = Modifier.testTag("open-donor-request-drawer"),
        ) {
            Text("Requests ($requestCount)")
        }
        IconButton(onClick = onCenter, enabled = hasSavedLocation) {
            Icon(Icons.Default.MyLocation, contentDescription = "Center on saved donor location")
        }
        IconButton(onClick = onRefresh, enabled = !loading) {
            if (loading) {
                CircularProgressIndicator()
            } else {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh request map")
            }
        }
    }
}
