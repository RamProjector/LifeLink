@file:Suppress("DEPRECATION")

package com.lifelink.app.core.location

import android.graphics.Color
import android.graphics.PointF
import android.view.MotionEvent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.lifelink.app.domain.DonorMapArea
import com.lifelink.app.domain.DonorRequestMapPin
import com.lifelink.app.domain.MatchedDonorMapPin
import kotlinx.coroutines.delay
import org.maplibre.android.MapLibre
import org.maplibre.android.annotations.Marker
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.annotations.PolylineOptions
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.tile.TileOperation
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val OPEN_FREE_MAP_STYLE = "https://tiles.openfreemap.org/styles/liberty"

// If MapLibre never reports success or failure, the loading state must still end
// so the picker does not spin forever.
private const val MAP_LOAD_TIMEOUT_MS = 30_000L
private const val MAP_RENDER_TIMEOUT_MS = 25_000L
private const val MIN_MAP_LATITUDE = -90.0
private const val MAX_MAP_LATITUDE = 90.0
private const val MIN_MAP_LONGITUDE = -180.0
private const val MAX_MAP_LONGITUDE = 180.0
private const val MARKER_OVERLAP_GRID_PX = 36f
private const val SPIDERFY_MIN_RADIUS_PX = 32f
private const val SPIDERFY_RADIUS_PER_MARKER_PX = 6f
private const val SPIDERFY_CONNECTOR_ALPHA = 0.72f
private const val SPIDERFY_CONNECTOR_WIDTH_PX = 1.5f
private val FULL_CIRCLE_RADIANS = 2.0 * PI

internal const val MAPLIBRE_DONOR_MAP_VIEW_TAG = "lifelink-donor-map-native-view"

/**
 * Optional observation hooks for a privacy-safe donor map. Tile callbacks expose
 * operation categories only; tile coordinates and source identifiers stay private.
 */
data class MapLibreMapCallbacks(
    val onAreaSelected: (DonorMapArea) -> Unit = {},
    val onRequestSelected: (DonorRequestMapPin) -> Unit = {},
    val onMatchedDonorSelected: (MatchedDonorMapPin) -> Unit = {},
    val onTileAction: (TileOperation) -> Unit = {},
)

/**
 * Supplies a deterministic local MapLibre style to previews and instrumentation tests.
 * Production uses the OpenFreeMap style when no override is provided.
 */
val LocalMapLibreStyleJson = staticCompositionLocalOf<String?> { null }

private fun donorMapStyle(styleJson: String?): Style.Builder =
    if (styleJson.isNullOrBlank()) {
        Style.Builder().fromUri(OPEN_FREE_MAP_STYLE)
    } else {
        Style.Builder().fromJson(styleJson)
    }

/**
 * Real native MapLibre map. No WebView or JavaScript is used. OpenFreeMap
 * supplies the documented Liberty vector-tile style; exact coordinates remain
 * private and only the selected approximate point is sent to LifeLink.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod")
@Composable
fun MapLibreLocationPicker(
    latitude: Double?,
    longitude: Double?,
    onLocationSelected: (Double, Double) -> Unit,
    recenterRequest: Int = 0,
    onLoadingChanged: (Boolean) -> Unit = {},
    onMapError: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val latestLatitude by rememberUpdatedState(latitude)
    val latestLongitude by rememberUpdatedState(longitude)
    var marker by remember { mutableStateOf<Marker?>(null) }
    var appliedLatitude by remember { mutableStateOf<Double?>(null) }
    var appliedLongitude by remember { mutableStateOf<Double?>(null) }
    var appliedRecenterRequest by remember { mutableStateOf(-1) }
    var mapLoading by remember { mutableStateOf(true) }
    var mapError by remember { mutableStateOf<String?>(null) }
    var styleReady by remember { mutableStateOf(false) }
    var mapRendered by remember { mutableStateOf(false) }
    var retryRequest by remember { mutableStateOf(0) }
    var recenterBump by remember { mutableStateOf(0) }
    val effectiveRecenterRequest = recenterRequest + recenterBump
    val mapView = remember {
        MapLibre.getInstance(context.applicationContext)
        MapView(context).also { it.onCreate(null) }
    }

    DisposableEffect(mapView) {
        mapView.onStart()
        mapView.onResume()
        onDispose {
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    // Style JSON loading and visible tile rendering are separate milestones.
    // Keep the loading state until MapLibre reports a fully rendered frame.
    LaunchedEffect(mapLoading, styleReady, retryRequest) {
        if (!mapLoading || styleReady) return@LaunchedEffect
        delay(MAP_LOAD_TIMEOUT_MS)
        if (mapLoading && !styleReady) {
            mapLoading = false
            mapError = "The map is taking too long to load. You can enter coordinates manually or retry the map."
            onLoadingChanged(false)
            onMapError("Map style could not be loaded. You can enter coordinates manually or retry the map.")
        }
    }
    LaunchedEffect(styleReady, mapRendered, mapError, retryRequest) {
        if (!styleReady || mapRendered || mapError != null) return@LaunchedEffect
        delay(MAP_RENDER_TIMEOUT_MS)
        if (styleReady && !mapRendered && mapError == null) {
            mapLoading = false
            mapError = "The map tiles are taking too long to render. You can retry the map."
            onLoadingChanged(false)
            onMapError("Map tiles could not be rendered. You can retry the map.")
        }
    }

    Box(modifier.fillMaxWidth().heightIn(min = 260.dp)) {
        AndroidView(
            modifier = Modifier.fillMaxWidth().heightIn(min = 260.dp).semantics {
                contentDescription = when {
                    mapError != null -> "Location map unavailable"
                    mapRendered -> "Location map rendered"
                    mapLoading -> "Location map loading"
                    else -> "Location map waiting for tiles"
                }
            },
            factory = {
                mapView.apply {
                    addOnDidFailLoadingMapListener {
                        styleReady = false
                        mapRendered = false
                        mapLoading = false
                        mapError = "Map preview unavailable. You can enter coordinates manually or retry the map."
                        onLoadingChanged(false)
                        onMapError("Map tiles could not be loaded. You can enter coordinates manually or retry the map.")
                    }
                    addOnDidFinishRenderingMapListener { fully ->
                        if (fully && styleReady) {
                            mapRendered = true
                            mapLoading = false
                            mapError = null
                            onLoadingChanged(false)
                        }
                    }
                    setOnTouchListener { view, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> view.parent?.requestDisallowInterceptTouchEvent(true)
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.parent?.requestDisallowInterceptTouchEvent(false)
                        }
                        false
                    }
                    getMapAsync { map ->
                        mapLoading = true
                        styleReady = false
                        mapRendered = false
                        mapError = null
                        onLoadingChanged(true)
                        map.setStyle(OPEN_FREE_MAP_STYLE) {
                            styleReady = true
                            mapError = null
                            val currentPosition = latestLatitude?.let { lat -> latestLongitude?.let { lon -> LatLng(lat, lon) } }
                            currentPosition?.let { position ->
                                map.cameraPosition = CameraPosition.Builder()
                                    .target(position)
                                    .zoom(15.0)
                                    .build()
                            }
                            appliedLatitude = latestLatitude
                            appliedLongitude = latestLongitude
                            appliedRecenterRequest = effectiveRecenterRequest
                            marker = currentPosition?.let {
                                map.addMarker(MarkerOptions().position(it).title("Selected approximate location"))
                            }
                            fun select(position: LatLng) {
                                appliedLatitude = position.latitude
                                appliedLongitude = position.longitude
                                marker?.let {
                                    it.position = position
                                    map.updateMarker(it)
                                }
                                    ?: run {
                                        marker =
                                            map.addMarker(
                                                MarkerOptions().position(position).title("Selected approximate location"),
                                            )
                                    }
                                onLocationSelected(position.latitude, position.longitude)
                            }
                            map.addOnMapClickListener { position ->
                                select(position)
                                true
                            }
                        }
                    }
                }
            },
            update = { view ->
                view.getMapAsync { map ->
                    val target = latitude?.let { lat -> longitude?.let { lon -> LatLng(lat, lon) } }
                    if (retryRequest > 0) {
                        mapLoading = true
                        styleReady = false
                        mapRendered = false
                        mapError = null
                        onLoadingChanged(true)
                        map.setStyle(OPEN_FREE_MAP_STYLE) {
                            styleReady = true
                            mapError = null
                            val currentPosition = latestLatitude?.let { lat ->
                                latestLongitude?.let { lon -> LatLng(lat, lon) }
                            }
                            marker?.let(map::removeMarker)
                            marker = currentPosition?.let { position ->
                                map.addMarker(
                                    MarkerOptions().position(position).title("Selected approximate location"),
                                )
                            }
                            appliedLatitude = latestLatitude
                            appliedLongitude = latestLongitude
                            appliedRecenterRequest = effectiveRecenterRequest
                            currentPosition?.let { position ->
                                map.cameraPosition = CameraPosition.Builder().target(position).zoom(15.0).build()
                            }
                        }
                        retryRequest = 0
                        return@getMapAsync
                    }
                    if (target != null) {
                        val targetChanged = appliedLatitude != latitude || appliedLongitude != longitude
                        val recenterChanged = appliedRecenterRequest != effectiveRecenterRequest
                        if (targetChanged || recenterChanged) {
                            appliedLatitude = latitude
                            appliedLongitude = longitude
                            appliedRecenterRequest = effectiveRecenterRequest
                            marker?.let {
                                it.position = target
                                map.updateMarker(it)
                            }
                            map.cameraPosition = CameraPosition.Builder()
                                .target(target)
                                .zoom(map.cameraPosition.zoom.coerceAtLeast(12.0))
                                .build()
                        }
                    }
                }
            },
        )
        when {
            mapLoading -> Card(
                Modifier.align(androidx.compose.ui.Alignment.Center).padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
            ) {
                RowLoading()
            }
            mapError != null -> Card(
                Modifier.align(androidx.compose.ui.Alignment.Center).padding(16.dp).semantics { liveRegion = LiveRegionMode.Assertive },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Map unavailable",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(mapError.orEmpty(), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
                    FilledTonalButton(onClick = { retryRequest++ }) { Text("Retry map") }
                }
            }
        }

        if (!mapLoading && mapError == null) {
            if (latitude != null && longitude != null) {
                IconButton(
                    onClick = { recenterBump++ },
                    modifier = Modifier.align(androidx.compose.ui.Alignment.BottomEnd).padding(12.dp),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(),
                ) {
                    Icon(Icons.Default.MyLocation, contentDescription = "Recenter map on selected location")
                }
            }
        }
    }
}

@Composable
private fun RowLoading() {
    androidx.compose.foundation.layout.Row(
        Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text("Loading map preview…", style = MaterialTheme.typography.bodySmall)
    }
}

private fun hasValidDonorAreaCoordinates(area: DonorMapArea): Boolean =
    area.latitude.isFinite() &&
        area.longitude.isFinite() &&
        area.latitude in MIN_MAP_LATITUDE..MAX_MAP_LATITUDE &&
        area.longitude in MIN_MAP_LONGITUDE..MAX_MAP_LONGITUDE

private fun addAreaMarkers(
    map: MapLibreMap,
    areas: List<DonorMapArea>,
    markerAreas: MutableMap<Long, DonorMapArea>,
) {
    map.clear()
    markerAreas.clear()
    areas.filter(::hasValidDonorAreaCoordinates).forEach { area ->
        val marker = map.addMarker(
            MarkerOptions()
                .position(LatLng(area.latitude, area.longitude))
                .title("Donor pin · ${area.bloodType}")
                .snippet("${area.availability} · Approximate location only"),
        )
        markerAreas[marker.id] = area
    }
}

private fun spreadOverlappingMarkerPositions(
    map: MapLibreMap,
    locations: List<LatLng>,
): List<LatLng> {
    if (locations.size < 2) return locations
    val screenPoints = locations.map(map.projection::toScreenLocation)
    val groups = screenPoints.indices.groupBy { index ->
        val point = screenPoints[index]
        (point.x / MARKER_OVERLAP_GRID_PX).toInt() to
            (point.y / MARKER_OVERLAP_GRID_PX).toInt()
    }
    val markerPositions = locations.toMutableList()
    groups.values.filter { it.size > 1 }.forEach { group ->
        val center = PointF(
            group.map { screenPoints[it].x }.average().toFloat(),
            group.map { screenPoints[it].y }.average().toFloat(),
        )
        val radius = maxOf(SPIDERFY_MIN_RADIUS_PX, group.size * SPIDERFY_RADIUS_PER_MARKER_PX)
        group.forEachIndexed { index, locationIndex ->
            val angle = FULL_CIRCLE_RADIANS * index / group.size
            val offset = PointF(
                center.x + cos(angle).toFloat() * radius,
                center.y + sin(angle).toFloat() * radius,
            )
            val markerPosition = map.projection.fromScreenLocation(offset)
            val validLatitude = markerPosition.latitude.isFinite() &&
                markerPosition.latitude in MIN_MAP_LATITUDE..MAX_MAP_LATITUDE
            val validLongitude = markerPosition.longitude.isFinite() &&
                markerPosition.longitude in MIN_MAP_LONGITUDE..MAX_MAP_LONGITUDE
            if (validLatitude && validLongitude) {
                map.addPolyline(
                    PolylineOptions()
                        .add(locations[locationIndex])
                        .add(markerPosition)
                        .color(Color.DKGRAY)
                        .alpha(SPIDERFY_CONNECTOR_ALPHA)
                        .width(SPIDERFY_CONNECTOR_WIDTH_PX),
                )
                markerPositions[locationIndex] = markerPosition
            }
        }
    }
    return markerPositions
}

private fun addRequestMarkers(
    map: MapLibreMap,
    pins: List<DonorRequestMapPin>,
    markerRequests: MutableMap<Long, DonorRequestMapPin>,
) {
    map.clear()
    markerRequests.clear()
    val validPins = pins.filter {
        it.latitude.isFinite() && it.longitude.isFinite() &&
            it.latitude in MIN_MAP_LATITUDE..MAX_MAP_LATITUDE &&
            it.longitude in MIN_MAP_LONGITUDE..MAX_MAP_LONGITUDE
    }
    val markerPositions = spreadOverlappingMarkerPositions(
        map,
        validPins.map { LatLng(it.latitude, it.longitude) },
    )
    validPins.forEachIndexed { index, pin ->
        val marker = map.addMarker(
            MarkerOptions()
                .position(markerPositions[index])
                .title("${pin.bloodType} · ${pin.units} unit(s)")
                .snippet("${pin.facilityName} · ${pin.area}"),
        )
        markerRequests[marker.id] = pin
    }
}

private fun addMatchedDonorMarkers(
    map: MapLibreMap,
    pins: List<MatchedDonorMapPin>,
    markerMatchedDonors: MutableMap<Long, MatchedDonorMapPin>,
) {
    map.clear()
    markerMatchedDonors.clear()
    val validPins = pins.filter {
        it.latitude.isFinite() && it.longitude.isFinite() &&
            it.latitude in MIN_MAP_LATITUDE..MAX_MAP_LATITUDE &&
            it.longitude in MIN_MAP_LONGITUDE..MAX_MAP_LONGITUDE
    }
    val markerPositions = spreadOverlappingMarkerPositions(
        map,
        validPins.map { LatLng(it.latitude, it.longitude) },
    )
    validPins.forEachIndexed { index, pin ->
        val marker = map.addMarker(
            MarkerOptions()
                .position(markerPositions[index])
                .title("${pin.bloodType} donor")
                .snippet("${pin.displayName} · ${"%.1f".format(pin.distanceKm)} km"),
        )
        markerMatchedDonors[marker.id] = pin
    }
}

@Suppress("LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@Composable
fun MapLibrePrivacySafeDonorMap(
    latitude: Double,
    longitude: Double,
    areas: List<DonorMapArea> = emptyList(),
    requestPins: List<DonorRequestMapPin> = emptyList(),
    matchedDonorPins: List<MatchedDonorMapPin> = emptyList(),
    modifier: Modifier = Modifier,
    fullScreen: Boolean = false,
    callbacks: MapLibreMapCallbacks = MapLibreMapCallbacks(),
    styleJson: String? = null,
) {
    val context = LocalContext.current
    val latestOnAreaSelected by rememberUpdatedState(callbacks.onAreaSelected)
    val latestOnRequestSelected by rememberUpdatedState(callbacks.onRequestSelected)
    val latestOnMatchedDonorSelected by rememberUpdatedState(callbacks.onMatchedDonorSelected)
    val latestOnTileAction = rememberUpdatedState(callbacks.onTileAction)
    val markerAreas = remember { mutableMapOf<Long, DonorMapArea>() }
    val markerRequests = remember { mutableMapOf<Long, DonorRequestMapPin>() }
    val markerMatchedDonors = remember { mutableMapOf<Long, MatchedDonorMapPin>() }
    val onMarkerClick: (Marker) -> Boolean = { marker ->
        markerAreas[marker.id]?.let(latestOnAreaSelected)
        markerRequests[marker.id]?.let(latestOnRequestSelected)
        markerMatchedDonors[marker.id]?.let(latestOnMatchedDonorSelected)
        true
    }
    val center = remember(latitude, longitude) { LatLng(latitude, longitude) }
    var mapLoading by remember { mutableStateOf(true) }
    var mapError by remember { mutableStateOf(false) }
    var mapRendered by remember { mutableStateOf(false) }
    var styleReady by remember { mutableStateOf(false) }
    var retryRequest by remember { mutableStateOf(0) }
    var recenterRequest by remember { mutableStateOf(0) }
    var appliedRecenterRequest by remember { mutableStateOf(-1) }
    var appliedCenter by remember { mutableStateOf<LatLng?>(null) }
    var appliedAreas by remember { mutableStateOf<List<DonorMapArea>?>(null) }
    var appliedRequestPins by remember { mutableStateOf<List<DonorRequestMapPin>?>(null) }
    var appliedMatchedDonorPins by remember { mutableStateOf<List<MatchedDonorMapPin>?>(null) }
    val mapView = remember {
        MapLibre.getInstance(context.applicationContext)
        MapView(context).also { it.onCreate(null) }
    }
    val tileActionListener = remember(mapView) {
        MapView.OnTileActionListener { operation, _, _, _, _, _, _ ->
            // Do not expose tile coordinates or source metadata: these can reveal
            // the viewed area. Consumers receive only the operation category.
            latestOnTileAction.value(operation)
        }
    }
    DisposableEffect(mapView, tileActionListener) {
        mapView.addOnTileActionListener(tileActionListener)
        mapView.onStart()
        mapView.onResume()
        onDispose {
            mapView.removeOnTileActionListener(tileActionListener)
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }
    // Mirror the picker's guard: a stalled style load must not spin forever.
    LaunchedEffect(mapLoading) {
        if (!mapLoading) return@LaunchedEffect
        delay(MAP_LOAD_TIMEOUT_MS)
        if (mapLoading) {
            mapLoading = false
            mapError = true
        }
    }
    // Style completion is not the same as visible tile rendering. Track MapLibre's
    // fully-rendered callback so CI can detect a blank native map instead of passing
    // after the style JSON alone has loaded.
    LaunchedEffect(mapLoading, mapRendered, mapError, retryRequest) {
        if (mapLoading || mapRendered || mapError) return@LaunchedEffect
        delay(MAP_RENDER_TIMEOUT_MS)
        if (!mapLoading && !mapRendered && !mapError) mapError = true
    }
    val mapRenderStatus = when {
        mapError -> "Donor map unavailable"
        mapLoading -> "Donor map loading"
        mapRendered -> "Donor map rendered"
        else -> "Donor map waiting for tiles"
    }
    val renderStateTag = when {
        mapError -> "maplibre-map-error"
        mapLoading -> "maplibre-map-loading"
        mapRendered -> "maplibre-map-rendered"
        else -> "maplibre-map-not-rendered"
    }
    val mapModifier = if (fullScreen) modifier.fillMaxSize() else modifier.fillMaxWidth().height(280.dp)
    Box(mapModifier.testTag(renderStateTag)) {
        AndroidView(
            modifier = Modifier.fillMaxSize().testTag("donor-map-native-view").semantics {
                contentDescription = mapRenderStatus
            },
            factory = {
                mapView.apply {
                    tag = MAPLIBRE_DONOR_MAP_VIEW_TAG
                    addOnDidFailLoadingMapListener {
                        styleReady = false
                        mapLoading = false
                        mapError = true
                        mapRendered = false
                    }
                    addOnDidFinishRenderingMapListener { fully ->
                        if (fully && styleReady) {
                            mapRendered = true
                            mapLoading = false
                            mapError = false
                        }
                    }
                    getMapAsync { map ->
                        styleReady = false
                        mapLoading = true
                        mapError = false
                        mapRendered = false
                        map.setStyle(donorMapStyle(styleJson)) {
                            styleReady = true
                            mapLoading = false
                            mapError = false
                            map.cameraPosition = CameraPosition.Builder().target(center).zoom(12.0).build()
                            appliedCenter = center
                            appliedRecenterRequest = recenterRequest
                            if (matchedDonorPins.isNotEmpty()) {
                                addMatchedDonorMarkers(map, matchedDonorPins, markerMatchedDonors)
                                appliedMatchedDonorPins = matchedDonorPins.toList()
                            } else if (requestPins.isNotEmpty()) {
                                addRequestMarkers(map, requestPins, markerRequests)
                                appliedRequestPins = requestPins.toList()
                            } else {
                                addAreaMarkers(map, areas, markerAreas)
                                appliedAreas = areas.toList()
                            }
                            map.setOnMarkerClickListener { marker -> onMarkerClick(marker) }
                        }
                    }
                }
            },
            update = { view ->
                view.getMapAsync { map ->
                    if (retryRequest > 0) {
                        styleReady = false
                        mapLoading = true
                        mapError = false
                        mapRendered = false
                        map.setStyle(donorMapStyle(styleJson)) {
                            styleReady = true
                            mapLoading = false
                            mapError = false
                            if (matchedDonorPins.isNotEmpty()) {
                                addMatchedDonorMarkers(map, matchedDonorPins, markerMatchedDonors)
                                appliedMatchedDonorPins = matchedDonorPins.toList()
                            } else if (requestPins.isNotEmpty()) {
                                addRequestMarkers(map, requestPins, markerRequests)
                                appliedRequestPins = requestPins.toList()
                            } else {
                                addAreaMarkers(map, areas, markerAreas)
                                appliedAreas = areas.toList()
                            }
                            map.cameraPosition = CameraPosition.Builder()
                                .target(center)
                                .zoom(12.0)
                                .build()
                            appliedCenter = center
                            appliedRecenterRequest = recenterRequest
                            map.setOnMarkerClickListener { marker -> onMarkerClick(marker) }
                        }
                        retryRequest = 0
                    }
                    if (!styleReady) return@getMapAsync
                    if (matchedDonorPins.isNotEmpty() || appliedMatchedDonorPins != null) {
                        if (appliedMatchedDonorPins != matchedDonorPins) {
                            addMatchedDonorMarkers(map, matchedDonorPins, markerMatchedDonors)
                            appliedMatchedDonorPins = matchedDonorPins.toList()
                            map.setOnMarkerClickListener { marker -> onMarkerClick(marker) }
                        }
                    } else if (requestPins.isNotEmpty() || appliedRequestPins != null) {
                        if (appliedRequestPins != requestPins) {
                            addRequestMarkers(map, requestPins, markerRequests)
                            appliedRequestPins = requestPins.toList()
                            map.setOnMarkerClickListener { marker -> onMarkerClick(marker) }
                        }
                    } else if (appliedAreas != areas) {
                        addAreaMarkers(map, areas, markerAreas)
                        appliedAreas = areas.toList()
                        map.setOnMarkerClickListener { marker -> onMarkerClick(marker) }
                    }
                    // Repeated Compose updates must not keep resetting the camera.
                    // Unnecessary camera moves cancel vector-tile requests and make the map
                    // feel broken while filters, loading state, or visibility controls change.
                    if (appliedCenter != center) {
                        mapError = false
                        map.cameraPosition = CameraPosition.Builder()
                            .target(center)
                            .zoom(map.cameraPosition.zoom.coerceAtLeast(10.0))
                            .build()
                        appliedCenter = center
                    }
                    if (appliedRecenterRequest != recenterRequest) {
                        mapError = false
                        map.cameraPosition = CameraPosition.Builder()
                            .target(center)
                            .zoom(map.cameraPosition.zoom.coerceAtLeast(10.0))
                            .build()
                        appliedRecenterRequest = recenterRequest
                    }
                }
            },
        )
        when {
            mapLoading -> Card(
                Modifier.align(androidx.compose.ui.Alignment.Center).padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
            ) { RowLoading() }
            !mapRendered && !mapError -> Card(
                Modifier.align(androidx.compose.ui.Alignment.Center).padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
            ) {
                RowLoading()
            }
            mapError -> Card(
                Modifier.align(androidx.compose.ui.Alignment.Center).padding(16.dp).semantics { liveRegion = LiveRegionMode.Assertive },
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Map preview unavailable",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        "The map is temporarily unavailable. Your available requests and messages remain accessible.",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    FilledTonalButton(onClick = { retryRequest++ }) {
                        Text("Retry map")
                    }
                }
            }
        }
        if (!mapLoading && !mapError) {
            IconButton(
                onClick = { recenterRequest++ },
                modifier = Modifier.align(androidx.compose.ui.Alignment.BottomEnd).padding(12.dp),
            ) {
                Icon(Icons.Default.MyLocation, contentDescription = "Recenter map on request location")
            }
        }
    }
}
