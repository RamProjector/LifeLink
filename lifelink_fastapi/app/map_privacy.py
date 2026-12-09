"""Shared coordinate validation and coarsening for both LifeLink API backends.

The public donor map uses a fixed 0.01-degree coordinate lattice. This is a
coarse coordinate transform, not a metric grid: longitude cell width varies
with latitude, and entries are still per-donor rather than aggregated.
"""
from __future__ import annotations

import math
from datetime import datetime, timezone

MAP_COORDINATE_GRID_DEGREES = 0.01
_MAP_COORDINATE_SCALE = 1 / MAP_COORDINATE_GRID_DEGREES
MIN_LATITUDE = -90.0
MAX_LATITUDE = 90.0
MIN_LONGITUDE = -180.0
MAX_LONGITUDE = 180.0


def has_valid_coordinate_pair(latitude: float | None, longitude: float | None) -> bool:
    """Return whether a coordinate pair is finite and within geographic bounds."""
    try:
        latitude_value = float(latitude)
        longitude_value = float(longitude)
    except (TypeError, ValueError, OverflowError):
        return False
    return (
        math.isfinite(latitude_value)
        and math.isfinite(longitude_value)
        and MIN_LATITUDE <= latitude_value <= MAX_LATITUDE
        and MIN_LONGITUDE <= longitude_value <= MAX_LONGITUDE
    )


def coarsen_map_coordinate(value: float) -> float:
    """Snap one validated latitude/longitude value to the lower grid boundary."""
    if not math.isfinite(value):
        raise ValueError("map coordinates must be finite")
    return math.floor(value * _MAP_COORDINATE_SCALE) / _MAP_COORDINATE_SCALE


def coarsened_location_uncertainty_radius_meters(
    latitude: float,
    location_precision_meters: int,
) -> int:
    """Bound the map-pin displacement plus the source GPS uncertainty.

    Coordinates are snapped to the southwest corner of a 0.01-degree cell.
    The maximum in-cell displacement is the cell diagonal, whose longitude
    component varies with latitude. Add the source's reported GPS uncertainty
    so the public radius does not understate the possible donor location.
    """
    if not math.isfinite(latitude) or not MIN_LATITUDE <= latitude <= MAX_LATITUDE:
        raise ValueError("latitude must be finite and within geographic bounds")
    precision = max(0, int(location_precision_meters))
    latitude_span = 6_371_008.8 * math.radians(MAP_COORDINATE_GRID_DEGREES)
    longitude_span = (
        latitude_span * abs(math.cos(math.radians(latitude)))
    )
    cell_diagonal = math.hypot(latitude_span, longitude_span)
    return math.ceil(cell_diagonal) + precision


MAP_FRESHNESS_BUCKET_MINUTES = 15


def coarsen_freshness_timestamp(value: datetime) -> datetime:
    """Round public map freshness down to a 15-minute UTC bucket.

    Exact presence timestamps are operational metadata and should not be
    exposed to map viewers. Keep the original timestamp server-side for
    freshness eligibility checks; only coarsen the response value.
    """
    normalized = value if value.tzinfo else value.replace(tzinfo=timezone.utc)
    normalized = normalized.astimezone(timezone.utc)
    bucket_minute = (normalized.minute // MAP_FRESHNESS_BUCKET_MINUTES) * MAP_FRESHNESS_BUCKET_MINUTES
    return normalized.replace(minute=bucket_minute, second=0, microsecond=0)


def coarsen_freshness_age_minutes(age_minutes: int) -> int:
    """Return public freshness age in 15-minute buckets, never below zero."""
    return max(0, int(age_minutes) // MAP_FRESHNESS_BUCKET_MINUTES * MAP_FRESHNESS_BUCKET_MINUTES)
