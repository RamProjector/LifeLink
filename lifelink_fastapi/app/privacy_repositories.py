"""Persistence and policy for the confirmed LifeLink privacy behavior.

The store is the single place that decides whether exact donor coordinates may
be disclosed. Every read path re-checks that an active, unexpired location
share exists for the exact (request, donor) pair, so a stale client cannot keep
showing a pin after the donor revokes it or the request ends.
"""
from __future__ import annotations

import re
from datetime import UTC, datetime, timedelta
from uuid import uuid4

from sqlalchemy import and_, delete, exists, func, or_, select, text, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession

from .db_models import (
    AuditEvent,
    ContactShare,
    Conversation,
    ConversationAttachment,
    ConversationBlock,
    ConversationReadState,
    ConversationTypingState,
    DonorLocationShare,
    LifeLinkProfile,
    Message,
    RequestMatch,
    RequestStatusEnum,
    SavedMessage,
)
from .db_models import (
    Donor as DonorRow,
)
from .db_models import (
    EmergencyRequest as RequestRow,
)
from .expiry import ACTIVE_REQUEST_STATUSES, is_request_expired
from .main import donor_location_max_age_minutes
from .map_privacy import (
    coarsen_freshness_age_minutes,
    coarsen_freshness_timestamp,
    coarsen_map_coordinate,
    coarsened_location_uncertainty_radius_meters,
    has_valid_coordinate_pair,
)
from .privacy_api import (
    AttachmentIn,
    ContactShareIn,
    DonorMapEntry,
    DonorMapVisibilityIn,
    MessageIn,
)

# Exact location is disclosed for a bounded window even while the request is
# open, so a donor who stops refreshing is not exposed indefinitely.
DEFAULT_LOCATION_SHARE_MINUTES = 120
# Minimum uncertainty radius disclosed with a coarsened map coordinate.
# The coordinate grid is degree-based and is not a globally uniform metric grid.
class LocationShareRevokedError(Exception):
    """Raised when a request-scoped donor consent has already been revoked."""


class LocationSharingDisabledError(Exception):
    """Raised when donor-level location sharing is no longer enabled."""


class LocationRequestInactiveError(Exception):
    """Raised when the request ends before exact-location sharing is activated."""


# Contact details are only accepted in a plausible shape, so a typo cannot be
# broadcast to the other participant as a "shared" phone/email.
_EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")
_PHONE_RE = re.compile(r"^\+?[0-9][0-9\s().-]{5,}$")


def _enum_value(value):
    """Return the raw value of an enum member, or the value itself if not an enum."""
    return getattr(value, "value", value)


def _as_utc(value: datetime) -> datetime:
    """Return ``value`` as a timezone-aware UTC datetime, assuming UTC if naive."""
    return value if value.tzinfo else value.replace(tzinfo=UTC)


class SqlAlchemyPrivacyStore:
    def __init__(self, session: AsyncSession) -> None:
        """Bind the store to an open async SQLAlchemy session."""
        self.session = session

    # ------------------------------------------------------------------ map
    async def donor_map_entries(self) -> list[DonorMapEntry]:
        """Return approximate areas for all available, profile-visible donors.

        The legacy map-visible flag and GPS freshness do not gate donor
        discovery. A stale coordinate is labelled stale; absent or invalid
        coordinates produce no pin. Coordinates use the shared fixed
        0.01-degree lower-bound grid and are not metric-uniform coarsening.
        """
        now = datetime.now(UTC)
        max_age = donor_location_max_age_minutes()
        rows = await self.session.scalars(
            select(DonorRow)
            .outerjoin(LifeLinkProfile, LifeLinkProfile.user_id == func.coalesce(DonorRow.user_id, DonorRow.id))
            .where(
                DonorRow.available.is_(True),
                DonorRow.profile_visible.is_(True),
                # A persisted donor opt-out also removes the public approximate pin.
                or_(
                    LifeLinkProfile.user_id.is_(None),
                    and_(
                        LifeLinkProfile.can_donate.is_(True),
                        LifeLinkProfile.donor_access_restricted.is_(False),
                    ),
                ),
            )
        )
        entries: list[DonorMapEntry] = []
        for row in rows.all():
            # A saved coordinate may still be useful for approximate discovery,
            # but its age must be visible. Never present stale GPS as live.
            if not has_valid_coordinate_pair(row.latitude, row.longitude):
                continue
            freshness_at = _as_utc(row.last_presence_at) if row.last_presence_at else datetime.min.replace(tzinfo=UTC)
            age_minutes = max(0, int((now - freshness_at).total_seconds() // 60))
            is_stale = age_minutes > max_age
            entries.append(
                DonorMapEntry(
                    area_label="Approximate donor area",
                    latitude=coarsen_map_coordinate(float(row.latitude)),
                    longitude=coarsen_map_coordinate(float(row.longitude)),
                    radius_meters=coarsened_location_uncertainty_radius_meters(
                        float(row.latitude),
                        int(row.last_location_precision_meters or 0),
                    ),
                    blood_type=_enum_value(row.blood_type),
                    availability="available",
                    freshness_at=coarsen_freshness_timestamp(freshness_at),
                    freshness_age_minutes=coarsen_freshness_age_minutes(age_minutes),
                    is_stale=is_stale,
                )
            )
        return entries

    async def set_map_visibility(self, donor_id: str, payload: DonorMapVisibilityIn) -> DonorRow:
        """Persist a donor's map opt-in and revoke live shares when hiding.

        Turning the map off (or disabling exact-location sharing) immediately
        revokes every active location share for the donor, so hiding is real
        rather than cosmetic.
        """
        row = await self.session.scalar(
            select(DonorRow)
            .where(DonorRow.id == donor_id)
            .with_for_update()
            .execution_options(populate_existing=True)
        )
        if row is None:
            raise KeyError(donor_id)
        now = datetime.now(UTC)
        # Exact-location sharing is a stricter capability layered on top of
        # donor-map consent. Keep the persisted state internally consistent:
        # hiding the approximate map pin also disables exact-location sharing.
        exact_sharing_enabled = payload.map_visible and payload.exact_location_sharing_enabled
        row.map_visible = payload.map_visible
        row.exact_location_sharing_enabled = exact_sharing_enabled
        row.map_visibility_updated_at = now
        if not payload.map_visible or not exact_sharing_enabled:
            # Hiding from the map, or turning off exact-location sharing, must
            # withdraw any live exact-location share immediately.
            await self._revoke_all_shares_for_donor(row.id, now)
        # Commit the privacy change, any share revocations, and its audit
        # event together. A failed audit insert must roll back the opt-out too.
        self.session.add(AuditEvent(
            id=f"audit_{uuid4().hex}",
            actor_id=row.user_id or row.id,
            action="donor_map_visibility_updated",
            donor_id=row.id,
            event_metadata={
                "map_visible": payload.map_visible,
                "exact_location_sharing_enabled": exact_sharing_enabled,
            },
        ))
        await self.session.commit()
        return row

    # -------------------------------------------------------- location share
    async def location_share_for_pair(
        self, request_id: str, donor_id: str
    ) -> DonorLocationShare | None:
        """Return the existing request-scoped share, if one exists."""
        return await self.session.scalar(
            select(DonorLocationShare).where(
                DonorLocationShare.request_id == request_id,
                DonorLocationShare.donor_id == donor_id,
            )
        )

    async def ensure_location_share(
        self,
        request_id: str,
        donor_id: str,
        requester_id: str,
        expires_at: datetime,
        actor_id: str | None = None,
    ) -> DonorLocationShare:
        """Create or refresh the matched-requester-only exact location share.

        Called only after the request has matched the donor. The share expires
        with the request deadline, or sooner if the donor disabled sharing.
        """
        # Lock the request first, matching the global request -> donor -> share
        # ordering used by other request-scoped mutations. The API pre-check is
        # not enough: cancellation may commit while this write is waiting.
        request = await self.session.scalar(
            select(RequestRow)
            .where(RequestRow.id == request_id)
            .with_for_update()
            .execution_options(populate_existing=True)
        )
        if request is None:
            raise KeyError(request_id)
        if request.requester_id != requester_id:
            raise PermissionError("Not the requester for this request")
        if (
            _enum_value(request.status) not in ACTIVE_REQUEST_STATUSES
            or is_request_expired(_enum_value(request.status), request.response_deadline)
        ):
            raise LocationRequestInactiveError(request_id)
        # Serialize activation and donor opt-out. Locking the donor row also
        # covers the first-share case, where no share row exists yet.
        donor = await self.session.scalar(
            select(DonorRow)
            .where(DonorRow.id == donor_id)
            .with_for_update()
            .execution_options(populate_existing=True)
        )
        if donor is None:
            raise KeyError(donor_id)
        if not donor.map_visible or not donor.exact_location_sharing_enabled:
            raise LocationSharingDisabledError(donor_id)
        if not await self.donor_matched_to_request(request_id, donor.id):
            raise PermissionError("Donor is not matched to this request")
        now = datetime.now(UTC)
        share = await self.session.scalar(
            select(DonorLocationShare).where(
                DonorLocationShare.request_id == request_id,
                DonorLocationShare.donor_id == donor_id,
            )
        )
        if share is not None and share.status == "revoked":
            raise LocationShareRevokedError(request_id)
        window_end = min(_as_utc(expires_at), now + timedelta(minutes=DEFAULT_LOCATION_SHARE_MINUTES))
        if share is None:
            share = DonorLocationShare(
                id=f"locshare_{uuid4().hex}",
                request_id=request_id,
                donor_id=donor_id,
                requester_id=requester_id,
                status="active",
                shared_at=now,
                expires_at=window_end,
            )
            self.session.add(share)
        else:
            share.requester_id = requester_id
            share.status = "active"
            share.revoked_at = None
            share.shared_at = now
            share.expires_at = window_end
            share.updated_at = now
        # Persist the disclosure and its audit event atomically. A failed audit
        # insert must not leave an active exact-location share without evidence.
        self.session.add(AuditEvent(
            id=f"audit_{uuid4().hex}",
            actor_id=actor_id or requester_id,
            action="location_share_activated",
            request_id=request_id,
            donor_id=donor_id,
            event_metadata={},
        ))
        await self.session.commit()
        return share

    async def revoke_location_share(
        self, request_id: str, donor_id: str, actor_id: str | None = None
    ) -> DonorLocationShare:
        """Mark a donor's location share for a request as revoked.

        Raises ``KeyError`` when no share exists for the (request, donor) pair.
        """
        # Use the same per-donor lock as activation so overlapping requests
        # have a deterministic order and a revoke cannot be overwritten.
        donor = await self.session.scalar(
            select(DonorRow)
            .where(DonorRow.id == donor_id)
            .with_for_update()
            .execution_options(populate_existing=True)
        )
        if donor is None:
            raise KeyError(donor_id)
        share = await self.session.scalar(
            select(DonorLocationShare).where(
                DonorLocationShare.request_id == request_id,
                DonorLocationShare.donor_id == donor_id,
            )
        )
        if share is None:
            raise KeyError(request_id)
        now = datetime.now(UTC)
        share.status = "revoked"
        share.revoked_at = now
        share.updated_at = now
        # Revocation and its audit event share one transaction so a successful
        # withdrawal can never be committed without its corresponding record.
        self.session.add(AuditEvent(
            id=f"audit_{uuid4().hex}",
            actor_id=actor_id or donor_id,
            action="location_share_revoked",
            request_id=request_id,
            donor_id=donor_id,
            event_metadata={},
        ))
        await self.session.commit()
        return share

    async def exact_location_for_requester(
        self,
        request_id: str,
        donor_id: str,
        requester_id: str,
        actor_id: str | None = None,
    ) -> dict:
        """Return exact coordinates only while a live share authorizes them."""
        # Keep request, donor consent, and share state stable until the
        # response is assembled. This uses the same request -> donor -> share
        # lock order as activation and prevents a late GET from returning exact
        # coordinates after cancellation, opt-out, or revocation commits.
        request = await self.session.scalar(
            select(RequestRow)
            .where(RequestRow.id == request_id)
            .with_for_update()
            .execution_options(populate_existing=True)
        )
        if request is None:
            raise KeyError(request_id)
        if request.requester_id != requester_id:
            raise PermissionError("Not the requester for this request")
        donor = await self.session.scalar(
            select(DonorRow)
            .where(DonorRow.id == donor_id)
            .with_for_update()
            .execution_options(populate_existing=True)
        )
        if donor is None:
            donor = await self.session.scalar(
                select(DonorRow)
                .where(DonorRow.user_id == donor_id)
                .limit(1)
                .with_for_update()
                .execution_options(populate_existing=True)
            )
        if donor is None:
            raise KeyError(donor_id)
        share = await self.session.scalar(
            select(DonorLocationShare)
            .where(
                DonorLocationShare.request_id == request_id,
                DonorLocationShare.donor_id == donor.id,
            )
            .with_for_update()
            .execution_options(populate_existing=True)
        )
        now = datetime.now(UTC)
        # Profile edits and account creation are not evidence of a fresh GPS observation.
        # A missing server-recorded presence timestamp must never authorize exact coordinates.
        freshness_at = _as_utc(donor.last_presence_at) if donor.last_presence_at else None
        freshness_age_minutes = (
            float("inf")
            if freshness_at is None
            else max(0.0, (now - freshness_at).total_seconds() / 60)
        )
        request_active = (
            _enum_value(request.status) in ACTIVE_REQUEST_STATUSES
            and not is_request_expired(_enum_value(request.status), request.response_deadline, now)
        )
        donor_matched = await self.donor_matched_to_request(request_id, donor.id)
        donor_consent_enabled = donor.map_visible and donor.exact_location_sharing_enabled
        location_is_fresh = freshness_age_minutes <= donor_location_max_age_minutes()
        coordinates_are_valid = has_valid_coordinate_pair(donor.latitude, donor.longitude)
        share_can_be_reactivated = share is None or (
            share.status != "revoked"
            and (share.status == "expired" or _as_utc(share.expires_at) <= now)
        )
        can_request = (
            request_active
            and donor_matched
            and donor_consent_enabled
            and location_is_fresh
            and coordinates_are_valid
            and share_can_be_reactivated
        )
        reason = None
        live = False
        if share is None:
            reason = "No location share exists for this request and donor"
        elif share.status == "revoked":
            reason = "The donor revoked exact location sharing"
        elif share.status == "expired" or _as_utc(share.expires_at) <= now:
            reason = "Exact location sharing has expired"
        elif share.status != "active":
            reason = "Exact location sharing is unavailable"
        elif is_request_expired(_enum_value(request.status), request.response_deadline, now):
            reason = "The request has expired"
        elif _enum_value(request.status) not in ACTIVE_REQUEST_STATUSES:
            reason = "The request is no longer active"
        elif not donor_matched:
            reason = "The donor is not matched to this request"
        elif not donor.map_visible or not donor.exact_location_sharing_enabled:
            reason = "The donor disabled exact location sharing"
        elif freshness_age_minutes > donor_location_max_age_minutes():
            reason = "The donor's location is no longer fresh"
        elif not has_valid_coordinate_pair(donor.latitude, donor.longitude):
            reason = "The donor's location is invalid"
        else:
            live = True

        if not live:
            if share is not None and share.status == "active" and _as_utc(share.expires_at) <= now:
                share.status = "expired"
                share.updated_at = now
                await self.session.commit()
            return {
                "request_id": request_id,
                "donor_id": donor.id,
                "shared": False,
                "can_request": can_request,
                "reason": reason,
            }
        # Exact coordinates are a sensitive disclosure. Persist one audit event
        # for this request-scoped share before returning coordinates; repeated
        # polling does not create an unbounded stream of duplicate read events.
        audit_actor = actor_id or requester_id
        prior_disclosure = await self.session.scalar(
            select(AuditEvent.id)
            .where(
                AuditEvent.actor_id == audit_actor,
                AuditEvent.action == "exact_location_viewed",
                AuditEvent.request_id == request_id,
                AuditEvent.donor_id == donor.id,
                AuditEvent.created_at >= share.shared_at,
            )
            .limit(1)
        )
        if prior_disclosure is None:
            self.session.add(
                AuditEvent(
                    id=f"audit_{uuid4().hex}",
                    actor_id=audit_actor,
                    action="exact_location_viewed",
                    request_id=request_id,
                    donor_id=donor.id,
                    # Never persist coordinates, precision, or location payload.
                    event_metadata={},
                )
            )
        # Do not disclose coordinates unless the audit write has committed.
        await self.session.commit()
        return {
            "request_id": request_id,
            "donor_id": donor.id,
            "shared": True,
            "can_request": False,
            "latitude": float(donor.latitude),
            "longitude": float(donor.longitude),
            "precision_meters": int(donor.last_location_precision_meters or 500),
            "freshness_at": freshness_at,
            "expires_at": _as_utc(share.expires_at),
        }

    async def expire_shares_for_request(self, request_id: str, *, commit: bool = True) -> int:
        """Expire live shares and optionally leave commit control to the caller."""
        now = datetime.now(UTC)
        result = await self.session.execute(
            update(DonorLocationShare)
            .where(
                DonorLocationShare.request_id == request_id,
                DonorLocationShare.status == "active",
            )
            .values(status="expired", updated_at=now)
            .returning(DonorLocationShare.id)
        )
        expired_ids = result.scalars().all()
        if expired_ids:
            self.session.add(
                AuditEvent(
                    id=f"audit_{uuid4().hex}",
                    actor_id="system",
                    action="location_shares_expired",
                    request_id=request_id,
                    event_metadata={"expired_count": len(expired_ids)},
                )
            )
            if commit:
                await self.session.commit()
        return len(expired_ids)

    async def expire_stale_shares(self) -> int:
        """Expire stale shares in one conditional update rather than an N+1 scan.

        A share expires when its own window has elapsed or no open request with
        a future response deadline exists for it. The active-status and expiry
        predicates are re-evaluated by PostgreSQL when the row is updated, so a
        share extended by a concurrent activation is not expired from a stale
        application-side snapshot.
        """
        now = datetime.now(UTC)
        has_live_request = exists(
            select(RequestRow.id).where(
                RequestRow.id == DonorLocationShare.request_id,
                RequestRow.status.in_(
                    [RequestStatusEnum(status) for status in ACTIVE_REQUEST_STATUSES]
                ),
                RequestRow.response_deadline > now,
            )
        )
        result = await self.session.execute(
            update(DonorLocationShare)
            .where(
                DonorLocationShare.status == "active",
                or_(
                    DonorLocationShare.expires_at <= now,
                    ~has_live_request,
                ),
            )
            .values(status="expired", updated_at=now)
            .returning(DonorLocationShare.id)
        )
        expired_ids = result.scalars().all()
        if expired_ids:
            await self.session.commit()
        return len(expired_ids)

    # --------------------------------------------------------- conversations
    async def get_or_create_conversation(
        self, request_id: str, donor_id: str, requester_id: str
    ) -> Conversation:
        """Return the conversation for a matched (request, donor), creating it once.

        Raises ``KeyError`` when the donor does not exist and ``PermissionError``
        when the donor is not matched to the request.
        """
        donor = await self._donor_row(donor_id)
        if donor is None:
            raise KeyError(donor_id)
        if not await self.donor_matched_to_request(request_id, donor.id):
            raise PermissionError("Donor is not matched to this request")
        conversation = await self.session.scalar(
            select(Conversation).where(
                Conversation.request_id == request_id,
                Conversation.donor_id == donor.id,
            )
        )
        if conversation is None:
            conversation = Conversation(
                id=f"conv_{uuid4().hex}",
                request_id=request_id,
                donor_id=donor.id,
                requester_id=requester_id,
            )
            self.session.add(conversation)
            try:
                # The unique (request_id, donor_id) constraint is the
                # authority when two devices open the same chat at once.
                # Flush inside a savepoint so a losing request can recover
                # the winner without poisoning the caller's transaction.
                async with self.session.begin_nested():
                    await self.session.flush()
            except IntegrityError:
                conversation = await self.session.scalar(
                    select(Conversation).where(
                        Conversation.request_id == request_id,
                        Conversation.donor_id == donor.id,
                    )
                )
                if conversation is None:
                    raise
            else:
                await self.session.commit()
        return conversation

    async def lock_conversation(self, conversation_id: str) -> Conversation:
        """Serialize message/contact writes against participant block changes.

        Call before checking block state and keep the transaction open until the
        protected write commits. The block route takes the same row lock before
        inserting a block, so either the action commits first or the block does.
        """
        conversation = await self.session.scalar(
            select(Conversation)
            .where(Conversation.id == conversation_id)
            .with_for_update()
        )
        if conversation is None:
            raise KeyError(conversation_id)
        return conversation

    async def conversation_for_participant(self, conversation_id: str, user_id: str) -> Conversation:
        """Return the conversation if ``user_id`` is one of its two participants.

        ``conversation.donor_id`` is the donor *row* id, which may differ from the
        donor's owning user id, so the donor is accepted under either identity.
        Raises ``KeyError`` when the conversation does not exist and
        ``PermissionError`` when the caller is not a participant.
        """
        conversation = await self.session.get(Conversation, conversation_id)
        if conversation is None:
            raise KeyError(conversation_id)
        donor = await self.session.get(DonorRow, conversation.donor_id)
        donor_user_id = donor.user_id if donor and donor.user_id else conversation.donor_id
        if user_id not in {conversation.requester_id, conversation.donor_id, donor_user_id}:
            raise PermissionError("Not a participant in this conversation")
        return conversation

    async def participant_display_name(self, conversation: Conversation, viewer_id: str) -> str:
        """Return only the other participant's chosen public display name."""
        donor = await self.session.get(DonorRow, conversation.donor_id)
        donor_user_id = donor.user_id if donor and donor.user_id else conversation.donor_id
        if viewer_id in {conversation.donor_id, donor_user_id}:
            requester_profile = await self.session.get(LifeLinkProfile, conversation.requester_id)
            name = requester_profile.display_name if requester_profile else None
            return name.strip() if name and name.strip() else "Requester"
        return donor.display_name.strip() if donor and donor.display_name.strip() else "Donor"

    async def list_conversations_for_user(self, user_id: str) -> list[Conversation]:
        """List a user's conversations, newest activity first.

        ``conversation.donor_id`` is the donor *row* id, which may differ from the
        donor's owning user id. The donor is therefore resolved through
        ``_donor_row`` and matched under either identity, so this list stays
        consistent with the sibling participant checks
        (``conversation_for_participant``, ``other_participant_user_id``,
        ``is_blocked``) instead of only matching the raw donor row id.
        """
        donor = await self._donor_row(user_id)
        donor_row_id = donor.id if donor is not None else user_id
        rows = await self.session.scalars(
            select(Conversation)
            .where(
                (Conversation.requester_id == user_id)
                | (Conversation.donor_id.in_({user_id, donor_row_id}))
            )
            .order_by(Conversation.updated_at.desc())
        )
        return list(rows.all())

    async def latest_message_previews(self, conversation_ids: list[str]) -> dict[str, str]:
        """Return bounded previews for only the supplied, already-authorized conversations."""
        if not conversation_ids:
            return {}
        ranked_messages = (
            select(
                Message.conversation_id.label("conversation_id"),
                Message.body.label("body"),
                func.row_number()
                .over(
                    partition_by=Message.conversation_id,
                    order_by=(Message.created_at.desc(), Message.id.desc()),
                )
                .label("message_rank"),
            )
            .where(Message.conversation_id.in_(conversation_ids))
            .subquery()
        )
        rows = await self.session.execute(
            select(ranked_messages.c.conversation_id, ranked_messages.c.body).where(
                ranked_messages.c.message_rank == 1
            )
        )
        previews: dict[str, str] = {}
        for conversation_id, body in rows.all():
            normalized = " ".join(str(body).split())
            previews[conversation_id] = normalized[:120] + ("…" if len(normalized) > 120 else "")
        return previews

    async def list_messages(self, conversation_id: str) -> list[Message]:
        """List a conversation's messages in chronological order."""
        rows = await self.session.scalars(
            select(Message)
            .where(Message.conversation_id == conversation_id)
            .order_by(Message.created_at.asc(), Message.id.asc())
        )
        return list(rows.all())

    async def read_state_for_user(self, conversation_id: str, user_id: str) -> ConversationReadState | None:
        """Return only the authenticated participant's private read cursor."""
        return await self.session.scalar(
            select(ConversationReadState).where(
                ConversationReadState.conversation_id == conversation_id,
                ConversationReadState.user_id == user_id,
            )
        )

    async def unread_count_for_user(self, conversation_id: str, user_id: str) -> int:
        """Count incoming messages strictly after this participant's read cursor."""
        state = await self.read_state_for_user(conversation_id, user_id)
        statement = select(func.count(Message.id)).where(
            Message.conversation_id == conversation_id,
            Message.sender_id != user_id,
        )
        if state is not None:
            statement = statement.where(
                or_(
                    Message.created_at > state.last_read_at,
                    and_(
                        Message.created_at == state.last_read_at,
                        Message.id > state.last_read_message_id,
                    ),
                )
            )
        return int((await self.session.scalar(statement)) or 0)

    async def unread_counts_for_user(self, user_id: str, conversation_ids: list[str]) -> dict[str, int]:
        """Batch unread counts for an already-authorized conversation list."""
        if not conversation_ids:
            return {}
        cursor_join = and_(
            ConversationReadState.conversation_id == Message.conversation_id,
            ConversationReadState.user_id == user_id,
        )
        unread_predicate = or_(
            ConversationReadState.id.is_(None),
            Message.created_at > ConversationReadState.last_read_at,
            and_(
                Message.created_at == ConversationReadState.last_read_at,
                Message.id > ConversationReadState.last_read_message_id,
            ),
        )
        rows = await self.session.execute(
            select(Message.conversation_id, func.count(Message.id))
            .outerjoin(ConversationReadState, cursor_join)
            .where(
                Message.conversation_id.in_(conversation_ids),
                Message.sender_id != user_id,
                unread_predicate,
            )
            .group_by(Message.conversation_id)
        )
        return {conversation_id: int(count) for conversation_id, count in rows.all()}

    async def read_receipt_message_ids(
        self,
        conversation: Conversation,
        viewer_id: str,
        messages: list[Message],
    ) -> set[str]:
        """Return this viewer's own messages that the other participant has read."""
        other_user_id = await self.other_participant_user_id(conversation, viewer_id)
        if other_user_id is None:
            return set()
        state = await self.read_state_for_user(conversation.id, other_user_id)
        if state is None:
            return set()
        cursor = (_as_utc(state.last_read_at), state.last_read_message_id)
        return {
            message.id
            for message in messages
            if message.sender_id == viewer_id and (_as_utc(message.created_at), message.id) <= cursor
        }

    async def set_typing_state(
        self,
        conversation_id: str,
        user_id: str,
        is_typing: bool,
    ) -> None:
        """Refresh or clear this participant's short-lived typing lease."""
        now = datetime.now(UTC)
        await self.session.execute(
            delete(ConversationTypingState).where(ConversationTypingState.expires_at <= now)
        )
        state = await self.session.scalar(
            select(ConversationTypingState).where(
                ConversationTypingState.conversation_id == conversation_id,
                ConversationTypingState.user_id == user_id,
            )
        )
        if is_typing:
            if state is None:
                self.session.add(
                    ConversationTypingState(
                        id=f"typing_{uuid4().hex}",
                        conversation_id=conversation_id,
                        user_id=user_id,
                        expires_at=now + timedelta(seconds=12),
                        updated_at=now,
                    )
                )
            else:
                state.expires_at = now + timedelta(seconds=12)
                state.updated_at = now
        elif state is not None:
            await self.session.delete(state)
        try:
            await self.session.commit()
        except IntegrityError:
            # Two devices can create the first lease concurrently. Re-read the
            # winner and refresh its expiry instead of surfacing a duplicate row.
            await self.session.rollback()
            if not is_typing:
                raise
            state = await self.session.scalar(
                select(ConversationTypingState).where(
                    ConversationTypingState.conversation_id == conversation_id,
                    ConversationTypingState.user_id == user_id,
                )
            )
            if state is None:
                raise
            state.expires_at = now + timedelta(seconds=12)
            state.updated_at = now
            await self.session.commit()

    async def other_participant_is_typing(self, conversation_id: str, user_id: str) -> bool:
        """Return only whether the other participant has a non-expired typing lease."""
        now = datetime.now(UTC)
        await self.session.execute(
            delete(ConversationTypingState).where(
                ConversationTypingState.conversation_id == conversation_id,
                ConversationTypingState.expires_at <= now,
            )
        )
        active = await self.session.scalar(
            select(ConversationTypingState.id)
            .where(
                ConversationTypingState.conversation_id == conversation_id,
                ConversationTypingState.user_id != user_id,
                ConversationTypingState.expires_at > now,
            )
            .limit(1)
        )
        await self.session.commit()
        return active is not None

    async def mark_conversation_read(
        self,
        conversation: Conversation,
        user_id: str,
        through_message_id: str,
    ) -> ConversationReadState:
        """Advance a participant's read cursor monotonically to a real message."""
        message = await self.session.scalar(
            select(Message).where(
                Message.id == through_message_id,
                Message.conversation_id == conversation.id,
            )
        )
        if message is None:
            raise KeyError(through_message_id)
        target_at = _as_utc(message.created_at)
        state = await self.session.scalar(
            select(ConversationReadState)
            .where(
                ConversationReadState.conversation_id == conversation.id,
                ConversationReadState.user_id == user_id,
            )
            .with_for_update()
        )
        advanced = False
        if state is None:
            state = ConversationReadState(
                id=f"read_{uuid4().hex}",
                conversation_id=conversation.id,
                user_id=user_id,
                last_read_message_id=message.id,
                last_read_at=target_at,
                updated_at=datetime.now(UTC),
            )
            self.session.add(state)
            advanced = True
        elif (target_at, message.id) > (_as_utc(state.last_read_at), state.last_read_message_id):
            state.last_read_message_id = message.id
            state.last_read_at = target_at
            state.updated_at = datetime.now(UTC)
            advanced = True

        if advanced:
            self.session.add(
                AuditEvent(
                    id=f"audit_{uuid4().hex}",
                    actor_id=user_id,
                    action="conversation_read_cursor_updated",
                    request_id=conversation.request_id,
                    donor_id=conversation.donor_id,
                    event_metadata={
                        "conversation_id": conversation.id,
                        "through_message_id": message.id,
                    },
                )
            )
            try:
                await self.session.commit()
            except IntegrityError:
                # Two devices may create the first cursor simultaneously. The
                # unique participant/conversation constraint wins; re-read and
                # apply only a forward move, never overwrite a newer cursor.
                await self.session.rollback()
                state = await self.session.scalar(
                    select(ConversationReadState)
                    .where(
                        ConversationReadState.conversation_id == conversation.id,
                        ConversationReadState.user_id == user_id,
                    )
                    .with_for_update()
                )
                if state is None:
                    raise
                if (target_at, message.id) > (_as_utc(state.last_read_at), state.last_read_message_id):
                    state.last_read_message_id = message.id
                    state.last_read_at = target_at
                    state.updated_at = datetime.now(UTC)
                    self.session.add(
                        AuditEvent(
                            id=f"audit_{uuid4().hex}",
                            actor_id=user_id,
                            action="conversation_read_cursor_updated",
                            request_id=conversation.request_id,
                            donor_id=conversation.donor_id,
                            event_metadata={
                                "conversation_id": conversation.id,
                                "through_message_id": message.id,
                            },
                        )
                    )
                    await self.session.commit()
        return state

    async def register_attachment(
        self, conversation: Conversation, uploader_id: str, payload: AttachmentIn
    ) -> ConversationAttachment:
        expected_prefix = f"{conversation.id}/{uploader_id}/"
        extension = {"image/jpeg": "jpg", "image/png": "png", "image/webp": "webp"}[payload.mime_type]
        if not payload.storage_path.startswith(expected_prefix) or payload.storage_path.count("/") != 2:
            raise PermissionError("Attachment object path does not belong to this participant")
        if payload.storage_path.rsplit("/", 1)[-1] != f"{payload.attachment_id}.{extension}":
            raise ValueError("Attachment object name does not match its attachment ID")
        result = await self.session.execute(
            text("SELECT metadata FROM storage.objects WHERE bucket_id = :bucket_id AND name = :storage_path"),
            {"bucket_id": "lifelink-chat-attachments", "storage_path": payload.storage_path},
        )
        metadata = result.scalar_one_or_none()
        if not isinstance(metadata, dict):
            raise ValueError("The uploaded image could not be verified in private storage")
        try:
            stored_size = int(metadata.get("size") or metadata.get("contentLength"))
        except (TypeError, ValueError):
            raise ValueError("The uploaded image has no verified size") from None
        stored_mime = metadata.get("mimetype") or metadata.get("contentType")
        if stored_size != payload.size_bytes or stored_mime != payload.mime_type:
            raise ValueError("Uploaded image metadata does not match the stored object")
        existing = await self.session.get(ConversationAttachment, payload.attachment_id)
        if existing is not None:
            actual = (
                existing.conversation_id, existing.uploader_id, existing.storage_path,
                existing.file_name, existing.mime_type, existing.size_bytes, existing.sha256,
            )
            expected = (
                conversation.id, uploader_id, payload.storage_path,
                payload.file_name, payload.mime_type, payload.size_bytes, payload.sha256,
            )
            if actual != expected:
                raise ValueError("This attachment ID is already registered with different metadata")
            return existing
        attachment = ConversationAttachment(
            id=payload.attachment_id, conversation_id=conversation.id, uploader_id=uploader_id,
            storage_path=payload.storage_path, file_name=payload.file_name, mime_type=payload.mime_type,
            size_bytes=payload.size_bytes, sha256=payload.sha256,
        )
        self.session.add(attachment)
        try:
            await self.session.commit()
        except IntegrityError as exc:
            await self.session.rollback()
            raise ValueError("This image could not be registered. Please retry.") from exc
        return attachment

    async def delete_unattached_attachment(self, conversation_id: str, attachment_id: str, uploader_id: str) -> bool:
        attachment = await self.session.scalar(
            select(ConversationAttachment).where(
                ConversationAttachment.id == attachment_id,
                ConversationAttachment.conversation_id == conversation_id,
            )
        )
        if attachment is None:
            return False
        if attachment.uploader_id != uploader_id:
            raise PermissionError("Only the uploader can remove this image")
        used = await self.session.scalar(
            select(Message.id).where(Message.attachment_id == attachment_id).limit(1)
        )
        if used is not None:
            raise ValueError("An image already sent in a message cannot be removed")
        await self.session.delete(attachment)
        await self.session.commit()
        return True

    async def attachment_for_message(self, attachment_id: str | None) -> ConversationAttachment | None:
        if not attachment_id:
            return None
        return await self.session.get(ConversationAttachment, attachment_id)

    async def attachments_by_ids(self, attachment_ids: list[str]) -> dict[str, ConversationAttachment]:
        if not attachment_ids:
            return {}
        rows = await self.session.scalars(
            select(ConversationAttachment).where(ConversationAttachment.id.in_(attachment_ids))
        )
        return {row.id: row for row in rows.all()}

    async def add_message(self, conversation: Conversation, sender_id: str, payload: MessageIn) -> tuple[Message, bool]:
        """Persist a message and bump the conversation's activity timestamps.

        Raises ``ValueError`` when the trimmed body is empty.
        """
        body = payload.body.strip()
        if not body:
            raise ValueError("Message body cannot be empty")
        message_id = f"msg_{payload.idempotency_key}" if payload.idempotency_key else f"msg_{uuid4().hex}"
        if payload.idempotency_key:
            existing = await self.session.scalar(select(Message).where(Message.id == message_id))
            if existing is not None:
                if (
                    existing.conversation_id != conversation.id
                    or existing.sender_id != sender_id
                    or existing.body != body
                    or existing.attachment_id != payload.attachment_id
                ):
                    raise ValueError("This idempotency key was already used for a different message")
                # A retried POST returns the original persisted message without
                # creating a second audit event or changing conversation ordering.
                return existing, False
        if payload.attachment_id:
            attachment = await self.session.scalar(
                select(ConversationAttachment).where(
                    ConversationAttachment.id == payload.attachment_id,
                    ConversationAttachment.conversation_id == conversation.id,
                    ConversationAttachment.uploader_id == sender_id,
                )
            )
            if attachment is None:
                raise PermissionError("This image is not available to attach to the message")
            already_used = await self.session.scalar(
                select(Message.id).where(Message.attachment_id == payload.attachment_id).limit(1)
            )
            if already_used is not None:
                raise ValueError("This image has already been sent")
        now = datetime.now(UTC)
        message = Message(
            id=message_id,
            conversation_id=conversation.id,
            sender_id=sender_id,
            body=body,
            attachment_id=payload.attachment_id,
        )
        self.session.add(message)
        conversation.last_message_at = now
        conversation.updated_at = now
        self.session.add(
            AuditEvent(
                id=f"audit_{uuid4().hex}",
                actor_id=sender_id,
                action="message_sent",
                request_id=conversation.request_id,
                donor_id=conversation.donor_id,
                # Message bodies and attachment/content payloads never enter audit metadata.
                event_metadata={},
            )
        )
        await self.session.commit()
        return message, True

    async def saved_message_ids(self, user_id: str, conversation_id: str) -> set[str]:
        """Return saved message IDs for this user and conversation only."""
        rows = await self.session.scalars(
            select(SavedMessage.message_id).where(
                SavedMessage.user_id == user_id,
                SavedMessage.conversation_id == conversation_id,
            )
        )
        return set(rows.all())

    async def save_message(self, user_id: str, conversation_id: str, message_id: str) -> SavedMessage:
        """Save a message idempotently after its conversation has been authorized."""
        message = await self.session.scalar(
            select(Message).where(
                Message.id == message_id,
                Message.conversation_id == conversation_id,
            )
        )
        if message is None:
            raise KeyError(message_id)
        existing = await self.session.scalar(
            select(SavedMessage).where(
                SavedMessage.user_id == user_id,
                SavedMessage.message_id == message_id,
            )
        )
        if existing is not None:
            return existing
        conversation = await self.session.get(Conversation, conversation_id)
        if conversation is None:
            raise KeyError(conversation_id)
        saved = SavedMessage(
            id=f"saved_{uuid4().hex}",
            user_id=user_id,
            conversation_id=conversation_id,
            message_id=message_id,
        )
        self.session.add(saved)
        self.session.add(
            AuditEvent(
                id=f"audit_{uuid4().hex}",
                actor_id=user_id,
                action="message_saved",
                request_id=conversation.request_id,
                donor_id=conversation.donor_id,
                event_metadata={},
            )
        )
        try:
            await self.session.commit()
        except IntegrityError:
            # Two retried taps can race after both observe no existing row. The
            # unique constraint is authoritative; recover the winning bookmark.
            await self.session.rollback()
            existing = await self.session.scalar(
                select(SavedMessage).where(
                    SavedMessage.user_id == user_id,
                    SavedMessage.message_id == message_id,
                )
            )
            if existing is None:
                raise
            return existing
        return saved

    async def unsave_message(self, user_id: str, conversation_id: str, message_id: str) -> bool:
        """Remove this user's bookmark; return false if the message is not in the conversation."""
        message = await self.session.scalar(
            select(Message).where(
                Message.id == message_id,
                Message.conversation_id == conversation_id,
            )
        )
        if message is None:
            return False
        saved = await self.session.scalar(
            select(SavedMessage).where(
                SavedMessage.user_id == user_id,
                SavedMessage.conversation_id == conversation_id,
                SavedMessage.message_id == message_id,
            )
        )
        if saved is not None:
            conversation = await self.session.get(Conversation, conversation_id)
            if conversation is None:
                raise KeyError(conversation_id)
            await self.session.delete(saved)
            self.session.add(
                AuditEvent(
                    id=f"audit_{uuid4().hex}",
                    actor_id=user_id,
                    action="message_unsaved",
                    request_id=conversation.request_id,
                    donor_id=conversation.donor_id,
                    event_metadata={},
                )
            )
            await self.session.commit()
        return True

    async def list_saved_messages(self, user_id: str, conversation_id: str) -> list[tuple[SavedMessage, Message]]:
        """List only this participant's saved messages in an authorized conversation."""
        rows = await self.session.execute(
            select(SavedMessage, Message)
            .join(Message, Message.id == SavedMessage.message_id)
            .where(
                SavedMessage.user_id == user_id,
                SavedMessage.conversation_id == conversation_id,
                Message.conversation_id == conversation_id,
            )
            .order_by(SavedMessage.saved_at.desc())
        )
        return list(rows.all())

    # -------------------------------------------------------- contact shares
    async def add_contact_share(
        self,
        conversation: Conversation,
        shared_by: str,
        payload: ContactShareIn,
        *,
        commit: bool = True,
    ) -> ContactShare:
        """Record an explicit phone/email disclosure inside a conversation.

        Raises ``ValueError`` when the value is not a plausible email or phone.
        """
        value = payload.value.strip()
        if payload.field == "email" and not _EMAIL_RE.match(value):
            raise ValueError("Enter a valid email address")
        if payload.field == "phone" and not _PHONE_RE.match(value):
            raise ValueError("Enter a valid phone number")
        share = ContactShare(
            id=f"share_{uuid4().hex}",
            conversation_id=conversation.id,
            request_id=conversation.request_id,
            donor_id=conversation.donor_id,
            requester_id=conversation.requester_id,
            shared_by=shared_by,
            field=payload.field,
            value=value,
        )
        self.session.add(share)
        if commit:
            await self.session.commit()
        else:
            await self.session.flush()
        return share

    async def list_contact_shares(self, conversation_id: str) -> list[ContactShare]:
        """List a conversation's contact disclosures in chronological order."""
        rows = await self.session.scalars(
            select(ContactShare)
            .where(ContactShare.conversation_id == conversation_id)
            .order_by(ContactShare.created_at.asc())
        )
        return list(rows.all())

    # ---------------------------------------------------------------- blocks
    async def other_participant_user_id(self, conversation: Conversation, user_id: str) -> str | None:
        """The other participant's user id, accepting either donor identity.

        ``conversation.donor_id`` is the donor row id, which may differ from the
        owning user id, so both are accepted as the donor's identity.
        """
        donor = await self.session.get(DonorRow, conversation.donor_id)
        donor_user_id = donor.user_id if donor and donor.user_id else conversation.donor_id
        if user_id == conversation.requester_id:
            return donor_user_id
        if user_id in {donor_user_id, conversation.donor_id}:
            return conversation.requester_id
        return None

    async def block_participant(
        self,
        conversation: Conversation,
        blocker_id: str,
        blocked_id: str,
        reason: str = "",
        *,
        commit: bool = True,
    ) -> ConversationBlock:
        """Persist an enforceable block. Idempotent for the same (blocker, blocked) pair."""
        existing = await self.session.scalar(
            select(ConversationBlock).where(
                ConversationBlock.conversation_id == conversation.id,
                ConversationBlock.blocker_id == blocker_id,
                ConversationBlock.blocked_id == blocked_id,
            )
        )
        if existing is not None:
            return existing
        block = ConversationBlock(
            id=f"block_{uuid4().hex}",
            conversation_id=conversation.id,
            request_id=conversation.request_id,
            blocker_id=blocker_id,
            blocked_id=blocked_id,
            reason=reason,
        )
        self.session.add(block)
        if commit:
            await self.session.commit()
        else:
            await self.session.flush()
        return block

    async def is_blocked(self, conversation: Conversation, sender_id: str) -> bool:
        """True when ``sender_id`` has been blocked by the other participant.

        A block is one-way: only the *blocked* participant is silenced. The
        sender must therefore be the blocked party and must not be the blocker,
        otherwise a requester who blocks a donor would also lock themselves out
        of messaging and contact sharing. The donor may be identified by either
        the donor row id or the owning user id, so every identity of the sender
        is checked against the stored block.
        """
        donor = await self.session.get(DonorRow, conversation.donor_id)
        donor_user_id = donor.user_id if donor and donor.user_id else conversation.donor_id
        # Resolve the sender's own identities. A block silences the sender only
        # when the sender is the *blocked* party, so the check must be scoped to
        # the sender's identities rather than to both participants.
        if sender_id == conversation.requester_id:
            sender_identities = {conversation.requester_id}
        elif sender_id in {conversation.donor_id, donor_user_id}:
            sender_identities = {conversation.donor_id, donor_user_id}
        else:
            return False
        block = await self.session.scalar(
            select(ConversationBlock)
            .where(
                ConversationBlock.conversation_id == conversation.id,
                ConversationBlock.blocked_id.in_(sender_identities),
            )
            .limit(1)
        )
        return block is not None

    # ------------------------------------------------------------- internals
    async def record_audit_async(
        self,
        actor_id: str,
        action: str,
        request_id: str | None = None,
        donor_id: str | None = None,
        metadata: dict | None = None,
        *,
        commit: bool = True,
    ) -> None:
        """Append an audit event, optionally leaving commit ownership to the caller."""
        self.session.add(AuditEvent(
            id=f"audit_{uuid4().hex}",
            actor_id=actor_id,
            action=action,
            request_id=request_id,
            donor_id=donor_id,
            event_metadata=metadata or {},
        ))
        if commit:
            await self.session.commit()
        else:
            await self.session.flush()

    async def donor_matched_to_request(self, request_id: str, donor_row_id: str) -> bool:
        """True only while the donor match remains actionable for this request.

        A historical match row is not enough: declined and withdrawn matches
        must no longer authorize chat creation or exact-location disclosure.
        """
        match = await self.session.scalar(
            select(RequestMatch).where(
                RequestMatch.request_id == request_id,
                RequestMatch.donor_id == donor_row_id,
                RequestMatch.status.notin_({"declined", "withdrawn"}),
            )
        )
        return match is not None

    async def donor_row(self, donor_id: str) -> DonorRow | None:
        """Public resolver for a donor row by primary key or owning user id."""
        return await self._donor_row(donor_id)

    async def _donor_row(self, donor_id: str) -> DonorRow | None:
        """Resolve a donor row by primary key, falling back to the owning user id."""
        row = await self.session.get(DonorRow, donor_id)
        if row is not None:
            return row
        return await self.session.scalar(
            select(DonorRow).where(DonorRow.user_id == donor_id).limit(1)
        )

    async def _revoke_all_shares_for_donor(self, donor_row_id: str, now: datetime) -> None:
        """Revoke every active location share for a donor (used when hiding)."""
        shares = await self.session.scalars(
            select(DonorLocationShare).where(
                DonorLocationShare.donor_id == donor_row_id,
                DonorLocationShare.status == "active",
            )
        )
        for share in shares.all():
            share.status = "revoked"
            share.revoked_at = now
            share.updated_at = now
