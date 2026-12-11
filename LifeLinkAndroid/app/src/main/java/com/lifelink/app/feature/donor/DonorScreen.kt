package com.lifelink.app.feature.donor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Assignment
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.android.gms.common.api.ResolvableApiException
import com.lifelink.app.core.location.LocationCaptureResult
import com.lifelink.app.core.location.LocationProvider
import com.lifelink.app.core.location.MapLibreLocationPicker
import com.lifelink.app.core.ui.LifeLinkAdaptiveContent
import com.lifelink.app.core.ui.LifeLinkEmptyState
import com.lifelink.app.core.ui.LifeLinkFeedbackLevel
import com.lifelink.app.domain.BloodType
import com.lifelink.app.domain.DonorAvailability
import com.lifelink.app.domain.DonorProfile
import com.lifelink.app.domain.DonorRequest
import com.lifelink.app.domain.DonorResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Displays donor setup, availability, and the request inbox from [state].
 *
 * [onOpenConversation] receives the request ID and donor ID when the donor messages
 * a requester from an accepted or arrived request.
 */
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DonorScreen(
    state: DonorUiState,
    onAction: (DonorAction) -> Unit,
    onBack: () -> Unit,
    onOpenConversation: (String, String) -> Unit = { _, _ -> },
    selectedTabKey: String? = null,
    onSelectedTabKeyChange: ((String) -> Unit)? = null,
    embeddedInShell: Boolean = false,
    highlightRequestId: String? = null,
    onOpenRequestMap: (String) -> Unit = {},
) {
    var profileExpanded by rememberSaveable { mutableStateOf(false) }
    var fullScreenProfile by rememberSaveable { mutableStateOf(false) }
    var internalSelectedTab by rememberSaveable { mutableStateOf(DonorTab.HOME) }
    val selectedTab = selectedTabKey
        ?.let { key -> DonorTab.values().firstOrNull { it.name == key } }
        ?: internalSelectedTab
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var locationCaptureRequest by remember { mutableStateOf(0) }
    var locationMessage by remember { mutableStateOf<String?>(null) }
    var locationMessageLevel by remember(state.profile.donorId) { mutableStateOf(LifeLinkFeedbackLevel.Info) }
    var showAppSettings by remember(state.profile.donorId) { mutableStateOf(false) }
    var locationSource by rememberSaveable(state.profile.donorId) { mutableStateOf<String?>(null) }
    var wasSaving by remember(state.profile.donorId) { mutableStateOf(false) }
    // A saved approximate location remains valid for donor availability until the
    // donor changes it. GPS freshness is metadata, not a profile-save/availability gate.
    val locationCapturedThisSession = state.profile.latitude != null && state.profile.longitude != null
    LaunchedEffect(state.saving) {
        if (!wasSaving && state.saving) {
            locationMessage = null
            showAppSettings = false
        }
        if (wasSaving && !state.saving) {
            locationMessage = null
            showAppSettings = false
        }
        wasSaving = state.saving
    }
    val settingsResolutionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult(),
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                showAppSettings = false
                locationCaptureRequest++
            } else {
                locationMessage =
                    "Location services remain off. Capture your current device GPS location and try again."
                locationMessageLevel = LifeLinkFeedbackLevel.Warning
            }
        }
    val locationLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            if (permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            ) {
                showAppSettings = false
                locationCaptureRequest++
            } else {
                showAppSettings = false
                locationMessage = "Location permission was not granted. Your saved location and availability are unchanged."
                locationMessageLevel = LifeLinkFeedbackLevel.Info
            }
        }
    LaunchedEffect(locationCaptureRequest) {
        if (locationCaptureRequest == 0) return@LaunchedEffect
        val provider = LocationProvider(context)
        locationMessage = "Checking device location settings\u2026"
        locationMessageLevel = LifeLinkFeedbackLevel.Info
        provider.checkLocationSettings(
            onReady = {
                scope.launch {
                    locationMessage = "Finding your current location\u2026"
                    locationMessageLevel = LifeLinkFeedbackLevel.Info
                    val precisePermission =
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.ACCESS_FINE_LOCATION,
                        ) == PackageManager.PERMISSION_GRANTED
                    val result = provider.currentLocationResult(precise = precisePermission)
                    when (result) {
                        is LocationCaptureResult.Success -> {
                            val fix = result.location
                            onAction(
                                DonorAction.SetLocation(
                                    fix.latitude,
                                    fix.longitude,
                                    fix.precisionMeters,
                                ),
                            )
                            locationSource = when (fix.provider) {
                                "fused" -> "Fused location"
                                "gps" -> "GNSS satellite"
                                "network" -> "Network-assisted location"
                                "passive" -> "Passive location"
                                else -> "Device location"
                            }
                            locationMessage = "$locationSource captured. Save your profile to update matching."
                            locationMessageLevel = LifeLinkFeedbackLevel.Success
                        }
                        LocationCaptureResult.TimedOut -> {
                            locationMessage = "No recent device location was available before the request timed out. " +
                                "Try again in an open area."
                            locationMessageLevel = LifeLinkFeedbackLevel.Warning
                        }
                        LocationCaptureResult.InvalidFix -> {
                            locationMessage = "The device returned an invalid location or accuracy reading. Try again."
                            locationMessageLevel = LifeLinkFeedbackLevel.Error
                        }
                        LocationCaptureResult.PermissionDenied -> {
                            locationMessage = "Location permission was denied or revoked. Your saved location remains unchanged."
                            locationMessageLevel = LifeLinkFeedbackLevel.Error
                            showAppSettings = true
                        }
                        LocationCaptureResult.Unavailable -> {
                            locationMessage = "The location service could not complete the request. " +
                                "Check device location settings and try again."
                            locationMessageLevel = LifeLinkFeedbackLevel.Error
                        }
                    }
                }
            },
            onNeedsResolution = { error: ResolvableApiException ->
                locationMessage = "Turn on device location to capture your current position."
                locationMessageLevel = LifeLinkFeedbackLevel.Warning
                runCatching {
                    settingsResolutionLauncher.launch(IntentSenderRequest.Builder(error.resolution).build())
                }.onFailure {
                    locationMessage =
                        "Location settings could not be opened. Capture your current device GPS location and try again."
                    locationMessageLevel = LifeLinkFeedbackLevel.Error
                }
            },
            onFailure = {
                locationMessage =
                    "Device location is unavailable. Capture your current device GPS location and try again."
                locationMessageLevel = LifeLinkFeedbackLevel.Error
            },
        )
    }
    // Explicitly typed as () -> Unit: the branches below return Int (the post-increment)
    // and Unit (the launcher call), so an inferred type would be () -> Any and would not
    // satisfy the () -> Unit parameter of ProfileCard.
    val captureLocation: () -> Unit = {
        val hasPermission =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ) == PackageManager.PERMISSION_GRANTED
        if (hasPermission) {
            locationCaptureRequest++
        } else {
            showAppSettings = false
            locationLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ),
            )
        }
    }
    val openAppSettings: () -> Unit = {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }
    // Unsaved editor input lives here, not inside ProfileCard, so switching between the
    // tabbed editor and the full-screen editor does not reset what the donor typed.
    var serviceRadius by remember(state.profile.donorId) { mutableStateOf(state.profile.serviceRadiusKm.toString()) }
    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("donor-workspace-screen"),
        topBar = {
            if (!embeddedInShell) TopAppBar(
                title = { Text("Home") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(
                        onClick = { fullScreenProfile = !fullScreenProfile },
                        enabled = profileExpanded || fullScreenProfile,
                    ) {
                        Icon(
                            if (fullScreenProfile) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                            if (fullScreenProfile) "Exit full screen profile" else "Open profile in full screen",
                        )
                    }
                    IconButton(
                        onClick = { onAction(DonorAction.RefreshRequests) },
                        enabled = !state.requestsRefreshing && state.profile.isSetupComplete,
                    ) { Icon(Icons.Default.Refresh, "Refresh requests") }
                },
            )
        },
    ) { padding ->
        if (fullScreenProfile) {
            // Full-screen profile editor: the whole surface is the form, so a long
            // donor profile is not cramped inside the tabbed workspace.
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                LifeLinkAdaptiveContent(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    compactMaxWidth = 760.dp,
                    expandedMaxWidth = 960.dp,
                ) { editorModifier ->
                    Column(editorModifier) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 12.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            Text(
                                "Donor profile",
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            TextButton(onClick = { fullScreenProfile = false }) { Text("Exit full screen") }
                        }
                        LazyColumn(
                            Modifier.fillMaxSize(),
                            contentPadding =
                            androidx.compose.foundation.layout
                                .PaddingValues(vertical = 12.dp),
                        ) {
                            item {
                                ProfileCard(
                                    profile = state.profile,
                                    saving = state.saving,
                                    onAction = onAction,
                                    onCaptureLocation = captureLocation,
                                    locationSource = locationSource,
                                    serviceRadius = serviceRadius,
                                    onServiceRadiusChange = { value ->
                                        if (value.length <= 3 &&
                                            value.all(Char::isDigit)
                                        ) {
                                            serviceRadius = value
                                        }
                                    },
                                    locationCapturedThisSession = locationCapturedThisSession,
                                )
                            }
                            // Keep the same status feedback the tabbed editor shows, so a
                            // failed save or a denied location permission is still visible
                            // while the donor is in full-screen mode.
                            (locationMessage ?: state.message)?.let { message ->
                                item {
                                    StatusMessage(
                                        message = message,
                                        level = if (locationMessage != null) locationMessageLevel else state.messageLevel,
                                        actionLabel = if (locationMessage != null && showAppSettings) "Open app settings" else null,
                                        onAction = if (locationMessage != null && showAppSettings) openAppSettings else null,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            return@Scaffold
        }
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            val expandedLayout = maxWidth >= 840.dp
            Row(Modifier.fillMaxSize()) {
                if (expandedLayout && !embeddedInShell) {
                    NavigationRail(
                        modifier = Modifier.fillMaxHeight().testTag("donor-navigation-rail"),
                        containerColor = MaterialTheme.colorScheme.surface,
                    ) {
                        DonorTab.values().forEach { tab ->
                            NavigationRailItem(
                                selected = selectedTab == tab,
                                onClick = {
                                    internalSelectedTab = tab
                                    onSelectedTabKeyChange?.invoke(tab.name)
                                },
                                icon = {
                                    Icon(
                                        if (tab == DonorTab.HOME) Icons.Default.Home else Icons.AutoMirrored.Filled.Assignment,
                                        contentDescription = null,
                                    )
                                },
                                label = { Text(tab.label) },
                                alwaysShowLabel = true,
                                modifier = Modifier.testTag("donor-tab-${tab.name}"),
                            )
                        }
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    if (!expandedLayout && !embeddedInShell) {
                        TabRow(selectedTabIndex = selectedTab.ordinal) {
                            DonorTab.values().forEach { tab ->
                                Tab(
                                    selected = selectedTab == tab,
                                    onClick = {
                                        internalSelectedTab = tab
                                        onSelectedTabKeyChange?.invoke(tab.name)
                                    },
                                    text = { Text(tab.label) },
                                    modifier = Modifier.testTag("donor-tab-${tab.name}"),
                                )
                            }
                        }
                    }
                    Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
                        Box(Modifier.widthIn(max = 960.dp).fillMaxSize()) {
                            when (selectedTab) {
                                DonorTab.HOME ->
                                    DonorHomeContent(
                                        state = state,
                                        locationMessage = locationMessage,
                                        locationMessageLevel = locationMessageLevel,
                                        onOpenAppSettings = if (showAppSettings) openAppSettings else null,
                                        profileExpanded = profileExpanded,
                                        onToggleProfile = { profileExpanded = !profileExpanded },
                                        onAction = onAction,
                                        onCaptureLocation = captureLocation,
                                        locationSource = locationSource,
                                        serviceRadius = serviceRadius,
                                        onServiceRadiusChange = { value ->
                                            if (value.length <= 3 && value.all(Char::isDigit)) serviceRadius = value
                                        },
                                        locationCapturedThisSession = locationCapturedThisSession,
                                    )
                                DonorTab.REQUESTS -> DonorRequestsContent(
                                    state = state,
                                    onAction = onAction,
                                    onOpenConversation = onOpenConversation,
                                    highlightRequestId = highlightRequestId,
                                    onOpenRequestMap = onOpenRequestMap,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private enum class DonorTab(val label: String) {
    HOME("Home"),
    REQUESTS("Requests"),
}

/** Shows donor availability or setup guidance, status messages, and the expandable profile editor. */
@Suppress("LongParameterList", "LongMethod") // The editor keeps each field callback explicit for Compose state ownership.
@Composable
private fun DonorHomeContent(
    state: DonorUiState,
    locationMessage: String?,
    locationMessageLevel: LifeLinkFeedbackLevel,
    onOpenAppSettings: (() -> Unit)?,
    profileExpanded: Boolean,
    onToggleProfile: () -> Unit,
    onAction: (DonorAction) -> Unit,
    onCaptureLocation: () -> Unit,
    locationSource: String?,
    serviceRadius: String,
    onServiceRadiusChange: (String) -> Unit,
    locationCapturedThisSession: Boolean,
) {
    val context = LocalContext.current
    LifeLinkAdaptiveContent(
        compactMaxWidth = 760.dp,
        expandedMaxWidth = 960.dp,
    ) { contentModifier ->
        LazyColumn(
            modifier = contentModifier,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 20.dp),
        ) {
            item {
                Text(
                    "Ready to help",
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Manage your availability, profile, and private location settings.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!state.profile.isSetupComplete) {
                item { SetupRequiredCard(state.profile) }
            } else {
                item { AvailabilityCard(state.profile, onAction, state.saving) }
            }
            (locationMessage ?: state.message)?.let { message ->
                item {
                    StatusMessage(
                        message = message,
                        level = if (locationMessage != null) locationMessageLevel else state.messageLevel,
                        actionLabel = if (locationMessage != null && onOpenAppSettings != null) "Open app settings" else null,
                        onAction = if (locationMessage != null) onOpenAppSettings else null,
                    )
                }
            }
            item {
                OutlinedButton(onClick = onToggleProfile, modifier = Modifier.fillMaxWidth()) {
                    Text(if (profileExpanded) "Hide profile editor" else "Edit donor profile")
                }
            }
            if (profileExpanded) {
                item {
                    ProfileCard(
                        profile = state.profile,
                        saving = state.saving,
                        onAction = onAction,
                        onCaptureLocation = onCaptureLocation,
                        locationSource = locationSource,
                        serviceRadius = serviceRadius,
                        onServiceRadiusChange = onServiceRadiusChange,
                        locationCapturedThisSession = locationCapturedThisSession,
                    )
                }
            }
        }
    }
}

/**
 * Shows setup guidance until the donor profile is complete, then renders the inbox.
 *
 * Passes the profile donor ID and [onOpenConversation] to each request card.
 */
@Suppress("LongMethod")
@Composable
private fun DonorRequestsContent(
    state: DonorUiState,
    onAction: (DonorAction) -> Unit,
    onOpenConversation: (String, String) -> Unit,
    highlightRequestId: String? = null,
    onOpenRequestMap: (String) -> Unit,
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var selectedRequestId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(highlightRequestId, state.requests) {
        if (highlightRequestId != null && state.requests.any { it.requestId == highlightRequestId }) {
            selectedRequestId = highlightRequestId
        }
        val index = state.requests.indexOfFirst { it.requestId == highlightRequestId }
        if (index >= 0) listState.animateScrollToItem(index + 1)
    }
    LaunchedEffect(selectedRequestId, state.requests, state.requestsRefreshing) {
        if (
            selectedRequestId != null &&
            !state.requestsRefreshing &&
            state.requests.none { it.requestId == selectedRequestId }
        ) {
            selectedRequestId = null
        }
    }
    val selectedRequest = state.requests.firstOrNull { it.requestId == selectedRequestId }
    if (selectedRequest != null) {
        DonorRequestReviewScreen(
            request = selectedRequest,
            onBack = { selectedRequestId = null },
            onOpenMap = { onOpenRequestMap(selectedRequest.requestId) },
            onShowSharedLocation = { onAction(DonorAction.ShowRequestLocation(selectedRequest.requestId)) },
            onAccept = { onAction(DonorAction.Respond(selectedRequest.requestId, DonorResponse.ACCEPTED)) },
            onDecline = { onAction(DonorAction.Respond(selectedRequest.requestId, DonorResponse.DECLINED)) },
            onMessageRequester = { onOpenConversation(selectedRequest.requestId, state.profile.donorId) },
            saving = state.saving,
            locationLoading = state.requestLocationLoadingId == selectedRequest.requestId,
            hasVerifiedMapPin = state.requestMapOwnerId == state.profile.donorId &&
                state.requestMapPins.any { it.requestId == selectedRequest.requestId },
        )
    } else {
        LifeLinkAdaptiveContent(
            compactMaxWidth = 760.dp,
            expandedMaxWidth = 960.dp,
        ) { contentModifier ->
            LazyColumn(
                state = listState,
                modifier = contentModifier,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 20.dp),
            ) {
            item {
                Text(
                    "Requests near you",
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Only requests matching your saved profile and availability appear here.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.requestsRefreshing) item { StatusMessage("Refreshing eligible requests\u2026", compact = true, loading = true) }
            state.message?.let { message ->
                if (!state.requestsRefreshing) {
                    item { StatusMessage(message, compact = true, level = state.messageLevel) }
                }
            }
            if (!state.profile.isSetupComplete) {
                item { SetupRequiredCard(state.profile) }
            } else if (state.requests.isEmpty() && !state.requestsRefreshing && state.messageLevel != LifeLinkFeedbackLevel.Error) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        LifeLinkEmptyState(
                            icon = Icons.Default.Refresh,
                            title = "No matching requests",
                            body =
                            "New requests will appear here when available. Refreshing does not change your availability.",
                        )
                        OutlinedButton(
                            onClick = { onAction(DonorAction.RefreshRequests) },
                            enabled = !state.requestsRefreshing,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Refresh requests") }
                    }
                }
            } else {
                items(state.requests, key = { it.requestId }) { request ->
                    RequestCard(
                        request = request,
                        onAction = onAction,
                        saving = state.saving,
                        requestLocationLoadingId = state.requestLocationLoadingId,
                        donorId = state.profile.donorId,
                        onOpenConversation = onOpenConversation,
                        highlighted = request.requestId == highlightRequestId,
                        onReview = { selectedRequestId = request.requestId },
                    )
                }
            }
        }
        }
    }
    state.requestLocation?.let { location ->
        AlertDialog(
            onDismissRequest = { onAction(DonorAction.ClearRequestLocation) },
            title = { Text("Request location") },
            text = {
                Text(
                    "The requester shared this location with eligible donors. " +
                        "Reported accuracy: approximately ${location.precisionMeters} m.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val mapUri = Uri.parse(
                            "geo:${location.latitude},${location.longitude}?q=${location.latitude},${location.longitude}",
                        )
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, mapUri))
                        }.onFailure {
                            Toast.makeText(context, "No map app is available to open this location.", Toast.LENGTH_SHORT).show()
                        }
                        onAction(DonorAction.ClearRequestLocation)
                    },
                ) { Text("Open map") }
            },
            dismissButton = {
                TextButton(onClick = { onAction(DonorAction.ClearRequestLocation) }) { Text("Close") }
            },
        )
    }
}

/** Displays a donor status message with optional compact styling and a loading indicator. */
@Composable
private fun StatusMessage(
    message: String,
    compact: Boolean = false,
    loading: Boolean = false,
    level: LifeLinkFeedbackLevel = LifeLinkFeedbackLevel.Info,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val containerColor = feedbackContainerColor(level)
    val contentColor = feedbackContentColor(level)
    Card(
        Modifier.fillMaxWidth().semantics {
            liveRegion = if (level == LifeLinkFeedbackLevel.Error) LiveRegionMode.Assertive else LiveRegionMode.Polite
            if (level == LifeLinkFeedbackLevel.Error) error(message)
        },
        colors = CardDefaults.cardColors(containerColor = containerColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(Modifier.padding(if (compact) 12.dp else 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    message,
                    color = contentColor,
                    style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                )
            }
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}

@Composable
private fun feedbackContainerColor(level: LifeLinkFeedbackLevel) =
    when (level) {
        LifeLinkFeedbackLevel.Success -> MaterialTheme.colorScheme.secondaryContainer
        LifeLinkFeedbackLevel.Info -> MaterialTheme.colorScheme.surfaceContainerHigh
        LifeLinkFeedbackLevel.Warning -> MaterialTheme.colorScheme.tertiaryContainer
        LifeLinkFeedbackLevel.Error -> MaterialTheme.colorScheme.errorContainer
    }

@Composable
private fun feedbackContentColor(level: LifeLinkFeedbackLevel) =
    when (level) {
        LifeLinkFeedbackLevel.Success -> MaterialTheme.colorScheme.onSecondaryContainer
        LifeLinkFeedbackLevel.Info -> MaterialTheme.colorScheme.onSurface
        LifeLinkFeedbackLevel.Warning -> MaterialTheme.colorScheme.onTertiaryContainer
        LifeLinkFeedbackLevel.Error -> MaterialTheme.colorScheme.onErrorContainer
    }

/** Displays availability choices and dispatches changes while no save is in progress. */
@Composable private fun AvailabilityCard(profile: DonorProfile, onAction: (DonorAction) -> Unit, saving: Boolean) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "Availability",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Text(profile.availability.label, color = MaterialTheme.colorScheme.onSecondaryContainer)
            Text(
                when {
                    !profile.verified -> "Your profile must be verified before you can appear in matching."
                    !profile.profileVisible -> "Your profile is hidden from matching. Make it visible when you are ready to be found."
                    profile.availability == DonorAvailability.PAUSED ->
                        "You will not receive new matching requests until you choose Available."
                    profile.availability == DonorAvailability.OFFLINE ->
                        "You will not receive new matching requests until you choose Available."
                    else ->
                        "Your saved approximate location is used until you update it. " +
                            "Location freshness does not change your availability."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DonorAvailability.entries.forEach { option ->
                    FilterChip(
                        selected = profile.availability == option,
                        enabled = !saving,
                        onClick = { onAction(DonorAction.SetAvailability(option)) },
                        label = { Text(option.label) },
                        modifier = Modifier.testTag("donor-availability-${option.name}"),
                    )
                }
            }
        }
    }
}

/** Lists missing donor profile fields and explains why requests remain hidden until setup is complete. */
@Composable
private fun SetupRequiredCard(profile: DonorProfile) {
    val missing =
        buildList {
            if (profile.displayName.trim().length < 2) add("display name")
            if (profile.bloodType == null) add("blood type")
            if (profile.latitude == null || profile.longitude == null) add("approximate location")
            if (profile.serviceRadiusKm !in 1..100) add("service radius")
        }
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Finish donor setup",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "Complete ${missing.joinToString()}. Requests stay hidden until your profile is ready.",
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Text(
                "Choose availability after setup is saved.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

/**
 * Edits donor profile fields through [onAction] and the supplied location callbacks.
 *
 * The caller owns unsaved radius and manual coordinate text so it survives switching
 * between the tabbed and full-screen profile editors.
 */
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@Composable
private fun ProfileCard(
    profile: DonorProfile,
    saving: Boolean,
    onAction: (DonorAction) -> Unit,
    onCaptureLocation: () -> Unit,
    locationSource: String?,
    serviceRadius: String,
    onServiceRadiusChange: (String) -> Unit,
    locationCapturedThisSession: Boolean,
) {
    // The editable profile lives in the ViewModel, like the emergency-request draft.
    // GPS can therefore update only coordinates without recreating this form. The
    // unsaved service radius and manual coordinates are owned by DonorScreen so they
    // survive switching between the tabbed and full-screen editors. Saved approximate
    // coordinates remain usable until the donor explicitly updates their location.
    var showMoreSettings by rememberSaveable(profile.donorId) { mutableStateOf(false) }
    var showManualLocationMap by rememberSaveable(profile.donorId) { mutableStateOf(false) }
    var manualLocationSelected by rememberSaveable(profile.donorId) { mutableStateOf(false) }
    val parsedServiceRadius = serviceRadius.toIntOrNull()
    val serviceRadiusValid = parsedServiceRadius != null && parsedServiceRadius in 1..100
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Donor profile",
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            OutlinedTextField(profile.displayName, { value ->
                onAction(
                    DonorAction.UpdateDraft {
                        it.copy(displayName = value)
                    },
                )
            }, Modifier.fillMaxWidth(), label = { Text("Display name") }, singleLine = true)
            OutlinedTextField(profile.area, { value ->
                onAction(
                    DonorAction.UpdateDraft {
                        it.copy(area = value)
                    },
                )
            }, Modifier.fillMaxWidth(), label = { Text("Area") }, singleLine = true)
            OutlinedButton(onClick = { showMoreSettings = !showMoreSettings }, modifier = Modifier.fillMaxWidth()) {
                Text(if (showMoreSettings) "Hide optional settings" else "Show optional settings")
            }
            if (showMoreSettings) {
                OutlinedTextField(
                    value = profile.donorNote,
                    onValueChange = {
                        if (it.length <= 500) {
                            onAction(DonorAction.UpdateDraft { draft -> draft.copy(donorNote = it) })
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Optional donor note") },
                    minLines = 2,
                    maxLines = 4,
                )
                Text("Preferred contact method", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("in_app" to "In-app", "phone" to "Phone").forEach { (value, label) ->
                        FilterChip(
                            selected = profile.preferredContactMethod == value,
                            onClick = {
                                onAction(DonorAction.UpdateDraft { it.copy(preferredContactMethod = value) })
                            },
                            label = { Text(label) },
                        )
                    }
                }
                if (profile.availability == DonorAvailability.PAUSED) {
                    OutlinedTextField(
                        value = profile.pauseReason.orEmpty(),
                        onValueChange = {
                            if (it.length <=
                                240
                            ) {
                                onAction(DonorAction.UpdateDraft { draft -> draft.copy(pauseReason = it) })
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Why are you paused? (optional)") },
                        singleLine = true,
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = profile.profileVisible,
                            role = Role.Switch,
                            onValueChange = { value ->
                                onAction(DonorAction.UpdateDraft { it.copy(profileVisible = value) })
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Profile visible to requesters", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (profile.profileVisible) {
                                "You can appear in matching results when available."
                            } else {
                                "You will not appear in new matching results."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = profile.profileVisible, onCheckedChange = null)
                }
            }
            Text("Blood type", fontWeight = FontWeight.SemiBold)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BloodType.entries.chunked(4).forEach { rowOptions ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        rowOptions.forEach { option ->
                            FilterChip(
                                selected = profile.bloodType == option,
                                onClick = {
                                    onAction(DonorAction.UpdateDraft { it.copy(bloodType = option) })
                                },
                                label = { Text(option.label) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            OutlinedTextField(
                value = serviceRadius,
                onValueChange = onServiceRadiusChange,
                modifier = Modifier.fillMaxWidth().testTag("donor-profile-service-radius"),
                label = { Text("Service radius (km)") },
                supportingText = { Text("Choose a whole number from 1 to 100 km.") },
                isError = serviceRadius.isNotBlank() && !serviceRadiusValid,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            Text(
                text =
                if (profile.latitude == null) {
                    "Location not captured"
                } else {
                    "Approximate location saved for matching " +
                        "(\u00b1${profile.locationPrecisionMeters} m)"
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (profile.latitude != null) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(
                        "Source: ${locationSource ?: "Previously saved"}",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Button(onClick = onCaptureLocation, enabled = !saving, modifier = Modifier.fillMaxWidth()) {
                Text(
                    if (profile.latitude ==
                        null
                    ) {
                        "Use my current location"
                    } else {
                        "Update current location"
                    },
                )
            }
            OutlinedButton(
                onClick = { showManualLocationMap = !showManualLocationMap },
                enabled = !saving,
                modifier = Modifier.fillMaxWidth().testTag("donor-manual-location-toggle"),
            ) {
                Text(if (showManualLocationMap) "Hide location map" else "Edit location on map")
            }
            if (showManualLocationMap) {
                Text(
                    "Tap the map to place your donor location. A manual pin is not GPS-verified.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                MapLibreLocationPicker(
                    latitude = profile.latitude ?: 12.8797,
                    longitude = profile.longitude ?: 121.7740,
                    onLocationSelected = { latitude, longitude ->
                        manualLocationSelected = true
                        onAction(DonorAction.SetLocation(latitude, longitude, 10_000, source = "manual_pin"))
                    },
                    modifier = Modifier.testTag("donor-manual-location-map"),
                )
                if (manualLocationSelected) {
                    Text(
                        "Manual location selected. Save your profile to apply it to matching.",
                        color = MaterialTheme.colorScheme.tertiary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Text(
                "Your saved approximate location stays in use until you update it. " +
                    "Location freshness does not switch off your donor availability.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            Button(
                onClick = {
                    serviceRadius.toIntOrNull()?.let { radius ->
                        onAction(DonorAction.UpdateDraft { it.copy(serviceRadiusKm = radius) })
                        onAction(DonorAction.SaveProfile)
                    }
                },
                enabled =
                !saving &&
                    locationCapturedThisSession &&
                    profile.displayName.trim().length >= 2 &&
                    profile.bloodType != null &&
                    profile.latitude != null &&
                    profile.longitude != null &&
                    serviceRadiusValid,
                modifier = Modifier.fillMaxWidth().testTag("donor-profile-save"),
            ) {
                Text(
                    if (saving) {
                        "Saving\u2026"
                    } else if (profile.isSetupComplete) {
                        "Save changes"
                    } else {
                        "Complete donor setup"
                    },
                )
            }
        }
    }
}

/**
 * Displays a donor request with response actions disabled while [saving].
 *
 * Accepted or arrived requests can open a conversation using the request ID and
 * [donorId]; [onOpenConversation] delegates navigation to the caller.
 */
@Suppress("LongMethod")
@Composable
ackage com.lifelink.app.feature.donor

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Assignment
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.android.gms.common.api.ResolvableApiException
import com.lifelink.app.core.location.LocationCaptureResult
import com.lifelink.app.core.location.LocationProvider
import com.lifelink.app.core.location.MapLibreLocationPicker
import com.lifelink.app.core.ui.LifeLinkAdaptiveContent
import com.lifelink.app.core.ui.LifeLinkEmptyState
import com.lifelink.app.core.ui.LifeLinkFeedbackLevel
import com.lifelink.app.domain.BloodType
import com.lifelink.app.domain.DonorAvailability
import com.lifelink.app.domain.DonorProfile
import com.lifelink.app.domain.DonorRequest
import com.lifelink.app.domain.DonorResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Displays donor setup, availability, and the request inbox from [state].
 *
 * [onOpenConversation] receives the request ID and donor ID when the donor messages
 * a requester from an accepted or arrived request.
 */
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DonorScreen(
    state: DonorUiState,
    onAction: (DonorAction) -> Unit,
    onBack: () -> Unit,
    onOpenConversation: (String, String) -> Unit = { _, _ -> },
    selectedTabKey: String? = null,
    onSelectedTabKeyChange: ((String) -> Unit)? = null,
    embeddedInShell: Boolean = false,
    highlightRequestId: String? = null,
    onOpenRequestMap: (String) -> Unit = {},
) {
    var profileExpanded by rememberSaveable { mutableStateOf(false) }
    var fullScreenProfile by rememberSaveable { mutableStateOf(false) }
    var internalSelectedTab by rememberSaveable { mutableStateOf(DonorTab.HOME) }
    val selectedTab = selectedTabKey
        ?.let { key -> DonorTab.values().firstOrNull { it.name == key } }
        ?: internalSelectedTab
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var locationCaptureRequest by remember { mutableStateOf(0) }
    var locationMessage by remember { mutableStateOf<String?>(null) }
    var locationMessageLevel by remember(state.profile.donorId) { mutableStateOf(LifeLinkFeedbackLevel.Info) }
    var showAppSettings by remember(state.profile.donorId) { mutableStateOf(false) }
    var locationSource by rememberSaveable(state.profile.donorId) { mutableStateOf<String?>(null) }
    var wasSaving by remember(state.profile.donorId) { mutableStateOf(false) }
    // A saved approximate location remains valid for donor availability until the
    // donor changes it. GPS freshness is metadata, not a profile-save/availability gate.
    val locationCapturedThisSession = state.profile.latitude != null && state.profile.longitude != null
    LaunchedEffect(state.saving) {
        if (!wasSaving && state.saving) {
            locationMessage = null
            showAppSettings = false
        }
        if (wasSaving && !state.saving) {
            locationMessage = null
            showAppSettings = false
        }
        wasSaving = state.saving
    }
    val settingsResolutionLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult(),
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                showAppSettings = false
                locationCaptureRequest++
            } else {
                locationMessage =
                    "Location services remain off. Capture your current device GPS location and try again."
                locationMessageLevel = LifeLinkFeedbackLevel.Warning
            }
        }
    val locationLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            if (permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            ) {
                showAppSettings = false
                locationCaptureRequest++
            } else {
                showAppSettings = false
                locationMessage = "Location permission was not granted. Your saved location and availability are unchanged."
                locationMessageLevel = LifeLinkFeedbackLevel.Info
            }
        }
    LaunchedEffect(locationCaptureRequest) {
        if (locationCaptureRequest == 0) return@LaunchedEffect
        val provider = LocationProvider(context)
        locationMessage = "Checking device location settings\u2026"
        locationMessageLevel = LifeLinkFeedbackLevel.Info
        provider.checkLocationSettings(
            onReady = {
                scope.launch {
                    locationMessage = "Finding your current location\u2026"
                    locationMessageLevel = LifeLinkFeedbackLevel.Info
                    val precisePermission =
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.ACCESS_FINE_LOCATION,
                        ) == PackageManager.PERMISSION_GRANTED
                    val result = provider.currentLocationResult(precise = precisePermission)
                    when (result) {
                        is LocationCaptureResult.Success -> {
                            val fix = result.location
                            onAction(
                                DonorAction.SetLocation(
                                    fix.latitude,
                                    fix.longitude,
                                    fix.precisionMeters,
                                ),
                            )
                            locationSource = when (fix.provider) {
                                "fused" -> "Fused location"
                                "gps" -> "GNSS satellite"
                                "network" -> "Network-assisted location"
                                "passive" -> "Passive location"
                                else -> "Device location"
                            }
                            locationMessage = "$locationSource captured. Save your profile to update matching."
                            locationMessageLevel = LifeLinkFeedbackLevel.Success
                        }
                        LocationCaptureResult.TimedOut -> {
                            locationMessage = "No recent device location was available before the request timed out. " +
                                "Try again in an open area."
                            locationMessageLevel = LifeLinkFeedbackLevel.Warning
                        }
                        LocationCaptureResult.InvalidFix -> {
                            locationMessage = "The device returned an invalid location or accuracy reading. Try again."
                            locationMessageLevel = LifeLinkFeedbackLevel.Error
                        }
                        LocationCaptureResult.PermissionDenied -> {
                            locationMessage = "Location permission was denied or revoked. Your saved location remains unchanged."
                            locationMessageLevel = LifeLinkFeedbackLevel.Error
                            showAppSettings = true
                        }
                        LocationCaptureResult.Unavailable -> {
                            locationMessage = "The location service could not complete the request. " +
                                "Check device location settings and try again."
                            locationMessageLevel = LifeLinkFeedbackLevel.Error
                        }
                    }
                }
            },
            onNeedsResolution = { error: ResolvableApiException ->
                locationMessage = "Turn on device location to capture your current position."
                locationMessageLevel = LifeLinkFeedbackLevel.Warning
                runCatching {
                    settingsResolutionLauncher.launch(IntentSenderRequest.Builder(error.resolution).build())
                }.onFailure {
                    locationMessage =
                        "Location settings could not be opened. Capture your current device GPS location and try again."
                    locationMessageLevel = LifeLinkFeedbackLevel.Error
                }
            },
            onFailure = {
                locationMessage =
                    "Device location is unavailable. Capture your current device GPS location and try again."
                locationMessageLevel = LifeLinkFeedbackLevel.Error
            },
        )
    }
    // Explicitly typed as () -> Unit: the branches below return Int (the post-increment)
    // and Unit (the launcher call), so an inferred type would be () -> Any and would not
    // satisfy the () -> Unit parameter of ProfileCard.
    val captureLocation: () -> Unit = {
        val hasPermission =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ) == PackageManager.PERMISSION_GRANTED
        if (hasPermission) {
            locationCaptureRequest++
        } else {
            showAppSettings = false
            locationLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ),
            )
        }
    }
    val openAppSettings: () -> Unit = {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }
    // Unsaved editor input lives here, not inside ProfileCard, so switching between the
    // tabbed editor and the full-screen editor does not reset what the donor typed.
    var serviceRadius by remember(state.profile.donorId) { mutableStateOf(state.profile.serviceRadiusKm.toString()) }
    Scaffold(
        modifier = Modifier.fillMaxSize().testTag("donor-workspace-screen"),
        topBar = {
            if (!embeddedInShell) TopAppBar(
                title = { Text("Home") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(
                        onClick = { fullScreenProfile = !fullScreenProfile },
                        enabled = profileExpanded || fullScreenProfile,
                    ) {
                        Icon(
                            if (fullScreenProfile) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                            if (fullScreenProfile) "Exit full screen profile" else "Open profile in full screen",
                        )
                    }
                    IconButton(
                        onClick = { onAction(DonorAction.RefreshRequests) },
                        enabled = !state.requestsRefreshing && state.profile.isSetupComplete,
                    ) { Icon(Icons.Default.Refresh, "Refresh requests") }
                },
            )
        },
    ) { padding ->
        if (fullScreenProfile) {
            // Full-screen profile editor: the whole surface is the form, so a long
            // donor profile is not cramped inside the tabbed workspace.
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                LifeLinkAdaptiveContent(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    compactMaxWidth = 760.dp,
                    expandedMaxWidth = 960.dp,
                ) { editorModifier ->
                    Column(editorModifier) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 12.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            Text(
                                "Donor profile",
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            TextButton(onClick = { fullScreenProfile = false }) { Text("Exit full screen") }
                        }
                        LazyColumn(
                            Modifier.fillMaxSize(),
                            contentPadding =
                            androidx.compose.foundation.layout
                                .PaddingValues(vertical = 12.dp),
                        ) {
                            item {
                                ProfileCard(
                                    profile = state.profile,
                                    saving = state.saving,
                                    onAction = onAction,
                                    onCaptureLocation = captureLocation,
                                    locationSource = locationSource,
                                    serviceRadius = serviceRadius,
                                    onServiceRadiusChange = { value ->
                                        if (value.length <= 3 &&
                                            value.all(Char::isDigit)
                                        ) {
                                            serviceRadius = value
                                        }
                                    },
                                    locationCapturedThisSession = locationCapturedThisSession,
                                )
                            }
                            // Keep the same status feedback the tabbed editor shows, so a
                            // failed save or a denied location permission is still visible
                            // while the donor is in full-screen mode.
                            (locationMessage ?: state.message)?.let { message ->
                                item {
                                    StatusMessage(
                                        message = message,
                                        level = if (locationMessage != null) locationMessageLevel else state.messageLevel,
                                        actionLabel = if (locationMessage != null && showAppSettings) "Open app settings" else null,
                                        onAction = if (locationMessage != null && showAppSettings) openAppSettings else null,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            return@Scaffold
        }
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            val expandedLayout = maxWidth >= 840.dp
            Row(Modifier.fillMaxSize()) {
                if (expandedLayout && !embeddedInShell) {
                    NavigationRail(
                        modifier = Modifier.fillMaxHeight().testTag("donor-navigation-rail"),
                        containerColor = MaterialTheme.colorScheme.surface,
                    ) {
                        DonorTab.values().forEach { tab ->
                            NavigationRailItem(
                                selected = selectedTab == tab,
                                onClick = {
                                    internalSelectedTab = tab
                                    onSelectedTabKeyChange?.invoke(tab.name)
                                },
                                icon = {
                                    Icon(
                                        if (tab == DonorTab.HOME) Icons.Default.Home else Icons.AutoMirrored.Filled.Assignment,
                                        contentDescription = null,
                                    )
                                },
                                label = { Text(tab.label) },
                                alwaysShowLabel = true,
                                modifier = Modifier.testTag("donor-tab-${tab.name}"),
                            )
                        }
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    if (!expandedLayout && !embeddedInShell) {
                        TabRow(selectedTabIndex = selectedTab.ordinal) {
                            DonorTab.values().forEach { tab ->
                                Tab(
                                    selected = selectedTab == tab,
                                    onClick = {
                                        internalSelectedTab = tab
                                        onSelectedTabKeyChange?.invoke(tab.name)
                                    },
                                    text = { Text(tab.label) },
                                    modifier = Modifier.testTag("donor-tab-${tab.name}"),
                                )
                            }
                        }
                    }
                    Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.TopCenter) {
                        Box(Modifier.widthIn(max = 960.dp).fillMaxSize()) {
                            when (selectedTab) {
                                DonorTab.HOME ->
                                    DonorHomeContent(
                                        state = state,
                                        locationMessage = locationMessage,
                                        locationMessageLevel = locationMessageLevel,
                                        onOpenAppSettings = if (showAppSettings) openAppSettings else null,
                                        profileExpanded = profileExpanded,
                                        onToggleProfile = { profileExpanded = !profileExpanded },
                                        onAction = onAction,
                                        onCaptureLocation = captureLocation,
                                        locationSource = locationSource,
                                        serviceRadius = serviceRadius,
                                        onServiceRadiusChange = { value ->
                                            if (value.length <= 3 && value.all(Char::isDigit)) serviceRadius = value
                                        },
                                        locationCapturedThisSession = locationCapturedThisSession,
                                    )
                                DonorTab.REQUESTS -> DonorRequestsContent(
                                    state = state,
                                    onAction = onAction,
                                    onOpenConversation = onOpenConversation,
                                    highlightRequestId = highlightRequestId,
                                    onOpenRequestMap = onOpenRequestMap,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private enum class DonorTab(val label: String) {
    HOME("Home"),
    REQUESTS("Requests"),
}

/** Shows donor availability or setup guidance, status messages, and the expandable profile editor. */
@Suppress("LongParameterList", "LongMethod") // The editor keeps each field callback explicit for Compose state ownership.
@Composable
private fun DonorHomeContent(
    state: DonorUiState,
    locationMessage: String?,
    locationMessageLevel: LifeLinkFeedbackLevel,
    onOpenAppSettings: (() -> Unit)?,
    profileExpanded: Boolean,
    onToggleProfile: () -> Unit,
    onAction: (DonorAction) -> Unit,
    onCaptureLocation: () -> Unit,
    locationSource: String?,
    serviceRadius: String,
    onServiceRadiusChange: (String) -> Unit,
    locationCapturedThisSession: Boolean,
) {
    val context = LocalContext.current
    LifeLinkAdaptiveContent(
        compactMaxWidth = 760.dp,
        expandedMaxWidth = 960.dp,
    ) { contentModifier ->
        LazyColumn(
            modifier = contentModifier,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 20.dp),
        ) {
            item {
                Text(
                    "Ready to help",
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Manage your availability, profile, and private location settings.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!state.profile.isSetupComplete) {
                item { SetupRequiredCard(state.profile) }
            } else {
                item { AvailabilityCard(state.profile, onAction, state.saving) }
            }
            (locationMessage ?: state.message)?.let { message ->
                item {
                    StatusMessage(
                        message = message,
                        level = if (locationMessage != null) locationMessageLevel else state.messageLevel,
                        actionLabel = if (locationMessage != null && onOpenAppSettings != null) "Open app settings" else null,
                        onAction = if (locationMessage != null) onOpenAppSettings else null,
                    )
                }
            }
            item {
                OutlinedButton(onClick = onToggleProfile, modifier = Modifier.fillMaxWidth()) {
                    Text(if (profileExpanded) "Hide profile editor" else "Edit donor profile")
                }
            }
            if (profileExpanded) {
                item {
                    ProfileCard(
                        profile = state.profile,
                        saving = state.saving,
                        onAction = onAction,
                        onCaptureLocation = onCaptureLocation,
                        locationSource = locationSource,
                        serviceRadius = serviceRadius,
                        onServiceRadiusChange = onServiceRadiusChange,
                        locationCapturedThisSession = locationCapturedThisSession,
                    )
                }
            }
        }
    }
}

/**
 * Shows setup guidance until the donor profile is complete, then renders the inbox.
 *
 * Passes the profile donor ID and [onOpenConversation] to each request card.
 */
@Suppress("LongMethod")
@Composable
private fun DonorRequestsContent(
    state: DonorUiState,
    onAction: (DonorAction) -> Unit,
    onOpenConversation: (String, String) -> Unit,
    highlightRequestId: String? = null,
    onOpenRequestMap: (String) -> Unit,
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var selectedRequestId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(highlightRequestId, state.requests) {
        if (highlightRequestId != null && state.requests.any { it.requestId == highlightRequestId }) {
            selectedRequestId = highlightRequestId
        }
        val index = state.requests.indexOfFirst { it.requestId == highlightRequestId }
        if (index >= 0) listState.animateScrollToItem(index + 1)
    }
    LaunchedEffect(selectedRequestId, state.requests, state.requestsRefreshing) {
        if (
            selectedRequestId != null &&
            !state.requestsRefreshing &&
            state.requests.none { it.requestId == selectedRequestId }
        ) {
            selectedRequestId = null
        }
    }
    val selectedRequest = state.requests.firstOrNull { it.requestId == selectedRequestId }
    if (selectedRequest != null) {
        DonorRequestReviewScreen(
            request = selectedRequest,
            onBack = { selectedRequestId = null },
            onOpenMap = { onOpenRequestMap(selectedRequest.requestId) },
            onShowSharedLocation = { onAction(DonorAction.ShowRequestLocation(selectedRequest.requestId)) },
            onAccept = { onAction(DonorAction.Respond(selectedRequest.requestId, DonorResponse.ACCEPTED)) },
            onDecline = { onAction(DonorAction.Respond(selectedRequest.requestId, DonorResponse.DECLINED)) },
            onMessageRequester = { onOpenConversation(selectedRequest.requestId, state.profile.donorId) },
            saving = state.saving,
            locationLoading = state.requestLocationLoadingId == selectedRequest.requestId,
            hasVerifiedMapPin = state.requestMapOwnerId == state.profile.donorId &&
                state.requestMapPins.any { it.requestId == selectedRequest.requestId },
        )
    } else {
        LifeLinkAdaptiveContent(
            compactMaxWidth = 760.dp,
            expandedMaxWidth = 960.dp,
        ) { contentModifier ->
            LazyColumn(
                state = listState,
                modifier = contentModifier,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 20.dp),
            ) {
            item {
                Text(
                    "Requests near you",
                    Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Only requests matching your saved profile and availability appear here.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.requestsRefreshing) item { StatusMessage("Refreshing eligible requests\u2026", compact = true, loading = true) }
            state.message?.let { message ->
                if (!state.requestsRefreshing) {
                    item { StatusMessage(message, compact = true, level = state.messageLevel) }
                }
            }
            if (!state.profile.isSetupComplete) {
                item { SetupRequiredCard(state.profile) }
            } else if (state.requests.isEmpty() && !state.requestsRefreshing && state.messageLevel != LifeLinkFeedbackLevel.Error) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        LifeLinkEmptyState(
                            icon = Icons.Default.Refresh,
                            title = "No matching requests",
                            body =
                            "New requests will appear here when available. Refreshing does not change your availability.",
                        )
                        OutlinedButton(
                            onClick = { onAction(DonorAction.RefreshRequests) },
                            enabled = !state.requestsRefreshing,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Refresh requests") }
                    }
                }
            } else {
                items(state.requests, key = { it.requestId }) { request ->
                    RequestCard(
                        request = request,
                        onAction = onAction,
                        saving = state.saving,
                        requestLocationLoadingId = state.requestLocationLoadingId,
                        donorId = state.profile.donorId,
                        onOpenConversation = onOpenConversation,
                        highlighted = request.requestId == highlightRequestId,
                        onReview = { selectedRequestId = request.requestId },
                    )
                }
            }
        }
        }
    }
    state.requestLocation?.let { location ->
        AlertDialog(
            onDismissRequest = { onAction(DonorAction.ClearRequestLocation) },
            title = { Text("Request location") },
            text = {
                Text(
                    "The requester shared this location with eligible donors. " +
                        "Reported accuracy: approximately ${location.precisionMeters} m.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val mapUri = Uri.parse(
                            "geo:${location.latitude},${location.longitude}?q=${location.latitude},${location.longitude}",
                        )
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, mapUri))
                        }.onFailure {
                            Toast.makeText(context, "No map app is available to open this location.", Toast.LENGTH_SHORT).show()
                        }
                        onAction(DonorAction.ClearRequestLocation)
                    },
                ) { Text("Open map") }
            },
            dismissButton = {
                TextButton(onClick = { onAction(DonorAction.ClearRequestLocation) }) { Text("Close") }
            },
        )
    }
}

/** Displays a donor status message with optional compact styling and a loading indicator. */
@Composable
private fun StatusMessage(
    message: String,
    compact: Boolean = false,
    loading: Boolean = false,
    level: LifeLinkFeedbackLevel = LifeLinkFeedbackLevel.Info,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val containerColor = feedbackContainerColor(level)
    val contentColor = feedbackContentColor(level)
    Card(
        Modifier.fillMaxWidth().semantics {
            liveRegion = if (level == LifeLinkFeedbackLevel.Error) LiveRegionMode.Assertive else LiveRegionMode.Polite
            if (level == LifeLinkFeedbackLevel.Error) error(message)
        },
        colors = CardDefaults.cardColors(containerColor = containerColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(Modifier.padding(if (compact) 12.dp else 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    message,
                    color = contentColor,
                    style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                )
            }
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}

@Composable
private fun feedbackContainerColor(level: LifeLinkFeedbackLevel) =
    when (level) {
        LifeLinkFeedbackLevel.Success -> MaterialTheme.colorScheme.secondaryContainer
        LifeLinkFeedbackLevel.Info -> MaterialTheme.colorScheme.surfaceContainerHigh
        LifeLinkFeedbackLevel.Warning -> MaterialTheme.colorScheme.tertiaryContainer
        LifeLinkFeedbackLevel.Error -> MaterialTheme.colorScheme.errorContainer
    }

@Composable
private fun feedbackContentColor(level: LifeLinkFeedbackLevel) =
    when (level) {
        LifeLinkFeedbackLevel.Success -> MaterialTheme.colorScheme.onSecondaryContainer
        LifeLinkFeedbackLevel.Info -> MaterialTheme.colorScheme.onSurface
        LifeLinkFeedbackLevel.Warning -> MaterialTheme.colorScheme.onTertiaryContainer
        LifeLinkFeedbackLevel.Error -> MaterialTheme.colorScheme.onErrorContainer
    }

/** Displays availability choices and dispatches changes while no save is in progress. */
@Composable private fun AvailabilityCard(profile: DonorProfile, onAction: (DonorAction) -> Unit, saving: Boolean) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "Availability",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Text(profile.availability.label, color = MaterialTheme.colorScheme.onSecondaryContainer)
            Text(
                when {
                    !profile.verified -> "Your profile must be verified before you can appear in matching."
                    !profile.profileVisible -> "Your profile is hidden from matching. Make it visible when you are ready to be found."
                    profile.availability == DonorAvailability.PAUSED ->
                        "You will not receive new matching requests until you choose Available."
                    profile.availability == DonorAvailability.OFFLINE ->
                        "You will not receive new matching requests until you choose Available."
                    else ->
                        "Your saved approximate location is used until you update it. " +
                            "Location freshness does not change your availability."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DonorAvailability.entries.forEach { option ->
                    FilterChip(
                        selected = profile.availability == option,
                        enabled = !saving,
                        onClick = { onAction(DonorAction.SetAvailability(option)) },
                        label = { Text(option.label) },
                        modifier = Modifier.testTag("donor-availability-${option.name}"),
                    )
                }
            }
        }
    }
}

/** Lists missing donor profile fields and explains why requests remain hidden until setup is complete. */
@Composable
private fun SetupRequiredCard(profile: DonorProfile) {
    val missing =
        buildList {
            if (profile.displayName.trim().length < 2) add("display name")
            if (profile.bloodType == null) add("blood type")
            if (profile.latitude == null || profile.longitude == null) add("approximate location")
            if (profile.serviceRadiusKm !in 1..100) add("service radius")
        }
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Finish donor setup",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                "Complete ${missing.joinToString()}. Requests stay hidden until your profile is ready.",
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Text(
                "Choose availability after setup is saved.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

/**
 * Edits donor profile fields through [onAction] and the supplied location callbacks.
 *
 * The caller owns unsaved radius and manual coordinate text so it survives switching
 * between the tabbed and full-screen profile editors.
 */
@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@Composable
private fun ProfileCard(
    profile: DonorProfile,
    saving: Boolean,
    onAction: (DonorAction) -> Unit,
    onCaptureLocation: () -> Unit,
    locationSource: String?,
    serviceRadius: String,
    onServiceRadiusChange: (String) -> Unit,
    locationCapturedThisSession: Boolean,
) {
    // The editable profile lives in the ViewModel, like the emergency-request draft.
    // GPS can therefore update only coordinates without recreating this form. The
    // unsaved service radius and manual coordinates are owned by DonorScreen so they
    // survive switching between the tabbed and full-screen editors. Saved approximate
    // coordinates remain usable until the donor explicitly updates their location.
    var showMoreSettings by rememberSaveable(profile.donorId) { mutableStateOf(false) }
    var showManualLocationMap by rememberSaveable(profile.donorId) { mutableStateOf(false) }
    var manualLocationSelected by rememberSaveable(profile.donorId) { mutableStateOf(false) }
    val parsedServiceRadius = serviceRadius.toIntOrNull()
    val serviceRadiusValid = parsedServiceRadius != null && parsedServiceRadius in 1..100
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Donor profile",
                Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            OutlinedTextField(profile.displayName, { value ->
                onAction(
                    DonorAction.UpdateDraft {
                        it.copy(displayName = value)
                    },
                )
            }, Modifier.fillMaxWidth(), label = { Text("Display name") }, singleLine = true)
            OutlinedTextField(profile.area, { value ->
                onAction(
                    DonorAction.UpdateDraft {
                        it.copy(area = value)
                    },
                )
            }, Modifier.fillMaxWidth(), label = { Text("Area") }, singleLine = true)
            OutlinedButton(onClick = { showMoreSettings = !showMoreSettings }, modifier = Modifier.fillMaxWidth()) {
                Text(if (showMoreSettings) "Hide optional settings" else "Show optional settings")
            }
            if (showMoreSettings) {
                OutlinedTextField(
                    value = profile.donorNote,
                    onValueChange = {
                        if (it.length <= 500) {
                            onAction(DonorAction.UpdateDraft { draft -> draft.copy(donorNote = it) })
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Optional donor note") },
                    minLines = 2,
                    maxLines = 4,
                )
                Text("Preferred contact method", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("in_app" to "In-app", "phone" to "Phone").forEach { (value, label) ->
                        FilterChip(
                            selected = profile.preferredContactMethod == value,
                            onClick = {
                                onAction(DonorAction.UpdateDraft { it.copy(preferredContactMethod = value) })
                            },
                            label = { Text(label) },
                        )
                    }
                }
                if (profile.availability == DonorAvailability.PAUSED) {
                    OutlinedTextField(
                        value = profile.pauseReason.orEmpty(),
                        onValueChange = {
                            if (it.length <=
                                240
                            ) {
                                onAction(DonorAction.UpdateDraft { draft -> draft.copy(pauseReason = it) })
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Why are you paused? (optional)") },
                        singleLine = true,
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = profile.profileVisible,
                            role = Role.Switch,
                            onValueChange = { value ->
                                onAction(DonorAction.UpdateDraft { it.copy(profileVisible = value) })
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Profile visible to requesters", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (profile.profileVisible) {
                                "You can appear in matching results when available."
                            } else {
                                "You will not appear in new matching results."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = profile.profileVisible, onCheckedChange = null)
                }
            }
            Text("Blood type", fontWeight = FontWeight.SemiBold)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BloodType.entries.chunked(4).forEach { rowOptions ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        rowOptions.forEach { option ->
                            FilterChip(
                                selected = profile.bloodType == option,
                                onClick = {
                                    onAction(DonorAction.UpdateDraft { it.copy(bloodType = option) })
                                },
                                label = { Text(option.label) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            OutlinedTextField(
                value = serviceRadius,
                onValueChange = onServiceRadiusChange,
                modifier = Modifier.fillMaxWidth().testTag("donor-profile-service-radius"),
                label = { Text("Service radius (km)") },
                supportingText = { Text("Choose a whole number from 1 to 100 km.") },
                isError = serviceRadius.isNotBlank() && !serviceRadiusValid,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            Text(
                text =
                if (profile.latitude == null) {
                    "Location not captured"
                } else {
                    "Approximate location saved for matching " +
                        "(\u00b1${profile.locationPrecisionMeters} m)"
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (profile.latitude != null) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(
                        "Source: ${locationSource ?: "Previously saved"}",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Button(onClick = onCaptureLocation, enabled = !saving, modifier = Modifier.fillMaxWidth()) {
                Text(
                    if (profile.latitude ==
                        null
                    ) {
                        "Use my current location"
                    } else {
                        "Update current location"
                    },
                )
            }
            OutlinedButton(
                onClick = { showManualLocationMap = !showManualLocationMap },
                enabled = !saving,
                modifier = Modifier.fillMaxWidth().testTag("donor-manual-location-toggle"),
            ) {
                Text(if (showManualLocationMap) "Hide location map" else "Edit location on map")
            }
            if (showManualLocationMap) {
                Text(
                    "Tap the map to place your donor location. A manual pin is not GPS-verified.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                MapLibreLocationPicker(
                    latitude = profile.latitude ?: 12.8797,
                    longitude = profile.longitude ?: 121.7740,
                    onLocationSelected = { latitude, longitude ->
                        manualLocationSelected = true
                        onAction(DonorAction.SetLocation(latitude, longitude, 10_000, source = "manual_pin"))
                    },
                    modifier = Modifier.testTag("donor-manual-location-map"),
                )
                if (manualLocationSelected) {
                    Text(
                        "Manual location selected. Save your profile to apply it to matching.",
                        color = MaterialTheme.colorScheme.tertiary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Text(
                "Your saved approximate location stays in use until you update it. " +
                    "Location freshness does not switch off your donor availability.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            Button(
                onClick = {
                    serviceRadius.toIntOrNull()?.let { radius ->
                        onAction(DonorAction.UpdateDraft { it.copy(serviceRadiusKm = radius) })
                        onAction(DonorAction.SaveProfile)
                    }
                },
                enabled =
                !saving &&
                    locationCapturedThisSession &&
                    profile.displayName.trim().length >= 2 &&
                    profile.bloodType != null &&
                    profile.latitude != null &&
                    profile.longitude != null &&
                    serviceRadiusValid,
                modifier = Modifier.fillMaxWidth().testTag("donor-profile-save"),
            ) {
                Text(
                    if (saving) {
                        "Saving\u2026"
                    } else if (profile.isSetupComplete) {
                        "Save changes"
                    } else {
                        "Complete donor setup"
                    },
                )
            }
        }
    }
}

/**
 * Displays a donor request with response actions disabled while [saving].
 *
 * Accepted or arrived requests can open a conversation using the request ID and
 * [donorId]; [onOpenConversation] delegates navigation to the caller.
 */
@Suppress("LongMethod")
@Composable
private fun RequestCard(
    request: DonorRequest,
    onAction: (DonorAction) -> Unit,
    saving: Boolean,
    requestLocationLoadingId: String?,
    donorId: String,
    onOpenConversation: (String, String) -> Unit,
    highlighted: Boolean = false,
) {
    Card(
        Modifier.fillMaxWidth().testTag("donor-request-card-${request.requestId}"),
        colors = CardDefaults.cardColors(
            containerColor = if (highlighted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val urgencyColors =
                when (request.urgency.lowercase()) {
                    "critical" -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                    "urgent" -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
                    else -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
                }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${request.bloodType} \u00b7 ${request.units} unit${if (request.units == 1) "" else "s"}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Surface(color = urgencyColors.first, shape = MaterialTheme.shapes.small) {
                    Text(
                        request.urgency.replaceFirstChar { it.uppercase() },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        color = urgencyColors.second,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Text(request.facilityName, fontWeight = FontWeight.SemiBold)
            Text("${request.area} \u00b7 ${request.distanceKm} km away", color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (request.response != DonorResponse.DECLINED) {
                OutlinedButton(
                    enabled = requestLocationLoadingId == null,
                    onClick = { onAction(DonorAction.ShowRequestLocation(request.requestId)) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (requestLocationLoadingId == request.requestId) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    }
                    Text(if (requestLocationLoadingId == request.requestId) "Loading location…" else "Show location")
                }
            }
            if (request.response == null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !saving, onClick = {
                        onAction(DonorAction.Respond(request.requestId, DonorResponse.ACCEPTED))
                    }, modifier = Modifier.weight(1f)) { Text("Accept") }
                    OutlinedButton(enabled = !saving, onClick = {
                        onAction(DonorAction.Respond(request.requestId, DonorResponse.DECLINED))
                    }, modifier = Modifier.weight(1f)) { Text("Decline") }
                }
            } else {
                Text(
                    "Response: ${request.response.label}",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
                // A donor who accepted can open the in-app conversation with the
                // requester directly from their accepted request.
                if (request.response == DonorResponse.ACCEPTED || request.response == DonorResponse.ARRIVED) {
                    OutlinedButton(
                        onClick = { onOpenConversation(request.requestId, donorId) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Message requester") }
                }
            }
        }
    }
}
