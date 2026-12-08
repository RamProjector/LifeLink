"""Tests for the shared donor-map coordinate coarsening policy."""
from __future__ import annotations

import math

import pytest

from app.map_privacy import MAP_COORDINATE_GRID_DEGREES, coarsen_map_coordinate


@pytest.mark.parametrize(
    ("value", "expected"),
    [
        (11.244, 11.24),
        (125.001, 125.0),
        (-0.001, -0.01),
        (-11.244, -11.25),
        (0.01, 0.01),
        (0.0, 0.0),
    ],
)
def test_coarsen_map_coordinate_uses_lower_fixed_grid_boundary(value: float, expected: float) -> None:
    assert coarsen_map_coordinate(value) == pytest.approx(expected)


@pytest.mark.parametrize("value", [math.nan, math.inf, -math.inf])
def test_coarsen_map_coordinate_rejects_non_finite_values(value: float) -> None:
    with pytest.raises(ValueError, match="finite"):
        coarsen_map_coordinate(value)


def test_map_grid_is_explicitly_degree_based_not_a_metric_distance() -> None:
    assert MAP_COORDINATE_GRID_DEGREES == 0.01
