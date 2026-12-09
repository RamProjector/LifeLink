"""Tests for the shared donor-map coordinate coarsening policy."""
from __future__ import annotations

import math
from datetime import datetime, timezone
from types import SimpleNamespace

import pytest
from fastapi.testclient import TestClient

from app import main as memory_main
from app.main import BloodType, Donor
from app.main import app as memory_app
from app.map_privacy import (
    MAP_COORDINATE_GRID_DEGREES,
    coarsen_freshness_age_minutes,
    coarsen_freshness_timestamp,
    coarsen_map_coordinate,
    coarsened_location_uncertainty_radius_meters,
    has_valid_coordinate_pair,
)
from app.security import Principal, get_principal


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


@pytest.mark.parametrize(
    ("latitude", "longitude", "expected"),
    [
        (10.3, 123.9, True),
        (-90.0, -180.0, True),
        (90.0, 180.0, True),
        (90.01, 0.0, False),
        (0.0, -180.01, False),
        (math.nan, 123.9, False),
        (10.3, math.inf, False),
        (None, 123.9, False),
        (10.3, None, False),
    ],
)
def test_coordinate_pair_validation(latitude, longitude, expected: bool) -> None:
    assert has_valid_coordinate_pair(latitude, longitude) is expected


def test_map_grid_is_explicitly_degree_based_not_a_metric_distance() -> None:
    assert MAP_COORDINATE_GRID_DEGREES == 0.01


def test_in_memory_map_radius_includes_grid_displacement_and_gps_precision(monkeypatch: pytest.MonkeyPatch) -> None:
    now = datetime.now(timezone.utc)
    donors = [
        Donor(
            donor_id="wide-service-radius",
            display_name="Donor One",
            blood_type=BloodType.O_POS,
            latitude=10.3,
            longitude=123.9,
            available=True,
            availability_updated_at=now,
            verified=True,
            service_radius_km=50,
            last_location_precision_meters=2500,
            estimated_response_probability=0.5,
        ),
        Donor(
            donor_id="small-location-precision",
            display_name="Donor Two",
            blood_type=BloodType.A_POS,
            latitude=10.4,
            longitude=124.0,
            available=True,
            availability_updated_at=now,
            verified=True,
            service_radius_km=25,
            last_location_precision_meters=250,
            estimated_response_probability=0.5,
        ),
        Donor.model_construct(
            donor_id="invalid-coordinate",
            display_name="Invalid Coordinate",
            blood_type=BloodType.B_POS,
            latitude=math.nan,
            longitude=124.0,
            available=True,
            availability_updated_at=now,
            verified=True,
            service_radius_km=25,
            last_location_precision_meters=250,
            estimated_response_probability=0.5,
        ),
    ]
    monkeypatch.setattr(memory_main, "donor_repository", SimpleNamespace(donors=donors))

    entries = memory_main._approximate_map_entries(max_age_minutes=15)

    assert [entry.radius_meters for entry in entries] == [4060, 1810]


def test_in_memory_donor_map_requires_a_real_authenticated_principal(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("LIFELINK_AUTH_REQUIRED", "true")
    client = TestClient(memory_app)
    assert client.get("/v1/donor-map").status_code == 401

    memory_app.dependency_overrides[get_principal] = lambda: Principal(subject="development-user")
    try:
        assert client.get("/v1/donor-map").status_code == 401
        memory_app.dependency_overrides[get_principal] = lambda: Principal(subject="signed-in-viewer")
        response = client.get("/v1/donor-map")
        assert response.status_code == 200, response.text
        assert response.json()["approximate_only"] is True
    finally:
        memory_app.dependency_overrides.pop(get_principal, None)


@pytest.mark.parametrize(
    ("age_minutes", "expected"),
    [(0, 0), (14, 0), (15, 15), (29, 15), (30, 30), (46, 45), (-1, 0)],
)
def test_public_map_freshness_age_is_bucketed(age_minutes: int, expected: int) -> None:
    assert coarsen_freshness_age_minutes(age_minutes) == expected


def test_public_map_freshness_timestamp_is_rounded_down_to_utc_bucket() -> None:
    timestamp = datetime(2026, 12, 9, 10, 29, 47, 123456, tzinfo=timezone.utc)
    assert coarsen_freshness_timestamp(timestamp) == datetime(2026, 12, 9, 10, 15, tzinfo=timezone.utc)


def test_public_map_freshness_timestamp_treats_naive_storage_value_as_utc() -> None:
    timestamp = datetime(2026, 12, 9, 10, 44, 30)
    assert coarsen_freshness_timestamp(timestamp) == datetime(2026, 12, 9, 10, 30, tzinfo=timezone.utc)


@pytest.mark.parametrize(
    ("latitude", "precision_meters", "expected"),
    [(0.0, 0, 1573), (10.3, 0, 1560), (90.0, 250, 1362)],
)
def test_map_uncertainty_radius_covers_the_whole_coarsening_cell(
    latitude: float,
    precision_meters: int,
    expected: int,
) -> None:
    assert coarsened_location_uncertainty_radius_meters(latitude, precision_meters) == expected


def test_map_uncertainty_radius_rejects_invalid_latitude() -> None:
    with pytest.raises(ValueError, match="latitude"):
        coarsened_location_uncertainty_radius_meters(math.inf, 100)
