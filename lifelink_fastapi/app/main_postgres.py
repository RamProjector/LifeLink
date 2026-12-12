from __future__ import annotations

import asyncio
from collections import OrderedDict, deque
import contextlib
import hashlib
import os
import logging
import math
import time
import httpx
from decimal import Decimal
from contextlib import asynccontextmanager
from datetime import datetime, timedelta, timezone
from typing import Annotated
from uuid import uuid4
from urllib.parse import quote

from fastapi import Depends, FastAPI, Header, HTTPException, Request, status
from fastapi.middleware.cors import CORSMiddleware
from fastapi.encoders import jsonable_encoder
from fastapi.responses import JSONResponse, Response
from starlette.background import BackgroundTask
from sqlalchemy import func, select, text, update
from sqlalchemy.exc import IntegrityError, SQLAlchemyError
from fastapi.responses import HTMLResponse
from pydantic import BaseModel, Field, ValidationError
from sqlalchemy.ext.asyncio import AsyncSession

from .audit_context import get_audit_request_context, reset_audit_request_context, set_audit_request_context
from .db import AsyncSessionLocal, create_all_tables, get_db_session
from .db_models import (
    AuditEvent,
    Conversation,
    ConversationAttachment,
    Donor as DonorRow,
    DonorContactRequest,
    EmergencyRequest as EmergencyRequestRow,
    RequestMatch as RequestMatchRow,
    MatchStatusEnum,
    Facility,
    LifeLinkProfile,
    LifeLinkRoleEnum,
    Message,
    RequestStatusEnum,
)
from .ids_rules import ids_rule_threshold, ids_rule_window_minutes
from .fcm import PushDeliveryResult, send_push_safely
from . import admin_push
from .main import (
    EmergencyRequestIn,
    EmergencyRequestUpdateIn,
    EmergencyRequestEditableOut,
    EmergencyRequestEditablePayloadOut,
    EmergencyRequestRepostIn,
    EmergencyRequestOut,
    EmergencyRequestStatusOut,
    RequestActionOut,
    ContactSelectedDonorsIn,
    ContactSelectedDonorsOut,
    ManualFallbackOut,
    RequestStatus,
    RequestHistoryItemOut,
    score_donor,
    validate_business_rules,
)
from .repositories import SqlAlchemyDonorRepository, SqlAlchemyRequestStore, create_request_record
from .donor_api import (
    DonorAvailability,
    DonorAvailabilityIn,
    DonorInboxItem,
    DonorRequestLocationOut,
    DonorRequestMapPinOut,
    DonorProfileIn,
    DonorProfileOut,
    DonorResponseIn,
    DonorResponseOut,
    profile_to_out,
)
from .donor_repositories import SqlAlchemyDonorStore
from .donor_profile_api import (
    DonorAvailabilityToggleIn,
    DonorPresenceIn,
    DonorProfileMeOut,
    DonorProfileUpsertIn,
)
from .donor_profile_repositories import SqlAlchemyDonorProfileStore
from .main import Donor
from .chat_attachments import verify_chat_image_bytes
from .privacy_api import (
    AttachmentIn,
    AttachmentOut,
    ContactShareIn,
    ContactShareOut,
    ConversationModerationIn,
    ConversationModerationOut,
    ConversationOut,
    ConversationReadIn,
    ConversationReadOut,
    ConversationTypingIn,
    ConversationTypingOut,
    DonorMapOut,
    DonorMapVisibilityIn,
    DonorMapVisibilityOut,
    ExactLocationOut,
    LocationShareOut,
    MessageIn,
    MessageOut,
    SavedMessageOut,
)
from .privacy_repositories import (
    LocationRequestInactiveError,
    LocationShareRevokedError,
    LocationSharingDisabledError,
    SqlAlchemyPrivacyStore,
)
from .expiry import ACTIVE_REQUEST_STATUSES, is_request_expired
from .security import (
    Principal,
    device_class,
    get_active_postgres_principal,
    get_postgres_principal,
    require_verified_email,
)
from .rate_limit import enforce_rate_limit
from .admin_api import _correlation_id, _write_audit, router as admin_router
from .audit_api import router as audit_router
from .facility_api import NearbyFacilitiesOut, nearby_facilities, validate_nearby_query

@asynccontextmanager
async def lifespan(_: FastAPI):
    """Create tables and run expiry sweepers until application shutdown.

    Cancel and await every background task when the lifespan context exits.
    Table-creation errors and non-cancellation failures from awaited tasks
    propagate to the caller.
    """
    await create_all_tables()
    sweepers = [
        asyncio.create_task(_expire_stale_location_shares_forever()),
        asyncio.create_task(_expire_timed_out_requests_forever()),
        asyncio.create_task(_scan_rbac_discrepancies_forever()),
        asyncio.create_task(_deliver_admin_push_forever()),
        asyncio.create_task(_retry_mobile_fcm_deliveries_forever()),
    ]
    try:
        yield
    finally:
        for sweeper in sweepers:
            sweeper.cancel()
        for sweeper in sweepers:
            with contextlib.suppress(asyncio.CancelledError):
                await sweeper


async def _deliver_admin_push_forever() -> None:
    """Deliver queued admin Web Push events with durable retry state."""
    try:
        configured_interval = float(os.getenv("LIFELINK_ADMIN_PUSH_SWEEP_SECONDS", "15"))
        if not math.isfinite(configured_interval):
            raise ValueError("push sweep interval must be finite")
        interval = min(300.0, max(5.0, configured_interval))
    except (ValueError, OverflowError):
        logger.warning("LIFELINK_ADMIN_PUSH_SWEEP_SECONDS is invalid; using 15 seconds")
        interval = 15.0
    while True:
        admin_push.touch_worker_heartbeat()
        try:
            async with AsyncSessionLocal() as session:
                await admin_push.persist_worker_heartbeat(session, state="running")
                from .admin_api import _configured_admin_ids
                delivered = await admin_push.deliver_pending(session, _configured_admin_ids())
                await admin_push.persist_worker_heartbeat(
                    session, state="healthy", delivered_count=delivered
                )
            admin_push.record_worker_heartbeat(delivered_count=delivered)
        except asyncio.CancelledError:
            raise
        except Exception:
            admin_push.record_worker_heartbeat(error_code="worker_sweep_failed")
            logger.exception("Administrator Web Push delivery sweep failed")
            try:
                async with AsyncSessionLocal() as health_session:
                    await admin_push.persist_worker_heartbeat(
                        health_session, state="degraded", error_code="worker_sweep_failed"
                    )
            except Exception:
                logger.exception("Could not persist administrator Web Push worker failure status")
        await asyncio.sleep(interval)


async def _expire_stale_location_shares_forever() -> None:
    """Background sweep so exact-location shares expire even without a request action.

    A share is bounded by its own window and by the request deadline, but a
    request that simply times out never calls cancel/fulfil. This loop closes
    those shares so a stale client cannot keep reading a pin.
    """
    from .db import AsyncSessionLocal

    interval = float(os.getenv("LIFELINK_SHARE_SWEEP_SECONDS", "300"))
    while True:
        try:
            async with AsyncSessionLocal() as session:
                await SqlAlchemyPrivacyStore(session).expire_stale_shares()
        except asyncio.CancelledError:
            raise
        except Exception:  # pragma: no cover - defensive; never kill the loop
            logger.exception("Location-share sweep failed")
        await asyncio.sleep(interval)


async def _scan_rbac_discrepancies_forever() -> None:
    """Run RBAC discrepancy detection independently and persist scanner health.

    The transaction-scoped advisory lock prevents duplicate scans when multiple
    API instances are running. Findings use a system actor, never an admin identity.
    """
    from .db import AsyncSessionLocal
    from .admin_api import _scan_rbac_discrepancies

    try:
        configured_interval = float(os.getenv("LIFELINK_RBAC_SCAN_SECONDS", "300"))
        if not math.isfinite(configured_interval):
            raise ValueError("scan interval must be finite")
        interval = min(86400.0, max(60.0, configured_interval))
    except (ValueError, OverflowError):
        logger.warning("LIFELINK_RBAC_SCAN_SECONDS is invalid; using 300 seconds")
        interval = 300.0

    system_principal = Principal(subject="system:rbac-scanner", email_verified=True)
    while True:
        scan_started_at: datetime | None = None
        scan_correlation_id = str(uuid4())
        try:
            async with AsyncSessionLocal() as session:
                acquired = await session.scalar(
                    text("SELECT pg_try_advisory_xact_lock(728194620114)")
                )
                if acquired:
                    await session.execute(text("SET LOCAL statement_timeout = '15000ms'"))
                    # Publish the running state in its own committed transaction.
                    # The scan session must retain its transaction-scoped advisory
                    # lock throughout the scan, so its uncommitted health write is
                    # invisible to the Admin Console until the scan has finished.
                    async with AsyncSessionLocal() as health_session:
                        result = await health_session.execute(text(
                            "INSERT INTO lifelink_security_scanner_runs "
                            "(scanner_key, status, last_started_at, last_findings, updated_at) "
                            "VALUES ('rbac', 'running', clock_timestamp(), 0, clock_timestamp()) "
                            "ON CONFLICT (scanner_key) DO UPDATE SET "
                            "status = 'running', last_started_at = EXCLUDED.last_started_at, last_finished_at = NULL, "
                            "last_error_code = NULL, updated_at = EXCLUDED.updated_at "
                            "RETURNING last_started_at"
                        ))
                        # Use the database-generated timestamp for both completion
                        # guards and freshness calculations; API host clocks may drift.
                        scan_started_at = result.scalar_one()
                        await health_session.commit()
                    started_at = time.monotonic()
                    correlation_token = set_audit_request_context(
                        correlation_id=scan_correlation_id
                    )
                    try:
                        findings = await _scan_rbac_discrepancies(
                            session, system_principal, None
                        )
                    finally:
                        reset_audit_request_context(correlation_token)
                    duration_ms = round((time.monotonic() - started_at) * 1000)
                    await session.execute(text(
                        "UPDATE lifelink_security_scanner_runs SET status = 'succeeded', "
                        "last_finished_at = clock_timestamp(), last_succeeded_at = clock_timestamp(), "
                        "last_findings = :findings, last_duration_ms = :duration_ms, "
                        "consecutive_failures = 0, last_error_code = NULL, updated_at = clock_timestamp() "
                        "WHERE scanner_key = 'rbac' AND status = 'running' "
                        "AND last_started_at = :scan_started_at"
                    ), {
                        "findings": max(0, int(findings)),
                        "duration_ms": duration_ms,
                        "scan_started_at": scan_started_at,
                    })
                    await session.commit()
                    logger.info(
                        "RBAC discrepancy scan completed; findings=%s duration_ms=%s",
                        findings,
                        duration_ms,
                    )
                else:
                    await session.rollback()
                    logger.debug("RBAC discrepancy scan skipped; another instance holds the lock")
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("RBAC discrepancy scan failed")
            # Update only the running record created by this exact scan. The
            # advisory-lock transaction has been released during exception
            # handling, so another instance may already have published a newer run.
            # A timestamp guard prevents this stale failure from overwriting it.
            try:
                if scan_started_at is not None:
                    async with AsyncSessionLocal() as health_session:
                        failure_result = await health_session.execute(text(
                            "UPDATE lifelink_security_scanner_runs SET status = 'failed', "
                            "last_finished_at = clock_timestamp(), last_failed_at = clock_timestamp(), "
                            "last_error_code = 'scan_failed', "
                            "consecutive_failures = consecutive_failures + 1, "
                            "updated_at = clock_timestamp() "
                            "WHERE scanner_key = 'rbac' AND status = 'running' "
                            "AND last_started_at = :scan_started_at "
                            "RETURNING consecutive_failures"
                        ), {"scan_started_at": scan_started_at})
                        consecutive_failures = failure_result.scalar_one_or_none()
                        # Commit the durable failure state before attempting the
                        # optional IDS-12 alert write. Alert persistence must never
                        # roll back the scanner health transition.
                        await health_session.commit()
                        ids12_threshold = ids_rule_threshold("IDS-12", 3)
                        if consecutive_failures is not None and int(consecutive_failures) >= ids12_threshold:
                            try:
                                await health_session.execute(text(
                                    "INSERT INTO lifelink_security_alerts "
                                    "(rule_id, severity, status, user_id, summary, evidence, occurrences, correlation_id) "
                                    "VALUES ('IDS-12', 'high', 'open', 'system:rbac-scanner', "
                                    "'RBAC discrepancy scanner has failed repeatedly', "
                                    "CAST(:evidence AS jsonb), 1, :correlation_id) "
                                    "ON CONFLICT (rule_id, user_id) "
                                    "WHERE status IN ('open', 'acknowledged', 'investigating') "
                                    "DO UPDATE SET last_seen_at = now(), "
                                    "occurrences = lifelink_security_alerts.occurrences + 1, "
                                    "evidence = jsonb_set(EXCLUDED.evidence, '{response_history}', "
                                    "COALESCE(lifelink_security_alerts.evidence->'response_history', '[]'::jsonb), true), "
                                    "correlation_id = EXCLUDED.correlation_id"
                                ), {
                                    "evidence": __import__("json").dumps({
                                        "scanner": "rbac",
                                        "consecutive_failures": int(consecutive_failures),
                                        "threshold": ids12_threshold,
                                        "error_code": "scan_failed",
                                        "correlation_id": scan_correlation_id,
                                    }),
                                    "correlation_id": scan_correlation_id,
                                })
                                await health_session.commit()
                            except Exception:
                                await health_session.rollback()
                                logger.exception("Unable to persist IDS-12 scanner failure alert")
            except asyncio.CancelledError:
                raise
            except Exception:
                logger.exception("Unable to persist RBAC scanner failure status")
        await asyncio.sleep(interval)


async def _expire_timed_out_requests_forever() -> None:
    """Background sweep so a request past its deadline expires on its own.

    Applies the same ``is_request_expired`` rule as the lazy read paths.
    Runs immediately, then waits ``LIFELINK_REQUEST_SWEEP_SECONDS`` seconds
    (default 300) after each attempt. ``LIFELINK_REQUEST_SWEEP_LIMIT`` defaults
    to 500 for missing or non-integer text; values are clamped to at least one
    here and to ``MAX_SWEEP_LIMIT`` by the store.

    Sweep failures are caught and retried after the wait. Cancellation
    propagates, as does ``ValueError`` for a non-numeric interval setting
    before the loop starts.
    """
    from .db import AsyncSessionLocal

    interval = float(os.getenv("LIFELINK_REQUEST_SWEEP_SECONDS", "300"))
    # A non-integer or non-positive value must not kill the sweeper task or make
    # it spin without ever expiring anything; fall back to the default instead.
    try:
        batch = int(os.getenv("LIFELINK_REQUEST_SWEEP_LIMIT", "500"))
    except ValueError:
        logger.warning("LIFELINK_REQUEST_SWEEP_LIMIT is not an integer; using 500")
        batch = 500
    batch = max(1, batch)
    while True:
        try:
            async with AsyncSessionLocal() as session:
                await SqlAlchemyRequestStore(session).expire_timed_out_requests_async(limit=batch)
        except asyncio.CancelledError:
            raise
        except Exception:  # pragma: no cover - defensive; never kill the loop
            logger.exception("Request-expiry sweep failed")
        await asyncio.sleep(interval)


CONVERSATION_VIEW_AUDIT_WINDOW = timedelta(minutes=1)

app = FastAPI(title="LifeLink Matching Service \u2014 PostgreSQL", lifespan=lifespan)
app.add_middleware(
    CORSMiddleware,
    allow_origins=[
        origin.strip().rstrip("/")
        for origin in os.getenv("LIFELINK_CORS_ORIGINS", "").split(",")
        if origin.strip() and origin.strip() != "*"
    ],
    allow_credentials=False,
    allow_methods=["GET", "PATCH", "POST", "PUT", "DELETE", "OPTIONS"],
    allow_headers=["Authorization", "Content-Type", "Idempotency-Key", "X-Correlation-ID"],
)
app.include_router(admin_router)
app.include_router(audit_router)
logger = logging.getLogger("lifelink.api")


@app.middleware("http")
async def audit_request_context_middleware(request: Request, call_next):
    """Capture only the trusted socket peer and a coarse device label for audit rows."""
    correlation_id = _correlation_id(request.headers.get("x-correlation-id"))
    request.state.correlation_id = correlation_id
    token = set_audit_request_context(
        ip_address=request.client.host if request.client else None,
        device_used=device_class(request.headers.get("user-agent")),
        correlation_id=correlation_id,
    )
    try:
        return await call_next(request)
    finally:
        reset_audit_request_context(token)


_UNAUTH_DENIAL_WINDOWS: OrderedDict[str, deque[float]] = OrderedDict()
_UNAUTH_DENIAL_MAX_PEERS = 2048
_UNAUTH_DENIAL_MAX_ATTEMPTS = 1000


def _ids11_threshold() -> int:
    return min(max(ids_rule_threshold("IDS-11", 20), 1), _UNAUTH_DENIAL_MAX_ATTEMPTS)


def _record_unauthenticated_denial(peer_ip: str | None) -> tuple[int, str | None]:
    """Count a peer's 401 burst without retaining raw addresses or unbounded keys."""
    peer_key = (
        __import__("hashlib").sha256(peer_ip.encode("utf-8")).hexdigest()[:32]
        if peer_ip else "unknown-peer"
    )
    now = time.monotonic()
    attempts = _UNAUTH_DENIAL_WINDOWS.get(peer_key)
    if attempts is None:
        attempts = deque()
        _UNAUTH_DENIAL_WINDOWS[peer_key] = attempts
    else:
        _UNAUTH_DENIAL_WINDOWS.move_to_end(peer_key)
    window_seconds = ids_rule_window_minutes("IDS-11", 10) * 60
    while attempts and now - attempts[0] > window_seconds:
        attempts.popleft()
    threshold = _ids11_threshold()
    if len(attempts) < threshold + 1:
        attempts.append(now)
    while len(_UNAUTH_DENIAL_WINDOWS) > _UNAUTH_DENIAL_MAX_PEERS:
        _UNAUTH_DENIAL_WINDOWS.popitem(last=False)
    return min(len(attempts), threshold + 1), peer_key


async def _record_api_error(
    request: Request,
    exc: Exception,
    outcome: str = "error",
    *,
    unauthenticated_attempts: int | None = None,
    write_event: bool = True,
) -> None:
    """Best-effort operational audit record; never expose exception details to clients."""
    try:
        from .db import AsyncSessionLocal

        route = request.scope.get("route")
        route_path = getattr(route, "path", "unmatched")
        async with AsyncSessionLocal() as session:
            if write_event:
                await _write_audit(
                    session,
                    "system",
                    "error.api",
                    request=request,
                    outcome=outcome,
                    target_type="api_route",
                    target_id=str(route_path)[:128],
                    correlation_id=getattr(request.state, "correlation_id", None) or get_audit_request_context().correlation_id,
                    metadata={
                        "error_type": type(exc).__name__[:120],
                        "status_code": getattr(exc, "status_code", 500),
                        "method": request.method,
                    },
                )
                await session.commit()
            # IDS-11 uses a bounded process-local rolling counter so unauthenticated
            # floods do not require one database round trip per request. Audit rows
            # are sampled separately; the threshold event is persisted asynchronously.
            peer_ip = request.client.host if request.client else None
            status_code = getattr(exc, "status_code", 500)
            if outcome == "denied" and status_code in {401, 403} and peer_ip:
                ids11_threshold = _ids11_threshold()
                ids11_window_minutes = ids_rule_window_minutes("IDS-11", 10)
                attempts = unauthenticated_attempts
                if attempts is None:
                    attempts = 0
                peer_key = __import__("hashlib").sha256(peer_ip.encode("utf-8")).hexdigest()[:32]
                if int(attempts) >= ids11_threshold:
                    await session.execute(
                        text(
                            "INSERT INTO lifelink_security_alerts "
                            "(rule_id, severity, status, user_id, summary, evidence, occurrences, correlation_id) "
                            "VALUES ('IDS-11', 'medium', 'open', :user_id, "
                            "'Repeated unauthenticated API denials from one network peer', "
                            "CAST(:evidence AS jsonb), :occurrences, :correlation_id) "
                            "ON CONFLICT (rule_id, user_id) "
                            "WHERE status IN ('open', 'acknowledged', 'investigating') "
                            "DO UPDATE SET last_seen_at = now(), "
                            "occurrences = lifelink_security_alerts.occurrences + 1, "
                            "evidence = jsonb_set(EXCLUDED.evidence, '{response_history}', "
                            "COALESCE(lifelink_security_alerts.evidence->'response_history', '[]'::jsonb), true), "
                            "correlation_id = EXCLUDED.correlation_id"
                        ),
                        {
                            "user_id": "network:" + peer_key,
                            "evidence": __import__("json").dumps({
                                "denied_attempts": int(attempts),
                                "window_minutes": ids11_window_minutes,
                                "endpoint": str(route_path)[:128],
                                "method": request.method,
                                "network_peer_fingerprint": peer_key,
                                "response_status": status_code,
                                "prevention": "alert_only_shared_network_safe",
                            }),
                            "occurrences": int(attempts),
                            "correlation_id": getattr(request.state, "correlation_id", None),
                        },
                    )
                    await session.commit()
    except Exception:
        # Logging failure must not mask the original API response; operational
        # logs still contain the exception class and route without request data.
        logger.exception("Could not persist API error audit event")



def enum_value(value):
    """Accept SQLAlchemy enum instances and plain values on newly inserted rows."""
    return getattr(value, "value", value)


def donor_setup_complete(row: DonorRow) -> bool:
    return (
        len(row.display_name.strip()) >= 2
        and enum_value(row.blood_type) != "UNKNOWN"
        and -90 <= float(row.latitude) <= 90
        and -180 <= float(row.longitude) <= 180
        and 0 < float(row.service_radius_km) <= 100
    )


@app.middleware("http")
async def audit_admin_denials(request: Request, call_next):
    """Defer and sample unauthenticated API denials; retain authenticated admin audit events."""
    response = await call_next(request)
    path = request.url.path
    is_admin_route = path.startswith("/v1/admin/")
    is_application_denial = path.startswith("/v1/") and response.status_code in {401, 403}

    if is_application_denial:
        # Authenticated denials are recorded with the real actor by route-level
        # admin checks or audit_authenticated_application_activity. This fallback
        # is only for missing, malformed, expired, or unverifiable credentials.
        try:
            authorization = request.headers.get("authorization")
            if authorization:
                principal = get_postgres_principal(authorization)
                if principal.subject != "development-user":
                    return response
        except Exception:
            pass

        peer_ip = request.client.host if request.client else None
        attempts, _peer_key = _record_unauthenticated_denial(peer_ip)
        threshold = _ids11_threshold()
        # Sample one audit row at the first denial and then every tenth attempt.
        # Always persist the threshold crossing so IDS-11 remains actionable.
        should_write_event = (
            attempts == 1
            or (attempts < threshold and attempts % 10 == 0)
            or attempts == threshold
        )
        if should_write_event:
            existing_background = response.background

            async def persist_denial():
                if existing_background is not None:
                    await existing_background()
                await _record_api_error(
                    request,
                    HTTPException(status_code=response.status_code),
                    outcome="denied",
                    unauthenticated_attempts=attempts,
                    write_event=True,
                )

            response.background = BackgroundTask(persist_denial)
    elif is_admin_route and response.status_code >= 400:
        await _record_api_error(
            request,
            HTTPException(status_code=response.status_code),
            outcome="error",
        )
    return response


def _operation_audit_kind(method: str) -> tuple[str, str]:
    """Normalize API operations to the assignment's ADD/EDIT/DELETE vocabulary."""
    if method == "POST":
        return "ADD", "added"
    if method in {"PUT", "PATCH"}:
        return "EDIT", "updated"
    if method == "DELETE":
        return "DELETE", "deleted"
    return "OTHER", "viewed"

def _audit_resource_name(path: str) -> str:
    """Return a safe resource label without copying request payloads or identifiers."""
    if "messages" in path:
        return "conversation message"
    if "contact-shares" in path:
        return "contact share"
    if "location-share" in path:
        return "location share"
    if "/report" in path:
        return "conversation report"
    if "/block" in path:
        return "conversation block"
    if "emergency-requests" in path:
        return "emergency request"
    if "donor-profile" in path:
        return "donor profile"
    if "/donors/" in path and "/requests/" in path:
        return "donor request response"
    if "/donors/" in path:
        return "donor profile"
    if "conversations" in path:
        return "conversation"
    if "profile" in path:
        return "account profile"
    if "push-token" in path:
        return "notification device registration"
    return "application resource"

@app.middleware("http")
async def audit_authenticated_application_activity(request: Request, call_next):
    """Record authenticated /v1 activity, including successful CRUD operations and reads.

    Business handlers retain responsibility for atomic domain writes. This API-boundary
    record provides broad coverage without logging payloads, message bodies, or locations.
    """
    response = await call_next(request)
    path = request.url.path
    if not path.startswith("/v1/") or path.startswith("/v1/admin/"):
        return response
    authorization = request.headers.get("authorization")
    if not authorization:
        return response
    try:
        principal = get_postgres_principal(authorization)
        if principal.subject == "development-user":
            return response
        route = request.scope.get("route")
        route_path = getattr(route, "path", path)
        action_kind, verb = _operation_audit_kind(request.method)
        resource = _audit_resource_name(route_path)
        action = f"api.{verb}.{resource.replace(' ', '_')}"
        description = f"User {verb} {resource}."
        async with AsyncSessionLocal() as audit_session:
            await _write_audit(
                audit_session, principal.subject, action, request=request,
                session_id=principal.session_id, session_expires_at=principal.session_expires_at,
                outcome="success" if response.status_code < 400 else "denied",
                target_type=resource.replace(" ", "_")[:64],
                correlation_id=getattr(request.state, "correlation_id", None) or get_audit_request_context().correlation_id,
                metadata={"method": request.method, "route": route_path[:160],
                          "status_code": response.status_code, "actions": action_kind,
                          "description": description},
            )
            await audit_session.commit()
    except Exception:
        # Never mask a completed business response; surface audit persistence failures
        # to server logs so monitoring can detect the gap.
        logger.exception("Could not persist authenticated application activity audit")
    return response

@app.exception_handler(IntegrityError)
async def integrity_error_handler(request: Request, exc: IntegrityError) -> JSONResponse:
    logger.exception("Database constraint failure on %s", request.scope.get("route"))
    await _record_api_error(request, exc)
    return JSONResponse(status_code=409, content={"detail": "This request conflicts with current server data. Refresh and submit again."})


@app.exception_handler(SQLAlchemyError)
async def sqlalchemy_error_handler(request: Request, exc: SQLAlchemyError) -> JSONResponse:
    logger.exception("Database failure on %s", request.scope.get("route"))
    await _record_api_error(request, exc)
    return JSONResponse(status_code=503, content={"detail": "LifeLink could not save the request right now. Please retry."})


@app.exception_handler(Exception)
async def unexpected_error_handler(request: Request, exc: Exception) -> JSONResponse:
    logger.exception("Unhandled API failure on %s", request.scope.get("route"))
    await _record_api_error(request, exc)
    return JSONResponse(status_code=500, content={"detail": "LifeLink encountered an unexpected error. Please retry."})


async def _push_recipients_for_donors(session: AsyncSession, donor_ids: list[str]) -> list[tuple[str, str]]:
    if not donor_ids:
        return []
    result = await session.execute(
        select(LifeLinkProfile.user_id, LifeLinkProfile.fcm_token)
        .join(
            DonorRow,
            LifeLinkProfile.user_id == func.coalesce(DonorRow.user_id, DonorRow.id),
        )
        .where(DonorRow.id.in_(donor_ids))
    )
    # Keep recipients without a registered device in the inbox. The FCM sender
    # filters empty tokens, while the durable notification writer still records them.
    return [(owner_id, token or "") for owner_id, token in result.all() if owner_id]


async def _clear_unregistered_fcm_tokens(
    session: AsyncSession,
    recipients: list[tuple[str, str]],
    outcomes,
) -> int:
    """Clear only exact token values explicitly rejected as UNREGISTERED by FCM."""
    tokens_by_owner = {owner_id: token for owner_id, token in recipients}
    invalidated = 0
    try:
        for outcome in outcomes:
            if outcome.state != "invalid_token":
                continue
            token = tokens_by_owner.get(outcome.owner_id)
            if not token:
                continue
            result = await session.execute(
                update(LifeLinkProfile)
                .where(
                    LifeLinkProfile.user_id == outcome.owner_id,
                    LifeLinkProfile.fcm_token == token,
                )
                .values(fcm_token=None)
            )
            invalidated += max(0, int(result.rowcount or 0))
        if invalidated:
            await session.commit()
    except Exception:
        await session.rollback()
        logger.exception("Unable to clear a provider-rejected FCM registration")
        return 0
    return invalidated


async def _persist_fcm_delivery_outcomes(
    session: AsyncSession,
    *,
    event_type: str,
    event_key: str,
    outcomes,
) -> None:
    """Persist bounded provider outcomes without tokens, payloads, or provider bodies."""
    if event_type not in {"contact_request", "donor_response", "location_share", "message", "contact_share"} or not event_key or len(event_key) > 160:
        raise ValueError("invalid_push_delivery_event")
    if not outcomes:
        return
    try:
        for outcome in outcomes:
            if not outcome.owner_id or len(outcome.owner_id) > 160:
                continue
            await session.execute(
                text(
                    "INSERT INTO lifelink_push_delivery_outcomes "
                    "(event_type, event_key, recipient_user_id, state, http_status, error_code, "
                    "attempt_count, first_attempt_at, last_attempt_at, last_success_at, "
                    "next_attempt_at, claimed_until, updated_at) "
                    "VALUES (:event_type, :event_key, :recipient_user_id, :state, :http_status, "
                    ":error_code, 1, now(), now(), "
                    "CASE WHEN :state = 'sent' THEN now() ELSE NULL END, "
                    "CASE WHEN :state = 'transient_failure' THEN "
                    "now() + make_interval(secs => 30 * (0.9 + random() * 0.2)) "
                    "ELSE NULL END, NULL, now()) "
                    "ON CONFLICT (event_type, event_key, recipient_user_id) DO UPDATE SET "
                    "state = CASE WHEN EXCLUDED.state = 'transient_failure' AND "
                    "lifelink_push_delivery_outcomes.attempt_count + 1 >= 6 "
                    "THEN 'permanent_failure' ELSE EXCLUDED.state END, "
                    "http_status = EXCLUDED.http_status, "
                    "error_code = CASE WHEN EXCLUDED.state = 'transient_failure' AND "
                    "lifelink_push_delivery_outcomes.attempt_count + 1 >= 6 "
                    "THEN 'retry_exhausted' ELSE EXCLUDED.error_code END, "
                    "attempt_count = lifelink_push_delivery_outcomes.attempt_count + 1, "
                    "last_attempt_at = now(), "
                    "last_success_at = CASE WHEN EXCLUDED.state = 'sent' THEN now() "
                    "ELSE lifelink_push_delivery_outcomes.last_success_at END, "
                    "next_attempt_at = CASE WHEN EXCLUDED.state = 'transient_failure' AND "
                    "lifelink_push_delivery_outcomes.attempt_count + 1 < 6 THEN "
                    "now() + make_interval(secs => LEAST(3600, "
                    "(30 * power(2, lifelink_push_delivery_outcomes.attempt_count)) * "
                    "(0.9 + random() * 0.2))) ELSE NULL END, "
                    "claimed_until = NULL, updated_at = now()"
                ),
                {
                    "event_type": event_type,
                    "event_key": event_key,
                    "recipient_user_id": outcome.owner_id,
                    "state": outcome.state,
                    "http_status": outcome.http_status,
                    "error_code": outcome.error_code,
                },
            )
        await session.commit()
    except Exception:
        await session.rollback()
        logger.exception("Unable to persist FCM delivery outcome ledger")


async def _persist_user_notifications(
    session: AsyncSession,
    *,
    event_type: str,
    event_key: str,
    recipients: list[tuple[str, str]],
    request_id: str | None,
    conversation_id: str | None,
) -> None:
    """Persist one privacy-safe inbox row per recipient, independent of FCM availability."""
    allowed_types = {"contact_request", "donor_response", "location_share", "message", "contact_share"}
    if event_type not in allowed_types or not event_key or len(event_key) > 160:
        raise ValueError("invalid_user_notification_event")
    owner_ids = sorted({owner_id for owner_id, _token in recipients if owner_id and len(owner_id) <= 160})
    if not owner_ids:
        return
    try:
        # Isolate this optional side effect in a savepoint. If the inbox table is
        # temporarily unavailable, do not roll back the request/message already
        # created in the surrounding transaction.
        async with session.begin_nested():
            for owner_id in owner_ids:
                await session.execute(
                    text(
                        "INSERT INTO lifelink_user_notifications "
                        "(id, recipient_user_id, event_type, event_key, request_id, conversation_id) "
                        "VALUES (:id, :recipient_user_id, :event_type, :event_key, :request_id, :conversation_id) "
                        "ON CONFLICT (recipient_user_id, event_type, event_key) DO NOTHING"
                    ),
                    {
                        "id": f"{event_type}:{event_key}",
                        "recipient_user_id": owner_id,
                        "event_type": event_type,
                        "event_key": event_key,
                        "request_id": request_id,
                        "conversation_id": conversation_id,
                    },
                )
        await session.commit()
    except Exception:
        logger.exception("Unable to persist durable user notification inbox rows")


async def _send_and_record_fcm(
    session: AsyncSession,
    *,
    event_type: str,
    event_key: str,
    recipients: list[tuple[str, str]],
    title: str,
    body: str,
    data: dict[str, str],
) -> None:
    """Persist inbox rows first, then attempt best-effort high-priority device delivery."""
    event_key = str(event_key)
    if len(event_key) > 160:
        event_key = hashlib.sha256(event_key.encode("utf-8")).hexdigest()
    event_data = {**data, "event_id": f"{event_type}:{event_key}"}
    await _persist_user_notifications(
        session,
        event_type=event_type,
        event_key=event_key,
        recipients=recipients,
        request_id=event_data.get("request_id"),
        conversation_id=event_data.get("conversation_id"),
    )
    outcomes = await send_push_safely(recipients, title, body, event_data)
    outcomes = outcomes or []
    await _clear_unregistered_fcm_tokens(session, recipients, outcomes)
    await _persist_fcm_delivery_outcomes(
        session, event_type=event_type, event_key=event_key, outcomes=outcomes
    )



def _fcm_notification_should_retry(notification: dict[str, object]) -> bool:
    """Do not deliver a delayed push after the recipient has read the inbox item."""
    return notification.get("read_at") is None


def _fcm_retry_notification_copy(event_type: str) -> tuple[str, str] | None:
    """Return generic copy; notification bodies and chat text never enter the retry ledger."""
    return {
        "contact_request": ("New donor request", "Open LifeLink to review the request."),
        "donor_response": ("Donor response received", "Open LifeLink to view the update."),
        "location_share": ("Location shared", "Open LifeLink to view the shared location."),
        "message": ("New message", "Open LifeLink to view the conversation."),
        "contact_share": ("Contact shared", "Open LifeLink to view the shared contact."),
    }.get(event_type)


async def _mark_fcm_retry_permanent(session: AsyncSession, delivery_id: int, error_code: str) -> None:
    await session.execute(
        text(
            "UPDATE lifelink_push_delivery_outcomes SET state = 'permanent_failure', "
            "error_code = :error_code, next_attempt_at = NULL, claimed_until = NULL, "
            "updated_at = now() WHERE delivery_id = :delivery_id "
            "AND state = 'transient_failure'"
        ),
        {"delivery_id": delivery_id, "error_code": error_code},
    )
    await session.commit()


async def _retry_mobile_fcm_deliveries_forever() -> None:
    """Retry transient mobile FCM failures with leases, bounded batches and backoff."""
    try:
        configured_interval = float(os.getenv("LIFELINK_FCM_RETRY_SWEEP_SECONDS", "15"))
        if not math.isfinite(configured_interval):
            raise ValueError("FCM retry interval must be finite")
        interval = min(300.0, max(5.0, configured_interval))
    except (ValueError, OverflowError):
        logger.warning("LIFELINK_FCM_RETRY_SWEEP_SECONDS is invalid; using 15 seconds")
        interval = 15.0

    claim_sql = text(
        "WITH due AS ("
        "SELECT delivery_id FROM lifelink_push_delivery_outcomes "
        "WHERE state = 'transient_failure' AND attempt_count < 6 "
        "AND next_attempt_at IS NOT NULL AND next_attempt_at <= now() "
        "AND (claimed_until IS NULL OR claimed_until < now()) "
        "ORDER BY next_attempt_at, delivery_id FOR UPDATE SKIP LOCKED LIMIT :batch_size"
        ") UPDATE lifelink_push_delivery_outcomes AS delivery "
        "SET claimed_until = now() + interval '180 seconds', updated_at = now() "
        "FROM due WHERE delivery.delivery_id = due.delivery_id "
        "RETURNING delivery.delivery_id, delivery.event_type, delivery.event_key, "
        "delivery.recipient_user_id, delivery.attempt_count"
    )
    event_sql = text(
        "SELECT notification.event_type, notification.event_key, notification.request_id, "
        "notification.conversation_id, notification.read_at, profile.fcm_token "
        "FROM lifelink_user_notifications AS notification "
        "LEFT JOIN lifelink_profiles AS profile "
        "ON profile.user_id = notification.recipient_user_id "
        "WHERE notification.recipient_user_id = :recipient_user_id "
        "AND notification.event_type = :event_type AND notification.event_key = :event_key"
    )

    while True:
        try:
            async with AsyncSessionLocal() as claim_session:
                claimed_result = await claim_session.execute(claim_sql, {"batch_size": 5})
                claimed = claimed_result.mappings().all()
                # Commit leases before any network call; SKIP LOCKED prevents
                # concurrent API instances from claiming the same delivery.
                await claim_session.commit()

            for delivery in claimed:
                delivery_id = int(delivery["delivery_id"])
                recipient_id = str(delivery["recipient_user_id"])
                event_type = str(delivery["event_type"])
                event_key = str(delivery["event_key"])
                try:
                    async with AsyncSessionLocal() as read_session:
                        event_result = await read_session.execute(
                            event_sql,
                            {
                                "recipient_user_id": recipient_id,
                                "event_type": event_type,
                                "event_key": event_key,
                            },
                        )
                        notification = event_result.mappings().first()
                        await read_session.commit()

                    if not notification:
                        async with AsyncSessionLocal() as failure_session:
                            await _mark_fcm_retry_permanent(
                                failure_session, delivery_id, "inbox_event_missing"
                            )
                        continue

                    if not _fcm_notification_should_retry(notification):
                        async with AsyncSessionLocal() as read_failure_session:
                            await _mark_fcm_retry_permanent(
                                read_failure_session, delivery_id, "notification_already_read"
                            )
                        continue

                    copy = _fcm_retry_notification_copy(event_type)
                    token = notification.get("fcm_token")
                    if not copy or not isinstance(token, str) or not token.strip():
                        async with AsyncSessionLocal() as failure_session:
                            await _mark_fcm_retry_permanent(
                                failure_session, delivery_id, "no_active_registration"
                            )
                        continue

                    title, body = copy
                    data = {
                        "type": event_type,
                        "event_id": f"{event_type}:{event_key}",
                    }
                    if notification.get("request_id"):
                        data["request_id"] = str(notification["request_id"])
                    if notification.get("conversation_id"):
                        data["conversation_id"] = str(notification["conversation_id"])

                    recipients = [(recipient_id, token)]
                    outcomes = await send_push_safely(
                        recipients, title, body, data
                    )
                    if not outcomes:
                        outcomes = [
                            PushDeliveryResult(
                                recipient_id,
                                "transient_failure",
                                error_code="empty_delivery_result",
                            )
                        ]

                    async with AsyncSessionLocal() as persist_session:
                        await _clear_unregistered_fcm_tokens(
                            persist_session, recipients, outcomes
                        )
                        await _persist_fcm_delivery_outcomes(
                            persist_session,
                            event_type=event_type,
                            event_key=event_key,
                            outcomes=outcomes,
                        )
                except asyncio.CancelledError:
                    raise
                except Exception:
                    # Leave the lease to expire if persistence itself failed;
                    # this avoids immediately duplicating a possibly accepted send.
                    logger.exception("Mobile FCM retry attempt failed")

        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("Mobile FCM retry sweep failed")
        await asyncio.sleep(interval)


async def _push_recipient_for_user(session: AsyncSession, user_id: str) -> list[tuple[str, str]]:
    if not user_id:
        return []
    token = await session.scalar(select(LifeLinkProfile.fcm_token).where(LifeLinkProfile.user_id == user_id))
    return [(user_id, token or "")]


async def _conversation_recipient(
    session: AsyncSession, conversation: Conversation, sender_id: str
) -> list[tuple[str, str]]:
    """The other participant of a conversation, for a chat/contact-share push.

    ``conversation.donor_id`` is the donor row id, so it is resolved to the
    owning user id before looking up a push token.
    """
    donor = await session.get(DonorRow, conversation.donor_id)
    donor_user_id = (donor.user_id if donor and donor.user_id else conversation.donor_id)
    # ``open_conversation`` accepts either the donor row id or the owning user id
    # as the donor's identity, so both must be recognized here. Otherwise a donor
    # sending a message would be treated as the requester and the push would go
    # to the donor's own token instead of the requester.
    if sender_id == conversation.requester_id:
        recipient = donor_user_id
    elif sender_id in {donor_user_id, conversation.donor_id}:
        recipient = conversation.requester_id
    else:
        recipient = donor_user_id
    if not recipient or recipient == sender_id:
        return []
    return await _push_recipient_for_user(session, recipient)


class UserNotificationOut(BaseModel):
    id: str
    event_type: str
    request_id: str | None = None
    conversation_id: str | None = None
    created_at_epoch_millis: int
    is_read: bool


class ProfileIn(BaseModel):
    # Capabilities are output-only; legacy client payloads are ignored by Pydantic.
    role: str = Field(pattern="^(requester|donor)$")
    display_name: str = Field(min_length=2, max_length=160)


class ProfileOut(BaseModel):
    user_id: str
    email: str
    role: str
    display_name: str | None = None
    can_request: bool = True
    can_donate: bool = False


async def _require_profile_capability(
    session: AsyncSession,
    user_id: str,
    capability: str,
    *,
    detail: str,
) -> None:
    """Enforce persisted account capability flags without trusting client profile sync.

    Accounts predating the profile table retain the historical default behavior;
    once a profile exists, a disabled capability is authoritative.
    """
    if capability not in {"can_request", "can_donate"}:
        raise ValueError("unsupported_profile_capability")
    profile = await session.scalar(
        select(LifeLinkProfile)
        .where(LifeLinkProfile.user_id == user_id)
        .with_for_update()
        .execution_options(populate_existing=True)
    )
    if profile is not None and (
        not bool(getattr(profile, capability))
        or (capability == "can_donate" and profile.donor_access_restricted)
    ):
        raise HTTPException(status_code=403, detail=detail)


async def _require_donor_enrollment_allowed(
    session: AsyncSession,
    user_id: str,
) -> None:
    """Reject self-service enrollment when an administrator has restricted it."""
    profile = await session.scalar(
        select(LifeLinkProfile)
        .where(LifeLinkProfile.user_id == user_id)
        .with_for_update()
        .execution_options(populate_existing=True)
    )
    if profile is not None and profile.donor_access_restricted:
        raise HTTPException(
            status_code=403,
            detail="Donor participation is disabled by an administrator",
        )



class PushTokenIn(BaseModel):
    token: str = Field(min_length=1, max_length=4096)
    platform: str = Field(default="android", pattern="^android$")


class RequesterContactOut(BaseModel):
    donor_id: str
    display_name: str
    status: str
    accepted_at: datetime | None = None
    contact_shared_at: datetime | None = None
    updated_at: datetime | None = None
    contact_email: str | None = None


class ContactStatusUpdateIn(BaseModel):
    status: str = Field(pattern="^(contact_shared|meeting_arranged|fulfilled|cancelled)$")


class ContactModerationIn(BaseModel):
    reason: str = Field(default="", max_length=500)


class ContactModerationOut(BaseModel):
    request_id: str
    donor_id: str
    action: str
    accepted: bool = True


@app.put("/v1/profile", response_model=ProfileOut)
async def upsert_profile(
    payload: ProfileIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    # An unverified account must never be persisted or served as a real profile.
    require_verified_email(principal)
    display_name = payload.display_name.strip()
    if len(display_name) < 2:
        raise HTTPException(status_code=422, detail="Full name is required (at least 2 characters)")
    await enforce_rate_limit(f"profile-upsert:{principal.subject}", 20, 300)
    row = await session.get(LifeLinkProfile, principal.subject)
    is_new_profile = row is None
    if is_new_profile:
        row = LifeLinkProfile(
            user_id=principal.subject,
            email=principal.email or "",
            role=LifeLinkRoleEnum(payload.role),
            # Capabilities are server-managed. New accounts start as request-capable;
            # donor capability is granted only by the explicit donor opt-in flow.
            can_request=True,
            can_donate=False,
            display_name=display_name,
        )
        session.add(row)
        changed_fields = ["email", "role", "display_name"]
    else:
        before = {
            "email": row.email,
            "role": enum_value(row.role),
            "display_name": row.display_name,
        }
        row.email = principal.email or row.email
        # Role remains a display preference for older clients; it grants no permissions.
        # Never accept capability changes from profile sync payloads.
        row.role = LifeLinkRoleEnum(payload.role)
        row.display_name = display_name
        after = {
            "email": row.email,
            "role": enum_value(row.role),
            "display_name": row.display_name,
        }
        changed_fields = [field for field, value in after.items() if before[field] != value]
    # Keep the audit event in the same transaction as the profile mutation.
    # Store field names only: never copy email or display-name values to audit.
    if is_new_profile or changed_fields:
        session.add(
            AuditEvent(
                id=f"audit_{uuid4().hex}",
                actor_id=principal.subject,
                action="profile.created" if is_new_profile else "profile.updated",
                event_metadata={"changed_fields": changed_fields},
            )
        )
    await session.commit()
    return ProfileOut(
        user_id=row.user_id,
        email=row.email,
        role=row.role.value,
        display_name=row.display_name,
        can_request=row.can_request,
        can_donate=row.can_donate,
    )


@app.get("/v1/notifications", response_model=list[UserNotificationOut])
async def list_user_notifications(
    limit: int = 50,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Return only the authenticated account's durable notification history."""
    bounded_limit = min(max(limit, 1), 100)
    result = await session.execute(
        text(
            "SELECT id, event_type, request_id, conversation_id, "
            "(EXTRACT(EPOCH FROM created_at) * 1000)::bigint AS created_at_epoch_millis, "
            "(read_at IS NOT NULL) AS is_read "
            "FROM lifelink_user_notifications "
            "WHERE recipient_user_id = :recipient_user_id "
            "ORDER BY created_at DESC, id DESC LIMIT :limit"
        ),
        {"recipient_user_id": principal.subject, "limit": bounded_limit},
    )
    return [UserNotificationOut(**dict(row)) for row in result.mappings().all()]


@app.patch("/v1/notifications/{notification_id}/read")
async def mark_user_notification_read(
    notification_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Mark a notification read only when it belongs to the authenticated account."""
    if not notification_id or len(notification_id) > 224:
        raise HTTPException(status_code=404, detail="Notification not found")
    result = await session.execute(
        text(
            "UPDATE lifelink_user_notifications "
            "SET read_at = COALESCE(read_at, now()) "
            "WHERE id = :id AND recipient_user_id = :recipient_user_id "
            "RETURNING id"
        ),
        {"id": notification_id, "recipient_user_id": principal.subject},
    )
    if result.first() is None:
        raise HTTPException(status_code=404, detail="Notification not found")
    await session.commit()
    return {"updated": True}


@app.post("/v1/notifications/read-all")
async def mark_all_user_notifications_read(
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Mark only the authenticated account's unread notifications as read."""
    result = await session.execute(
        text(
            "UPDATE lifelink_user_notifications SET read_at = now() "
            "WHERE recipient_user_id = :recipient_user_id AND read_at IS NULL"
        ),
        {"recipient_user_id": principal.subject},
    )
    updated = max(0, int(result.rowcount or 0))
    await session.commit()
    return {"updated": updated}


@app.get("/v1/profile", response_model=ProfileOut)
async def get_profile(
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    require_verified_email(principal)
    row = await session.get(LifeLinkProfile, principal.subject)
    if row is None:
        raise HTTPException(status_code=404, detail="Profile not found")
    return ProfileOut(
        user_id=row.user_id,
        email=row.email,
        role=row.role.value,
        display_name=row.display_name,
        can_request=row.can_request,
        can_donate=row.can_donate,
    )


@app.put("/v1/push-token", status_code=204)
async def register_push_token(
    payload: PushTokenIn,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
    x_correlation_id: str | None = Header(default=None),
):
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    row = await session.get(LifeLinkProfile, principal.subject)
    if row is None:
        raise HTTPException(status_code=404, detail="Profile not found")
    action = "api.updated.push_token" if row.fcm_token else "api.added.push_token"
    row.fcm_token = payload.token
    await _write_audit(
        session,
        principal.subject,
        action,
        request=request,
        session_id=principal.session_id,
        correlation_id=_correlation_id(x_correlation_id),
        metadata={"description": "Push notification token registered"},
    )
    await session.commit()


@app.delete("/v1/push-token", status_code=204)
async def unregister_push_token(
    request: Request,
    payload: PushTokenIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Revoke the authenticated account FCM registration without exposing the token."""
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    row = await session.get(LifeLinkProfile, principal.subject)
    if row is None or not row.fcm_token or row.fcm_token != payload.token:
        return Response(status_code=204)
    row.fcm_token = None
    await _write_audit(
        session,
        principal.subject,
        "api.deleted.push_token",
        request=request,
        session_id=principal.session_id,
        metadata={"description": "Push notification token registration revoked"},
    )
    await session.commit()
    return Response(status_code=204)

@app.get("/health")
async def health() -> dict[str, str]:
    """Liveness probe: the process is up and serving."""
    return {"status": "ok", "service": "lifelink-matching-postgres"}


@app.get("/v1/health-facilities/nearby", response_model=NearbyFacilitiesOut)
async def nearby_health_facilities(
    latitude: float,
    longitude: float,
    radius_km: float = 10.0,
    limit: int = 20,
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Find nearby hospitals and clinics from OpenStreetMap via Overpass.

    Results are discovery aids only. The app must not treat an OSM facility as
    clinically verified, and request submission continues to support an
    approximate requester location when no facility is selected.
    """
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    require_verified_email(principal)
    validate_nearby_query(latitude, longitude, radius_km, limit)
    await enforce_rate_limit(f"nearby-facilities:{principal.subject}", 20, 300)
    return await nearby_facilities(latitude, longitude, radius_km, limit)


@app.get("/health/ready")
async def health_ready(session: AsyncSession = Depends(get_db_session)) -> JSONResponse:
    """Readiness probe: the process can actually serve traffic.

    Verifies the database answers a trivial query. Returns 503 when it does
    not, so a load balancer stops routing to a broken instance instead of
    keeping it in rotation behind a shallow 200.
    """
    try:
        await session.execute(text("SELECT 1"))
    except Exception:
        return JSONResponse(
            status_code=503,
            content={"status": "unavailable", "service": "lifelink-matching-postgres", "database": "unreachable"},
        )
    return JSONResponse(
        status_code=200,
        content={"status": "ok", "service": "lifelink-matching-postgres", "database": "ok"},
    )


@app.get("/auth/confirmed", response_class=HTMLResponse)
async def auth_confirmed() -> str:
    """Landing page for Supabase email confirmation links."""
    return """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>LifeLink email confirmed</title>
<style>body{font-family:system-ui,sans-serif;margin:0;padding:3rem 1.5rem;background:#fff8f8;color:#241a1c}main{max-width:30rem;margin:auto;background:#fff;padding:2rem;border-radius:1rem;box-shadow:0 8px 30px #3b171714}h1{color:#bd123f}p{line-height:1.6}strong{color:#8b1232}.open{display:block;margin-top:1.5rem;padding:1rem;text-align:center;border-radius:.75rem;background:#bd123f;color:#fff;text-decoration:none;font-weight:700}</style>
</head><body><main><h1>Email confirmed</h1>
<p>Your LifeLink account email has been confirmed.</p>
<p>Open LifeLink to finish account authentication, or choose <strong>Sign in</strong> using the email and password you registered with.</p>
<a id="open-app" class="open" href="lifelink://auth/confirm">Open LifeLink</a>
</main><script>const target=document.getElementById('open-app');const recovery=new URLSearchParams(window.location.search).get('type')==='recovery';const path=recovery?'/recovery':'/confirm';target.href='lifelink://auth'+path+window.location.search+window.location.hash;</script></body></html>"""


def _same_emergency_request_intent(
    incoming: EmergencyRequestIn,
    stored: EmergencyRequestIn,
) -> bool:
    """Compare fields durably persisted for an idempotent request.

    Display-only facility labels/area/verification are intentionally excluded:
    they can be hydrated from mutable facility data and are not stored as
    requester-supplied values. Coordinates and precision are included.
    Location source is diagnostic metadata and intentionally excluded, so an
    idempotent retry from a newer client cannot conflict over attribution.
    """
    def persisted_intent(payload: EmergencyRequestIn) -> tuple:
        location = payload.location
        return (
            payload.requester_id,
            payload.blood_type.value,
            payload.units,
            payload.urgency.value,
            payload.response_deadline,
            location.facility_id,
            float(location.latitude),
            float(location.longitude),
            location.precision_meters,
            payload.contact_method.value,
            payload.note,
            payload.genuine_request_confirmed,
            payload.sharing_consent_confirmed,
            payload.ai_matching_enabled,
        )

    return persisted_intent(incoming) == persisted_intent(stored)


@app.post("/v1/emergency-requests", response_model=EmergencyRequestOut | ManualFallbackOut, status_code=201)
async def create_emergency_request_postgres(
    payload: EmergencyRequestIn,
    idempotency_header: Annotated[str | None, Header(alias="Idempotency-Key")] = None,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    validate_business_rules(payload)
    if principal.subject != "development-user" and principal.subject != payload.requester_id:
        raise HTTPException(status_code=403, detail="requester_id must match the authenticated user")
    require_verified_email(principal)
    await _require_profile_capability(
        session, principal.subject, "can_request", detail="Requesting is disabled for this account"
    )
    requester_id = payload.requester_id
    await enforce_rate_limit(f"request-create:{principal.subject}", 5, 300)
    if idempotency_header and idempotency_header != payload.idempotency_key:
        raise HTTPException(status_code=400, detail="Idempotency-Key header must match payload.idempotency_key.")

    # Android drafts can outlive a facility seed or migration. Preserve the
    # coordinates but clear an unknown facility foreign key instead of failing
    # the entire request on the hosted database.
    facility_id = payload.location.facility_id
    if facility_id:
        facility = await session.scalar(select(Facility).where(Facility.id == facility_id))
        if facility is None:
            logger.warning("Unknown facility_id=%s; using approximate location", facility_id)
            payload = payload.model_copy(update={
                "location": payload.location.model_copy(update={"facility_id": None, "verified": False})
            })

    # Serialize creates for the same key across API workers. The
    # transaction-scoped advisory lock is released automatically on commit or
    # rollback, so the following lookup and insert behave as one check-and-act
    # operation even when two retries arrive at the same time.
    await session.execute(
        text("SELECT pg_advisory_xact_lock(hashtextextended(:lock_key, 0))"),
        {"lock_key": f"lifelink:emergency-request:{payload.idempotency_key}"},
    )
    store = SqlAlchemyRequestStore(session)
    existing = await store.get_by_idempotency_key_async(payload.idempotency_key)
    if existing:
        if not _same_emergency_request_intent(payload, existing.payload):
            raise HTTPException(
                status_code=422,
                detail="Idempotency key was already used for a different emergency request.",
            )
        return EmergencyRequestOut(
            request_id=existing.request_id,
            status=existing.status,
            created_at=existing.created_at,
            expires_at=existing.expires_at,
            matches=existing.matches,
            matching_version=(
                "v1-explainable-weighted" if existing.payload.ai_matching_enabled else "v1-distance-only"
            ),
            # Matches are candidates for requester review, not notifications.
            # Replaying a completed create must report zero new side effects.
            notifications_created=0,
        )

    # Idempotency locks protect retries of one key; this separate requester lock
    # serializes distinct request intents from the same account across API workers.
    await session.execute(
        text("SELECT pg_advisory_xact_lock(hashtextextended(:lock_key, 0))"),
        {"lock_key": f"lifelink:requester-active-request:{requester_id}"},
    )
    now = datetime.now(timezone.utc)

    # Expire overdue requests under the same transaction and lock before
    # enforcing the one-active-request rule. Keep the lock until the new request
    # and its audit event commit, so a concurrent create cannot slip between
    # expiry and insertion.
    expired_result = await session.execute(
        update(EmergencyRequestRow)
        .where(
            EmergencyRequestRow.requester_id == requester_id,
            EmergencyRequestRow.status.in_(
                [RequestStatusEnum(value) for value in ACTIVE_REQUEST_STATUSES]
            ),
            EmergencyRequestRow.response_deadline <= now,
        )
        .values(status=RequestStatusEnum.EXPIRED, updated_at=now)
        .returning(EmergencyRequestRow.id)
    )
    expired_request_ids = list(expired_result.scalars().all())
    if expired_request_ids:
        await store.close_expired_request_children_async(expired_request_ids, now)

    active_request_id = await session.scalar(
        select(EmergencyRequestRow.id)
        .where(
            EmergencyRequestRow.requester_id == requester_id,
            EmergencyRequestRow.status.in_(
                [RequestStatusEnum(value) for value in ACTIVE_REQUEST_STATUSES]
            ),
            EmergencyRequestRow.response_deadline > now,
        )
        .order_by(EmergencyRequestRow.created_at.desc())
        .limit(1)
        .with_for_update()
    )
    if active_request_id is not None:
        raise HTTPException(
            status_code=409,
            detail=(
                "active_request_exists: You already have an active blood request. "
                "Manage or close it before creating another."
            ),
        )

    request_id = f"req_{uuid4().hex}"
    donor_repository = SqlAlchemyDonorRepository(session)
    donors = await donor_repository.list_active_donors(excluded_user_id=principal.subject)
    matches = [
        scored
        for donor in donors
        if (scored := score_donor(payload, donor, now)) is not None
    ]
    if payload.ai_matching_enabled:
        matches.sort(key=lambda item: (-item.score, item.estimated_travel_minutes, item.distance_km))
        matching_version = "v1-explainable-weighted"
    else:
        matches.sort(key=lambda item: (item.distance_km, item.estimated_travel_minutes, -item.score))
        matching_version = "v1-distance-only"
    matches = matches[:10]

    if payload.blood_type.value == "UNKNOWN":
        await create_request_record(
            session=session,
            payload=payload,
            matches=[],
            request_id=request_id,
            status=RequestStatus.MANUAL_BROADCAST,
            audit_actor_id=principal.subject,
        )
        return ManualFallbackOut(
            request_id=request_id,
            reason="Blood type must be verified by a blood-bank professional before automatic eligibility matching.",
            eligible_audience_filter={"verification": "verified", "status": "manual_review"},
        )

    record = await create_request_record(
        session=session,
        payload=payload,
        matches=matches,
        request_id=request_id,
        status=RequestStatus.AWAITING_RESPONSES,
        audit_actor_id=principal.subject,
    )
    # Submitting a request must NOT broadcast it. Matches are computed and stored
    # so the requester can review them, but no donor is notified here. Donors are
    # notified only when the requester explicitly contacts selected donors via
    # POST /v1/emergency-requests/{request_id}/contact.
    return EmergencyRequestOut(
        request_id=record.request_id,
        status=record.status,
        created_at=record.created_at,
        expires_at=record.expires_at,
        matches=record.matches,
        matching_version=matching_version,
        notifications_created=0,
    )


@app.post("/v1/emergency-requests/{request_id}/contact", response_model=ContactSelectedDonorsOut)
async def contact_selected_donors_postgres(
    request_id: str,
    payload: ContactSelectedDonorsIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    store = SqlAlchemyRequestStore(session)
    record = await store.get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if principal.subject != "development-user" and principal.subject != record.payload.requester_id:
        raise HTTPException(status_code=403, detail="Not allowed to contact donors for this request")
    if principal.subject in payload.donor_ids:
        raise HTTPException(status_code=403, detail="You cannot contact your own donor profile")
    await _require_profile_capability(
        session, principal.subject, "can_request", detail="Requesting is disabled for this account"
    )
    donor_capabilities = list((await session.execute(
        select(
            DonorRow.id,
            LifeLinkProfile.can_donate,
            LifeLinkProfile.donor_access_restricted,
        )
        .join(
            LifeLinkProfile,
            LifeLinkProfile.user_id == func.coalesce(DonorRow.user_id, DonorRow.id),
        )
        .where(DonorRow.id.in_(payload.donor_ids))
        .order_by(LifeLinkProfile.user_id)
        .with_for_update(of=LifeLinkProfile)
    )).all())
    disabled_donors = [
        donor_id
        for donor_id, can_donate, donor_access_restricted in donor_capabilities
        if not can_donate or donor_access_restricted
    ]
    if disabled_donors:
        raise HTTPException(
            status_code=409,
            detail="One or more selected donors are no longer eligible for contact",
        )
    await enforce_rate_limit(f"contact-request:{principal.subject}", 20, 300)
    try:
        _, newly_contacted, donors_to_notify = await store.contact_selected_donors_async(
            request_id, payload.donor_ids, audit_actor_id=principal.subject
        )
    except KeyError:
        raise HTTPException(status_code=404, detail="Request not found") from None
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    if donors_to_notify:
        await _send_and_record_fcm(
            session,
            event_type="contact_request",
            event_key=request_id,
            recipients=await _push_recipients_for_donors(session, donors_to_notify),
            title="LifeLink contact request",
            body="A requester selected you for contact. Open LifeLink to review the request.",
            data={"type": "contact_request", "request_id": request_id},
        )
    return ContactSelectedDonorsOut(request_id=request_id, donor_ids=newly_contacted)


@app.get("/v1/emergency-requests/{request_id}/contacts", response_model=list[RequesterContactOut])
async def requester_contacts_postgres(
    request_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    store = SqlAlchemyRequestStore(session)
    record = await store.get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if principal.subject != "development-user" and principal.subject != record.payload.requester_id:
        raise HTTPException(status_code=403, detail="Not allowed to view contacts for this request")
    contacts = await store.requester_contacts_async(request_id, record.payload.requester_id)
    disclosed_email_count = sum(item["contact_email"] is not None for item in contacts)
    if disclosed_email_count:
        await store.record_audit_async(
            principal.subject,
            "requester_contact_details_viewed",
            request_id,
            metadata={"contact_email_count": disclosed_email_count},
        )
    return [RequesterContactOut(**item) for item in contacts]


@app.patch("/v1/emergency-requests/{request_id}/contacts/{donor_id}", response_model=RequesterContactOut)
async def update_requester_contact_status(
    request_id: str,
    donor_id: str,
    payload: ContactStatusUpdateIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    store = SqlAlchemyRequestStore(session)
    record = await store.get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if principal.subject != "development-user" and principal.subject != record.payload.requester_id:
        raise HTTPException(status_code=403, detail="Not allowed to update this contact")
    await enforce_rate_limit(f"contact-status:{principal.subject}", 30, 300)
    try:
        await store.update_contact_status_async(
            request_id,
            donor_id,
            record.payload.requester_id,
            payload.status,
            audit_actor_id=principal.subject,
        )
    except KeyError:
        raise HTTPException(status_code=404, detail="Contact not found") from None
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    contacts = await store.requester_contacts_async(request_id, record.payload.requester_id)
    return RequesterContactOut(**next(contact for contact in contacts if contact["donor_id"] == donor_id))


@app.post("/v1/emergency-requests/{request_id}/contacts/{donor_id}/report", response_model=ContactModerationOut)
async def report_requester_contact(
    request_id: str,
    donor_id: str,
    payload: ContactModerationIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    store = SqlAlchemyRequestStore(session)
    record = await store.get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if principal.subject != "development-user" and principal.subject != record.payload.requester_id:
        raise HTTPException(status_code=403, detail="Not allowed to report this contact")
    contacts = await store.requester_contacts_async(request_id, record.payload.requester_id)
    if not any(contact["donor_id"] == donor_id for contact in contacts):
        raise HTTPException(status_code=404, detail="Contact not found")
    await enforce_rate_limit(f"contact-report:{principal.subject}", 10, 300)
    await store.record_audit_async(
        principal.subject,
        "contact_reported",
        request_id,
        donor_id,
        {"reason_provided": bool(payload.reason.strip())},
    )
    return ContactModerationOut(request_id=request_id, donor_id=donor_id, action="reported")


@app.post("/v1/emergency-requests/{request_id}/contacts/{donor_id}/block", response_model=ContactModerationOut)
async def block_requester_contact(
    request_id: str,
    donor_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    store = SqlAlchemyRequestStore(session)
    record = await store.get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if principal.subject != "development-user" and principal.subject != record.payload.requester_id:
        raise HTTPException(status_code=403, detail="Not allowed to block this contact")
    contacts = await store.requester_contacts_async(request_id, record.payload.requester_id)
    if not any(contact["donor_id"] == donor_id for contact in contacts):
        raise HTTPException(status_code=404, detail="Contact not found")
    await enforce_rate_limit(f"contact-block:{principal.subject}", 10, 300)
    await store.record_audit_async(principal.subject, "contact_blocked", request_id, donor_id)
    return ContactModerationOut(request_id=request_id, donor_id=donor_id, action="blocked")


@app.post("/v1/emergency-requests/{request_id}/manual-broadcast", response_model=ManualFallbackOut)
async def manual_broadcast_postgres(
    request_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    store = SqlAlchemyRequestStore(session)
    record = await store.get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if principal.subject != "development-user" and principal.subject != record.payload.requester_id:
        raise HTTPException(status_code=403, detail="Not allowed to broadcast this request")
    await _require_profile_capability(
        session, principal.subject, "can_request", detail="Requesting is disabled for this account"
    )
    await enforce_rate_limit(f"manual-broadcast:{principal.subject}", 5, 300)
    try:
        record = await store.set_manual_broadcast_async(request_id, audit_actor_id=principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Request not found") from None
    except ValueError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    return ManualFallbackOut(
        request_id=request_id,
        reason="Automatic ranking is unavailable or the request requires manual blood-bank review.",
        eligible_audience_filter={
            "blood_type": record.payload.blood_type.value,
            "verification": "verified",
            "area": record.payload.location.area,
        },
    )


@app.get("/v1/emergency-requests", response_model=list[RequestHistoryItemOut])
async def list_emergency_request_history(
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject == "development-user":
        return []
    store = SqlAlchemyRequestStore(session)
    records = await store.list_by_requester_async(principal.subject)
    items: list[RequestHistoryItemOut] = []
    for record in records:
        contacts = await store.requester_contacts_async(record.request_id, principal.subject)
        items.append(RequestHistoryItemOut(
            request_id=record.request_id,
            status=record.status,
            created_at=record.created_at,
            expires_at=record.expires_at,
            blood_type=record.payload.blood_type,
            units=record.payload.units,
            urgency=record.payload.urgency,
            facility_name=record.payload.location.facility_name,
            area=record.payload.location.area,
            notifications_created=len(record.matches),
            matches_responded=sum(
                1 for contact in contacts
                if contact["accepted_at"] is not None or contact["status"] == "declined"
            ),
            contact_statuses=[contact["status"] for contact in contacts],
        ))
    return items


@app.get("/v1/emergency-requests/{request_id}", response_model=EmergencyRequestStatusOut)
async def get_emergency_request_status(
    request_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    record = await SqlAlchemyRequestStore(session).get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if principal.subject != "development-user" and principal.subject != record.payload.requester_id:
        raise HTTPException(status_code=403, detail="Not allowed to view this request")
    store = SqlAlchemyRequestStore(session)
    contacts = await store.requester_contacts_async(request_id, record.payload.requester_id)
    return EmergencyRequestStatusOut(
        request_id=record.request_id,
        status=record.status,
        notifications_created=len(record.matches),
        matches_responded=sum(
            1 for contact in contacts
            if contact["accepted_at"] is not None or contact["status"] == "declined"
        ),
        reason=(
            "Automatic matching is unavailable; manual review is required."
            if record.status == RequestStatus.MANUAL_BROADCAST
            else None
        ),
        matches=record.matches,
    )


@app.get("/v1/emergency-requests/{request_id}/editable", response_model=EmergencyRequestEditableOut)
async def get_editable_emergency_request(
    request_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Return private edit details only to the owner while the request is safely editable."""
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    require_verified_email(principal)
    store = SqlAlchemyRequestStore(session)
    record = await store.get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if record.payload.requester_id != principal.subject:
        raise HTTPException(status_code=403, detail="Not allowed to edit this request")
    row = await session.scalar(
        select(EmergencyRequestRow)
        .where(EmergencyRequestRow.id == request_id)
        .execution_options(populate_existing=True)
    )
    if row is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if row.response_deadline <= datetime.now(timezone.utc) or row.status not in {
        RequestStatusEnum.MATCHING,
        RequestStatusEnum.AWAITING_RESPONSES,
    }:
        raise HTTPException(status_code=409, detail="Only a pending request can be edited")
    contact_exists = await session.scalar(
        select(DonorContactRequest.id)
        .where(DonorContactRequest.request_id == request_id)
        .limit(1)
    )
    response_exists = await session.scalar(
        select(RequestMatchRow.id)
        .where(
            RequestMatchRow.request_id == request_id,
            RequestMatchRow.status.in_([
                MatchStatusEnum.NOTIFIED,
                MatchStatusEnum.CONSIDERING,
                MatchStatusEnum.CONFIRMED,
                MatchStatusEnum.DECLINED,
            ]),
        )
        .limit(1)
    )
    if contact_exists or response_exists:
        raise HTTPException(status_code=409, detail="This request can no longer be edited after donor contact or response")
    # The stored request was validated on creation. Do not re-run the
    # input-only future-deadline validator while serializing existing data.
    editable_payload = EmergencyRequestEditablePayloadOut.model_validate(
        record.payload.model_dump(exclude={"requester_id", "idempotency_key"})
    )
    if row.response_deadline <= datetime.now(timezone.utc):
        raise HTTPException(status_code=409, detail="Only a pending request can be edited")
    return EmergencyRequestEditableOut(
        request_id=request_id,
        status=record.status,
        payload=editable_payload,
    )


@app.patch("/v1/emergency-requests/{request_id}", response_model=EmergencyRequestOut | ManualFallbackOut)
async def edit_pending_emergency_request(
    request_id: str,
    payload: EmergencyRequestUpdateIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Edit an owned, still-pending request before any donor has been contacted or responded."""
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    require_verified_email(principal)
    await enforce_rate_limit(f"request-edit:{principal.subject}", 10, 300)

    store = SqlAlchemyRequestStore(session)
    existing = await store.get_by_id_async(request_id)
    if existing is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if existing.payload.requester_id != principal.subject:
        raise HTTPException(status_code=403, detail="Not allowed to edit this request")
    await _require_profile_capability(
        session, principal.subject, "can_request", detail="Requesting is disabled for this account"
    )

    row = await session.scalar(
        select(EmergencyRequestRow)
        .where(EmergencyRequestRow.id == request_id)
        .with_for_update()
        .execution_options(populate_existing=True)
    )
    if row is None:
        raise HTTPException(status_code=404, detail="Request not found")
    now = datetime.now(timezone.utc)
    if row.response_deadline <= now or row.status not in {
        RequestStatusEnum.MATCHING,
        RequestStatusEnum.AWAITING_RESPONSES,
    }:
        raise HTTPException(status_code=409, detail="Only a pending request can be edited")
    if row.requester_id != principal.subject:
        raise HTTPException(status_code=403, detail="Not allowed to edit this request")

    contact_exists = await session.scalar(
        select(DonorContactRequest.id)
        .where(DonorContactRequest.request_id == request_id)
        .limit(1)
    )
    response_exists = await session.scalar(
        select(RequestMatchRow.id)
        .where(
            RequestMatchRow.request_id == request_id,
            RequestMatchRow.status.in_([
                MatchStatusEnum.NOTIFIED,
                MatchStatusEnum.CONSIDERING,
                MatchStatusEnum.CONFIRMED,
                MatchStatusEnum.DECLINED,
            ]),
        )
        .limit(1)
    )
    if contact_exists or response_exists:
        raise HTTPException(
            status_code=409,
            detail="This request can no longer be edited because a donor has been contacted or has responded",
        )

    try:
        updated = EmergencyRequestIn(
            requester_id=principal.subject,
            **payload.model_dump(),
            idempotency_key=existing.payload.idempotency_key,
        )
        validate_business_rules(updated)
    except ValidationError as exc:
        raise HTTPException(status_code=422, detail=jsonable_encoder(exc.errors())) from exc
    if updated.location.facility_id:
        facility = await session.scalar(select(Facility).where(Facility.id == updated.location.facility_id))
        if facility is None:
            updated = updated.model_copy(update={
                "location": updated.location.model_copy(update={"facility_id": None, "verified": False})
            })

    donors = await SqlAlchemyDonorRepository(session).list_active_donors(excluded_user_id=principal.subject)
    matches = [
        scored for donor in donors
        if (scored := score_donor(updated, donor, now)) is not None
    ]
    if updated.ai_matching_enabled:
        matches.sort(key=lambda item: (-item.score, item.estimated_travel_minutes, item.distance_km))
    else:
        matches.sort(key=lambda item: (item.distance_km, item.estimated_travel_minutes, -item.score))
    matches = matches[:10]

    row.facility_id = updated.location.facility_id
    row.requester_latitude = Decimal(str(updated.location.latitude))
    row.requester_longitude = Decimal(str(updated.location.longitude))
    row.location_precision_meters = updated.location.precision_meters
    row.requester_location_source = updated.location.source
    row.blood_type = updated.blood_type.value
    row.units = updated.units
    row.urgency = updated.urgency.value
    row.response_deadline = updated.response_deadline
    row.contact_method = updated.contact_method.value
    row.note = updated.note
    row.genuine_request_confirmed = updated.genuine_request_confirmed
    row.sharing_consent_confirmed = updated.sharing_consent_confirmed
    row.matching_version = "v1-explainable-weighted" if updated.ai_matching_enabled else "v1-distance-only"
    row.status = (
        RequestStatusEnum.MANUAL_BROADCAST
        if updated.blood_type.value == "UNKNOWN"
        else RequestStatusEnum.AWAITING_RESPONSES
    )

    old_matches_result = await session.scalars(
        select(RequestMatchRow).where(RequestMatchRow.request_id == request_id)
    )
    old_matches = old_matches_result.all()
    old_by_donor = {match.donor_id: match for match in old_matches}
    for old_match in old_matches:
        old_match.status = MatchStatusEnum.WITHDRAWN
    if updated.blood_type.value != "UNKNOWN":
        for rank, match in enumerate(matches, start=1):
            prior = old_by_donor.get(match.donor_id)
            if prior is not None:
                # The request/donor pair is unique even for withdrawn history.
                # Reuse its uncontacted ranked row instead of inserting a duplicate.
                prior.rank = rank
                prior.score = Decimal(str(match.score))
                prior.distance_km = Decimal(str(match.distance_km))
                prior.estimated_travel_minutes = match.estimated_travel_minutes
                prior.status = MatchStatusEnum.RANKED
                prior.responded_at = None
                prior.notified_at = None
                prior.explanation = match.explanation.model_dump(mode="json")
                continue
            session.add(RequestMatchRow(
                id=f"match_{uuid4().hex}",
                request_id=request_id,
                donor_id=match.donor_id,
                rank=rank,
                score=Decimal(str(match.score)),
                distance_km=Decimal(str(match.distance_km)),
                estimated_travel_minutes=match.estimated_travel_minutes,
                status=MatchStatusEnum.RANKED,
                explanation=match.explanation.model_dump(mode="json"),
            ))
    session.add(AuditEvent(
        id=f"audit_{uuid4().hex}",
        actor_id=principal.subject,
        action="emergency_request_updated",
        request_id=request_id,
        event_metadata={"changed_fields": [
            "blood_type", "units", "urgency", "response_deadline", "location",
            "contact_method", "note", "genuine_request_confirmed",
            "sharing_consent_confirmed", "ai_matching_enabled",
        ]},
    ))
    await session.commit()
    record = await store.get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if updated.blood_type.value == "UNKNOWN":
        return ManualFallbackOut(
            request_id=request_id,
            reason="Blood type must be verified by a blood-bank professional before automatic eligibility matching.",
            eligible_audience_filter={"verification": "verified", "status": "manual_review"},
        )
    return EmergencyRequestOut(
        request_id=record.request_id,
        status=record.status,
        created_at=record.created_at,
        expires_at=record.expires_at,
        matches=record.matches,
        matching_version=row.matching_version,
        notifications_created=0,
    )


def _repost_deadline_for_urgency(
    urgency_value: str,
    requested_deadline: datetime,
    now: datetime,
) -> datetime:
    """Keep critical reposts within the two-hour business-rule window."""
    normalized_deadline = (
        requested_deadline
        if requested_deadline.tzinfo is not None
        else requested_deadline.replace(tzinfo=timezone.utc)
    )
    if urgency_value.lower() != "critical":
        return normalized_deadline
    critical_deadline = now + timedelta(hours=2)
    return (
        min(normalized_deadline, critical_deadline)
        if normalized_deadline > now
        else critical_deadline
    )


@app.post("/v1/emergency-requests/{request_id}/repost", response_model=EmergencyRequestOut | ManualFallbackOut, status_code=201)
async def repost_inactive_emergency_request(
    request_id: str,
    payload: EmergencyRequestRepostIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Create a fresh request from a cancelled/expired request with a new server-generated idempotency key."""
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    require_verified_email(principal)
    await _require_profile_capability(
        session, principal.subject, "can_request", detail="Requesting is disabled for this account"
    )
    await enforce_rate_limit(f"request-repost:{principal.subject}", 5, 300)

    store = SqlAlchemyRequestStore(session)
    previous = await store.get_by_id_async(request_id)
    if previous is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if previous.payload.requester_id != principal.subject:
        raise HTTPException(status_code=403, detail="Not allowed to repost this request")
    async def find_existing_repost():
        existing_request_id = await session.scalar(
            text(
                "SELECT request_row.id FROM audit_events repost_event "
                "JOIN emergency_requests request_row ON request_row.id::text = repost_event.request_id::text "
                "WHERE repost_event.actor_id = :actor_id "
                "AND repost_event.action = 'emergency_request_reposted' "
                "AND repost_event.metadata->>'source_request_id' = :source_request_id "
                "AND request_row.status::text = ANY(CAST(:active_statuses AS text[])) "
                "ORDER BY request_row.created_at DESC, repost_event.timestamp DESC LIMIT 1"
            ),
            {
                "actor_id": principal.subject,
                "source_request_id": request_id,
                "active_statuses": sorted(ACTIVE_REQUEST_STATUSES),
            },
        )
        if not existing_request_id:
            return None
        existing_record = await store.get_by_id_async(existing_request_id)
        if existing_record is None or existing_record.status.value not in ACTIVE_REQUEST_STATUSES:
            return None
        return existing_record

    async def repost_response(existing_record):
        if existing_record.payload.blood_type.value == "UNKNOWN":
            return ManualFallbackOut(
                request_id=existing_record.request_id,
                reason="Blood type must be verified by a blood-bank professional before automatic eligibility matching.",
                eligible_audience_filter={"verification": "verified", "status": "manual_review"},
            )
        return EmergencyRequestOut(
            request_id=existing_record.request_id,
            status=existing_record.status,
            created_at=existing_record.created_at,
            expires_at=existing_record.expires_at,
            matches=existing_record.matches,
            matching_version="v1-explainable-weighted" if existing_record.payload.ai_matching_enabled else "v1-distance-only",
            notifications_created=0,
        )

    existing_repost = await find_existing_repost()
    if existing_repost is not None:
        return await repost_response(existing_repost)
    old_row = await session.scalar(
        select(EmergencyRequestRow)
        .where(EmergencyRequestRow.id == request_id)
        .with_for_update()
        .execution_options(populate_existing=True)
    )
    if old_row is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if old_row.requester_id != principal.subject:
        raise HTTPException(status_code=403, detail="Not allowed to repost this request")
    if old_row.status not in {RequestStatusEnum.CANCELLED, RequestStatusEnum.EXPIRED}:
        raise HTTPException(status_code=409, detail="Only a cancelled or expired request can be reposted")

    await session.execute(
        text("SELECT pg_advisory_xact_lock(hashtextextended(:lock_key, 0))"),
        {"lock_key": f"lifelink:requester-active-request:{principal.subject}"},
    )
    existing_repost = await find_existing_repost()
    if existing_repost is not None:
        return await repost_response(existing_repost)
    now = datetime.now(timezone.utc)
    expired_result = await session.execute(
        update(EmergencyRequestRow)
        .where(
            EmergencyRequestRow.requester_id == principal.subject,
            EmergencyRequestRow.status.in_([RequestStatusEnum(value) for value in ACTIVE_REQUEST_STATUSES]),
            EmergencyRequestRow.response_deadline <= now,
        )
        .values(status=RequestStatusEnum.EXPIRED, updated_at=now)
        .returning(EmergencyRequestRow.id)
    )
    expired_ids = list(expired_result.scalars().all())
    if expired_ids:
        await store.close_expired_request_children_async(expired_ids, now)
    active_id = await session.scalar(
        select(EmergencyRequestRow.id)
        .where(
            EmergencyRequestRow.requester_id == principal.subject,
            EmergencyRequestRow.status.in_([RequestStatusEnum(value) for value in ACTIVE_REQUEST_STATUSES]),
            EmergencyRequestRow.response_deadline > now,
        )
        .limit(1)
        .with_for_update()
    )
    if active_id is not None:
        raise HTTPException(status_code=409, detail="active_request_exists: Close your active request before reposting")

    copied = previous.payload.model_dump(mode="json")
    requested_deadline = _repost_deadline_for_urgency(
        previous.payload.urgency.value,
        payload.response_deadline,
        now,
    )
    copied["response_deadline"] = requested_deadline.isoformat()
    copied["idempotency_key"] = uuid4().hex
    try:
        reposted = EmergencyRequestIn.model_validate(copied)
        validate_business_rules(reposted)
    except ValidationError as exc:
        raise HTTPException(status_code=422, detail=jsonable_encoder(exc.errors())) from exc
    if reposted.location.facility_id:
        facility = await session.scalar(select(Facility).where(Facility.id == reposted.location.facility_id))
        if facility is None:
            reposted = reposted.model_copy(update={
                "location": reposted.location.model_copy(update={"facility_id": None, "verified": False})
            })
    donors = await SqlAlchemyDonorRepository(session).list_active_donors(excluded_user_id=principal.subject)
    matches = [
        scored for donor in donors
        if (scored := score_donor(reposted, donor, now)) is not None
    ]
    if reposted.ai_matching_enabled:
        matches.sort(key=lambda item: (-item.score, item.estimated_travel_minutes, item.distance_km))
    else:
        matches.sort(key=lambda item: (item.distance_km, item.estimated_travel_minutes, -item.score))
    matches = matches[:10]
    new_id = f"req_{uuid4().hex}"
    new_status = (
        RequestStatus.MANUAL_BROADCAST
        if reposted.blood_type.value == "UNKNOWN"
        else RequestStatus.AWAITING_RESPONSES
    )
    session.add(AuditEvent(
        id=f"audit_{uuid4().hex}",
        actor_id=principal.subject,
        action="emergency_request_reposted",
        request_id=new_id,
        event_metadata={"source_request_id": request_id, "source_status": old_row.status.value},
    ))
    record = await create_request_record(
        session=session,
        payload=reposted,
        matches=[] if reposted.blood_type.value == "UNKNOWN" else matches,
        request_id=new_id,
        status=new_status,
        audit_actor_id=principal.subject,
    )
    if reposted.blood_type.value == "UNKNOWN":
        return ManualFallbackOut(
            request_id=new_id,
            reason="Blood type must be verified by a blood-bank professional before automatic eligibility matching.",
            eligible_audience_filter={"verification": "verified", "status": "manual_review"},
        )
    return EmergencyRequestOut(
        request_id=record.request_id,
        status=record.status,
        created_at=record.created_at,
        expires_at=record.expires_at,
        matches=record.matches,
        matching_version="v1-explainable-weighted" if reposted.ai_matching_enabled else "v1-distance-only",
        notifications_created=0,
    )


@app.post("/v1/emergency-requests/{request_id}/cancel", response_model=RequestActionOut)
async def cancel_emergency_request(
    request_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    store = SqlAlchemyRequestStore(session)
    record = await store.get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if principal.subject != "development-user" and principal.subject != record.payload.requester_id:
        raise HTTPException(status_code=403, detail="Not allowed to cancel this request")
    try:
        record = await store.set_cancelled_async(request_id, audit_actor_id=principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Request not found") from None
    except ValueError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    return RequestActionOut(
        request_id=record.request_id,
        status=record.status,
        reason="Cancelled by coordinator",
    )


@app.post("/v1/emergency-requests/{request_id}/fulfill", response_model=RequestActionOut)
async def fulfill_emergency_request(
    request_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    store = SqlAlchemyRequestStore(session)
    record = await store.get_by_id_async(request_id)
    if record is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if principal.subject != "development-user" and principal.subject != record.payload.requester_id:
        raise HTTPException(status_code=403, detail="Not allowed to fulfill this request")
    try:
        record = await store.set_fulfilled_async(request_id, audit_actor_id=principal.subject)
    except ValueError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    return RequestActionOut(request_id=record.request_id, status=record.status, reason="Marked fulfilled by requester")


# ---------------------------------------------------------------------------
# Separate donor-profile flow: opt in to donating after account creation.
#
# The account identity always comes from the authenticated principal, so a
# caller can only ever read or write their own donor profile. Matching is
# delegated to the existing engine; a profile is only matchable when it is
# verified AND available (see donor_profile_repositories.effective_available).
# ---------------------------------------------------------------------------


@app.put("/v1/donor-profile", response_model=DonorProfileMeOut)
async def upsert_donor_profile(
    payload: DonorProfileUpsertIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    require_verified_email(principal)
    if payload.blood_type.value == "UNKNOWN":
        raise HTTPException(status_code=400, detail="Select a confirmed blood type before becoming a donor")
    await enforce_rate_limit(f"donor-profile-upsert:{principal.subject}", 20, 300)
    try:
        await _require_donor_enrollment_allowed(session, principal.subject)
        profile = await session.get(LifeLinkProfile, principal.subject)
        if profile is not None:
            profile.can_donate = True
        out = await SqlAlchemyDonorProfileStore(session).upsert(principal.subject, payload)
        return out
    except SQLAlchemyError as exc:
        await session.rollback()
        logger.exception("Donor profile save database failure for operation donor_profile_upsert")
        raise HTTPException(status_code=503, detail="Donor profile could not be saved right now. Please try again.") from exc


@app.get("/v1/donor-profile", response_model=DonorProfileMeOut)
async def get_donor_profile(
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    require_verified_email(principal)
    row = await SqlAlchemyDonorProfileStore(session).get(principal.subject)
    if row is None:
        raise HTTPException(status_code=404, detail="Donor profile not found")
    donor_row = await SqlAlchemyDonorStore(session).get_by_identity(principal.subject)
    display_name = donor_row.display_name if donor_row is not None else "LifeLink donor"
    return SqlAlchemyDonorProfileStore(session).to_out(row, display_name, None)


@app.post("/v1/donor-profile/presence", response_model=DonorProfileMeOut)
async def record_donor_presence(
    payload: DonorPresenceIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Accept a fresh GPS observation from the authenticated donor.

    The server stamps the observation time and preserves explicit donor
    availability choices. This is freshness tracking, not GPS attestation.
    """
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    require_verified_email(principal)
    await enforce_rate_limit(f"donor-profile-presence:{principal.subject}", 60, 300)
    try:
        return await SqlAlchemyDonorProfileStore(session).record_presence(principal.subject, payload)
    except KeyError:
        raise HTTPException(status_code=404, detail="Donor profile not found") from None
    except SQLAlchemyError as exc:
        await session.rollback()
        logger.exception("Donor GPS presence update failed for operation donor_presence")
        raise HTTPException(
            status_code=503,
            detail="GPS presence could not be updated right now. Please try again.",
        ) from exc


@app.patch("/v1/donor-profile/availability", response_model=DonorProfileMeOut)
async def toggle_donor_profile_availability(
    payload: DonorAvailabilityToggleIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    require_verified_email(principal)
    await enforce_rate_limit(f"donor-profile-availability:{principal.subject}", 30, 300)
    try:
        return await SqlAlchemyDonorProfileStore(session).set_availability(principal.subject, payload.availability_status)
    except KeyError:
        raise HTTPException(status_code=404, detail="Donor profile not found") from None


@app.delete("/v1/donor-profile", status_code=204)
async def delete_donor_profile(
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    require_verified_email(principal)
    await SqlAlchemyDonorProfileStore(session).delete(principal.subject)


@app.get("/v1/donors/{donor_id}", response_model=DonorProfileOut)
async def get_donor_postgres(
    donor_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject != "development-user" and principal.subject != donor_id:
        raise HTTPException(status_code=403, detail="donor_id must match the authenticated user")
    row = await session.get(DonorRow, donor_id)
    if row is None:
        raise HTTPException(status_code=404, detail="Donor profile not found")
    donor = Donor(
        donor_id=row.id,
        display_name=row.display_name,
        blood_type=row.blood_type.value,
        latitude=float(row.latitude),
        longitude=float(row.longitude),
        available=row.available,
        availability_updated_at=row.availability_updated_at,
        verified=row.verified,
        service_radius_km=float(row.service_radius_km),
        estimated_response_probability=float(row.estimated_response_probability),
        donor_note=row.donor_note,
        preferred_contact_method=row.preferred_contact_method,
        pause_reason=row.pause_reason,
        profile_visible=row.profile_visible,
    )
    return profile_to_out(donor, DonorAvailability.AVAILABLE if row.available else DonorAvailability.OFFLINE)


@app.put("/v1/donors/{donor_id}", response_model=DonorProfileOut)
async def register_donor_postgres(
    donor_id: str,
    payload: DonorProfileIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject != "development-user" and principal.subject != donor_id:
        raise HTTPException(status_code=403, detail="donor_id must match the authenticated user")
    require_verified_email(principal)
    if donor_id != payload.donor_id:
        raise HTTPException(status_code=400, detail="Path donor_id must match payload donor_id")
    if payload.blood_type.value == "UNKNOWN":
        raise HTTPException(status_code=400, detail="Select a confirmed blood type before completing donor setup")
    try:
        store = SqlAlchemyDonorStore(session)
        previous = await store.get_by_identity(donor_id)
        previous_values = {
            "display_name": previous.display_name if previous is not None else None,
            "blood_type": enum_value(previous.blood_type) if previous is not None else None,
            "service_radius_km": previous.service_radius_km if previous is not None else None,
            "donor_note": previous.donor_note if previous is not None else None,
            "preferred_contact_method": previous.preferred_contact_method if previous is not None else None,
            "pause_reason": previous.pause_reason if previous is not None else None,
            "profile_visible": previous.profile_visible if previous is not None else None,
        }
        await _require_donor_enrollment_allowed(session, donor_id)
        profile = await session.get(LifeLinkProfile, donor_id)
        previous_can_donate = bool(profile.can_donate) if profile is not None else False
        if profile is not None:
            profile.can_donate = True
        row = await store.upsert_profile(donor_id, payload, commit=False)
        changed_fields = [
            field
            for field, previous_value, current_value in (
                ("display_name", previous_values["display_name"], payload.display_name),
                ("blood_type", previous_values["blood_type"], payload.blood_type.value),
                ("service_radius_km", previous_values["service_radius_km"], Decimal(str(payload.service_radius_km))),
                ("donor_note", previous_values["donor_note"], payload.donor_note),
                ("preferred_contact_method", previous_values["preferred_contact_method"], payload.preferred_contact_method),
                ("pause_reason", previous_values["pause_reason"], payload.pause_reason),
                ("profile_visible", previous_values["profile_visible"], payload.profile_visible),
            )
            if previous is None or previous_value != current_value
        ]
        if profile is not None and not previous_can_donate:
            changed_fields.append("can_donate")
        if previous is None or changed_fields:
            session.add(AuditEvent(
                id=f"audit_{uuid4().hex}",
                actor_id=principal.subject,
                action="donor_profile_created" if previous is None else "donor_profile_updated",
                donor_id=row.id,
                event_metadata={"changed_fields": sorted(set(changed_fields))},
            ))
        await session.commit()
        donor = Donor(
            donor_id=row.id,
            display_name=row.display_name,
            blood_type=enum_value(row.blood_type),
            latitude=float(row.latitude),
            longitude=float(row.longitude),
            available=row.available,
            availability_updated_at=row.availability_updated_at,
            verified=row.verified,
            service_radius_km=float(row.service_radius_km),
            estimated_response_probability=float(row.estimated_response_probability),
            donor_note=row.donor_note,
            preferred_contact_method=row.preferred_contact_method,
            pause_reason=row.pause_reason,
            profile_visible=row.profile_visible,
        )
        out = profile_to_out(donor, DonorAvailability.AVAILABLE if row.available else DonorAvailability.OFFLINE)
        # A blood-type or radius change must refresh matching after the profile
        # and its audit event have committed together.
        try:
            await store.recompute_matches_for_donor(donor_id)
        except Exception:
            await session.rollback()
            logger.exception("Donor match recompute failed after profile save for donor_id=%s", donor_id)
        return out
    except HTTPException:
        raise
    except SQLAlchemyError as exc:
        await session.rollback()
        logger.exception("Donor profile save database failure for operation donor_profile_save")
        raise HTTPException(status_code=503, detail="Donor profile could not be saved right now. Please try again.") from exc
    except Exception as exc:
        await session.rollback()
        logger.exception("Donor profile save application failure for operation donor_profile_save")
        raise HTTPException(status_code=500, detail="Donor profile could not be saved because of a temporary server problem.") from exc


@app.post("/v1/donors/{donor_id}/presence", response_model=DonorProfileOut)
async def record_legacy_donor_presence_postgres(
    donor_id: str,
    payload: DonorPresenceIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Record a fresh GPS observation for the authenticated legacy donor workspace."""
    if principal.subject != "development-user" and principal.subject != donor_id:
        raise HTTPException(status_code=403, detail="donor_id must match the authenticated user")
    require_verified_email(principal)
    await enforce_rate_limit(f"legacy-donor-presence:{principal.subject}", 60, 300)
    store = SqlAlchemyDonorStore(session)
    row = await store.get_by_identity(donor_id)
    if row is None or not donor_setup_complete(row):
        raise HTTPException(status_code=409, detail="Complete donor setup before refreshing GPS presence")
    now = datetime.now(timezone.utc)
    row.latitude = Decimal(str(payload.latitude))
    row.longitude = Decimal(str(payload.longitude))
    row.last_location_precision_meters = payload.precision_meters
    if payload.provider is not None:
        row.last_location_provider = payload.provider
    row.last_presence_at = now
    row.availability_updated_at = now
    row.updated_at = now
    precision_bucket = (
        "high" if payload.precision_meters <= 20
        else "medium" if payload.precision_meters <= 100
        else "low" if payload.precision_meters <= 1000
        else "very_low"
    )
    session.add(AuditEvent(
        id=f"audit_{uuid4().hex}",
        actor_id=principal.subject,
        action="donor_presence_recorded",
        donor_id=row.id,
        event_metadata={
            "provider": payload.provider or "unknown",
            "precision_bucket": precision_bucket,
        },
    ))
    try:
        await session.commit()
        await store.recompute_matches_for_donor(donor_id)
    except SQLAlchemyError as exc:
        await session.rollback()
        logger.exception("Legacy donor GPS presence update failed for operation donor_presence")
        raise HTTPException(status_code=503, detail="GPS presence could not be updated right now. Please try again.") from exc
    donor = Donor(
        donor_id=row.id,
        display_name=row.display_name,
        blood_type=enum_value(row.blood_type),
        latitude=float(row.latitude),
        longitude=float(row.longitude),
        available=row.available,
        availability_updated_at=row.last_presence_at,
        verified=row.verified,
        service_radius_km=float(row.service_radius_km),
        estimated_response_probability=float(row.estimated_response_probability),
        donor_note=row.donor_note,
        preferred_contact_method=row.preferred_contact_method,
        pause_reason=row.pause_reason,
        profile_visible=row.profile_visible,
    )
    return profile_to_out(donor, DonorAvailability.AVAILABLE if row.available else DonorAvailability.OFFLINE)


@app.patch("/v1/donors/{donor_id}/availability", response_model=DonorProfileOut)
async def update_donor_availability_postgres(
    donor_id: str,
    payload: DonorAvailabilityIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject != "development-user" and principal.subject != donor_id:
        raise HTTPException(status_code=403, detail="donor_id must match the authenticated user")
    require_verified_email(principal)
    donor_row = await SqlAlchemyDonorStore(session).get_by_identity(donor_id)
    if donor_row is None or not donor_setup_complete(donor_row):
        raise HTTPException(status_code=409, detail="Complete donor setup before choosing availability")
    try:
        row = await SqlAlchemyDonorStore(session).set_availability(
            donor_id, payload.availability, audit_actor_id=principal.subject
        )
    except KeyError:
        raise HTTPException(status_code=404, detail="Donor not found") from None
    donor = Donor(
        donor_id=row.id,
        display_name=row.display_name,
        blood_type=enum_value(row.blood_type),
        latitude=float(row.latitude), longitude=float(row.longitude),
        available=row.available, availability_updated_at=row.availability_updated_at,
        verified=row.verified, service_radius_km=float(row.service_radius_km),
        estimated_response_probability=float(row.estimated_response_probability),
        donor_note=row.donor_note, preferred_contact_method=row.preferred_contact_method,
        pause_reason=row.pause_reason, profile_visible=row.profile_visible,
    )
    return profile_to_out(donor, payload.availability)


@app.get(
    "/v1/donors/{donor_id}/requests/{request_id}/location",
    response_model=DonorRequestLocationOut,
)
async def donor_request_location_postgres(
    donor_id: str,
    request_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Disclose request location only to its currently eligible matched donor.

    The requester's explicit sharing confirmation is checked again at read time.
    Access is audited without storing the coordinates in the audit metadata.
    """
    if principal.subject != "development-user" and principal.subject != donor_id:
        raise HTTPException(status_code=403, detail="donor_id must match the authenticated user")
    await _require_profile_capability(
        session, principal.subject, "can_donate", detail="Donor participation is disabled for this account"
    )
    donor_row = await SqlAlchemyDonorStore(session).get_by_identity(donor_id)
    if donor_row is None or not donor_setup_complete(donor_row):
        raise HTTPException(status_code=403, detail="Donor is not eligible for this request")
    inbox = await SqlAlchemyDonorStore(session).inbox(donor_row.id)
    eligible = next((item for item in inbox if item[0].id == request_id), None)
    if eligible is None:
        raise HTTPException(status_code=403, detail="Donor is not eligible for this request")
    request, match, _contact = eligible
    match_status = getattr(match.status, "value", match.status)
    if match_status in {MatchStatusEnum.DECLINED.value, MatchStatusEnum.WITHDRAWN.value}:
        raise HTTPException(status_code=403, detail="Donor is no longer eligible for this request")
    if not request.sharing_consent_confirmed:
        raise HTTPException(status_code=403, detail="The requester has not shared this location")
    location = DonorRequestLocationOut(
        request_id=request.id,
        latitude=float(request.requester_latitude),
        longitude=float(request.requester_longitude),
        precision_meters=request.location_precision_meters,
        source=request.requester_location_source,
    )
    session.add(AuditEvent(
        id=f"audit_{uuid4().hex}",
        actor_id=principal.subject,
        action="donor_request_location_viewed",
        request_id=request.id,
        donor_id=donor_row.id,
        event_metadata={"precision_meters": request.location_precision_meters},
    ))
    try:
        await session.commit()
    except SQLAlchemyError:
        await session.rollback()
        raise HTTPException(
            status_code=503,
            detail="Request location is temporarily unavailable because access could not be audited. Please retry.",
        ) from None
    return location


@app.get("/v1/donors/{donor_id}/requests", response_model=list[DonorInboxItem])
async def donor_request_inbox_postgres(
    donor_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject != "development-user" and principal.subject != donor_id:
        raise HTTPException(status_code=403, detail="donor_id must match the authenticated user")
    await _require_profile_capability(
        session, principal.subject, "can_donate", detail="Donor participation is disabled for this account"
    )
    donor_row = await SqlAlchemyDonorStore(session).get_by_identity(donor_id)
    if donor_row is None or not donor_setup_complete(donor_row):
        return []
    items = []
    for request, match, contact in await SqlAlchemyDonorStore(session).inbox(donor_row.id):
        items.append(DonorInboxItem(
            request_id=request.id,
            blood_type=request.blood_type.value,
            units=request.units,
            urgency=request.urgency.value,
            facility_name=request.facility.name if request.facility else "Approximate request area",
            area=request.facility.area if request.facility else "Location shared after acceptance",
            distance_km=float(match.distance_km),
            status=contact.status if contact is not None else match.status.value,
            responded_at=match.responded_at,
        ))
    return items


@app.get(
    "/v1/donors/{donor_id}/request-map",
    response_model=list[DonorRequestMapPinOut],
)
async def donor_request_map_postgres(
    donor_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Return one verified-facility pin per active, eligible inbox request.

    This deliberately does not expose requester GPS coordinates. Requests
    without a verified facility remain available in the inbox but are omitted
    from the map until a trusted facility destination exists.
    """
    if principal.subject != "development-user" and principal.subject != donor_id:
        raise HTTPException(status_code=403, detail="donor_id must match the authenticated user")
    await _require_profile_capability(
        session, principal.subject, "can_donate", detail="Donor participation is disabled for this account"
    )
    donor_row = await SqlAlchemyDonorStore(session).get_by_identity(donor_id)
    if donor_row is None or not donor_setup_complete(donor_row):
        return []

    pins: list[DonorRequestMapPinOut] = []
    for request, match, contact in await SqlAlchemyDonorStore(session).inbox(donor_row.id):
        match_status = getattr(match.status, "value", match.status)
        contact_status = getattr(contact.status, "value", contact.status) if contact is not None else None
        if match_status in {MatchStatusEnum.DECLINED.value, MatchStatusEnum.WITHDRAWN.value}:
            continue
        if contact_status in {"declined", "withdrawn"}:
            continue
        facility = request.facility
        if facility is None or not facility.verified:
            continue
        latitude = float(facility.latitude)
        longitude = float(facility.longitude)
        if not math.isfinite(latitude) or not math.isfinite(longitude):
            continue
        if not (-90 <= latitude <= 90 and -180 <= longitude <= 180):
            continue
        pins.append(DonorRequestMapPinOut(
            request_id=request.id,
            blood_type=request.blood_type.value,
            units=request.units,
            urgency=request.urgency.value,
            facility_name=facility.name,
            area=facility.area,
            distance_km=float(match.distance_km),
            status=contact.status if contact is not None else match_status,
            latitude=latitude,
            longitude=longitude,
        ))
    return pins


@app.post("/v1/donors/{donor_id}/requests/{request_id}/response", response_model=DonorResponseOut)
async def donor_response_postgres(
    donor_id: str,
    request_id: str,
    payload: DonorResponseIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject != "development-user" and principal.subject != donor_id:
        raise HTTPException(status_code=403, detail="donor_id must match the authenticated user")
    await _require_profile_capability(
        session, principal.subject, "can_donate", detail="Donor participation is disabled for this account"
    )
    try:
        donor_row = await SqlAlchemyDonorStore(session).get_by_identity(donor_id)
        if donor_row is None:
            raise KeyError(donor_id)
        match = await SqlAlchemyDonorStore(session).respond(
            donor_row.id, request_id, payload, audit_actor_id=principal.subject
        )
    except KeyError:
        raise HTTPException(status_code=403, detail="Donor is not eligible for this request") from None
    except ValueError as exc:
        message = str(exc)
        conflict = "request is no longer accepting" in message.lower() or "request has expired" in message.lower()
        raise HTTPException(status_code=409 if conflict else 400, detail=message) from exc
    request = await session.get(EmergencyRequestRow, request_id)
    if request is not None:
        await _send_and_record_fcm(
            session,
            event_type="donor_response",
            event_key=f"{request_id}:{donor_id}",
            recipients=await _push_recipient_for_user(session, request.requester_id),
            title="LifeLink donor response",
            body={
                "accepted": "A donor accepted your request. Open LifeLink to view the update.",
                "declined": "A donor declined your request. Open LifeLink to view the update.",
                "arrived": "A donor has arrived for your request. Open LifeLink to view the update.",
            }[payload.response.value if hasattr(payload.response, "value") else payload.response],
            data={"type": "donor_response", "request_id": request_id},
        )
    return DonorResponseOut(
        request_id=request_id,
        donor_id=donor_id,
        response=payload.response,
        responded_at=match.responded_at,
    )


# ---------------------------------------------------------------------------
# Donor map, matched-requester-only exact location, chat, and contact sharing.
# ---------------------------------------------------------------------------


@app.get("/v1/donor-map", response_model=DonorMapOut)
async def donor_map(
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Approximate donor areas with a freshness timestamp.

    Never returns donor identity or exact coordinates, and never returns
    individual pins to unauthenticated or unmatched users.
    """
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    store = SqlAlchemyPrivacyStore(session)
    return DonorMapOut(
        generated_at=datetime.now(timezone.utc),
        approximate_only=True,
        entries=await store.donor_map_entries(),
    )


@app.get("/v1/donors/{donor_id}/map-visibility", response_model=DonorMapVisibilityOut)
async def get_donor_map_visibility(
    donor_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Return the signed-in donor's persisted map and exact-location consent."""
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    if principal.subject != donor_id:
        raise HTTPException(status_code=403, detail="donor_id must match the authenticated user")
    row = await SqlAlchemyPrivacyStore(session).donor_row(donor_id)
    if row is None:
        raise HTTPException(status_code=404, detail="Donor profile not found")
    return DonorMapVisibilityOut(
        donor_id=row.id,
        map_visible=row.map_visible,
        exact_location_sharing_enabled=row.exact_location_sharing_enabled,
        map_visibility_updated_at=row.map_visibility_updated_at,
        freshness_at=row.last_presence_at,
    )


@app.put("/v1/donors/{donor_id}/map-visibility", response_model=DonorMapVisibilityOut)
async def set_donor_map_visibility(
    donor_id: str,
    payload: DonorMapVisibilityIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Donor opt-in for the map and for matched-requester exact location.

    Hiding from the map also revokes any live exact-location share.
    """
    if principal.subject == "development-user":
        raise HTTPException(status_code=401, detail="An authenticated user is required")
    if principal.subject != donor_id:
        raise HTTPException(status_code=403, detail="donor_id must match the authenticated user")
    store = SqlAlchemyPrivacyStore(session)
    try:
        row = await store.set_map_visibility(donor_id, payload)
    except KeyError:
        raise HTTPException(status_code=404, detail="Donor profile not found") from None
    return DonorMapVisibilityOut(
        donor_id=row.id,
        map_visible=row.map_visible,
        exact_location_sharing_enabled=row.exact_location_sharing_enabled,
        map_visibility_updated_at=row.map_visibility_updated_at,
        freshness_at=row.last_presence_at,
    )


@app.post(
    "/v1/emergency-requests/{request_id}/donors/{donor_id}/location-share",
    response_model=LocationShareOut,
)
async def activate_location_share(
    request_id: str,
    donor_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Activate exact-location sharing for a matched donor.

    Only the requester of the request may call this, and only for a donor that
    the request actually matched and that enabled exact-location sharing.
    """
    request = await session.get(EmergencyRequestRow, request_id)
    if request is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if principal.subject != "development-user" and principal.subject != request.requester_id:
        raise HTTPException(status_code=403, detail="Not allowed to share this donor's location")
    if enum_value(request.status) not in ACTIVE_REQUEST_STATUSES:
        raise HTTPException(status_code=409, detail="This request is no longer active")
    store = SqlAlchemyPrivacyStore(session)
    donor = await store.donor_row(donor_id)
    if donor is None:
        raise HTTPException(status_code=404, detail="Donor profile not found")
    if not await store.donor_matched_to_request(request_id, donor.id):
        raise HTTPException(status_code=403, detail="Donor is not matched to this request")
    if not donor.exact_location_sharing_enabled:
        raise HTTPException(status_code=409, detail="The donor has not enabled exact location sharing")
    existing_share = await store.location_share_for_pair(request_id, donor.id)
    if existing_share is not None and existing_share.status == "revoked":
        # Revocation is final for this request. A requester must not be able to
        # silently re-enable exact GPS after the donor explicitly withdrew it.
        # A future matched request creates a separate consent scope.
        raise HTTPException(
            status_code=409,
            detail="The donor revoked exact location sharing for this request",
        )
    await enforce_rate_limit(f"location-share:{principal.subject}", 30, 300)
    try:
        share = await store.ensure_location_share(
            request_id,
            donor.id,
            request.requester_id,
            request.response_deadline,
            actor_id=principal.subject,
        )
    except LocationShareRevokedError:
        # The repository re-checks request-scoped consent after acquiring its lock.
        raise HTTPException(
            status_code=409,
            detail="The donor revoked exact location sharing for this request",
        ) from None
    except LocationSharingDisabledError:
        # A concurrent donor opt-out/map-hide must win over this activation.
        raise HTTPException(
            status_code=409,
            detail="The donor has disabled exact location sharing or hidden their map",
        ) from None
    except LocationRequestInactiveError:
        raise HTTPException(status_code=409, detail="This request is no longer active") from None
    except PermissionError as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc
    except KeyError:
        raise HTTPException(status_code=404, detail="Request or donor profile not found") from None
    # Tell the donor their exact location is now visible to the matched requester,
    # so the disclosure is never silent and they can revoke it.
    await _send_and_record_fcm(
        session,
        event_type="location_share",
        event_key=f"{request_id}:{donor.id}",
        recipients=await _push_recipient_for_user(session, donor.user_id or donor.id),
        title="Exact location shared",
        body="A matched requester can now see your exact location for this request. You can revoke it at any time.",
        data={"type": "location_share", "request_id": request_id},
    )
    return LocationShareOut(
        request_id=request_id,
        donor_id=donor.id,
        status=share.status,
        shared_at=share.shared_at,
        expires_at=share.expires_at,
        revoked_at=share.revoked_at,
    )


@app.delete(
    "/v1/emergency-requests/{request_id}/donors/{donor_id}/location-share",
    response_model=LocationShareOut,
)
async def revoke_location_share(
    request_id: str,
    donor_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Donor revokes exact-location sharing for one request at any time."""
    store = SqlAlchemyPrivacyStore(session)
    donor = await store.donor_row(donor_id)
    if donor is None:
        raise HTTPException(status_code=404, detail="Donor profile not found")
    if principal.subject != "development-user" and principal.subject not in {donor.id, donor.user_id}:
        raise HTTPException(status_code=403, detail="Only the donor can revoke this share")
    try:
        share = await store.revoke_location_share(request_id, donor.id, actor_id=principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Location share not found") from None
    return LocationShareOut(
        request_id=request_id,
        donor_id=donor.id,
        status=share.status,
        shared_at=share.shared_at,
        expires_at=share.expires_at,
        revoked_at=share.revoked_at,
    )


@app.get(
    "/v1/emergency-requests/{request_id}/donors/{donor_id}/location",
    response_model=ExactLocationOut,
)
async def matched_donor_exact_location(
    request_id: str,
    donor_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Exact donor location for the matched requester, while a live share exists.

    Returns ``shared: false`` with null coordinates whenever the share is
    missing, revoked, expired, or the request has ended.
    """
    store = SqlAlchemyPrivacyStore(session)
    try:
        result = await store.exact_location_for_requester(
            request_id, donor_id, principal.subject, actor_id=principal.subject
        )
    except KeyError:
        raise HTTPException(status_code=404, detail="Request or donor not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not allowed to view this donor's location") from None
    except SQLAlchemyError:
        # Fail closed: never return exact coordinates when the disclosure audit
        # could not be durably recorded.
        await session.rollback()
        raise HTTPException(
            status_code=503,
            detail="Exact location is temporarily unavailable because access could not be audited. Please retry.",
        ) from None
    return ExactLocationOut(**result)


@app.post(
    "/v1/emergency-requests/{request_id}/donors/{donor_id}/conversation",
    response_model=ConversationOut,
)
async def open_conversation(
    request_id: str,
    donor_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Open (or create) the in-app conversation for a matched request and donor.

    Only the requester or the donor of the request may open it.
    """
    request = await session.get(EmergencyRequestRow, request_id)
    if request is None:
        raise HTTPException(status_code=404, detail="Request not found")
    store = SqlAlchemyPrivacyStore(session)
    donor = await store.donor_row(donor_id)
    if donor is None:
        raise HTTPException(status_code=404, detail="Donor profile not found")
    donor_user_ids = {donor.id}
    if donor.user_id:
        donor_user_ids.add(donor.user_id)
    if principal.subject != request.requester_id and principal.subject not in donor_user_ids:
        raise HTTPException(status_code=403, detail="Not a participant in this request")
    # "Request chat" is an actionable requester intent, not just a local
    # navigation event. Persist the pending contact request before creating
    # the conversation so the donor inbox, contact status, audit trail, and
    # push notification remain synchronized with the chat UI. Donor opens do
    # not create a new contact request; they are only allowed after matching.
    if principal.subject == request.requester_id:
        await enforce_rate_limit(f"contact-request:{principal.subject}", 20, 300)
        request_store = SqlAlchemyRequestStore(session)
        try:
            _, _newly_contacted, donors_to_notify = await request_store.contact_selected_donors_async(
                request_id, [donor.id], audit_actor_id=principal.subject
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        if donors_to_notify:
            await _send_and_record_fcm(
                session,
                event_type="contact_request",
                event_key=request_id,
                recipients=await _push_recipients_for_donors(session, donors_to_notify),
                title="LifeLink contact request",
                body="A requester selected you for contact. Open LifeLink to review the request.",
                data={"type": "contact_request", "request_id": request_id},
            )
    try:
        conversation = await store.get_or_create_conversation(request_id, donor.id, request.requester_id)
    except PermissionError:
        raise HTTPException(status_code=403, detail="Donor is not matched to this request") from None
    return ConversationOut(
        conversation_id=conversation.id,
        request_id=conversation.request_id,
        donor_id=conversation.donor_id,
        requester_id=conversation.requester_id,
        participant_name=await store.participant_display_name(conversation, principal.subject),
        last_message_at=conversation.last_message_at,
        created_at=conversation.created_at,
    )


@app.get("/v1/conversations", response_model=list[ConversationOut])
async def list_conversations(
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    if principal.subject == "development-user":
        return []
    store = SqlAlchemyPrivacyStore(session)
    conversations = await store.list_conversations_for_user(principal.subject)
    conversation_ids = [conversation.id for conversation in conversations]
    previews = await store.latest_message_previews(conversation_ids)
    unread_counts = await store.unread_counts_for_user(principal.subject, conversation_ids)
    return [
        ConversationOut(
            conversation_id=conversation.id,
            request_id=conversation.request_id,
            donor_id=conversation.donor_id,
            requester_id=conversation.requester_id,
            participant_name=await store.participant_display_name(conversation, principal.subject),
            last_message_at=conversation.last_message_at,
            created_at=conversation.created_at,
            last_message_preview=previews.get(conversation.id),
            unread_count=unread_counts.get(conversation.id, 0),
        )
        for conversation in conversations
    ]


@app.get("/v1/conversations/{conversation_id}/messages", response_model=list[MessageOut])
async def list_conversation_messages(
    conversation_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """List the messages of a conversation the caller participates in."""
    store = SqlAlchemyPrivacyStore(session)
    try:
        conversation = await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    saved_ids = await store.saved_message_ids(principal.subject, conversation_id)
    messages = await store.list_messages(conversation_id)
    read_receipt_ids = await store.read_receipt_message_ids(conversation, principal.subject, messages)
    attachments = await store.attachments_by_ids([m.attachment_id for m in messages if m.attachment_id])
    # Serialize the check-and-insert across API workers. The transaction-scoped
    # lock releases when the audit row commits, so concurrent device polls cannot
    # both observe an empty one-minute window and write duplicate view events.
    audit_lock_key = f"lifelink:conversation-view-audit:{principal.subject}:{conversation.id}"
    await session.execute(
        text("SELECT pg_advisory_xact_lock(hashtextextended(:lock_key, 0))"),
        {"lock_key": audit_lock_key},
    )
    # Calculate the cutoff only after waiting for the lock, using the latest
    # committed audit record rather than a timestamp captured before the wait.
    audit_window_start = datetime.now(timezone.utc) - CONVERSATION_VIEW_AUDIT_WINDOW
    recent_view_audit = await session.scalar(
        select(AuditEvent.id)
        .where(
            AuditEvent.actor_id == principal.subject,
            AuditEvent.action == "conversation_messages_viewed",
            AuditEvent.request_id == conversation.request_id,
            AuditEvent.donor_id == conversation.donor_id,
            AuditEvent.event_metadata["conversation_id"].as_string() == conversation.id,
            AuditEvent.created_at >= audit_window_start,
        )
        .limit(1)
    )
    if recent_view_audit is None:
        await store.record_audit_async(
            principal.subject,
            "conversation_messages_viewed",
            conversation.request_id,
            conversation.donor_id,
            {"conversation_id": conversation.id, "message_count": len(messages)},
        )
    return [
        MessageOut(
            message_id=message.id,
            conversation_id=message.conversation_id,
            sender_id=message.sender_id,
            body=message.body,
            created_at=message.created_at,
            saved_by_me=message.id in saved_ids,
            read_by_recipient=message.id in read_receipt_ids,
            attachment=_conversation_attachment_out(attachments.get(message.attachment_id)),
        )
        for message in messages
    ]


@app.put("/v1/conversations/{conversation_id}/typing", response_model=ConversationTypingOut)
async def set_conversation_typing(
    conversation_id: str,
    payload: ConversationTypingIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Set or clear this participant's expiring typing lease."""
    await enforce_rate_limit(f"conversation-typing-set:{principal.subject}", 30, 60)
    store = SqlAlchemyPrivacyStore(session)
    try:
        await store.conversation_for_participant(conversation_id, principal.subject)
        await store.set_typing_state(conversation_id, principal.subject, payload.is_typing)
        other_typing = await store.other_participant_is_typing(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    except SQLAlchemyError:
        await session.rollback()
        raise HTTPException(status_code=503, detail="Typing status could not be synchronized.") from None
    return ConversationTypingOut(other_typing=other_typing)


@app.get("/v1/conversations/{conversation_id}/typing", response_model=ConversationTypingOut)
async def get_conversation_typing(
    conversation_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Read only the other participant's currently active typing lease."""
    await enforce_rate_limit(f"conversation-typing-poll:{principal.subject}", 60, 60)
    store = SqlAlchemyPrivacyStore(session)
    try:
        await store.conversation_for_participant(conversation_id, principal.subject)
        other_typing = await store.other_participant_is_typing(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    except SQLAlchemyError:
        await session.rollback()
        raise HTTPException(status_code=503, detail="Typing status could not be loaded.") from None
    return ConversationTypingOut(other_typing=other_typing)


@app.put("/v1/conversations/{conversation_id}/read", response_model=ConversationReadOut)
async def mark_conversation_read(
    conversation_id: str,
    payload: ConversationReadIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Advance only this participant's read cursor to a message in this conversation."""
    store = SqlAlchemyPrivacyStore(session)
    try:
        conversation = await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    try:
        read_state = await store.mark_conversation_read(
            conversation,
            principal.subject,
            payload.through_message_id,
        )
        unread_count = await store.unread_count_for_user(conversation_id, principal.subject)
    except KeyError:
        await session.rollback()
        raise HTTPException(status_code=404, detail="Message not found in this conversation") from None
    except SQLAlchemyError:
        await session.rollback()
        raise HTTPException(status_code=503, detail="Read state could not be synchronized. Please retry.") from None
    return ConversationReadOut(
        conversation_id=conversation_id,
        last_read_message_id=read_state.last_read_message_id,
        last_read_at=read_state.last_read_at,
        unread_count=unread_count,
    )


@app.get("/v1/conversations/{conversation_id}/saved-messages", response_model=list[SavedMessageOut])
async def list_saved_conversation_messages(
    conversation_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """List only the authenticated participant's saved messages in this conversation."""
    store = SqlAlchemyPrivacyStore(session)
    try:
        conversation = await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    saved_messages = await store.list_saved_messages(principal.subject, conversation_id)
    attachments = await store.attachments_by_ids([
        message.attachment_id for _, message in saved_messages if message.attachment_id
    ])
    await store.record_audit_async(
        principal.subject,
        "conversation_saved_messages_viewed",
        conversation.request_id,
        conversation.donor_id,
        {"conversation_id": conversation.id, "message_count": len(saved_messages)},
    )
    return [
        SavedMessageOut(
            message_id=message.id,
            conversation_id=message.conversation_id,
            sender_id=message.sender_id,
            body=message.body,
            created_at=message.created_at,
            saved_at=saved.saved_at,
            attachment=_conversation_attachment_out(attachments.get(message.attachment_id)),
        )
        for saved, message in saved_messages
    ]


@app.put("/v1/conversations/{conversation_id}/messages/{message_id}/saved", response_model=SavedMessageOut)
async def save_conversation_message(
    conversation_id: str,
    message_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Save a message privately for the authenticated conversation participant."""
    store = SqlAlchemyPrivacyStore(session)
    try:
        await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    try:
        saved = await store.save_message(principal.subject, conversation_id, message_id)
    except KeyError:
        raise HTTPException(status_code=404, detail="Message not found in this conversation") from None
    except SQLAlchemyError:
        await session.rollback()
        raise HTTPException(
            status_code=503,
            detail="The saved-message change could not be audited. Please retry.",
        ) from None
    message = await session.get(Message, message_id)
    if message is None:
        raise HTTPException(status_code=404, detail="Message not found in this conversation")
    attachment = await store.attachment_for_message(message.attachment_id)
    return SavedMessageOut(
        message_id=message.id,
        conversation_id=message.conversation_id,
        sender_id=message.sender_id,
        body=message.body,
        created_at=message.created_at,
        saved_at=saved.saved_at,
        attachment=_conversation_attachment_out(attachment),
    )


@app.delete("/v1/conversations/{conversation_id}/messages/{message_id}/saved", status_code=204)
async def unsave_conversation_message(
    conversation_id: str,
    message_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Remove only the authenticated participant's bookmark."""
    store = SqlAlchemyPrivacyStore(session)
    try:
        await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    try:
        removed = await store.unsave_message(principal.subject, conversation_id, message_id)
    except SQLAlchemyError:
        await session.rollback()
        raise HTTPException(
            status_code=503,
            detail="The saved-message change could not be audited. Please retry.",
        ) from None
    if not removed:
        raise HTTPException(status_code=404, detail="Message not found in this conversation")
    return Response(status_code=204)


async def _verify_uploaded_chat_image(
    request: Request, payload: AttachmentIn, conversation_id: str
) -> None:
    """Verify an uploaded object through a short-lived, participant-scoped URL."""
    supabase_url = os.getenv("SUPABASE_URL", "").rstrip("/")
    authorization = request.headers.get("authorization")
    publishable_key = request.headers.get("apikey")
    if not supabase_url or not authorization or not publishable_key:
        raise HTTPException(status_code=503, detail="Private image verification is not configured.")
    function_url = f"{supabase_url}/functions/v1/lifelink-chat-attachments"
    try:
        async with httpx.AsyncClient(timeout=25.0) as client:
            signed_response = await client.post(
                function_url,
                headers={
                    "Authorization": authorization,
                    "apikey": publishable_key,
                    "Content-Type": "application/json",
                },
                json={
                    "action": "signed-download",
                    "conversation_id": conversation_id,
                    "storage_path": payload.storage_path,
                },
            )
            if signed_response.status_code in (401, 403):
                raise HTTPException(status_code=403, detail="The uploaded image is not accessible to this participant.")
            if signed_response.status_code != 200:
                raise HTTPException(status_code=503, detail="Private image verification is temporarily unavailable.")
            signed_url = signed_response.json().get("signed_url")
            if not isinstance(signed_url, str) or not signed_url.startswith(f"{supabase_url}/storage/v1/"):
                raise HTTPException(status_code=503, detail="Private image verification returned an invalid URL.")
            response = await client.get(
                signed_url,
                headers={"Accept": "application/octet-stream"},
            )
    except HTTPException:
        raise
    except httpx.HTTPError:
        raise HTTPException(status_code=503, detail="The uploaded image could not be verified.") from None
    if response.status_code == 404:
        raise HTTPException(status_code=400, detail="The uploaded image was not found in private storage.")
    if response.status_code != 200:
        raise HTTPException(status_code=503, detail="Private image verification is temporarily unavailable.")
    try:
        verify_chat_image_bytes(
            response.content,
            payload.mime_type,
            payload.size_bytes,
            payload.sha256,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc

def _conversation_attachment_out(attachment: ConversationAttachment | None) -> AttachmentOut | None:
    if attachment is None:
        return None
    return AttachmentOut(
        attachment_id=attachment.id,
        conversation_id=attachment.conversation_id,
        uploader_id=attachment.uploader_id,
        storage_path=attachment.storage_path,
        file_name=attachment.file_name,
        mime_type=attachment.mime_type,
        size_bytes=attachment.size_bytes,
        sha256=attachment.sha256,
        created_at=attachment.created_at,
    )


@app.post(
    "/v1/conversations/{conversation_id}/attachments",
    response_model=AttachmentOut,
    status_code=201,
)
async def register_conversation_attachment(
    conversation_id: str,
    payload: AttachmentIn,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Register an authenticated participant's verified private Storage upload."""
    store = SqlAlchemyPrivacyStore(session)
    try:
        conversation = await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    request_row = await session.get(EmergencyRequestRow, conversation.request_id)
    if request_row is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if enum_value(request_row.status) not in ACTIVE_REQUEST_STATUSES or is_request_expired(
        enum_value(request_row.status), request_row.response_deadline
    ):
        raise HTTPException(status_code=409, detail="This conversation is read-only")
    await enforce_rate_limit(f"conversation-attachment:{principal.subject}", 20, 300)
    if await store.is_blocked(conversation, principal.subject):
        raise HTTPException(status_code=403, detail="You cannot upload to this conversation")
    extension = {"image/jpeg": "jpg", "image/png": "png", "image/webp": "webp"}[payload.mime_type]
    expected_storage_path = (
        f"{conversation.id}/{principal.subject}/{payload.attachment_id}.{extension}"
    )
    if payload.storage_path != expected_storage_path:
        raise HTTPException(status_code=400, detail="The private image object path is invalid.")
    await _verify_uploaded_chat_image(request, payload, conversation_id)
    conversation = await store.lock_conversation(conversation.id)
    if await store.is_blocked(conversation, principal.subject):
        raise HTTPException(status_code=403, detail="You cannot upload to this conversation")
    request_row = await session.get(EmergencyRequestRow, conversation.request_id)
    if request_row is None or enum_value(request_row.status) not in ACTIVE_REQUEST_STATUSES or is_request_expired(
        enum_value(request_row.status), request_row.response_deadline
    ):
        raise HTTPException(status_code=409, detail="This conversation is read-only")
    try:
        attachment = await store.register_attachment(conversation, principal.subject, payload)
    except PermissionError as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except SQLAlchemyError:
        await session.rollback()
        raise HTTPException(status_code=503, detail="The image could not be registered. Please retry.") from None
    return _conversation_attachment_out(attachment)


@app.delete(
    "/v1/conversations/{conversation_id}/attachments/{attachment_id}",
    status_code=status.HTTP_204_NO_CONTENT,
)
async def delete_conversation_attachment(
    conversation_id: str,
    attachment_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Delete only an uploader-owned image that has not been sent in a message."""
    store = SqlAlchemyPrivacyStore(session)
    try:
        conversation = await store.conversation_for_participant(conversation_id, principal.subject)
        await store.lock_conversation(conversation.id)
        removed = await store.delete_unattached_attachment(
            conversation_id, attachment_id, principal.subject
        )
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc
    except ValueError as exc:
        raise HTTPException(status_code=409, detail=str(exc)) from exc
    except SQLAlchemyError:
        await session.rollback()
        raise HTTPException(status_code=503, detail="The image could not be removed.") from None
    if not removed:
        raise HTTPException(status_code=404, detail="Attachment not found")
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@app.post("/v1/conversations/{conversation_id}/messages", response_model=MessageOut, status_code=201)
async def send_conversation_message(
    conversation_id: str,
    payload: MessageIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Send a message in a conversation, unless the sender is blocked."""
    store = SqlAlchemyPrivacyStore(session)
    try:
        conversation = await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    # A conversation is scoped to one request. Sending must respect the same
    # request lifecycle guard as activate_location_share: once the request is no
    # longer active (fulfilled, cancelled, expired) or its response deadline has
    # passed, the conversation is read-only. Without this check a stale client
    # could keep messaging after the request ended.
    request = await session.get(EmergencyRequestRow, conversation.request_id)
    if request is None:
        raise HTTPException(status_code=404, detail="Request not found")
    if enum_value(request.status) not in ACTIVE_REQUEST_STATUSES:
        raise HTTPException(status_code=409, detail="This request is no longer active")
    if is_request_expired(enum_value(request.status), request.response_deadline):
        raise HTTPException(status_code=409, detail="This request has expired")
    await enforce_rate_limit(f"message:{principal.subject}", 60, 300)
    # Block creation takes the same conversation-row lock. Holding it until
    # add_message commits serializes the block check and message insert, closing
    # the former check-then-insert race.
    conversation = await store.lock_conversation(conversation.id)
    if await store.is_blocked(conversation, principal.subject):
        raise HTTPException(status_code=403, detail="You cannot message this person")
    try:
        message, created = await store.add_message(conversation, principal.subject, payload)
    except PermissionError as exc:
        raise HTTPException(status_code=403, detail=str(exc)) from exc
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except SQLAlchemyError:
        await session.rollback()
        raise HTTPException(
            status_code=503,
            detail="The message could not be sent because its audit record could not be saved. Please retry.",
        ) from None
    if created:
        await _send_and_record_fcm(
            session,
            event_type="message",
            event_key=message.id,
            recipients=await _conversation_recipient(session, conversation, principal.subject),
            title="New message",
            body="You have a new message in your LifeLink conversation.",
            data={"type": "message", "request_id": conversation.request_id, "conversation_id": conversation.id},
        )
    attachment = await store.attachment_for_message(message.attachment_id)
    return MessageOut(
        message_id=message.id,
        conversation_id=message.conversation_id,
        sender_id=message.sender_id,
        body=message.body,
        created_at=message.created_at,
        attachment=_conversation_attachment_out(attachment),
    )


@app.get("/v1/conversations/{conversation_id}/contact-shares", response_model=list[ContactShareOut])
async def list_contact_shares(
    conversation_id: str,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """List the contact disclosures made in a conversation the caller is in."""
    store = SqlAlchemyPrivacyStore(session)
    try:
        conversation = await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    shares = await store.list_contact_shares(conversation_id)
    await store.record_audit_async(
        principal.subject,
        "contact_shares_viewed",
        conversation.request_id,
        conversation.donor_id,
        {"conversation_id": conversation.id, "share_count": len(shares)},
    )
    return [
        ContactShareOut(
            share_id=share.id,
            conversation_id=share.conversation_id,
            shared_by=share.shared_by,
            field=share.field,
            value=share.value,
            created_at=share.created_at,
        )
        for share in shares
    ]


@app.post("/v1/conversations/{conversation_id}/contact-shares", response_model=ContactShareOut, status_code=201)
async def share_contact_details(
    conversation_id: str,
    payload: ContactShareIn,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Explicitly share one contact field (phone or email) and record an audit event.

    Contact details are hidden by default; this is the only path that discloses
    them, and it always writes an append-only audit record.
    """
    store = SqlAlchemyPrivacyStore(session)
    try:
        conversation = await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    await enforce_rate_limit(f"contact-share:{principal.subject}", 20, 300)
    # Keep block state stable until the disclosure and its audit event commit.
    conversation = await store.lock_conversation(conversation.id)
    if await store.is_blocked(conversation, principal.subject):
        raise HTTPException(status_code=403, detail="You cannot share contact details with this person")
    try:
        # The disclosure and its audit event are one security-sensitive unit:
        # neither should persist if the other write fails.
        share = await store.add_contact_share(
            conversation,
            principal.subject,
            payload,
            commit=False,
        )
        await store.record_audit_async(
            principal.subject,
            f"contact_share_{payload.field}",
            conversation.request_id,
            conversation.donor_id,
            {"conversation_id": conversation.id},
            commit=False,
        )
        await session.commit()
    except ValueError as exc:
        await session.rollback()
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    except Exception:
        await session.rollback()
        raise
    await _send_and_record_fcm(
        session,
        event_type="contact_share",
        event_key=str(share.id),
        recipients=await _conversation_recipient(session, conversation, principal.subject),
        title="Contact details shared",
        body=f"The other person shared their {payload.field} with you.",
        data={"type": "contact_share", "request_id": conversation.request_id, "conversation_id": conversation.id},
    )
    return ContactShareOut(
        share_id=share.id,
        conversation_id=share.conversation_id,
        shared_by=share.shared_by,
        field=share.field,
        value=share.value,
        created_at=share.created_at,
    )


@app.post("/v1/conversations/{conversation_id}/report", response_model=ConversationModerationOut)
async def report_conversation_participant(
    conversation_id: str,
    payload: ConversationModerationIn | None = None,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Report the other participant of a conversation.

    Either participant may report the other, so this is not limited to the
    requester-only contact endpoints.
    """
    store = SqlAlchemyPrivacyStore(session)
    try:
        conversation = await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    await enforce_rate_limit(f"conversation-report:{principal.subject}", 10, 300)
    other = await store.other_participant_user_id(conversation, principal.subject)
    await store.record_audit_async(
        principal.subject,
        "conversation_reported",
        conversation.request_id,
        conversation.donor_id,
        {
            "conversation_id": conversation.id,
            "reported_id": other,
            "reason_provided": bool(payload and payload.reason and payload.reason.strip()),
        },
    )
    return ConversationModerationOut(conversation_id=conversation.id, action="reported")


@app.post("/v1/conversations/{conversation_id}/block", response_model=ConversationModerationOut)
async def block_conversation_participant(
    conversation_id: str,
    payload: ConversationModerationIn | None = None,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(get_active_postgres_principal),
):
    """Block the other participant of a conversation.

    The block is persisted as enforceable state: the blocked participant can no
    longer send messages or share contact details, and no push is delivered to
    the blocker. Either participant may block the other.
    """
    store = SqlAlchemyPrivacyStore(session)
    try:
        conversation = await store.conversation_for_participant(conversation_id, principal.subject)
    except KeyError:
        raise HTTPException(status_code=404, detail="Conversation not found") from None
    except PermissionError:
        raise HTTPException(status_code=403, detail="Not a participant in this conversation") from None
    await enforce_rate_limit(f"conversation-block:{principal.subject}", 10, 300)
    # Message and contact-share routes acquire this same lock before checking
    # block state; the block becomes atomic with respect to those operations.
    conversation = await store.lock_conversation(conversation.id)
    other = await store.other_participant_user_id(conversation, principal.subject)
    if other is None:
        raise HTTPException(status_code=400, detail="No other participant to block")
    try:
        await store.block_participant(
            conversation,
            principal.subject,
            other,
            (payload.reason if payload else ""),
            commit=False,
        )
        await store.record_audit_async(
            principal.subject,
            "conversation_blocked",
            conversation.request_id,
            conversation.donor_id,
            {"conversation_id": conversation.id, "blocked_id": other},
            commit=False,
        )
        await session.commit()
    except Exception:
        await session.rollback()
        raise
    return ConversationModerationOut(conversation_id=conversation.id, action="blocked")
