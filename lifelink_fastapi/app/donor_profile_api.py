"""Request/response models for the separate donor-profile flow.

A user creates a normal account first and then opts in to donating through
these models. The account identity always comes from the authenticated
principal, never from the request body, so a caller can only ever read or
write their own donor profile.
"""

from __future__ import annotations

from datetime import date, datetime
from typing import Literal

from pydantic import BaseModel, Field

from .donor_api import DonorAvailability
from .main import BloodType


class DonorProfileUpsertIn(BaseModel):
    """Opt-in / update payload for the current user's donor profile."""

    blood_type: BloodType
    latitude: float = Field(ge=-90, le=90)
    longitude: float = Field(ge=-180, le=180)
    location_source: Literal["device", "manual_pin", "unknown"] = "unknown"
    area: str = Field(default="", max_length=120)
    service_radius_km: float = Field(default=15, gt=0, le=500)
    availability_status: DonorAvailability = DonorAvailability.OFFLINE
    last_donation_date: date | None = None
    notifications_enabled: bool = True
    display_name: str | None = Field(default=None, max_length=160)
    donor_note: str = Field(default="", max_length=500)
    preferred_contact_method: str = Field(default="in_app", pattern="^(in_app|phone)$")
    profile_visible: bool = True


class DonorAvailabilityToggleIn(BaseModel):
    availability_status: DonorAvailability


class DonorPresenceIn(BaseModel):
    """Fresh GPS observation sent while a donor is actively using the app."""

    latitude: float = Field(ge=-90, le=90)
    longitude: float = Field(ge=-180, le=180)
    precision_meters: int = Field(ge=1, le=10000)
    # Client-reported Android location provider. This is diagnostic metadata,
    # not proof of the physical sensor or accuracy of a location fix.
    provider: Literal["fused", "gps", "network", "passive", "unknown"] | None = None


class DonorProfileMeOut(BaseModel):
    """The current user's own donor profile, including server-controlled fields."""

    user_id: str
    donor_id: str
    blood_type: BloodType
    latitude: float
    longitude: float
    location_source: Literal["device", "manual_pin", "unknown"] = "unknown"
    area: str
    service_radius_km: float
    availability_status: DonorAvailability
    last_donation_date: date | None = None
    verified: bool
    notifications_enabled: bool
    display_name: str
    donor_note: str
    preferred_contact_method: str
    profile_visible: bool
    created_at: datetime | None = None
    updated_at: datetime | None = None
