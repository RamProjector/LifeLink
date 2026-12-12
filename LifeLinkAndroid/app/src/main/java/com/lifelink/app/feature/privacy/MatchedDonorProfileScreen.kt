package com.lifelink.app.feature.privacy

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lifelink.app.core.ui.LifeLinkAdaptiveContent
import com.lifelink.app.domain.DiscoveredDonor

/**
 * Authorized detail view for a matched donor. It deliberately contains no exact
 * coordinates or private contact fields; those remain request-scoped server actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MatchedDonorProfileScreen(
    donor: DiscoveredDonor,
    onBack: () -> Unit,
    onRequestChat: (() -> Unit)? = null,
) {
    BackHandler(onBack = onBack)
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Donor review") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        MatchedDonorProfileBody(
            donor = donor,
            onBack = onBack,
            onRequestChat = onRequestChat,
            modifier = Modifier.fillMaxSize().navigationBarsPadding().padding(padding),
        )
    }
}

@Composable
private fun MatchedDonorProfileBody(
    donor: DiscoveredDonor,
    onBack: () -> Unit,
    onRequestChat: (() -> Unit)?,
    modifier: Modifier,
) {
    LifeLinkAdaptiveContent(
        modifier = modifier,
        compactMaxWidth = 760.dp,
        expandedMaxWidth = 880.dp,
    ) { contentModifier ->
        BoxWithConstraints(contentModifier) {
            val expandedLayout = maxWidth >= 840.dp
            val compactHeight = maxHeight < 560.dp
            val sectionSpacing = if (compactHeight) 12.dp else 16.dp
            val verticalGutter = if (compactHeight) 10.dp else 16.dp
            if (expandedLayout) {
                Column(
                    Modifier.fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = verticalGutter)
                        .testTag("matched-donor-profile-expanded"),
                    verticalArrangement = Arrangement.spacedBy(sectionSpacing),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(
                            Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            MatchedDonorIdentityCard(donor)
                            MatchedDonorMatchDetails(donor)
                        }
                        Column(
                            Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            MatchedDonorPrivacyCard()
                            MatchedDonorActions(onBack, onRequestChat)
                        }
                    }
                }
            } else {
                Column(
                    Modifier.fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = verticalGutter)
                        .testTag("matched-donor-profile-compact"),
                    verticalArrangement = Arrangement.spacedBy(sectionSpacing),
                ) {
                    MatchedDonorIdentityCard(donor)
                    MatchedDonorMatchDetails(donor)
                    MatchedDonorPrivacyCard()
                    MatchedDonorActions(onBack, onRequestChat)
                }
            }
        }
    }
}

@Composable
private fun MatchedDonorActions(onBack: () -> Unit, onRequestChat: (() -> Unit)?) {
    onRequestChat?.let { requestChat ->
        Button(
            onClick = requestChat,
            modifier = Modifier.fillMaxWidth().testTag("matched-donor-message"),
            contentPadding = PaddingValues(vertical = 14.dp),
        ) {
            Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = null)
            Text("Message donor", Modifier.padding(start = 8.dp))
        }
    }
    OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
        Text("Back to map")
    }
}

@Composable
private fun MatchedDonorIdentityCard(donor: DiscoveredDonor) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(donor.displayName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("Matched for this request", color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
}

@Composable
private fun MatchedDonorMatchDetails(donor: DiscoveredDonor) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Match details", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                DetailRow("Blood type", donor.bloodType)
                DetailRow("Distance", "${"%.1f".format(donor.distanceKm)} km")
                DetailRow("Estimated travel", "${donor.travelMinutes} min")
                if (donor.explanation.isNotEmpty()) {
                    Text("Match reasons", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    donor.explanation.forEach { explanation ->
                        Text("• $explanation", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun MatchedDonorPrivacyCard() {
    var showPrivacyDetails by remember { mutableStateOf(false) }
    Card(
        Modifier.fillMaxWidth().testTag("matched-donor-privacy-notice"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                Icons.Default.LocationOn,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                "Location shared for this request only",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            IconButton(
                onClick = { showPrivacyDetails = true },
                modifier = Modifier.testTag("matched-donor-privacy-info"),
            ) {
                Icon(Icons.Default.Info, contentDescription = "Location privacy information")
            }
        }
    }
    if (showPrivacyDetails) {
        AlertDialog(
            onDismissRequest = { showPrivacyDetails = false },
            title = { Text("Location privacy") },
            text = {
                Text(
                    "The donor’s location appears only while sharing is authorized for this request. " +
                        "Exact coordinates and private contact details are not shown on this review page.",
                )
            },
            confirmButton = {
                TextButton(onClick = { showPrivacyDetails = false }) {
                    Text("Got it")
                }
            },
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}
