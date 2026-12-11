"""Request/response models for the confirmed LifeLink privacy behavior.

These models are the API contract for:

* the donor map (approximate area + bucketed freshness only, never exact pins),
* donor-controlled map visibility and exact-location sharing,
* matched-requester-only exact location with expiry and revocation,
* in-app conversations scoped to the requester and donor of one request,
* explicit, audited phone/email sharing.

The FastAPI service remains the policy boundary. Nothing here returns exact
donor coordinates unless an active, unexpired location share exists.
"""
from __future__ import annotations

from datetime import datetime

from pydantic import BaseModel, Field

from .main import BloodType


class DonorMapEntry(BaseModel):
    """One approximate donor area on the map.

    Deliberately excludes donor identity and exact coordinates. Coordinates
    are snapped to a fixed 0.01-degree latitude/longitude grid. Its physical
    dimensions vary with latitude, and the response is still one entry per
    eligible donor rather than an aggregate or a minimum-size cohort.
    """

    area_label: str
    latitude: float
    longitude: float
    radius_meters: int
    blood_type: BloodType
    availability: str
    # Public map values are rounded down to 15-minute buckets; exact presence
    # timestamps remain server-side for eligibility and stale-location checks.
    freshness_at: datetime
    freshness_age_minutes: int
    is_stale: bool


class DonorMapOut(BaseModel):
    generated_at: datetime
    approximate_only: bool = True
    entries: list[DonorMapEntry] = Field(default_factory=list)


class DonorMapVisibilityIn(BaseModel):
    map_visible: bool
    exact_location_sharing_enabled: bool = False


class DonorMapVisibilityOut(BaseModel):
    donor_id: str
    map_visible: bool
    exact_location_sharing_enabled: bool
    map_visibility_updated_at: datetime | None = None
    freshness_at: datetime | None = None


class LocationShareOut(BaseModel):
    request_id: str
    donor_id: str
    status: str
    shared_at: datetime | None = None
    expires_at: datetime | None = None
    revoked_at: datetime | None = None


class ExactLocationOut(BaseModel):
    """Exact donor location, returned only to the matched requester.

    When ``shared`` is false the coordinate fields are always null, so a client
    can never render a pin it was not authorized to see.
    """

    request_id: str
    donor_id: str
    shared: bool
    can_request: bool = False
    latitude: float | None = None
    longitude: float | None = None
    precision_meters: int | None = None
    freshness_at: datetime | None = None
    expires_at: datetime | None = None
    reason: str | None = None


class ConversationOut(BaseModel):
    conversation_id: str
    request_id: str
    donor_id: str
    requester_id: str
    participant_name: str = "LifeLink participant"
    last_message_at: datetime | None = None
    created_at: datetime
    last_message_preview: str | None = None
    unread_count: int = 0


class AttachmentIn(BaseModel):
    attachment_id: str = Field(pattern="^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
    storage_path: str = Field(min_length=1, max_length=512)
    file_name: str = Field(min_length=1, max_length=160)
    mime_type: str = Field(pattern="^(image/jpeg|image/png|image/webp)$")
    size_bytes: int = Field(gt=0, le=10 * 1024 * 1024)
    sha256: str = Field(pattern="^[0-9a-f]{64}$")


class AttachmentOut(BaseModel):
    attachment_id: str
    conversation_id: str
    uploader_id: str
    storage_path: str
    file_name: str
    mime_type: str
    size_bytes: int
    sha256: str
    created_at: datetime


class MessageIn(BaseModel):
    body: str = Field(min_length=1, max_length=2000)
    idempotency_key: str | None = Field(default=None, pattern="^[0-9a-f]{32}$")
    attachment_id: str | None = Field(default=None, pattern="^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")


class MessageOut(BaseModel):
    message_id: str
    conversation_id: str
    sender_id: str
    body: str
    created_at: datetime
    saved_by_me: bool = False
    read_by_recipient: bool = False
    attachment: AttachmentOut | None = None


class ConversationReadIn(BaseModel):
    through_message_id: str = Field(min_length=1, max_length=128)


class ConversationReadOut(BaseModel):
    conversation_id: str
    last_read_message_id: str
    last_read_at: datetime
    unread_count: int = 0


class ConversationTypingIn(BaseModel):
    is_typing: bool


class ConversationTypingOut(BaseModel):
    other_typing: bool


class SavedMessageOut(BaseModel):
    message_id: str
    conversation_id: str
    sender_id: str
    body: str
    created_at: datetime
    saved_at: datetime
    attachment: AttachmentOut | None = None


class ContactShareIn(BaseModel):
    field: str = Field(pattern="^(phone|email)$")
    value: str = Field(min_length=3, max_length=320)


class ContactShareOut(BaseModel):
    share_id: str
    conversation_id: str
    shared_by: str
    field: str
    value: str
    created_at: datetime


class ConversationModerationIn(BaseModel):
    reason: str = Field(default="", max_length=500)


class ConversationModerationOut(BaseModel):
    """Result of a conversation-scoped report or block.

    Either participant of a conversation may report or block the other, so this
    is not tied to the requester-only contact endpoints.
    """

    conversation_id: str
    action: str
    accepted: bool = True
