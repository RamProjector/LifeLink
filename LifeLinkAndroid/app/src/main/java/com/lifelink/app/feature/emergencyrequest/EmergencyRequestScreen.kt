package com.lifelink.app.feature.emergencyrequest

import android.app.Activity
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.RadioButton
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.android.gms.common.api.ResolvableApiException
import com.lifelink.app.core.location.LocationCaptureResult
import com.lifelink.app.core.location.LocationProvider
import com.lifelink.app.core.location.MapLibreLocationPicker
import com.lifelink.app.core.ui.LifeLinkAdaptiveContent
import com.lifelink.app.core.ui.LifeLinkEmptyState
import com.lifelink.app.domain.BloodType
import com.lifelink.app.domain.EmergencyRequestDraft
import com.lifelink.app.domain.Facility
import com.lifelink.app.domain.NearbyFacility
import com.lifelink.app.domain.RequestLocationSource
import com.lifelink.app.domain.RequestStep
import com.lifelink.app.domain.Urgency
import kotlinx.coroutines.launch

/** Renders the emergency request flow using the supplied state and action handler. */
@Composable
fun LifeLinkApp(state: EmergencyRequestUiState, onAction: (EmergencyRequestAction) -> Unit) {
    EmergencyRequestScreen(state = state, onAction = onAction)
}

/**
 * Renders the four-step request wizard. Successful persisted submissions leave the
 * wizard and return to Home; donor responses remain in request management.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmergencyRequestScreen(
    state: EmergencyRequestUiState,
    onAction: (EmergencyRequestAction) -> Unit,
    onExit: () -> Unit = {},
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val handleBack = {
        if (state.step == RequestStep.BLOOD_NEED) {
            onExit()
        } else {
            onAction(EmergencyRequestAction.Back)
        }
    }
    BackHandler(onBack = handleBack)
    LaunchedEffect(state.submission, state.contactRequestSent) {
        val feedback =
            when (val submission = state.submission) {
                is SubmissionState.Error -> submission.message to if (submission.retryable) "Retry" else null
                is SubmissionState.Matching -> "Request submitted. Matching donors nearby…" to null
                is SubmissionState.ManualFallback ->
                    (
                        "Automatic matching is unavailable. Manual review is pending; " +
                            "this status change does not send donor notifications."
                        ) to null
                is SubmissionState.QueuedOffline -> "Saved offline. It will sync when connection returns." to null
                else -> null
            }
        if (feedback != null) {
            val result =
                snackbarHostState.showSnackbar(
                    message = feedback.first,
                    actionLabel = feedback.second,
                    duration = if (feedback.second == null) SnackbarDuration.Short else SnackbarDuration.Indefinite,
                )
            if (result == SnackbarResult.ActionPerformed) {
                if (feedback.second == "Retry") onAction(EmergencyRequestAction.Retry)
            }
        }
        if (state.contactRequestSent) snackbarHostState.showSnackbar("Contact request sent")
    }
    LaunchedEffect(state.submission) {
        // Only a server-confirmed persisted request returns to Home. Offline-queued,
        // uncertain, and failed submissions remain visible in this flow.
        if (state.submission is SubmissionState.Matching ||
            state.submission is SubmissionState.ManualFallback
        ) {
            onAction(EmergencyRequestAction.SubmissionHandled)
            onExit()
        }
    }
    LaunchedEffect(state.draftSavedManually) {
        if (state.draftSavedManually) {
            snackbarHostState.showSnackbar("Draft saved. Returning to Home…")
            onAction(EmergencyRequestAction.DraftSaveHandled)
            onExit()
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (state.step ==
                            RequestStep.REVIEW
                        ) {
                            "Review request"
                        } else {
                            "Create request"
                        },
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = {
                        handleBack()
                    }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = {
            BottomBar(
                    state = state,
                    onContinue = { onAction(EmergencyRequestAction.Continue) },
                    onSubmit = { onAction(EmergencyRequestAction.Submit) },
                    onSave = { onAction(EmergencyRequestAction.SaveDraft) },
                )
        },
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.navigationBarsPadding().padding(horizontal = 12.dp),
            )
        },
    ) { padding ->
        LifeLinkAdaptiveContent(
            modifier = Modifier.fillMaxSize().padding(padding),
            compactMaxWidth = 760.dp,
            expandedMaxWidth = 900.dp,
        ) { contentModifier ->
            BoxWithConstraints(modifier = contentModifier) {
                val compactHeight = maxHeight < 480.dp
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = if (compactHeight) 12.dp else 16.dp),
                    verticalArrangement = Arrangement.spacedBy(if (compactHeight) 12.dp else 18.dp),
                ) {
                    item { Progress(step = state.step.index, total = RequestStep.entries.size) }
                    if (state.submission is SubmissionState.Error) {
                        item { ErrorBanner((state.submission as SubmissionState.Error).message) { onAction(EmergencyRequestAction.Retry) } }
                    }
                    item {
                        when (state.step) {
                            RequestStep.BLOOD_NEED -> BloodNeedStep(state.draft, onAction)
                            RequestStep.URGENCY -> UrgencyStep(state.draft, onAction)
                            RequestStep.LOCATION ->
                                LocationStep(
                                    draft = state.draft,
                                    nearbyFacilities = state.nearbyFacilities,
                                    nearbyFacilitiesLoading = state.nearbyFacilitiesLoading,
                                    nearbyFacilitiesError = state.nearbyFacilitiesError,
                                    onAction = onAction,
                                )
                            RequestStep.REVIEW -> ReviewStep(state.draft, onAction)
                        }
                    }
                }
            }
        }
    }
    if (state.criticalConfirmationVisible) CriticalSheet(state.draft, onAction)
}


/** Displays the current wizard step label and highlights progress through the supplied number of steps. */
@Composable private fun Progress(step: Int, total: Int) {
    val labels = listOf("Blood need", "Timing", "Location", "Review")
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(
            "Step ${step + 1} of $total · ${labels.getOrElse(step) { "Request" }}",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.semantics { heading() },
        )
        Row(
            Modifier
                .fillMaxWidth()
                .semantics { progressBarRangeInfo = ProgressBarRangeInfo((step + 1).toFloat(), 1f..total.toFloat()) },
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            repeat(total) { index ->
                Surface(
                    Modifier.weight(1f).height(6.dp),
                    color =
                    if (index <=
                        step
                    ) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    shape = MaterialTheme.shapes.small,
                ) {}
            }
        }
    }
}

/** Edits the requested blood type and unit count through draft-update actions. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BloodNeedStep(draft: EmergencyRequestDraft, onAction: (EmergencyRequestAction) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Heading("Blood need", "Select the type and amount required.")
        Text("Blood type", fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            BloodType.entries.forEach { type ->
                Chip(type.label, draft.bloodType == type) {
                    onAction(EmergencyRequestAction.UpdateDraft { it.copy(bloodType = type, typeUnknown = false) })
                }
            }
        }
        Text("Units needed", fontWeight = FontWeight.SemiBold)
        QuantityStepper(draft.units) { units -> onAction(EmergencyRequestAction.UpdateDraft { it.copy(units = units) }) }
    }
}

/** Edits urgency, response timing, and the optional request note through draft-update actions. */
@Composable private fun UrgencyStep(draft: EmergencyRequestDraft, onAction: (EmergencyRequestAction) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Heading("Timing", "Choose the closest accurate response window.")
        Urgency.entries.forEach { urgency ->
            Card(
                modifier =
                Modifier.fillMaxWidth().selectable(
                    selected = draft.urgency == urgency,
                    role = Role.RadioButton,
                    onClick = { onAction(EmergencyRequestAction.UpdateDraft { it.copy(urgency = urgency) }) },
                ),
                colors =
                CardDefaults.cardColors(
                    containerColor =
                    if (draft.urgency ==
                        urgency
                    ) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                ),
                border =
                if (draft.urgency ==
                    urgency
                ) {
                    BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                } else {
                    BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                },
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = draft.urgency == urgency, onClick = null)
                    Column(Modifier.padding(start = 7.dp)) {
                        Text(urgency.label, fontWeight = FontWeight.SemiBold)
                        Text(urgency.description, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (urgency ==
                            Urgency.CRITICAL
                        ) {
                            Text(
                                "Use only for an immediate, verified need",
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            }
        }
        TextField(draft.responseDeadline, { value ->
            onAction(
                EmergencyRequestAction.UpdateDraft { draftValue ->
                    draftValue.copy(responseDeadline = value)
                },
            )
        }, "Latest acceptable response", "Today, 12:30 PM")
        TextField(draft.note, { value ->
            if (value.length <=
                180
            ) {
                onAction(EmergencyRequestAction.UpdateDraft { draftValue -> draftValue.copy(note = value) })
            }
        }, "Request note (optional)", "Avoid names or medical records.", minLines = 3, supporting = "${draft.note.length}/180 characters")
    }
}

/** Displays the request location picker and supports recentering and retrying the map. */
@Composable
private fun LocationMapPicker(
    draft: EmergencyRequestDraft,
    onLocationSelected: (Double, Double) -> Unit,
    recenterRequest: Int = 0,
    modifier: Modifier = Modifier,
) {
    var retryRequest by remember { mutableStateOf(0) }
    // MapLibreLocationPicker renders its own loading and error UI, so this screen
    // must not add a second spinner on top of it.
    Box(modifier.fillMaxWidth()) {
        key(retryRequest) {
            MapLibreLocationPicker(
                draft.requesterLatitude,
                draft.requesterLongitude,
                onLocationSelected,
                recenterRequest + retryRequest,
                modifier = modifier,
            )
        }
        OutlinedButton(onClick = { retryRequest++ }, modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)) { Text("Reload map") }
    }
    Text(
        if (draft.requesterLatitude != null && draft.requesterLongitude != null) {
            "Tap or long-press to move the selected approximate pin."
        } else {
            "Pan and zoom to an area, then tap or long-press to choose your approximate location. No location is selected until you choose a point."
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Captures or edits request coordinates using device location, map selection, or manual input. */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongMethod", "CyclomaticComplexMethod", "ComplexCondition")
@Composable
private fun LocationStep(
    draft: EmergencyRequestDraft,
    nearbyFacilities: List<NearbyFacility>,
    nearbyFacilitiesLoading: Boolean,
    nearbyFacilitiesError: String?,
    onAction: (EmergencyRequestAction) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var locationCaptureRequest by remember { mutableStateOf(0) }
    var locationMessage by remember { mutableStateOf<String?>(null) }
    var hasPreciseLocationPermission by remember { mutableStateOf(false) }
    var hasApproximateLocationPermission by remember { mutableStateOf(false) }
    fun refreshLocationPermissionState() {
        hasPreciseLocationPermission = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        hasApproximateLocationPermission = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
    }
    val hasLocationPermission = hasPreciseLocationPermission || hasApproximateLocationPermission
    var locationRationaleVisible by rememberSaveable { mutableStateOf(false) }
    val locationSource = locationSourceLabel(draft.locationSource)
    var fullMapVisible by rememberSaveable(draft.id) { mutableStateOf(false) }
    val settingsResolutionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult(),
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                locationCaptureRequest++
            } else {
                locationMessage = "Location services remain off. Turn them on to center the map automatically."
            }
        }
    val appSettingsLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshLocationPermissionState()
            if (hasPreciseLocationPermission || hasApproximateLocationPermission) {
                locationCaptureRequest++
            } else {
                locationMessage = "Location permission is required for location-based requests. Grant access to continue."
            }
        }
    val locationPermissionLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestMultiplePermissions(),
        ) { _ ->
            refreshLocationPermissionState()
            if (hasPreciseLocationPermission || hasApproximateLocationPermission) {
                locationCaptureRequest++
            } else {
                locationMessage = "Location permission is required for location-based requests. Grant access to continue."
            }
        }
    LaunchedEffect(Unit) {
        refreshLocationPermissionState()
        if (
            draft.requesterLatitude == null &&
            (hasPreciseLocationPermission || hasApproximateLocationPermission)
        ) {
            locationCaptureRequest++
        }
    }
    LaunchedEffect(locationCaptureRequest) {
        if (locationCaptureRequest == 0) return@LaunchedEffect
        refreshLocationPermissionState()
        if (!hasPreciseLocationPermission && !hasApproximateLocationPermission) {
            locationMessage = "Location permission is required for location-based requests. Grant access to continue."
            return@LaunchedEffect
        }
        val precisePermission = hasPreciseLocationPermission
        val provider = LocationProvider(context)
        locationMessage = "Checking device location settings…"
        provider.checkLocationSettings(
            onReady = {
                scope.launch {
                    locationMessage = "Finding your current location…"
                    when (val result = provider.currentLocationResult(precise = precisePermission)) {
                        is LocationCaptureResult.Success -> {
                            val location = result.location
                            onAction(
                                EmergencyRequestAction.SetGpsLocation(
                                    location.latitude,
                                    location.longitude,
                                    location.precisionMeters,
                                    source = RequestLocationSource.fromWire(location.provider),
                                ),
                            )
                            val sourceLabel = locationSourceLabel(
                                RequestLocationSource.fromWire(location.provider),
                            )
                            val permissionMode = if (precisePermission) "Precise" else "Approximate"
                            locationMessage = "$permissionMode access: map centered on $sourceLabel " +
                                "(accuracy ±${location.precisionMeters} m)."
                        }
                        LocationCaptureResult.TimedOut ->
                            locationMessage = "No recent GPS fix was available before the request timed out. " +
                                "Try again or move the pin on the map."
                        LocationCaptureResult.InvalidFix ->
                            locationMessage = "The device returned an invalid location or accuracy reading. " +
                                "Choose the request area on the map."
                        LocationCaptureResult.PermissionDenied -> {
                            refreshLocationPermissionState()
                            locationMessage = "Location permission was denied or revoked. Grant access or move the pin on the map."
                        }
                        LocationCaptureResult.Unavailable ->
                            locationMessage = "The location service could not complete the request. " +
                                "Check device settings or choose a location manually."
                    }
                }
            },
            onNeedsResolution = { error: ResolvableApiException ->
                locationMessage = "Turn on device location to center the map automatically."
                runCatching {
                    settingsResolutionLauncher.launch(IntentSenderRequest.Builder(error.resolution).build())
                }.onFailure {
                    locationMessage = "Location settings could not be opened. Choose the request area on the map."
                }
            },
            onFailure = { locationMessage = "Device location is unavailable. Choose the request area on the map." },
            precise = precisePermission,
        )
    }
    LaunchedEffect(draft.requesterLatitude, draft.requesterLongitude) {
        val latitude = draft.requesterLatitude
        val longitude = draft.requesterLongitude
        if (latitude != null && longitude != null && nearbyFacilities.isEmpty() && nearbyFacilitiesError == null) {
            onAction(EmergencyRequestAction.LoadNearbyFacilities(latitude, longitude))
        }
    }
    if (locationRationaleVisible) {
        AlertDialog(
            onDismissRequest = { locationRationaleVisible = false },
            title = { Text("Location access is required") },
            text = {
                Text(
                    "LifeLink needs location access for nearby facility discovery and relevant donor/request " +
                        "matching. Location is accessed when needed; continuous background tracking is not " +
                        "required. Your exact coordinates are not automatically visible to other users. " +
                        "Exact location sharing has separate consent controls and can be revoked.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    locationRationaleVisible = false
                    locationPermissionLauncher.launch(
                        arrayOf(
                            android.Manifest.permission.ACCESS_COARSE_LOCATION,
                            android.Manifest.permission.ACCESS_FINE_LOCATION,
                        ),
                    )
                }) { Text("Continue") }
            },
            dismissButton = {
                TextButton(onClick = { locationRationaleVisible = false }) { Text("Not now") }
            },
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(15.dp)) {
        Heading("Approximate location", "Used to find nearby potential donors. Your exact location stays private.")
        Text(
            when {
                hasPreciseLocationPermission -> "Precise device-location access is enabled. The measured accuracy appears after capture."
                hasApproximateLocationPermission ->
                    "Approximate device-location access is enabled. " +
                        "Switch to Precise in app settings for a tighter fix."
                else -> "Location permission is required for location-based requests. Grant access to continue."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (hasApproximateLocationPermission && !hasPreciseLocationPermission) {
            TextButton(
                onClick = {
                    appSettingsLauncher.launch(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", context.packageName, null)
                        },
                    )
                },
            ) { Text("Open app permissions") }
        }
        locationMessage?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedButton(
                modifier = Modifier.weight(1f),
                onClick = {
                    if (hasLocationPermission) {
                        locationCaptureRequest++
                    } else {
                        locationRationaleVisible = true
                    }
                },
            ) { Text(if (draft.requesterLatitude == null) "Use my location" else "Recenter") }
            OutlinedButton(
                modifier = Modifier.weight(1f),
                onClick = { fullMapVisible = true },
            ) { Text("Expand map") }
        }
        Text("Move the pin to adjust the approximate request area.", fontWeight = FontWeight.SemiBold)
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val mapHeight = when {
                    maxWidth < 360.dp -> 180.dp
                    maxWidth < 600.dp -> 210.dp
                    else -> 240.dp
                }
                LocationMapPicker(
                    draft = draft,
                    onLocationSelected = { latitude, longitude ->
                        if (hasLocationPermission) {
                            onAction(
                                EmergencyRequestAction.SetGpsLocation(
                                    latitude,
                                    longitude,
                                    500,
                                    source = RequestLocationSource.MANUAL_PIN,
                                ),
                            )
                        } else {
                            locationRationaleVisible = true
                        }
                    },
                    recenterRequest = locationCaptureRequest,
                    modifier = Modifier.fillMaxWidth().height(mapHeight).padding(4.dp),
                )
            }
        }
        if (draft.requesterLatitude != null && draft.requesterLongitude != null) {
            Text(
                "$locationSource · reported accuracy about ${draft.locationPrecisionMeters} m",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (draft.requesterLatitude != null && draft.requesterLongitude != null) {
            val latitude = draft.requesterLatitude!!
            val longitude = draft.requesterLongitude!!
            NearbyFacilitiesSection(
                facilities = nearbyFacilities,
                selectedFacilityId = draft.facility?.id,
                loading = nearbyFacilitiesLoading,
                error = nearbyFacilitiesError,
                onRetry = {
                    onAction(
                        EmergencyRequestAction.LoadNearbyFacilities(
                            latitude,
                            longitude,
                        ),
                    )
                },
                onSelect = {
                    onAction(EmergencyRequestAction.SelectNearbyFacility(it))
                },
            )
        }
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (draft.requesterLatitude ==
                        null
                    ) {
                        "Location not captured"
                    } else {
                        "Approximate location captured"
                    },
                    fontWeight = FontWeight.SemiBold,
                )
                if (draft.requesterLatitude !=
                    null
                ) {
                    Text(
                        "$locationSource · reported accuracy about ${draft.locationPrecisionMeters} m",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    if (fullMapVisible) {
        ModalBottomSheet(onDismissRequest = { fullMapVisible = false }) {
            Column(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Choose an approximate location", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "Pan and zoom the map, then tap or long-press to move the private marker.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val mapHeight = (maxHeight * 0.55f).coerceIn(180.dp, 480.dp)
                    LocationMapPicker(
                        draft = draft,
                        onLocationSelected = { latitude, longitude ->
                            if (hasLocationPermission) {
                                onAction(
                                    EmergencyRequestAction.SetGpsLocation(
                                        latitude,
                                        longitude,
                                        500,
                                        source = RequestLocationSource.MANUAL_PIN,
                                    ),
                                )
                            } else {
                                locationRationaleVisible = true
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(mapHeight),
                    )
                }
                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { fullMapVisible = false }) { Text("Done") }
            }
        }
    }
}

/** Summarizes the request draft with edit actions and request-sharing consent. */
@Suppress("LongMethod")
@Composable
private fun ReviewStep(draft: EmergencyRequestDraft, onAction: (EmergencyRequestAction) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Heading("Review request", "Check the essentials before notifying potential donors.")
        Surface(
            Modifier.fillMaxWidth(),
            color =
            if (draft.urgency ==
                Urgency.CRITICAL
            ) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
            shape = MaterialTheme.shapes.large,
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "${draft.bloodType?.label ?: "Unknown type"} · ${draft.units} unit${if (draft.units == 1) "" else "s"}",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "${draft.urgency.label.uppercase()} · ${displayDeadline(draft)}",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
                Text(locationSummary(draft))
            }
        }
        Summary(
            "Blood need",
            "${draft.bloodType?.label ?: "Unknown type"} · ${draft.units} unit${if (draft.units == 1) "" else "s"}",
            0,
            onAction,
        )
        Summary("Urgency", "${draft.urgency.label} · ${draft.urgency.description}", 1, onAction)
        Summary("Request location", locationSummary(draft), 2, onAction)
        CheckRow(
            checked = draft.genuineRequestConfirmed,
            label = "I confirm this is a genuine blood request.",
        ) { checked ->
            onAction(EmergencyRequestAction.UpdateDraft { it.copy(genuineRequestConfirmed = checked) })
        }
        CheckRow(
            checked = draft.sharingConsentConfirmed,
            label = "I agree to share the listed request details with eligible donors for this request.",
        ) { checked ->
            onAction(EmergencyRequestAction.UpdateDraft { it.copy(sharingConsentConfirmed = checked) })
        }
        Text(
            "A licensed facility remains responsible for eligibility, screening, and care.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        CheckRow(
            checked = draft.aiMatchingEnabled,
            label = "Use assisted donor ranking",
            supporting = "Ranks matches using distance, availability, urgency, and other matching signals.",
        ) { enabled -> onAction(EmergencyRequestAction.UpdateDraft { it.copy(aiMatchingEnabled = enabled) }) }
    }
}

/** Offers step continuation or submission and draft saving, disabling actions during submission. */
@Composable
private fun BottomBar(
    state: EmergencyRequestUiState,
    onContinue: () -> Unit,
    onSubmit: () -> Unit,
    onSave: () -> Unit,
) {
    val submitting = state.submission is SubmissionState.Submitting
    val reviewStep = state.step == RequestStep.REVIEW
    Surface(
        Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.background,
        shadowElevation = 8.dp,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val availableWidth = maxWidth
            val availableHeight = maxHeight
            val gutter = when {
                availableWidth < 360.dp -> 12.dp
                availableWidth < 600.dp -> 16.dp
                else -> 24.dp
            }
            Column(
                Modifier
                    .align(Alignment.Center)
                    .widthIn(max = 760.dp)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(horizontal = gutter, vertical = if (availableHeight < 480.dp) 8.dp else 12.dp)
                    .testTag("emergency-request-bottom-actions"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (reviewStep) {
                    ReviewBottomActions(submitting, onSave, onSubmit, stacked = availableWidth < 380.dp)
                } else {
                    ContinueBottomAction(submitting, onContinue)
                }
            }
        }
    }
}

@Composable
private fun ReviewBottomActions(
    submitting: Boolean,
    onSave: () -> Unit,
    onSubmit: () -> Unit,
    stacked: Boolean,
) {
    if (stacked) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onSubmit,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                enabled = !submitting,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                shape = MaterialTheme.shapes.medium,
            ) {
                if (submitting) {
                    CircularProgressIndicator(
                        Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Text("Submit request", fontWeight = FontWeight.SemiBold)
                }
            }
            OutlinedButton(
                onClick = onSave,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                enabled = !submitting,
                shape = MaterialTheme.shapes.medium,
            ) { Text("Save draft") }
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = onSave,
                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                enabled = !submitting,
                shape = MaterialTheme.shapes.medium,
            ) { Text("Save draft") }
            Button(
                onClick = onSubmit,
                modifier = Modifier.weight(1.2f).heightIn(min = 52.dp),
                enabled = !submitting,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                shape = MaterialTheme.shapes.medium,
            ) {
                if (submitting) {
                    CircularProgressIndicator(
                        Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Text("Submit request", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun ContinueBottomAction(submitting: Boolean, onContinue: () -> Unit) {
    Button(
        onClick = onContinue,
        modifier = Modifier.fillMaxWidth().height(54.dp),
        enabled = !submitting,
        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
        shape = MaterialTheme.shapes.medium,
    ) {
        if (submitting) {
            CircularProgressIndicator(
                Modifier.size(22.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
            )
            Spacer(Modifier.width(10.dp))
            Text("Submitting…")
        } else {
            Text("Continue", fontWeight = FontWeight.SemiBold)
        }
    }
}

/** Displays a title and subtitle with heading semantics for accessibility. */
@Composable private fun Heading(title: String, subtitle: String) {
    Column(Modifier.semantics { heading() }, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(subtitle, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Displays a selectable option with radio-button semantics and forwards clicks to [onClick]. */
@Composable private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        Modifier.height(48.dp).clickable(role = Role.RadioButton, onClick = onClick).semantics {
            role = Role.RadioButton
            this.selected = selected
        },
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
    ) {
        Box(Modifier.padding(horizontal = 18.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/** Displays the unit count and invokes [onChange] for permitted increments and decrements. */
@Composable private fun QuantityStepper(quantity: Int, onChange: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(
            {
                if (quantity >
                    1
                ) {
                    onChange(quantity - 1)
                }
            },
            enabled = quantity > 1,
            modifier =
            Modifier
                .size(
                    52.dp,
                ).semantics { contentDescription = "Decrease units" },
            contentPadding = PaddingValues(0.dp),
        ) { Text("−", fontSize = 24.sp) }
        Text(
            "$quantity unit${if (quantity == 1) "" else "s"}",
            Modifier.padding(horizontal = 24.dp).semantics {
                contentDescription =
                    "$quantity unit${if (quantity == 1) "" else "s"} selected"
            },
            fontWeight = FontWeight.SemiBold,
        )
        OutlinedButton(
            {
                if (quantity <
                    20
                ) {
                    onChange(quantity + 1)
                }
            },
            enabled = quantity < 20,
            modifier =
            Modifier
                .size(
                    52.dp,
                ).semantics { contentDescription = "Increase units" },
            contentPadding = PaddingValues(0.dp),
        ) { Text("+", fontSize = 24.sp) }
    }
}

/** Displays a checkbox, label, and optional supporting text; clicking the row toggles the value. */
@Composable private fun CheckRow(checked: Boolean, label: String, supporting: String? = null, onChecked: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onChecked)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null)
        Column(Modifier.padding(start = 8.dp).weight(1f)) {
            Text(label)
            supporting?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

/** Displays a titled message using a container color selected by [accent]. */
@Composable private fun InfoCard(title: String, body: String, accent: Color = MaterialTheme.colorScheme.primary) {
    Surface(
        Modifier.fillMaxWidth(),
        color =
        if (accent ==
            MaterialTheme.colorScheme.secondary
        ) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(body, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun NearbyFacilitiesSection(
    facilities: List<NearbyFacility>,
    selectedFacilityId: String?,
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    onSelect: (NearbyFacility) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text("Nearby health facilities", fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        Text(
            "Sorted by distance from your approximate location. Map data is for discovery; confirm availability directly.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when {
            loading -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("Finding nearby facilities…", Modifier.padding(start = 10.dp))
                }
            }
            error != null -> {
                InfoCard("Facilities unavailable", error, MaterialTheme.colorScheme.secondary)
                OutlinedButton(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text("Retry facility search") }
            }
            facilities.isEmpty() -> {
                InfoCard(
                    "No facilities found nearby",
                    "You can continue with your approximate location and still request donor matches.",
                    MaterialTheme.colorScheme.secondary,
                )
            }
            else -> facilities.forEach { facility ->
                NearbyFacilityRow(facility, selected = facility.id == selectedFacilityId) { onSelect(facility) }
            }
        }
        Text(
            "© OpenStreetMap contributors",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun NearbyFacilityRow(facility: NearbyFacility, selected: Boolean, onClick: () -> Unit) {
    Surface(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline),
    ) {
        Row(Modifier.padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.LocationOn, "Facility location", tint = MaterialTheme.colorScheme.secondary)
            Column(Modifier.padding(start = 10.dp).weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(facility.name, fontWeight = FontWeight.SemiBold)
                Text(
                    "${facility.category.replaceFirstChar { it.uppercase() }} · ${"%.1f".format(facility.distanceKm)} km",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                facility.area?.let {
                    Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                Text("Map data · tap to select", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
            }
            if (selected) Icon(Icons.Default.Check, "Selected facility", tint = MaterialTheme.colorScheme.secondary)
        }
    }
}

/** Displays a selectable facility with its area and an indicator for verified facilities. */
@Composable private fun FacilityRow(facility: Facility, selected: Boolean, onClick: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline),
    ) {
        Row(Modifier.padding(13.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.LocationOn, "Facility location", tint = MaterialTheme.colorScheme.secondary)
            Column(Modifier.padding(start = 10.dp).weight(1f)) {
                Text(facility.name, fontWeight = FontWeight.SemiBold)
                Text(facility.area, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (facility.verified) Icon(Icons.Default.Check, "Verified facility", tint = MaterialTheme.colorScheme.secondary)
        }
    }
}

/** Displays a review value with an edit action for the supplied request-step index. */
@Composable private fun Summary(title: String, value: String, step: Int, onAction: (EmergencyRequestAction) -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                Text(value, fontWeight = FontWeight.Medium)
            }
            TextButton(onClick = { onAction(EmergencyRequestAction.EditStep(RequestStep.entries[step])) }) { Text("Edit") }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
    }
}

/** Displays an error message and delegates retry requests to [onRetry]. */
@Composable private fun ErrorBanner(message: String, onRetry: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Assertive },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Something needs attention", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onErrorContainer)
                Text(message, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onRetry) { Text("Retry") }
        }
    }
}

/** Displays an outlined request field with optional supporting text and configurable line count. */
@Composable
private fun TextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    minLines: Int = 1,
    supporting: String? = null,
) {
    OutlinedTextField(
        value,
        onValueChange,
        Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        minLines = minLines,
        singleLine =
        minLines == 1,
        supportingText =
        supporting?.let {
            {
                Text(it)
            }
        },
        shape = MaterialTheme.shapes.medium,
    )
}

/** Shows the critical-request summary and dispatches confirmation or dismissal actions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CriticalSheet(draft: EmergencyRequestDraft, onAction: (EmergencyRequestAction) -> Unit) {
    ModalBottomSheet(onDismissRequest = {
        onAction(EmergencyRequestAction.DismissCriticalSubmit)
    }) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Send this emergency request?", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                "Eligible nearby donors will be notified. You can stop alerts from the live request screen.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            InfoCard(
                "Request summary",
                "${draft.bloodType?.label ?: "Unknown type"} · ${draft.units} unit${if (draft.units == 1) "" else "s"}\n${locationSummary(
                    draft,
                )}",
            )
            Button(
                onClick = { onAction(EmergencyRequestAction.ConfirmCriticalSubmit) },
                shape = MaterialTheme.shapes.medium,
            ) { Text("Send request") }
            OutlinedButton(onClick = { onAction(EmergencyRequestAction.DismissCriticalSubmit) }) { Text("Go back and edit") }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** Reports whether both request coordinates are present without exposing their values. */
private fun locationSourceLabel(source: RequestLocationSource): String = when (source) {
    RequestLocationSource.FUSED -> "Fused location provider"
    RequestLocationSource.GPS -> "GNSS provider"
    RequestLocationSource.NETWORK -> "Network-assisted provider"
    RequestLocationSource.PASSIVE -> "Passive location provider"
    RequestLocationSource.MANUAL_PIN -> "Manually selected map point"
    RequestLocationSource.MANUAL_COORDINATES -> "Manually entered coordinates"
    RequestLocationSource.FACILITY -> "Selected nearby facility"
    RequestLocationSource.UNKNOWN -> "Location source not reported"
}

private fun locationSummary(draft: EmergencyRequestDraft): String =
    if (draft.requesterLatitude != null && draft.requesterLongitude != null) {
        "Approximate GPS location captured"
    } else {
        "Approximate GPS location not captured"
    }

/** Describes the response deadline, treating blank text and the hours placeholder as unset. */
private fun displayDeadline(draft: EmergencyRequestDraft): String =
    if (draft.responseDeadline.isBlank() || draft.responseDeadline.equals("hours", ignoreCase = true)) {
        "response deadline not set"
    } else {
        "respond by ${draft.responseDeadline}"
    }
