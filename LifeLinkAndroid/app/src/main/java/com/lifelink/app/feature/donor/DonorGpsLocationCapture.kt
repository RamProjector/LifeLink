package com.lifelink.app.feature.donor

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lifelink.app.core.location.LocationCaptureResult
import com.lifelink.app.core.location.LocationProvider
import com.lifelink.app.core.location.MapLibreLocationPicker
import com.lifelink.app.core.ui.LifeLinkFeedbackLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Requires a fresh device GPS fix; users cannot type or pin arbitrary coordinates. */
@Composable
internal fun GpsLocationCapture(
    latitude: Double?,
    longitude: Double?,
    capturedThisSession: Boolean,
    manualLocationSelected: Boolean,
    onCaptureStateChanged: (Boolean) -> Unit,
    onLocationCaptured: (Double, Double, Int) -> Unit,
    onManualLocationSelected: (Double, Double) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val provider = remember(context) { LocationProvider(context.applicationContext) }
    var cardState by remember { mutableStateOf(GpsLocationCardState()) }
    val readState = { cardState }
    val setState: (GpsLocationCardState) -> Unit = { cardState = it }
    val captureCurrentGps = {
        launchGpsCapture(
            scope = scope,
            provider = provider,
            onCaptureStateChanged = onCaptureStateChanged,
            onLocationCaptured = onLocationCaptured,
            precise = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
            readState = readState,
            setState = setState,
        )
    }
    val requestCurrentGps = rememberGpsPermissionFlow(
        context = context,
        provider = provider,
        captureCurrentGps = captureCurrentGps,
        onCaptureStateChanged = onCaptureStateChanged,
        readState = readState,
        setState = setState,
    )
    val cardUiState = cardState.copy(
        latitude = latitude,
        longitude = longitude,
        capturedThisSession = capturedThisSession,
        manualLocationSelected = manualLocationSelected,
    )
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        GpsLocationCard(cardUiState, requestCurrentGps) {
            when (cardUiState.settingsAction) {
                GpsSettingsAction.APP_PERMISSION -> openAppSettings(context)
                GpsSettingsAction.DEVICE_LOCATION -> openLocationSettings(context)
                null -> Unit
            }
        }
        ManualDonorLocationPicker(
            latitude = latitude,
            longitude = longitude,
            onLocationSelected = { selectedLatitude, selectedLongitude ->
                onManualLocationSelected(selectedLatitude, selectedLongitude)
                onCaptureStateChanged(false)
                setState(
                    readState().copy(
                        message = "Manual map location selected. It is not GPS-verified.",
                        messageLevel = LifeLinkFeedbackLevel.Warning,
                        settingsAction = null,
                    ),
                )
            },
        )
    }
}

@Composable
private fun rememberGpsPermissionFlow(
    context: Context,
    provider: LocationProvider,
    captureCurrentGps: () -> Unit,
    onCaptureStateChanged: (Boolean) -> Unit,
    readState: () -> GpsLocationCardState,
    setState: (GpsLocationCardState) -> Unit,
): () -> Unit {
    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        handleLocationSettingsResolution(result.resultCode, captureCurrentGps, readState, setState)
    }
    val checkSettings = {
        checkDeviceLocationSettings(provider, settingsLauncher, captureCurrentGps, readState, setState)
    }
    var rationaleVisible by remember { mutableStateOf(false) }
    val requestPermission = rememberGpsPermissionRequest(
        context = context,
        onGranted = checkSettings,
        onDenied = {
            onCaptureStateChanged(false)
            setState(
                readState().copy(
                    message = "GPS permission was not granted. You can still choose a location manually on the map.",
                    messageLevel = LifeLinkFeedbackLevel.Warning,
                    settingsAction = GpsSettingsAction.APP_PERMISSION,
                ),
            )
        },
    )
    if (rationaleVisible) {
        DonorGpsLocationRationaleDialog(
            onDismiss = { rationaleVisible = false },
            onContinue = {
                rationaleVisible = false
                requestPermission()
            },
        )
    }
    return { rationaleVisible = true }
}

@Composable
private fun DonorGpsLocationRationaleDialog(
    onDismiss: () -> Unit,
    onContinue: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("About location access") },
        text = {
            Text(
                "GPS access lets LifeLink capture your current location for matching. You can also choose " +
                    "a location manually on the map. Location is used when needed; continuous background " +
                    "tracking is not required. Your exact coordinates are not automatically visible to " +
                    "requesters. Exact location sharing has separate consent controls.",
            )
        },
        confirmButton = {
            TextButton(onClick = onContinue) { Text("Continue") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Not now") }
        },
    )
}

@Composable
private fun ManualDonorLocationPicker(
    latitude: Double?,
    longitude: Double?,
    onLocationSelected: (Double, Double) -> Unit,
) {
    Text("Or choose your location manually", fontWeight = FontWeight.SemiBold)
    Text(
        "Tap the map to place your donor location. A manual pin is not GPS-verified.",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
    MapLibreLocationPicker(
        latitude = latitude ?: 12.8797,
        longitude = longitude ?: 121.7740,
        onLocationSelected = onLocationSelected,
    )
}

@Composable
private fun rememberGpsPermissionRequest(
    context: Context,
    onGranted: () -> Unit,
    onDenied: () -> Unit,
): () -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (
            grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        ) {
            onGranted()
        } else {
            onDenied()
        }
    }
    return {
        val fineGranted = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarseGranted = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (fineGranted || coarseGranted) {
            onGranted()
        } else {
            launcher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }
}

private fun handleLocationSettingsResolution(
    resultCode: Int,
    onReady: () -> Unit,
    readState: () -> GpsLocationCardState,
    setState: (GpsLocationCardState) -> Unit,
) {
    if (resultCode == Activity.RESULT_OK) {
        onReady()
    } else {
        setState(
            readState().copy(
                message = "Device location is still off. Turn it on in location settings, then try again.",
                messageLevel = LifeLinkFeedbackLevel.Warning,
                settingsAction = GpsSettingsAction.DEVICE_LOCATION,
            ),
        )
    }
}

private fun checkDeviceLocationSettings(
    provider: LocationProvider,
    resolutionLauncher: ActivityResultLauncher<IntentSenderRequest>,
    onReady: () -> Unit,
    readState: () -> GpsLocationCardState,
    setState: (GpsLocationCardState) -> Unit,
) {
    setState(
        readState().copy(
            message = "Checking device location settings…",
            messageLevel = LifeLinkFeedbackLevel.Info,
            settingsAction = null,
        ),
    )
    provider.checkLocationSettings(
        onReady = onReady,
        onNeedsResolution = { error ->
            setState(
                readState().copy(
                    message = "Turn on device location to capture a current GPS fix.",
                    messageLevel = LifeLinkFeedbackLevel.Warning,
                    settingsAction = GpsSettingsAction.DEVICE_LOCATION,
                ),
            )
            runCatching {
                resolutionLauncher.launch(IntentSenderRequest.Builder(error.resolution).build())
            }.onFailure {
                setState(
                    readState().copy(
                        message = "Device location settings could not be opened. Use the button below and try again.",
                        messageLevel = LifeLinkFeedbackLevel.Error,
                        settingsAction = GpsSettingsAction.DEVICE_LOCATION,
                    ),
                )
            }
        },
        onFailure = {
            setState(
                readState().copy(
                    message = "Device location services are unavailable. Open location settings and try again.",
                    messageLevel = LifeLinkFeedbackLevel.Warning,
                    settingsAction = GpsSettingsAction.DEVICE_LOCATION,
                ),
            )
        },
    )
}

private fun launchGpsCapture(
    scope: CoroutineScope,
    provider: LocationProvider,
    onCaptureStateChanged: (Boolean) -> Unit,
    onLocationCaptured: (Double, Double, Int) -> Unit,
    precise: Boolean,
    readState: () -> GpsLocationCardState,
    setState: (GpsLocationCardState) -> Unit,
) {
    scope.launch {
        setState(
            readState().copy(
                loading = true,
                message = null,
                messageLevel = LifeLinkFeedbackLevel.Info,
                settingsAction = null,
            ),
        )
        onCaptureStateChanged(false)
        try {
            val result = provider.currentLocationResult(precise = precise)
            when (result) {
                is LocationCaptureResult.Success -> {
                    val location = result.location
                    onLocationCaptured(location.latitude, location.longitude, location.precisionMeters)
                    onCaptureStateChanged(true)
                    setState(
                        readState().copy(
                            message = "Current device location captured (about ±${location.precisionMeters} m accuracy).",
                            messageLevel = LifeLinkFeedbackLevel.Success,
                        ),
                    )
                }
                LocationCaptureResult.TimedOut -> setState(
                    readState().copy(
                        message = "No recent GPS fix was available before the request timed out. " +
                            "Move to an open area and try again.",
                        messageLevel = LifeLinkFeedbackLevel.Error,
                    ),
                )
                LocationCaptureResult.InvalidFix -> setState(
                    readState().copy(
                        message = "The device returned an invalid location or accuracy reading. " +
                            "Try capturing your current location again.",
                        messageLevel = LifeLinkFeedbackLevel.Error,
                    ),
                )
                LocationCaptureResult.PermissionDenied -> setState(
                    readState().copy(
                        message = "Precise location permission was denied or revoked. Grant it in app settings and try again.",
                        messageLevel = LifeLinkFeedbackLevel.Error,
                        settingsAction = GpsSettingsAction.APP_PERMISSION,
                    ),
                )
                LocationCaptureResult.Unavailable -> setState(
                    readState().copy(
                        message = "The location service could not complete the request. " +
                            "Check device location settings and try again.",
                        messageLevel = LifeLinkFeedbackLevel.Error,
                    ),
                )
            }
        } finally {
            setState(readState().copy(loading = false))
        }
    }
}

private fun openAppSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        },
    )
}

private fun openLocationSettings(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

/** Notification preference for matching requests. */
@Composable
internal fun NotificationToggle(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("Notify me about matching requests", fontWeight = FontWeight.SemiBold)
            Text(
                "Turn off to stay a donor without push notifications.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = null,
            modifier = Modifier.testTag("donor-notifications"),
        )
    }
}
