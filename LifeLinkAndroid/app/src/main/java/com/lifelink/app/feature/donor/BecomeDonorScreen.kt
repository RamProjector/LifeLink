package com.lifelink.app.feature.donor

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lifelink.app.core.location.LocationCaptureResult
import com.lifelink.app.core.location.LocationProvider
import com.lifelink.app.core.location.MapLibreLocationPicker
import com.lifelink.app.core.ui.LifeLinkAdaptiveContent
import com.lifelink.app.core.ui.LifeLinkFeedbackCard
import com.lifelink.app.core.ui.LifeLinkFeedbackLevel
import com.lifelink.app.core.ui.LifeLinkLoadingIndicator
import com.lifelink.app.domain.BloodType
import com.lifelink.app.domain.DonorAvailability
import com.lifelink.app.domain.DonorProfileMe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private const val GPS_CAPTURE_MAX_AGE_MILLIS = 5 * 60 * 1000L

/**
 * Separate donor-profile flow: opt in to donating after account creation.
 *
 * This screen is reachable from Profile ("Become a donor") and is deliberately
 * not part of the signup form, so a user can create a normal account first and
 * decide later whether to donate. It also edits the profile and toggles
 * availability once the user has opted in.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BecomeDonorScreen(state: BecomeDonorUiState, onAction: (BecomeDonorAction) -> Unit, onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (state.optedIn) "Donor profile" else "Become a donor") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
            )
        },
    ) { padding ->
        if (state.loading) {
            LoadingContent(padding)
        } else {
            BecomeDonorContent(state, onAction, padding)
        }
    }
}

@Composable
private fun LoadingContent(padding: PaddingValues) {
    Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
        LifeLinkLoadingIndicator(label = "Loading your donor profile\u2026")
    }
}

@Composable
private fun BecomeDonorContent(
    state: BecomeDonorUiState,
    onAction: (BecomeDonorAction) -> Unit,
    padding: PaddingValues,
) {
    LifeLinkAdaptiveContent(
        modifier = Modifier.fillMaxSize().padding(padding),
        compactMaxWidth = 760.dp,
        expandedMaxWidth = 880.dp,
    ) { contentModifier ->
        Column(
            contentModifier
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                if (state.optedIn) "Manage your donor profile" else "Offer to donate",
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "Your account is already created. Becoming a donor is optional and separate: fill in a donor " +
                    "profile only when you want to help. You can pause or opt out at any time.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.optedIn) {
                VerificationCard(state.draft)
                AvailabilityCard(state.draft, state.saving, onAction)
            }
            DonorDetailsCard(state, onAction)
            state.message?.let { message ->
                LifeLinkFeedbackCard(
                    title = "Donor profile",
                    message = message,
                    level = state.messageLevel,
                    modifier = Modifier.testTag("donor-feedback"),
                )
            }
            if (state.optedIn) {
                OutlinedButton(
                    onClick = { onAction(BecomeDonorAction.OptOut) },
                    enabled = !state.saving,
                    modifier = Modifier.fillMaxWidth().testTag("donor-opt-out"),
                ) { Text("Stop being a donor") }
            }
        }
    }
}

/** Explains the verified + available gating so the donor knows why they may not be matched yet. */
@Composable
private fun VerificationCard(profile: DonorProfileMe) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Matching status", fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            Text(
                when {
                    !profile.verified ->
                        "Waiting for verification. You will not appear in matching results until an admin verifies you."
                    !profile.profileVisible -> "Your profile is hidden from matching. Make it visible when you are ready to be found."
                    profile.availability == DonorAvailability.AVAILABLE ->
                        "You are verified and available. Matching still requires a recent location."
                    profile.availability == DonorAvailability.PAUSED ->
                        "You are verified but paused. You will not receive new matching requests until you resume."
                    else -> "You are verified but offline. Set availability to Available when you are ready to receive matches."
                },
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

/** Availability choices; only a verified + available profile is matchable. */
@Composable
private fun AvailabilityCard(profile: DonorProfileMe, saving: Boolean, onAction: (BecomeDonorAction) -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Availability",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DonorAvailability.entries.forEach { option ->
                    FilterChip(
                        selected = profile.availability == option,
                        enabled = !saving,
                        onClick = { onAction(BecomeDonorAction.SetAvailability(option)) },
                        label = { Text(option.label) },
                        modifier = Modifier.testTag("donor-availability-${option.name}"),
                    )
                }
            }
            Text(
                "Only verified, available donors with a recent location are matched. " +
                    "Keep LifeLink open to refresh your location; backgrounded donors may stop appearing after 15 minutes.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Blood type, location, radius, and notification preference for the donor profile. */
@Composable
private fun DonorDetailsCard(state: BecomeDonorUiState, onAction: (BecomeDonorAction) -> Unit) {
    val profile = state.draft
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Donor details",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            DonorIdentityFields(profile, onAction)
            BloodTypePicker(profile.bloodType) { option ->
                onAction(BecomeDonorAction.UpdateDraft { it.copy(bloodType = option) })
            }
            DonorLocationAndSave(state, onAction)
        }
    }
}



/** Location capture, manual pin selection, radius, and notification preferences. */
@Composable
private fun DonorLocationAndSave(state: BecomeDonorUiState, onAction: (BecomeDonorAction) -> Unit) {
    val profile = state.draft
        var radius by rememberSaveable(profile.donorId) { mutableStateOf(profile.serviceRadiusKm.toString()) }
        var manualLocationSelected by rememberSaveable(profile.donorId) { mutableStateOf(false) }
        var gpsCapturedAtElapsedMillis by remember(profile.donorId) { mutableStateOf<Long?>(null) }
        LaunchedEffect(gpsCapturedAtElapsedMillis) {
            val capturedAt = gpsCapturedAtElapsedMillis ?: return@LaunchedEffect
            val elapsedSinceCapture = SystemClock.elapsedRealtime() - capturedAt
            val remainingMillis = (GPS_CAPTURE_MAX_AGE_MILLIS - elapsedSinceCapture).coerceAtLeast(0L)
            kotlinx.coroutines.delay(remainingMillis)
            if (gpsCapturedAtElapsedMillis == capturedAt) gpsCapturedAtElapsedMillis = null
        }
        GpsLocationCapture(
            latitude = profile.latitude,
            longitude = profile.longitude,
            capturedThisSession = gpsCapturedAtElapsedMillis != null,
            manualLocationSelected = manualLocationSelected,
            onCaptureStateChanged = { captured ->
                gpsCapturedAtElapsedMillis = if (captured) SystemClock.elapsedRealtime() else null
            },
            onLocationCaptured = { latitude, longitude, precisionMeters ->
                manualLocationSelected = false
                onAction(
                    BecomeDonorAction.UpdateDraft {
                        it.copy(
                            latitude = latitude,
                            longitude = longitude,
                            locationPrecisionMeters = precisionMeters,
                        )
                    },
                )
            },
            onManualLocationSelected = { latitude, longitude ->
                manualLocationSelected = true
                onAction(
                    BecomeDonorAction.UpdateDraft {
                        it.copy(
                            latitude = latitude,
                            longitude = longitude,
                            locationPrecisionMeters = 10_000,
                        )
                    },
                )
            },
        )
        RadiusAndSave(
            state,
            radius,
            locationCaptured = manualLocationSelected || gpsCapturedAtElapsedMillis?.let { capturedAt ->
                SystemClock.elapsedRealtime() - capturedAt < GPS_CAPTURE_MAX_AGE_MILLIS
            } == true,
            onRadiusChange = { radius = it },
            onAction = onAction,
        )
}
/** Service-radius field plus the save/become-a-donor action. */
@Composable
private fun RadiusAndSave(
    state: BecomeDonorUiState,
    radius: String,
    locationCaptured: Boolean,
    onRadiusChange: (String) -> Unit,
    onAction: (BecomeDonorAction) -> Unit,
) {
    val parsedRadius = radius.toIntOrNull()
    val radiusValid = parsedRadius != null && parsedRadius in 1..500
    OutlinedTextField(
        value = radius,
        onValueChange = { value -> if (value.length <= 3 && value.all(Char::isDigit)) onRadiusChange(value) },
        modifier = Modifier.fillMaxWidth().testTag("donor-service-radius"),
        label = { Text("Service radius (km)") },
        supportingText = { Text("Choose a whole number from 1 to 500 km.") },
        isError = radius.isNotBlank() && !radiusValid,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
    NotificationToggle(state.draft.notificationsEnabled) { value ->
        onAction(BecomeDonorAction.UpdateDraft { it.copy(notificationsEnabled = value) })
    }
    SaveButton(state, parsedRadius, radiusValid, locationCaptured, onAction) { value ->
        onAction(BecomeDonorAction.UpdateDraft { it.copy(serviceRadiusKm = value) })
    }
}

/** Save / become-a-donor action, applying the typed radius first. */
@Composable
private fun SaveButton(
    state: BecomeDonorUiState,
    radius: Int?,
    radiusValid: Boolean,
    locationCaptured: Boolean,
    onAction: (BecomeDonorAction) -> Unit,
    onRadiusCommit: (Int) -> Unit,
) {
    Button(
        onClick = {
            radius?.takeIf { radiusValid }?.let(onRadiusCommit)
            onAction(BecomeDonorAction.Save)
        },
        enabled = !state.saving && locationCaptured && radiusValid,
        modifier = Modifier.fillMaxWidth().testTag("donor-save"),
    ) {
        Text(
            when {
                state.saving -> "Saving\u2026"
                state.optedIn -> "Save changes"
                else -> "Become a donor"
            },
        )
    }
}

/** Blood-type chips, laid out four per row. */
@Composable
private fun BloodTypePicker(selected: BloodType?, onSelect: (BloodType) -> Unit) {
    Text("Blood type", fontWeight = FontWeight.SemiBold)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BloodType.entries.chunked(4).forEach { rowOptions ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                rowOptions.forEach { option ->
                    FilterChip(
                        selected = selected == option,
                        onClick = { onSelect(option) },
                        label = { Text(option.label) },
                        modifier = Modifier.weight(1f).testTag("donor-blood-${option.name}"),
                    )
                }
            }
        }
    }
}

/** Editable identity fields separated from the location and save controls. */
@Composable
private fun DonorIdentityFields(profile: DonorProfileMe, onAction: (BecomeDonorAction) -> Unit) {
    OutlinedTextField(
        value = profile.displayName,
        onValueChange = { value ->
            onAction(BecomeDonorAction.UpdateDraft { it.copy(displayName = value) })
        },
        modifier = Modifier.fillMaxWidth().testTag("donor-display-name"),
        label = { Text("Display name") },
        singleLine = true,
    )
    OutlinedTextField(
        value = profile.area,
        onValueChange = { value ->
            onAction(BecomeDonorAction.UpdateDraft { it.copy(area = value) })
        },
        modifier = Modifier.fillMaxWidth(),
        label = { Text("Area") },
        singleLine = true,
    )
}
