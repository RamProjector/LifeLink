package com.lifelink.app.feature.privacy

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Request-scoped donor location status. Coordinates are never rendered as text;
 * the map is the only location presentation while the server confirms a live share.
 */
@Suppress("LongMethod")
@Composable
fun MatchedDonorLocationCard(
    state: PrivacyUiState,
    requestId: String,
    donorId: String,
    onAction: (PrivacyAction) -> Unit,
    onShowOnMap: (() -> Unit)? = null,
) {
    LaunchedEffect(requestId, donorId) {
        onAction(PrivacyAction.LoadMatchedLocation(requestId, donorId))
    }
    val location = state.matchedLocation
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Donor location",
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            when {
                state.locationLoading -> Row(
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("Checking location sharing…", style = MaterialTheme.typography.bodySmall)
                }
                location?.shared == true -> {
                    Text(
                        "Exact location is shared for this request.",
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    location.expiresAt?.let { expiry ->
                        Text(
                            "Sharing ends: $expiry",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    onShowOnMap?.let { showOnMap ->
                        OutlinedButton(onClick = showOnMap) { Text("Show on map") }
                    }
                }
                else -> {
                    Text(
                        state.locationError ?: location?.reason
                            ?: "Exact location is not available for this donor.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (state.locationError != null) {
                        OutlinedButton(
                            onClick = { onAction(PrivacyAction.LoadMatchedLocation(requestId, donorId)) },
                        ) { Text("Retry") }
                    }
                    if (location?.canRequest == true) {
                        OutlinedButton(
                            onClick = { onAction(PrivacyAction.ActivateLocationShare(requestId, donorId)) },
                        ) { Text("Request exact location") }
                    }
                }
            }
        }
    }
}
