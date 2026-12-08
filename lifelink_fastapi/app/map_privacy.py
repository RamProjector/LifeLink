"""Shared coordinate coarsening for both LifeLink API backends.

The public donor map uses a fixed 0.01-degree coordinate lattice. This is a
coarse coordinate transform, not a metric grid: longitude cell width varies
with latitude, and entries are still per-donor rather than aggregated.
"""
from __future__ import annotations

import math

MAP_COORDINATE_GRID_DEGREES = 0.01
_MAP_COORDINATE_SCALE = 1 / MAP_COORDINATE_GRID_DEGREES


def coarsen_map_coordinate(value: float) -> float:
    """Snap one validated latitude/longitude value to the lower grid boundary."""
    if not math.isfinite(value):
        raise ValueError("map coordinates must be finite")
    return math.floor(value * _MAP_COORDINATE_SCALE) / _MAP_COORDINATE_SCALE
