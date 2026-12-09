"""Shared coordinate validation and coarsening for both LifeLink API backends.

The public donor map uses a fixed 0.01-degree coordinate lattice. This is a
coarse coordinate transform, not a metric grid: longitude cell width varies
with latitude, and entries are still per-donor rather than aggregated.
"""
from __future__ import annotations

import math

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
