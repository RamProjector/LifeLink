from __future__ import annotations

import base64
import binascii
import hashlib
import math
import os
import re
from datetime import datetime, timezone
from typing import Literal
from urllib.parse import urlsplit
from uuid import UUID, uuid4

from cryptography.hazmat.primitives.asymmetric import ec
from fastapi import APIRouter, Depends, Header, HTTPException, Query, Request, status
from pydantic import BaseModel, Field, field_validator
from sqlalchemy import func, select, text
from sqlalchemy.ext.asyncio import AsyncSession

from . import admin_push
from .audit_context import get_audit_request_context, normalized_audit_action
from .db import get_db_session
from .db_models import Donor, EmergencyRequest, LifeLinkProfile
from .ids_rules import ids_admin_cooldown_seconds, ids_rule_threshold, ids_rule_window_minutes
from .security import Principal, device_class, get_active_postgres_principal, require_verified_email

router = APIRouter(prefix="/v1/admin", tags=["admin"])


def _configured_admin_ids() -> set[str]:
    """Server-managed allowlist; never derive administrative access from user_metadata."""
    return {
        item.strip()
        for setting in (
            "LIFELINK_ADMIN_USER_IDS",
            "LIFELINK_ADDITIONAL_ADMIN_USER_IDS",
            # A separate additive key lets an initial administrator be enabled
            # without replacing existing production allowlist entries.
            "LIFELINK_ADMIN_USER_IDS_EXTRA",
            # One-time bootstrap allowlist; kept separate so existing entries are untouched.
            "LIFELINK_BOOTSTRAP_ADMIN_USER_IDS",
        )
        for item in os.getenv(setting, "").split(",")
        if item.strip()
    }

def _bootstrap_admin_ids() -> set[str]:
    """Explicit owner bootstrap identities temporarily exempt from mandatory MFA."""
    return {
        item.strip()
        for item in os.getenv("LIFELINK_BOOTSTRAP_ADMIN_USER_IDS", "").split(",")
        if item.strip()
    }



async def _enforce_admin_surface_cooldown(session: AsyncSession, principal: Principal) -> None:
    cooldown_seconds = ids_admin_cooldown_seconds()
    if cooldown_seconds <= 0:
        return
    thresholds = {
        "security.admin_access.denied": ids_rule_threshold("IDS-03", 5),
        "security.admin_mfa.assurance_denied": ids_rule_threshold("IDS-06", 3),
        "security.admin_mfa.factor_count_denied": ids_rule_threshold("IDS-07", 3),
        "security.admin_permission.denied": ids_rule_threshold("IDS-08", 3),
    }
    denial_counts = await session.execute(text(
        "WITH thresholds(action, threshold) AS (VALUES "
        "('security.admin_access.denied', CAST(:threshold_admin_access AS bigint)), "
        "('security.admin_mfa.assurance_denied', CAST(:threshold_mfa_assurance AS bigint)), "
        "('security.admin_mfa.factor_count_denied', CAST(:threshold_mfa_factor_count AS bigint)), "
        "('security.admin_permission.denied', CAST(:threshold_permission AS bigint))) "
        "SELECT audit.action, count(*) AS attempts, "
        "GREATEST(1, CEIL(EXTRACT(EPOCH FROM ("
        "(array_agg(audit.timestamp ORDER BY audit.timestamp))["
        "GREATEST(count(*) - thresholds.threshold + 1, 1)::integer] + "
        "make_interval(secs => :cooldown_seconds) - statement_timestamp())))::integer) "
        "AS retry_after_seconds FROM audit_events audit "
        "JOIN thresholds ON thresholds.action = audit.action "
        "WHERE audit.actor_id = :actor_id AND audit.outcome = 'denied' "
        "AND audit.timestamp >= statement_timestamp() - make_interval(secs => :cooldown_seconds) "
        "GROUP BY audit.action, thresholds.threshold"
    ), {
        "actor_id": principal.subject,
        "cooldown_seconds": cooldown_seconds,
        "threshold_admin_access": thresholds["security.admin_access.denied"],
        "threshold_mfa_assurance": thresholds["security.admin_mfa.assurance_denied"],
        "threshold_mfa_factor_count": thresholds["security.admin_mfa.factor_count_denied"],
        "threshold_permission": thresholds["security.admin_permission.denied"],
    })
    qualifying_denials = [
        row for row in denial_counts.mappings().all()
        if int(row["attempts"]) >= thresholds.get(row["action"], 10**9)
    ]
    if qualifying_denials:
        retry_after = max(int(row["retry_after_seconds"]) for row in qualifying_denials)
        raise HTTPException(
            status_code=status.HTTP_429_TOO_MANY_REQUESTS,
            detail="Administrator access is temporarily rate-limited after repeated security denials. Try again after the indicated cooldown.",
            headers={"Retry-After": str(retry_after)},
        )


async def require_admin_identity(
    request: Request,
    principal: Principal = Depends(get_active_postgres_principal),
    session: AsyncSession = Depends(get_db_session),
) -> Principal:
    if principal.subject == "development-user":
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Sign in with an authenticated account")
    require_verified_email(principal)
    await _enforce_admin_surface_cooldown(session, principal)
    if principal.subject not in _configured_admin_ids():
        await _record_denied_admin_attempt(
            session, principal, request, rule_id="IDS-03", action="security.admin_access.denied",
            severity="high", threshold=5,
            summary="Repeated attempts to access administrator endpoints without authorization",
        )
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Administrator access is required")
    if not principal.session_id:
        await _record_denied_admin_attempt(
            session, principal, request, rule_id="IDS-04", action="security.admin_session.missing",
            severity="medium", threshold=3,
            summary="Administrator endpoint accessed without a Supabase session identifier",
        )
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Session context is missing. Sign in again to establish a secure session.",
            headers={"WWW-Authenticate": "Bearer"},
        )
    if principal.session_id:
        revoked = await session.scalar(
            text(
                "SELECT EXISTS (SELECT 1 FROM lifelink_user_sessions "
                "WHERE session_id = :session_id AND revoked_at IS NOT NULL)"
            ),
            {"session_id": principal.session_id},
        )
        if revoked:
            await _record_denied_admin_attempt(
                session, principal, request, rule_id="IDS-05", action="security.revoked_session.reuse",
                severity="high", threshold=1,
                summary="A revoked administrator session attempted to access a protected endpoint",
            )
            raise HTTPException(
                status_code=status.HTTP_401_UNAUTHORIZED,
                detail="This session has been revoked. Sign in again.",
                headers={"WWW-Authenticate": "Bearer"},
            )
    await _enforce_admin_surface_cooldown(session, principal)
    return principal


async def _require_admin_aal2(
    request: Request,
    principal: Principal,
    session: AsyncSession,
) -> Principal:
    if principal.assurance_level != "aal2":
        await _record_denied_admin_attempt(
            session,
            principal,
            request,
            rule_id="IDS-06",
            action="security.admin_mfa.assurance_denied",
            severity="high",
            threshold=3,
            summary="An administrator session attempted protected access without verified MFA assurance",
        )
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Administrator multi-factor verification is required. Complete authenticator verification and sign in again.",
        )
    return principal


async def require_admin_mfa_event(
    request: Request,
    principal: Principal = Depends(get_active_postgres_principal),
    session: AsyncSession = Depends(get_db_session),
) -> Principal:
    """Allow AAL2 administrators to write enrollment receipts, including the first factor."""
    principal = await require_admin_identity(request, principal, session)
    return await _require_admin_aal2(request, principal, session)


async def require_admin(
    request: Request,
    principal: Principal = Depends(get_active_postgres_principal),
    session: AsyncSession = Depends(get_db_session),
) -> Principal:
    """Require an allowlisted identity and active session; bootstrap owner may configure MFA first."""
    principal = await require_admin_identity(request, principal, session)
    if principal.subject in _bootstrap_admin_ids():
        return principal
    principal = await _require_admin_aal2(request, principal, session)
    verified_totp_count = await session.scalar(
        text(
            "SELECT count(*) FROM auth.mfa_factors "
            "WHERE user_id::varchar = CAST(:user_id AS varchar) "
            "AND factor_type = 'totp' AND status = 'verified'"
        ),
        {"user_id": principal.subject},
    ) or 0
    if int(verified_totp_count) < 2:
        await _record_denied_admin_attempt(
            session,
            principal,
            request,
            rule_id="IDS-07",
            action="security.admin_mfa.factor_count_denied",
            severity="high",
            threshold=3,
            summary="An administrator session attempted protected access without two verified TOTP authenticators",
        )
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail=(
                "Two verified TOTP authenticators are required for administrator access. "
                "Complete backup authenticator enrollment."
            ),
        )
    return principal


def require_admin_permission(permission_key: str):
    """Build an endpoint guard with a safe, explicitly staged RBAC rollout.

    The default observe mode preserves the existing allowlist + MFA boundary while
    deployments provision role assignments. Enforce mode requires an active
    administrative role assignment carrying the exact permission key.
    """
    if not re.fullmatch(r"[a-z][a-z0-9_.]{1,99}", permission_key):
        raise ValueError("Invalid administrator permission key")

    async def dependency(
        request: Request,
        principal: Principal = Depends(require_admin),
        session: AsyncSession = Depends(get_db_session),
    ) -> Principal:
        mode = os.getenv("LIFELINK_RBAC_ENFORCEMENT_MODE", "observe").strip().lower()
        if mode not in {"observe", "enforce"}:
            raise HTTPException(
                status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
                detail="Administrator authorization mode is misconfigured",
            )
        if mode == "observe":
            return principal

        granted = await session.scalar(
            text(
                "SELECT EXISTS ("
                "SELECT 1 FROM lifelink_user_roles ur "
                "JOIN lifelink_roles r ON r.id = ur.role_id "
                "LEFT JOIN lifelink_role_permissions rp ON rp.role_id = r.id "
                "LEFT JOIN lifelink_permissions p ON p.id = rp.permission_id "
                "WHERE ur.user_id = CAST(:user_id AS uuid) "
                "AND r.role_key = 'admin' "
                "AND p.permission_key = :permission_key "
                "AND (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp())"
                ")"
            ),
            {
                "user_id": principal.subject,
                "permission_key": permission_key,
            },
        )
        if not granted:
            await _record_denied_admin_attempt(
                session,
                principal,
                request,
                rule_id="IDS-08",
                action="security.admin_permission.denied",
                severity="medium",
                threshold=3,
                summary="An administrator attempted an operation without its required RBAC permission",
            )
            raise HTTPException(
                status_code=status.HTTP_403_FORBIDDEN,
                detail="Your administrator role does not grant this permission",
            )
        return principal

    # Keep the established route-inventory contract: each operational route still
    # exposes an admin authorization dependency, now with a permission-specific guard.
    dependency.__name__ = "require_admin"
    dependency.__qualname__ = "require_admin"
    dependency.permission_key = permission_key  # type: ignore[attr-defined]
    return dependency


async def _record_denied_admin_attempt(
    session: AsyncSession,
    principal: Principal,
    request: Request,
    *,
    rule_id: str,
    action: str,
    severity: str,
    threshold: int,
    summary: str,
) -> None:
    """Persist denied admin access and raise a deduplicated alert after a threshold."""
    threshold = ids_rule_threshold(rule_id, threshold)
    cooldown_seconds = ids_admin_cooldown_seconds() if rule_id in {"IDS-03", "IDS-06", "IDS-07", "IDS-08"} else 0
    window_seconds = cooldown_seconds or ids_rule_window_minutes(rule_id, 10) * 60
    window_minutes = (window_seconds + 59) // 60
    correlation_id = _correlation_id(request.headers.get("x-correlation-id"))
    await _write_audit(
        session,
        principal.subject,
        action,
        request=request,
        session_id=principal.session_id,
        session_expires_at=principal.session_expires_at,
        outcome="denied",
        target_type="admin_api",
        target_id=request.url.path[:128],
        correlation_id=correlation_id,
        metadata={"method": request.method, "rule_id": rule_id},
    )
    count = await session.scalar(
        text(
            "SELECT count(*) FROM audit_events "
            "WHERE actor_id = :actor_id AND action = :action AND outcome = 'denied' "
            "AND timestamp >= statement_timestamp() - make_interval(secs => :window_seconds)"
        ),
        {"actor_id": principal.subject, "action": action, "window_seconds": window_seconds},
    ) or 0
    if count >= threshold:
        await session.execute(
            text(
                "INSERT INTO lifelink_security_alerts "
                "(rule_id, severity, status, user_id, session_id, summary, evidence, occurrences, correlation_id) "
                "VALUES (:rule_id, :severity, 'open', :user_id, :session_id, :summary, "
                "CAST(:evidence AS jsonb), :occurrences, :correlation_id) "
                "ON CONFLICT (rule_id, user_id) "
                "WHERE status IN ('open', 'acknowledged', 'investigating') "
                "DO UPDATE SET last_seen_at = now(), occurrences = lifelink_security_alerts.occurrences + 1, "
                "session_id = EXCLUDED.session_id, "
                "evidence = jsonb_set(EXCLUDED.evidence, '{response_history}', "
                "COALESCE(lifelink_security_alerts.evidence->'response_history', '[]'::jsonb), true), "
                "correlation_id = EXCLUDED.correlation_id"
            ),
            {
                "rule_id": rule_id,
                "severity": severity,
                "user_id": principal.subject,
                "session_id": principal.session_id,
                "summary": summary,
                "evidence": __import__("json").dumps({
                    "attempt_count": int(count),
                    "window_minutes": window_minutes,
                    "window_seconds": window_seconds,
                    "endpoint": request.url.path[:128],
                    "method": request.method,
                    "prevention": "admin_surface_cooldown" if rule_id in {"IDS-03", "IDS-06", "IDS-07", "IDS-08"} else "authorization_denied",
                    "cooldown_seconds": cooldown_seconds,
                }),
                "occurrences": int(count),
                "correlation_id": correlation_id,
            },
        )
    # Detect a distributed Admin-surface access campaign from one observed
    # network peer. This is alert-only: shared NAT/proxy addresses are not safe
    # automatic blocking keys, so no source-IP ban is applied.
    peer_ip = request.client.host if request and request.client else None
    if peer_ip:
        # Use a stable one-way network fingerprint for alert deduplication.
        # The raw peer address remains only in the existing restricted audit
        # envelope; it is not copied into the alert evidence or alert key.
        peer_key = hashlib.sha256(peer_ip.encode("utf-8")).hexdigest()[:32]
        ids10_threshold = ids_rule_threshold("IDS-10", 8)
        ids10_window_minutes = ids_rule_window_minutes("IDS-10", 10)
        distinct_subjects = await session.scalar(
            text(
                "SELECT count(DISTINCT actor_id) FROM audit_events "
                "WHERE ip_address = :ip_address AND outcome = 'denied' "
                "AND timestamp >= now() - make_interval(mins => :window_minutes) "
                "AND (action LIKE 'security.admin.%' OR action LIKE 'security.admin_access.%' "
                "OR action LIKE 'security.admin_session.%' OR action LIKE 'security.admin_mfa.%' "
                "OR action = 'security.admin_permission.denied' "
                "OR action = 'security.revoked_session.reuse')"
            ),
            {"ip_address": peer_ip, "window_minutes": ids10_window_minutes},
        ) or 0
        if int(distinct_subjects) >= ids10_threshold:
            await session.execute(
                text(
                    "INSERT INTO lifelink_security_alerts "
                    "(rule_id, severity, status, user_id, session_id, summary, evidence, occurrences, correlation_id) "
                    "VALUES ('IDS-10', 'medium', 'open', :user_id, :session_id, "
                    "'Multiple administrator identities were denied from one observed network peer', "
                    "CAST(:evidence AS jsonb), :occurrences, :correlation_id) "
                    "ON CONFLICT (rule_id, user_id) WHERE status IN ('open', 'acknowledged', 'investigating') "
                    "DO UPDATE SET last_seen_at = now(), "
                    "occurrences = GREATEST(lifelink_security_alerts.occurrences, EXCLUDED.occurrences), "
                    "evidence = jsonb_set(EXCLUDED.evidence, '{response_history}', "
                     "COALESCE(lifelink_security_alerts.evidence->'response_history', '[]'::jsonb), true), "
                    "correlation_id = COALESCE(EXCLUDED.correlation_id, lifelink_security_alerts.correlation_id)"
                ),
                {
                    "user_id": "network:" + peer_key,
                    "session_id": None,
                    "evidence": __import__("json").dumps({
                        "rule_id": "IDS-10",
                        "window_minutes": ids10_window_minutes,
                        "distinct_denied_subjects": int(distinct_subjects),
                        "peer_fingerprint": peer_key,
                        "response": "alert_only_no_ip_block",
                    }),
                    "occurrences": int(distinct_subjects),
                    "correlation_id": correlation_id,
                },
            )
    await session.commit()
    # Active prevention: repeated denied access is throttled at the server-side
    # administrator boundary. The rolling audit window is shared across API
    # instances, so an attacker cannot bypass the cooldown by reaching another
    # worker. This affects only the protected Admin surface; it does not suspend
    # the underlying LifeLink account or block ordinary requester/donor APIs.
    if count >= threshold and cooldown_seconds > 0:
        raise HTTPException(
            status_code=status.HTTP_429_TOO_MANY_REQUESTS,
            detail="Administrator access is temporarily rate-limited after repeated security denials. Try again after the indicated cooldown.",
            headers={"Retry-After": str(cooldown_seconds)},
        )


class AdminAlertUpdate(BaseModel):
    status: str = Field(pattern="^(acknowledged|investigating|resolved|false_positive)$")
    reason: str | None = Field(default=None, min_length=10, max_length=500)

    @field_validator("reason")
    @classmethod
    def validate_reason(cls, value: str | None) -> str | None:
        if value is None:
            return None
        normalized = value.strip()
        if len(normalized) < 10:
            raise ValueError("A meaningful response reason is required")
        return normalized

class AdminAlertEscalation(BaseModel):
    severity: Literal["high", "critical"]
    reason: str = Field(min_length=10, max_length=500)

    @field_validator("reason")
    @classmethod
    def validate_reason(cls, value: str) -> str:
        normalized = value.strip()
        if len(normalized) < 10:
            raise ValueError("A meaningful escalation reason is required")
        return normalized



class AdminProfileUpdate(BaseModel):
    role: str = Field(pattern="^(requester|donor)$")
    can_request: bool
    can_donate: bool
    donor_access_restricted: bool | None = None


class AdminUserSuspensionIn(BaseModel):
    duration_minutes: int = Field(ge=5, le=43200)
    reason: str = Field(min_length=5, max_length=500)

    @field_validator("reason")
    @classmethod
    def validate_reason(cls, value: str) -> str:
        normalized = value.strip()
        if len(normalized) < 5:
            raise ValueError("A meaningful suspension reason is required")
        return normalized


class AdminMfaAuditEvent(BaseModel):
    event_type: Literal[
        "factor_enrollment_verified",
        "backup_factor_verified",
        "factor_replacement_verified",
        "factor_removal_requested",
        "recovery_reenrollment_verified",
    ]
    verified_factor_count: int = Field(ge=0, le=10)
    ticket_reference: str | None = Field(default=None, min_length=3, max_length=64, pattern=r"^[A-Za-z0-9][A-Za-z0-9._-]{2,63}$")

class AdminMfaRecoveryApproval(BaseModel):
    target_admin_id: UUID
    ticket_reference: str = Field(min_length=3, max_length=64, pattern=r"^[A-Za-z0-9][A-Za-z0-9._-]{2,63}$")


def _audit_action_kind(action: str) -> str:
    """Map detailed event names to the normalized CRUD action vocabulary."""
    return normalized_audit_action(action)


async def _write_audit(
    session: AsyncSession,
    actor_id: str,
    action: str,
    *,
    request: Request | None = None,
    session_id: str | None = None,
    session_expires_at: datetime | None = None,
    outcome: str = "success",
    target_type: str | None = None,
    target_id: str | None = None,
    correlation_id: str | None = None,
    metadata: dict | None = None,
) -> None:
    # IP and device context are derived from the ASGI request, never client-supplied
    # headers. Do not trust X-Forwarded-For until the deployment's trusted-proxy
    # configuration is explicitly verified.
    peer_ip = request.client.host if request and request.client else None
    device_used = device_class(request.headers.get("user-agent") if request else None)
    if correlation_id is None:
        correlation_id = get_audit_request_context().correlation_id
    if session_id:
        await session.execute(
            text(
                "INSERT INTO lifelink_user_sessions "
                "(session_id, user_id, device_used, ip_address, created_at, last_seen_at, expires_at, status) "
                "VALUES (:session_id, :user_id, :device_used, :ip_address, :now, :now, :expires_at, 'active') "
                "ON CONFLICT (session_id) DO UPDATE SET "
                "last_seen_at = EXCLUDED.last_seen_at, "
                "device_used = EXCLUDED.device_used, "
                "ip_address = COALESCE(EXCLUDED.ip_address, lifelink_user_sessions.ip_address), "
                "expires_at = COALESCE(EXCLUDED.expires_at, lifelink_user_sessions.expires_at), "
                "status = CASE WHEN lifelink_user_sessions.revoked_at IS NULL THEN 'active' ELSE 'revoked' END"
            ),
            {
                "session_id": session_id,
                "user_id": actor_id,
                "device_used": device_used,
                "ip_address": peer_ip,
                "now": datetime.now(timezone.utc),
                "expires_at": session_expires_at,
            },
        )
    event_time = datetime.now(timezone.utc)
    await session.execute(
        text(
            "INSERT INTO audit_events "
            "(id, log_id, actor_id, action, actions, description, session_id, ip_address, "
            "timestamp, device_used, metadata, created_at, outcome, target_type, target_id, correlation_id) "
            "VALUES (:id, :log_id, :actor_id, :action, :actions, :description, :session_id, "
            ":ip_address, :timestamp, :device_used, CAST(:metadata AS jsonb), :created_at, :outcome, "
            ":target_type, :target_id, :correlation_id)"
        ),
        {
            "id": str(uuid4()),
            "log_id": uuid4(),
            "actor_id": actor_id,
            "action": action[:64],
            "actions": _audit_action_kind(action),
            "description": action.replace(".", " ").replace("_", " ")[:500],
            "session_id": session_id,
            "ip_address": peer_ip,
            "timestamp": event_time,
            "device_used": device_used,
            "metadata": __import__("json").dumps(metadata or {}),
            "created_at": event_time,
            "outcome": outcome,
            "target_type": target_type,
            "target_id": target_id,
            "correlation_id": correlation_id,
        },
    )


_SENSITIVE_AUDIT_KEY = re.compile(
    r"(?:email|phone|address|location|latitude|longitude|blood|token|password|secret|"
    r"authorization|credential|request.?body|payload|contact.?info|birth.?date)",
    re.IGNORECASE,
)


def _safe_audit_metadata(value, *, depth: int = 0):
    """Bound and redact untrusted metadata before showing it in the admin UI."""
    if depth >= 5:
        return "[TRUNCATED]"
    if isinstance(value, dict):
        safe = {}
        for key, item in list(value.items())[:50]:
            name = str(key)[:100]
            safe[name] = "[REDACTED]" if _SENSITIVE_AUDIT_KEY.search(name) else _safe_audit_metadata(
                item, depth=depth + 1
            )
        if len(value) > 50:
            safe["_truncated"] = True
        return safe
    if isinstance(value, (list, tuple)):
        safe = [_safe_audit_metadata(item, depth=depth + 1) for item in value[:50]]
        if len(value) > 50:
            safe.append("[TRUNCATED]")
        return safe
    if isinstance(value, str):
        return value[:1000]
    if value is None or isinstance(value, (bool, int, float)):
        return value
    return str(value)[:1000]


def _correlation_id(value: str | None) -> str:
    # Client-provided IDs are untrusted and bounded; generate one if invalid.
    if value and re.fullmatch(r"[A-Za-z0-9._:-]{1,80}", value):
        return value
    return str(uuid4())


@router.get("/preflight")
async def admin_identity_preflight(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_identity),
    x_correlation_id: str | None = Header(default=None),
):
    """Confirm allowlist/session eligibility before MFA without returning admin data.

    This endpoint intentionally remains available at AAL1 for first-time MFA
    enrollment. All operational admin endpoints, including /me, must require
    AAL2 when backend MFA enforcement is enabled.
    """
    await _write_audit(
        session, principal.subject, "admin.identity.preflight", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="admin_identity_preflight",
        correlation_id=_correlation_id(x_correlation_id),
        metadata={"purpose": "mfa_enrollment"},
    )
    await session.commit()
    return {
        "authorized": True,
        # Only identities explicitly placed in the separate bootstrap allowlist
        # may enter the console at AAL1 to configure the MFA policy.
        "mfa_required": principal.subject not in _bootstrap_admin_ids(),
    }


@router.post("/mfa/recovery-approvals")
async def admin_mfa_recovery_approval(
    payload: AdminMfaRecoveryApproval,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.mfa.recovery.approve")),
    x_correlation_id: str | None = Header(default=None),
):
    """Record one distinct AAL2 administrator approval for another admin's recovery."""
    target_id = str(payload.target_admin_id)
    if target_id not in _configured_admin_ids():
        raise HTTPException(status_code=404, detail="Recovery target is not an eligible administrator")
    if principal.subject == target_id:
        raise HTTPException(status_code=403, detail="The recovering administrator cannot approve their own recovery")

    await session.execute(
        text(
            "INSERT INTO lifelink_admin_mfa_recovery_approvals "
            "(ticket_reference, target_user_id, operator_user_id, approved_at, expires_at) "
            "VALUES (:ticket, CAST(:target AS uuid), CAST(:operator AS uuid), "
            "statement_timestamp(), statement_timestamp() + interval '24 hours') "
            "ON CONFLICT (ticket_reference, target_user_id, operator_user_id) DO UPDATE "
            "SET approved_at = statement_timestamp(), "
            "expires_at = statement_timestamp() + interval '24 hours' "
            "WHERE lifelink_admin_mfa_recovery_approvals.consumed_at IS NULL "
            "AND lifelink_admin_mfa_recovery_approvals.expires_at <= statement_timestamp()"
        ),
        {"ticket": payload.ticket_reference, "target": target_id, "operator": principal.subject},
    )
    approval_state = (await session.execute(
        text(
            "SELECT consumed_at, expires_at > statement_timestamp() AS is_active "
            "FROM lifelink_admin_mfa_recovery_approvals "
            "WHERE ticket_reference = :ticket AND target_user_id = CAST(:target AS uuid) "
            "AND operator_user_id = CAST(:operator AS uuid)"
        ),
        {"ticket": payload.ticket_reference, "target": target_id, "operator": principal.subject},
    )).mappings().first()
    if approval_state is None or approval_state["consumed_at"] is not None or not approval_state["is_active"]:
        await session.rollback()
        return {"recorded": False, "distinct_approvals": 0, "required_approvals": 2}
    approvals = int(await session.scalar(
        text(
            "SELECT count(DISTINCT operator_user_id) FROM lifelink_admin_mfa_recovery_approvals "
            "WHERE ticket_reference = :ticket AND target_user_id = CAST(:target AS uuid) "
            "AND consumed_at IS NULL AND expires_at > statement_timestamp()"
        ),
        {"ticket": payload.ticket_reference, "target": target_id},
    ) or 0)
    await _write_audit(
        session, principal.subject, "admin.mfa.recovery_operator_approved",
        request=request, session_id=principal.session_id,
        session_expires_at=principal.session_expires_at,
        target_type="admin_mfa_recovery", target_id=target_id,
        correlation_id=_correlation_id(x_correlation_id),
        metadata={"ticket_reference": payload.ticket_reference, "distinct_operator_approvals": approvals},
    )
    await session.commit()
    return {"recorded": True, "distinct_approvals": approvals, "required_approvals": 2}


@router.post("/mfa/events")
async def admin_mfa_event(
    payload: AdminMfaAuditEvent,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_mfa_event),
    x_correlation_id: str | None = Header(default=None),
):
    """Record an AAL2 MFA lifecycle receipt reconciled to Supabase's factor inventory.

    The client-reported count is retained only for discrepancy review; it is never
    treated as evidence. Recovery receipts still require external two-operator
    approval and an independently reconciled incident ticket.
    """
    if payload.event_type == "recovery_reenrollment_verified" and not payload.ticket_reference:
        raise HTTPException(status_code=422, detail="An incident recovery ticket reference is required")

    # The caller's count is useful for detecting stale UI state, but it is never
    # accepted as proof. Reconcile every lifecycle receipt against Supabase's
    # server-managed factor inventory before writing an audit claim.
    verified_totp_count = int(await session.scalar(
        text(
            "SELECT count(*) FROM auth.mfa_factors "
            "WHERE user_id::varchar = CAST(:user_id AS varchar) "
            "AND factor_type = 'totp' AND status = 'verified'"
        ),
        {"user_id": principal.subject},
    ) or 0)
    minimum_verified_factors = {
        "factor_enrollment_verified": 1,
        "backup_factor_verified": 2,
        "factor_replacement_verified": 2,
        "factor_removal_requested": 3,
        "recovery_reenrollment_verified": 2,
    }[payload.event_type]
    if verified_totp_count < minimum_verified_factors:
        raise HTTPException(
            status_code=409,
            detail="Supabase's verified authenticator inventory does not satisfy this MFA lifecycle action.",
        )

    if payload.event_type == "recovery_reenrollment_verified":
        # Serialize consumption per target/ticket so concurrent receipts cannot reuse approvals.
        approval_key = f"{payload.ticket_reference}:{principal.subject}"
        await session.scalar(
            text("SELECT pg_advisory_xact_lock(hashtextextended(:approval_key, 0))"),
            {"approval_key": approval_key},
        )
        approval_count = int(await session.scalar(
            text(
                "SELECT count(DISTINCT operator_user_id) "
                "FROM lifelink_admin_mfa_recovery_approvals "
                "WHERE ticket_reference = :ticket AND target_user_id = CAST(:target AS uuid) "
                "AND operator_user_id <> CAST(:target AS uuid) "
                "AND consumed_at IS NULL AND expires_at > statement_timestamp()"
            ),
            {"ticket": payload.ticket_reference, "target": principal.subject},
        ) or 0)
        if approval_count < 2:
            raise HTTPException(
                status_code=409,
                detail="Two distinct, unexpired operator approvals are required before recovery can be recorded.",
            )
        consumed = await session.execute(
            text(
                "UPDATE lifelink_admin_mfa_recovery_approvals SET consumed_at = statement_timestamp() "
                "WHERE ticket_reference = :ticket AND target_user_id = CAST(:target AS uuid) "
                "AND operator_user_id <> CAST(:target AS uuid) "
                "AND consumed_at IS NULL AND expires_at > statement_timestamp() "
                "RETURNING operator_user_id"
            ),
            {"ticket": payload.ticket_reference, "target": principal.subject},
        )
        consumed_operators = {str(row[0]) for row in consumed.fetchall()}
        if len(consumed_operators) < 2:
            await session.rollback()
            raise HTTPException(
                status_code=409,
                detail="Two distinct, unexpired operator approvals are required before recovery can be recorded.",
            )

    action = {
        "factor_enrollment_verified": "admin.mfa.factor_enrollment_verified",
        "backup_factor_verified": "admin.mfa.backup_factor_verified",
        "factor_replacement_verified": "admin.mfa.factor_replacement_verified",
        "factor_removal_requested": "admin.mfa.factor_removal_requested",
        "recovery_reenrollment_verified": "admin.mfa.recovery_reenrollment_verified",
    }[payload.event_type]
    metadata = {
        "event_type": payload.event_type,
        "verified_factor_count": verified_totp_count,
        "client_reported_factor_count": payload.verified_factor_count,
        "evidence_source": "server_confirmed_supabase_auth_factor_inventory",
    }
    if payload.ticket_reference:
        metadata["ticket_reference"] = payload.ticket_reference
    await _write_audit(
        session,
        principal.subject,
        action,
        request=request,
        session_id=principal.session_id,
        session_expires_at=principal.session_expires_at,
        target_type="admin_mfa",
        target_id=payload.event_type,
        correlation_id=_correlation_id(x_correlation_id),
        metadata=metadata,
    )
    await session.commit()
    return {"recorded": True}


@router.get("/me")
async def admin_me(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("dashboard.read")),
    x_correlation_id: str | None = Header(default=None),
):
    await _write_audit(
        session, principal.subject, "admin.session.verified", request=request, session_id=principal.session_id, session_expires_at=principal.session_expires_at, target_type="admin_session",
        correlation_id=_correlation_id(x_correlation_id),
    )
    await session.commit()
    return {"is_admin": True, "subject": principal.subject}


@router.get("/dashboard")
async def admin_dashboard(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("dashboard.read")),
    x_correlation_id: str | None = Header(default=None),
):
    correlation_id = _correlation_id(x_correlation_id)
    users = await session.scalar(select(func.count()).select_from(LifeLinkProfile)) or 0
    donors = await session.scalar(select(func.count()).select_from(Donor)) or 0
    requests = await session.scalar(select(func.count()).select_from(EmergencyRequest)) or 0
    await _write_audit(session, principal.subject, "admin.dashboard.view", request=request, session_id=principal.session_id, session_expires_at=principal.session_expires_at, target_type="dashboard",
                       correlation_id=correlation_id)
    await session.commit()
    return {
        "users": users,
        "donors": donors,
        "requests": requests,
        "generated_at": datetime.now(timezone.utc),
        "correlation_id": correlation_id,
    }


# users.read intentionally includes the effective RBAC role keys and mapped
# administrative permission summary shown in the user directory. Full role
# registry and assignment-detail endpoints remain separately gated by roles.read.
@router.get("/users")
async def admin_list_users(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("users.read")),
    limit: int = Query(default=50, ge=1, le=100),
    offset: int = Query(default=0, ge=0),
    x_correlation_id: str | None = Header(default=None),
):
    result = await session.execute(
        text(
            "SELECT u.id::varchar AS user_id, COALESCE(u.email, p.email) AS email, "
            "CASE WHEN NOT (to_jsonb(u) ? 'deleted_at') OR NOT (to_jsonb(u) ? 'banned_until') THEN 'unknown' "
            "WHEN NULLIF(to_jsonb(u)->>'deleted_at', '') IS NOT NULL THEN 'deleted' "
            "WHEN NULLIF(to_jsonb(u)->>'banned_until', '')::timestamptz > statement_timestamp() THEN 'banned' "
            "ELSE 'active' END AS account_state, "
            "CASE WHEN to_jsonb(u) ? 'email_confirmed_at' "
            "THEN NULLIF(to_jsonb(u)->>'email_confirmed_at', '') IS NOT NULL ELSE NULL END AS email_confirmed, "
            "CASE WHEN to_jsonb(u) ? 'is_anonymous' "
            "THEN COALESCE(to_jsonb(u)->>'is_anonymous', 'false') = 'true' ELSE NULL END AS is_anonymous, "
            "CASE WHEN EXISTS (SELECT 1 FROM lifelink_security_subject_blocks sb "
            "WHERE sb.user_id = u.id AND sb.revoked_at IS NULL AND sb.blocked_until > statement_timestamp()) "
            "THEN 'restricted' ELSE 'normal' END AS application_access_state, "
            "(SELECT max(sb.blocked_until) FROM lifelink_security_subject_blocks sb "
            "WHERE sb.user_id = u.id AND sb.revoked_at IS NULL AND sb.blocked_until > statement_timestamp()) "
            "AS application_blocked_until, "
            "COALESCE(p.role::varchar, 'unconfigured') AS role, p.display_name, "
            "COALESCE(p.can_request, false) AS can_request, "
            "COALESCE(p.can_donate, false) AS can_donate, "
            "COALESCE(p.donor_access_restricted, false) AS donor_access_restricted, "
            "COALESCE(p.created_at, u.created_at) AS created_at, "
            "(p.user_id IS NOT NULL) AS has_profile, "
            "COALESCE(array_agg(DISTINCT r.role_key ORDER BY r.role_key) "
            "FILTER (WHERE r.role_key IS NOT NULL), ARRAY[]::varchar[]) AS rbac_roles, "
            "COALESCE(array_agg(DISTINCT perm.permission_key ORDER BY perm.permission_key) "
            "FILTER (WHERE perm.permission_key IS NOT NULL), ARRAY[]::varchar[]) AS rbac_permissions "
            "FROM auth.users u "
            "LEFT JOIN lifelink_profiles p ON p.user_id = u.id::varchar "
            "LEFT JOIN lifelink_user_roles ur ON ur.user_id = u.id "
            "AND (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp()) "
            "LEFT JOIN lifelink_roles r ON r.id = ur.role_id "
            "LEFT JOIN lifelink_role_permissions rp ON rp.role_id = r.id "
            "LEFT JOIN lifelink_permissions perm ON perm.id = rp.permission_id "
            "GROUP BY u.id, u.email, u.created_at, p.user_id, p.email, p.role, "
            "p.display_name, p.can_request, p.can_donate, p.donor_access_restricted, p.created_at "
            "ORDER BY COALESCE(p.created_at, u.created_at) DESC, u.id "
            "LIMIT :limit OFFSET :offset"
        ),
        {"limit": limit, "offset": offset},
    )
    users = result.mappings().all()
    total = await session.scalar(text("SELECT count(*) FROM auth.users")) or 0
    # In enforce mode, user inventory and role-assignment disclosure are separate
    # capabilities. Match the dedicated /users/{id}/roles endpoint's roles.read
    # grant instead of implicitly exposing assignments through users.read.
    can_read_roles = True
    if os.getenv("LIFELINK_RBAC_ENFORCEMENT_MODE", "observe").strip().lower() == "enforce":
        can_read_roles = bool(await session.scalar(
            text(
                "SELECT EXISTS ("
                "SELECT 1 FROM lifelink_user_roles ur "
                "JOIN lifelink_roles r ON r.id = ur.role_id "
                "JOIN lifelink_role_permissions rp ON rp.role_id = r.id "
                "JOIN lifelink_permissions p ON p.id = rp.permission_id "
                "WHERE ur.user_id = CAST(:user_id AS uuid) "
                "AND r.role_key = 'admin' AND p.permission_key = 'roles.read' "
                "AND (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp())"
                ")"
            ),
            {"user_id": principal.subject},
        ))
    await _write_audit(session, principal.subject, "admin.users.list", request=request, session_id=principal.session_id, session_expires_at=principal.session_expires_at, target_type="user_list",
                       correlation_id=_correlation_id(x_correlation_id), metadata={"limit": limit, "offset": offset})
    await session.commit()
    items = []
    for row in users:
        item = {
            **dict(row),
            "created_at": row["created_at"].isoformat() if row["created_at"] else None,
            "is_self": str(row["user_id"]) == principal.subject,
        }
        if not can_read_roles:
            item.pop("rbac_roles", None)
            item.pop("rbac_permissions", None)
        items.append(item)
    return {
        "items": items,
        "total": total,
        "limit": limit,
        "offset": offset,
    }


@router.patch("/users/{user_id}")
async def admin_update_user(
    user_id: str,
    payload: AdminProfileUpdate,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("users.update")),
    x_correlation_id: str | None = Header(default=None),
):
    if user_id == principal.subject:
        raise HTTPException(status_code=409, detail="Administrators cannot change their own user capabilities here")
    row = await session.get(LifeLinkProfile, user_id)
    if row is None:
        raise HTTPException(status_code=404, detail="User profile not found")
    before = {
        "role": row.role.value if hasattr(row.role, "value") else str(row.role),
        "can_request": row.can_request,
        "can_donate": row.can_donate,
        "donor_access_restricted": row.donor_access_restricted,
    }
    from .db_models import LifeLinkRoleEnum
    row.role = LifeLinkRoleEnum(payload.role)
    row.can_request = payload.can_request
    row.can_donate = payload.can_donate
    # The restriction is an independent administrator decision. Preserve it
    # when an unrelated capability changes; legacy clients that explicitly
    # change donor capability retain the historical disable/enable behavior.
    if payload.donor_access_restricted is not None:
        row.donor_access_restricted = payload.donor_access_restricted
    elif payload.can_donate != before["can_donate"]:
        row.donor_access_restricted = not payload.can_donate
    row.updated_at = datetime.now(timezone.utc)
    after = payload.model_dump() | {
        "donor_access_restricted": row.donor_access_restricted,
    }
    await _write_audit(
        session, principal.subject, "admin.user.update", request=request, session_id=principal.session_id, session_expires_at=principal.session_expires_at, target_type="user", target_id=user_id,
        correlation_id=_correlation_id(x_correlation_id),
        metadata={"before": before, "after": after},
    )
    await session.commit()
    return {
        "user_id": row.user_id,
        "role": payload.role,
        "can_request": row.can_request,
        "can_donate": row.can_donate,
        "donor_access_restricted": row.donor_access_restricted,
    }


@router.post("/users/{user_id}/suspension")
async def admin_suspend_user(
    user_id: str,
    payload: AdminUserSuspensionIn,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("users.suspend")),
    x_correlation_id: str | None = Header(default=None),
):
    """Temporarily deny this account at every authenticated application API boundary."""
    try:
        target_id = str(UUID(user_id))
    except ValueError as exc:
        raise HTTPException(status_code=422, detail="A valid user ID is required") from exc
    if target_id == principal.subject:
        raise HTTPException(status_code=409, detail="Administrators cannot restrict their own account")
    exists = await session.scalar(
        text("SELECT EXISTS (SELECT 1 FROM auth.users WHERE id = CAST(:user_id AS uuid))"),
        {"user_id": target_id},
    )
    if not exists:
        raise HTTPException(status_code=404, detail="User account not found")
    # Serialize simultaneous restriction requests for one account so concurrent
    # operators cannot silently overwrite each other's incident record.
    await session.execute(
        text("SELECT pg_advisory_xact_lock(hashtextextended(CAST(:user_id AS text), 728194621))"),
        {"user_id": target_id},
    )
    # Preserve an expired restriction as incident history before creating a new
    # active restriction. The partial unique index also covers expired unrevoked
    # rows, so close those rows explicitly instead of overwriting their history.
    boundary = await session.scalar(text("SELECT statement_timestamp()"))
    await session.execute(
        text(
            "UPDATE lifelink_security_subject_blocks "
            "SET revoked_at = blocked_until, revoked_by = 'system:expiry' "
            "WHERE user_id = CAST(:user_id AS uuid) AND revoked_at IS NULL "
            "AND blocked_until <= CAST(:boundary AS timestamptz)"
        ),
        {"user_id": target_id, "boundary": boundary},
    )
    active = await session.scalar(
        text(
            "SELECT EXISTS (SELECT 1 FROM lifelink_security_subject_blocks "
            "WHERE user_id = CAST(:user_id AS uuid) AND revoked_at IS NULL "
            "AND blocked_until > CAST(:boundary AS timestamptz))"
        ),
        {"user_id": target_id, "boundary": boundary},
    )
    if active:
        raise HTTPException(status_code=409, detail="This account already has an active application access restriction")
    result = await session.execute(
        text(
            "INSERT INTO lifelink_security_subject_blocks "
            "(user_id, blocked_until, reason, created_by, created_at) "
            "VALUES (CAST(:user_id AS uuid), statement_timestamp() + make_interval(mins => :duration), "
            ":reason, :created_by, statement_timestamp()) "
            "ON CONFLICT (user_id) WHERE revoked_at IS NULL DO UPDATE SET "
            "blocked_until = EXCLUDED.blocked_until, reason = EXCLUDED.reason, "
            "created_by = EXCLUDED.created_by, created_at = statement_timestamp() "
            "RETURNING id, blocked_until"
        ),
        {
            "user_id": target_id,
            "duration": payload.duration_minutes,
            "reason": payload.reason,
            "created_by": principal.subject,
        },
    )
    row = result.mappings().one()
    await _write_audit(
        session, principal.subject, "admin.user.access_restricted", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="user", target_id=target_id,
        correlation_id=_correlation_id(x_correlation_id),
        metadata={"block_id": str(row["id"]), "duration_minutes": payload.duration_minutes,
                  "reason_recorded": True, "blocked_until": row["blocked_until"].isoformat()},
    )
    await session.commit()
    return {"user_id": target_id, "block_id": str(row["id"]),
            "blocked_until": row["blocked_until"].isoformat(),
            "application_access_state": "restricted"}


@router.delete("/users/{user_id}/suspension")
async def admin_restore_user_access(
    user_id: str,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("users.suspend")),
    x_correlation_id: str | None = Header(default=None),
):
    """Revoke a temporary application-level access restriction without changing Auth credentials."""
    try:
        target_id = str(UUID(user_id))
    except ValueError as exc:
        raise HTTPException(status_code=422, detail="A valid user ID is required") from exc
    if target_id == principal.subject:
        raise HTTPException(status_code=409, detail="Administrators cannot restore or modify their own account from user management")
    result = await session.execute(
        text(
            "UPDATE lifelink_security_subject_blocks SET revoked_at = statement_timestamp(), "
            "revoked_by = :actor_id WHERE user_id = CAST(:user_id AS uuid) "
            "AND revoked_at IS NULL AND blocked_until > statement_timestamp() "
            "RETURNING id"
        ),
        {"user_id": target_id, "actor_id": principal.subject},
    )
    row = result.mappings().first()
    if row is None:
        await session.rollback()
        raise HTTPException(status_code=404, detail="Active application access restriction not found")
    await _write_audit(
        session, principal.subject, "admin.user.access_restored", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="user", target_id=target_id,
        correlation_id=_correlation_id(x_correlation_id),
        metadata={"block_id": str(row["id"])},
    )
    await session.commit()
    return {"user_id": target_id, "application_access_state": "normal"}


# Exact grants explicitly reviewed for the three product roles.
# Administrative functional areas are permissions attached to the single admin
# role; requester/donor continue to use capability, ownership, consent, and
# participant checks and must hold no administrative permission grants.
RBAC_APPROVED_PERMISSION_MATRIX = {
    "requester": frozenset(),
    "donor": frozenset(),
    # One Admin product role; administrative areas are permissions, not roles.
    "admin": frozenset({
        "dashboard.read", "users.read", "users.update", "users.suspend",
        "requests.read", "operations.read",
        "audit.read", "security.alerts.read", "security.alerts.manage",
        "security.sessions.read", "security.sessions.revoke", "roles.read",
        "reports.read", "security.mfa.recovery.approve",
    }),
}


def _rbac_permission_mismatch(role_key: str, actual_permissions: set[str]) -> tuple[list[str], list[str]] | None:
    expected = RBAC_APPROVED_PERMISSION_MATRIX.get(role_key)
    if expected is None:
        return None
    return sorted(expected - actual_permissions), sorted(actual_permissions - expected)


async def _scan_rbac_discrepancies(session: AsyncSession, principal: Principal, request: Request | None) -> int:
    """Detect inapplicable roles and permission grants outside the approved role policy."""
    scan_query = text(
        "SELECT ur.user_id::text AS user_id, r.role_key, "
        "COALESCE(p.can_request, false) AS can_request, COALESCE(p.can_donate, false) AS can_donate, "
        "EXISTS (SELECT 1 FROM donor_profiles dp WHERE dp.user_id = ur.user_id::text) "
        "OR EXISTS (SELECT 1 FROM donors d WHERE d.user_id = ur.user_id::text) AS has_donor_profile, "
        "COALESCE(array_agg(DISTINCT perm.permission_key) FILTER (WHERE perm.permission_key IS NOT NULL), ARRAY[]::varchar[]) AS permissions "
        "FROM lifelink_user_roles ur JOIN lifelink_roles r ON r.id = ur.role_id "
        "LEFT JOIN lifelink_profiles p ON p.user_id = ur.user_id::text "
        "LEFT JOIN lifelink_role_permissions rp ON rp.role_id = r.id "
        "LEFT JOIN lifelink_permissions perm ON perm.id = rp.permission_id "
        "WHERE (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp()) "
        "AND (ur.user_id::text, r.role_key) > (:after_user_id, :after_role_key) "
        "GROUP BY ur.user_id, r.role_key, p.can_request, p.can_donate "
        "ORDER BY ur.user_id::text, r.role_key LIMIT :batch_size"
    )
    count = 0
    correlation_id = _correlation_id(
        request.headers.get("x-correlation-id")
        if request else get_audit_request_context().correlation_id
    )

    # A server-allowlisted identity is not fully provisioned merely because it
    # passes the outer identity gate. Require a live admin role assignment as
    # well, and surface stale allowlist entries without casting configuration
    # values to UUID.
    configured_admin_ids = sorted(_configured_admin_ids())
    if configured_admin_ids:
        admin_assignments = await session.execute(text(
            "SELECT configured.user_id, "
            "EXISTS (SELECT 1 FROM auth.users account "
            "WHERE account.id::text = configured.user_id) AS account_exists, "
            "EXISTS (SELECT 1 FROM lifelink_user_roles ur "
            "JOIN lifelink_roles assigned_role ON assigned_role.id = ur.role_id "
            "WHERE ur.user_id::text = configured.user_id AND assigned_role.role_key = 'admin' "
            "AND (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp())) "
            "AS has_active_admin_role "
            "FROM unnest(CAST(:admin_ids AS varchar[])) AS configured(user_id)"
        ), {"admin_ids": configured_admin_ids})
        for admin_row in admin_assignments.mappings().all():
            admin_user_id = admin_row["user_id"]
            mismatch_reason = (
                "admin_allowlist_account_missing"
                if not admin_row["account_exists"]
                else "admin_role_assignment_missing"
                if not admin_row["has_active_admin_role"]
                else None
            )
            if mismatch_reason:
                await _record_rbac_mismatch(
                    session, principal, request, admin_user_id, "admin",
                    mismatch_reason, correlation_id,
                )
                count += 1
            else:
                await _resolve_rbac_mismatch_role(session, admin_user_id, "admin")

    # Removing an identity from the server allowlist is also a valid
    # reconciliation path for allowlist-provisioning findings.
    await session.execute(text(
        "UPDATE lifelink_security_alerts SET status = 'resolved', resolved_at = now() "
        "WHERE rule_id = 'RBAC-01' "
        "AND evidence->>'mismatch_reason' IN "
        "('admin_allowlist_account_missing', 'admin_role_assignment_missing') "
        "AND status IN ('open', 'acknowledged', 'investigating') "
        "AND user_id <> ALL(CAST(:admin_ids AS varchar[]))"
    ), {"admin_ids": configured_admin_ids})

    after_user_id, after_role_key = "", ""
    batch_size = 500
    while True:
        result = await session.execute(
            scan_query,
            {
                "after_user_id": after_user_id,
                "after_role_key": after_role_key,
                "batch_size": batch_size,
            },
        )
        rows = result.mappings().all()
        if not rows:
            break
        for row in rows:
            user_id, role_key = row["user_id"], row["role_key"]
            profile = {"can_request": row["can_request"], "can_donate": row["can_donate"], "has_donor_profile": row["has_donor_profile"]}
            reason = _role_mismatch_reason(role_key, user_id, profile)
            if reason:
                await _record_rbac_mismatch(session, principal, request, user_id, role_key, reason, correlation_id)
                count += 1
            else:
                await _resolve_rbac_mismatch_role(session, user_id, role_key)
            permission_mismatch = _rbac_permission_mismatch(role_key, set(row["permissions"] or []))
            if permission_mismatch is not None:
                missing, unexpected = permission_mismatch
                if missing or unexpected:
                    mismatch_json = __import__("json").dumps({
                        "missing_permission_keys": missing,
                        "unexpected_permission_keys": unexpected,
                    })
                    evidence_json = __import__("json").dumps({
                        "role_key": role_key,
                        "missing_permission_keys": missing,
                        "unexpected_permission_keys": unexpected,
                        "permission_mismatches": {role_key: {
                            "missing_permission_keys": missing,
                            "unexpected_permission_keys": unexpected,
                        }},
                    })
                    prior_evidence_changed = await session.scalar(text(
                        "SELECT (evidence->'permission_mismatches'->:role_key "
                        "IS DISTINCT FROM CAST(:mismatch AS jsonb)) OR correlation_id IS NULL "
                        "FROM lifelink_security_alerts WHERE rule_id = 'RBAC-02' AND user_id = :user_id "
                        "AND status IN ('open', 'acknowledged', 'investigating') LIMIT 1"
                    ), {"user_id": user_id, "role_key": role_key, "mismatch": mismatch_json})
                    if prior_evidence_changed is None or prior_evidence_changed:
                        await _write_audit(session, principal.subject, "security.rbac.permission_mismatch", request=request,
                            session_id=principal.session_id, outcome="denied", target_type="user", target_id=user_id,
                            correlation_id=correlation_id,
                            metadata={"role_key": role_key, "missing_permission_keys": missing,
                                      "unexpected_permission_keys": unexpected, "rule_id": "RBAC-02"})
                    await session.execute(text(
                        "INSERT INTO lifelink_security_alerts (rule_id, severity, status, user_id, session_id, summary, evidence, occurrences, correlation_id) "
                        "VALUES ('RBAC-02', 'high', 'open', :user_id, :session_id, 'Role permission mapping differs from approved policy', CAST(:evidence AS jsonb), 1, :correlation_id) "
                        "ON CONFLICT (rule_id, user_id) WHERE status IN ('open', 'acknowledged', 'investigating') "
                        "DO UPDATE SET last_seen_at = now(), "
                        "occurrences = lifelink_security_alerts.occurrences + CASE "
                        "WHEN lifelink_security_alerts.evidence->'permission_mismatches'->:role_key "
                        "IS DISTINCT FROM CAST(:mismatch AS jsonb) THEN 1 ELSE 0 END, "
                        "evidence = jsonb_set(jsonb_set("
                        "COALESCE(lifelink_security_alerts.evidence, '{}'::jsonb) || EXCLUDED.evidence, "
                        "'{permission_mismatches}', "
                        "COALESCE(lifelink_security_alerts.evidence->'permission_mismatches', jsonb_build_object(lifelink_security_alerts.evidence->>'role_key', jsonb_build_object('missing_permission_keys', lifelink_security_alerts.evidence->'missing_permission_keys', 'unexpected_permission_keys', lifelink_security_alerts.evidence->'unexpected_permission_keys')), '{}'::jsonb) "
                        "|| jsonb_build_object(:role_key, CAST(:mismatch AS jsonb)), true), "
                        "'{response_history}', COALESCE(lifelink_security_alerts.evidence->'response_history', '[]'::jsonb), true), "
                        "correlation_id = CASE WHEN "
                        "lifelink_security_alerts.evidence->'permission_mismatches'->:role_key "
                        "IS DISTINCT FROM CAST(:mismatch AS jsonb) OR lifelink_security_alerts.correlation_id IS NULL "
                        "THEN EXCLUDED.correlation_id ELSE lifelink_security_alerts.correlation_id END"
                    ), {"user_id": user_id, "role_key": role_key, "mismatch": mismatch_json,
                        "session_id": principal.session_id,
                        "evidence": evidence_json, "correlation_id": correlation_id})
                    count += 1
                else:
                    await _resolve_rbac_permission_mismatch_role(session, user_id, role_key)
            else:
                await _resolve_rbac_permission_mismatch_role(session, user_id, role_key)

        after_user_id, after_role_key = rows[-1]["user_id"], rows[-1]["role_key"]

    # Prune each role that no longer has an active discrepancy. Keep allowlist
    # provisioning failures, valid sibling roles, and response_history intact.
    await session.execute(text(
        "WITH reconciled AS ("
        "SELECT finding.id, COALESCE(jsonb_object_agg(mismatch.role_key, mismatch.mismatch_reason) "
        "FILTER (WHERE mismatch.role_key IS NOT NULL AND ("
        "(mismatch.mismatch_reason = 'admin_allowlist_account_missing' "
        "AND finding.user_id = ANY(CAST(:admin_ids AS varchar[])) "
        "AND NOT EXISTS (SELECT 1 FROM auth.users account WHERE account.id::text = finding.user_id)) "
        "OR (mismatch.mismatch_reason = 'admin_role_assignment_missing' "
        "AND finding.user_id = ANY(CAST(:admin_ids AS varchar[])) "
        "AND EXISTS (SELECT 1 FROM auth.users account WHERE account.id::text = finding.user_id) "
        "AND NOT EXISTS (SELECT 1 FROM lifelink_user_roles ur "
        "JOIN lifelink_roles assigned_role ON assigned_role.id = ur.role_id "
        "WHERE ur.user_id::text = finding.user_id AND assigned_role.role_key = 'admin' "
        "AND (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp()))) "
        "OR (mismatch.mismatch_reason NOT IN ('admin_allowlist_account_missing', 'admin_role_assignment_missing') "
        "AND EXISTS (SELECT 1 FROM lifelink_user_roles ur "
        "JOIN lifelink_roles assigned_role ON assigned_role.id = ur.role_id "
        "WHERE ur.user_id::text = finding.user_id "
        "AND assigned_role.role_key = mismatch.role_key "
        "AND (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp()))))), '{}'::jsonb) AS remaining "
        "FROM lifelink_security_alerts finding "
        "LEFT JOIN LATERAL jsonb_each_text(COALESCE(finding.evidence->'role_mismatches', "
        "jsonb_build_object(finding.evidence->>'role_key', finding.evidence->>'mismatch_reason'))) "
        "AS mismatch(role_key, mismatch_reason) ON TRUE "
        "WHERE finding.rule_id = 'RBAC-01' "
        "AND finding.status IN ('open', 'acknowledged', 'investigating') "
        "GROUP BY finding.id"
        ") UPDATE lifelink_security_alerts finding "
        "SET evidence = jsonb_set(COALESCE(finding.evidence, '{}'::jsonb), '{role_mismatches}', reconciled.remaining, true), "
        "status = CASE WHEN reconciled.remaining = '{}'::jsonb THEN 'resolved' ELSE finding.status END, "
        "resolved_at = CASE WHEN reconciled.remaining = '{}'::jsonb THEN statement_timestamp() ELSE finding.resolved_at END "
        "FROM reconciled WHERE finding.id = reconciled.id"
    ), {"admin_ids": configured_admin_ids})
    await session.execute(text(
        "WITH reconciled AS ("
        "SELECT finding.id, COALESCE(jsonb_object_agg(mismatch.role_key, mismatch.mismatch_value) "
        "FILTER (WHERE mismatch.role_key IS NOT NULL AND EXISTS ("
        "SELECT 1 FROM lifelink_user_roles ur "
        "JOIN lifelink_roles assigned_role ON assigned_role.id = ur.role_id "
        "WHERE ur.user_id::text = finding.user_id "
        "AND assigned_role.role_key = mismatch.role_key "
        "AND (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp()))), '{}'::jsonb) AS remaining "
        "FROM lifelink_security_alerts finding "
        "LEFT JOIN LATERAL jsonb_each(COALESCE(finding.evidence->'permission_mismatches', "
        "jsonb_build_object(finding.evidence->>'role_key', jsonb_build_object("
        "'missing_permission_keys', finding.evidence->'missing_permission_keys', "
        "'unexpected_permission_keys', finding.evidence->'unexpected_permission_keys')))) "
        "AS mismatch(role_key, mismatch_value) ON TRUE "
        "WHERE finding.rule_id = 'RBAC-02' "
        "AND finding.status IN ('open', 'acknowledged', 'investigating') "
        "GROUP BY finding.id"
        ") UPDATE lifelink_security_alerts finding "
        "SET evidence = jsonb_set(COALESCE(finding.evidence, '{}'::jsonb), '{permission_mismatches}', reconciled.remaining, true), "
        "status = CASE WHEN reconciled.remaining = '{}'::jsonb THEN 'resolved' ELSE finding.status END, "
        "resolved_at = CASE WHEN reconciled.remaining = '{}'::jsonb THEN statement_timestamp() ELSE finding.resolved_at END "
        "FROM reconciled WHERE finding.id = reconciled.id"
    ))
    count += await _scan_rbac_role_policy_integrity(
        session, principal, request, correlation_id=correlation_id
    )
    return count


async def _scan_rbac_role_policy_integrity(
    session: AsyncSession, principal: Principal, request: Request | None,
    correlation_id: str | None = None,
) -> int:
    """Check the exact approved role registry, including missing and unapproved roles."""
    result = await session.execute(text(
        "SELECT r.role_key, "
        "COALESCE(array_agg(DISTINCT p.permission_key) FILTER (WHERE p.permission_key IS NOT NULL), ARRAY[]::varchar[]) AS permissions "
        "FROM lifelink_roles r "
        "LEFT JOIN lifelink_role_permissions rp ON rp.role_id = r.id "
        "LEFT JOIN lifelink_permissions p ON p.id = rp.permission_id "
        "GROUP BY r.role_key ORDER BY r.role_key"
    ))
    actual_by_role = {
        row["role_key"]: set(row["permissions"] or [])
        for row in result.mappings().all()
    }
    approved_role_keys = set(RBAC_APPROVED_PERMISSION_MATRIX)
    correlation_id = correlation_id or _correlation_id(
        request.headers.get("x-correlation-id")
        if request else get_audit_request_context().correlation_id
    )
    count = 0
    for role_key, expected in RBAC_APPROVED_PERMISSION_MATRIX.items():
        role_missing = role_key not in actual_by_role
        if role_missing:
            missing, unexpected = sorted(expected), []
        else:
            mismatch = _rbac_permission_mismatch(role_key, actual_by_role[role_key])
            if mismatch is None:
                await session.execute(text(
                    "UPDATE lifelink_role_security_findings SET status = 'resolved', resolved_at = now() "
                    "WHERE rule_id = 'RBAC-03' AND role_key = :role_key "
                    "AND status IN ('open', 'acknowledged', 'investigating')"
                ), {"role_key": role_key})
                continue
            missing, unexpected = mismatch
        evidence = {
            "role_key": role_key,
            "role_definition_missing": role_missing,
            "missing_permission_keys": missing,
            "unexpected_permission_keys": unexpected,
        }
        if role_missing or missing or unexpected:
            evidence_json = __import__("json").dumps(evidence)
            prior_evidence_changed = await session.scalar(text(
                "SELECT (evidence - 'response_history') IS DISTINCT FROM CAST(:evidence AS jsonb) "
                "OR correlation_id IS NULL FROM lifelink_role_security_findings "
                "WHERE rule_id = 'RBAC-03' AND role_key = :role_key "
                "AND status IN ('open', 'acknowledged', 'investigating') LIMIT 1"
            ), {"role_key": role_key, "evidence": evidence_json})
            if prior_evidence_changed is None or prior_evidence_changed:
                await _write_audit(
                    session, principal.subject, "security.rbac.role_policy_mismatch",
                    request=request, session_id=principal.session_id,
                    outcome="denied", target_type="role", target_id=role_key,
                    correlation_id=correlation_id,
                    metadata={
                        "rule_id": "RBAC-03",
                        "role_key": role_key,
                        "role_definition_missing": role_missing,
                        "missing_permission_keys": missing,
                        "unexpected_permission_keys": unexpected,
                    },
                )
            await session.execute(text(
                "INSERT INTO lifelink_role_security_findings "
                "(rule_id, role_key, severity, status, summary, evidence, occurrences, correlation_id) "
                "VALUES ('RBAC-03', :role_key, 'high', 'open', "
                "'Role permission mapping differs from approved policy', CAST(:evidence AS jsonb), 1, :correlation_id) "
                "ON CONFLICT (rule_id, role_key) "
                "WHERE status IN ('open', 'acknowledged', 'investigating') "
                "DO UPDATE SET last_seen_at = now(), "
                "occurrences = lifelink_role_security_findings.occurrences + CASE "
                "WHEN (lifelink_role_security_findings.evidence - 'response_history') "
                "IS DISTINCT FROM (EXCLUDED.evidence - 'response_history') THEN 1 ELSE 0 END, "
                "evidence = jsonb_set(EXCLUDED.evidence, '{response_history}', "
                "COALESCE(lifelink_role_security_findings.evidence->'response_history', '[]'::jsonb), true), "
                "correlation_id = CASE WHEN "
                "(lifelink_role_security_findings.evidence - 'response_history') "
                "IS DISTINCT FROM (EXCLUDED.evidence - 'response_history') "
                "OR lifelink_role_security_findings.correlation_id IS NULL "
                "THEN EXCLUDED.correlation_id ELSE lifelink_role_security_findings.correlation_id END"
            ), {"role_key": role_key, "evidence": evidence_json,
                "correlation_id": correlation_id})
            count += 1
        else:
            # Close an active finding automatically once the approved policy is restored.
            await session.execute(text(
                "UPDATE lifelink_role_security_findings SET status = 'resolved', resolved_at = now() "
                "WHERE rule_id = 'RBAC-03' AND role_key = :role_key "
                "AND status IN ('open', 'acknowledged', 'investigating')"
            ), {"role_key": role_key})

    # The policy is an exact three-role registry. An extra role definition is a
    # finding even before anyone is assigned to it, so it cannot become an
    # undocumented privilege path later.
    for role_key in sorted(set(actual_by_role) - approved_role_keys):
        evidence = {
            "role_key": role_key,
            "role_definition_unapproved": True,
            "actual_permission_keys": sorted(actual_by_role[role_key]),
        }
        evidence_json = __import__("json").dumps(evidence)
        prior_evidence_changed = await session.scalar(text(
            "SELECT (evidence - 'response_history') IS DISTINCT FROM CAST(:evidence AS jsonb) "
            "OR correlation_id IS NULL FROM lifelink_role_security_findings "
            "WHERE rule_id = 'RBAC-03' AND role_key = :role_key "
            "AND status IN ('open', 'acknowledged', 'investigating') LIMIT 1"
        ), {"role_key": role_key, "evidence": evidence_json})
        if prior_evidence_changed is None or prior_evidence_changed:
            await _write_audit(
                session, principal.subject, "security.rbac.role_policy_mismatch",
                request=request, session_id=principal.session_id,
                outcome="denied", target_type="role", target_id=role_key,
                correlation_id=correlation_id,
                metadata={
                    "rule_id": "RBAC-03",
                    "role_key": role_key,
                    "role_definition_unapproved": True,
                    "actual_permission_keys": sorted(actual_by_role[role_key]),
                },
            )
        await session.execute(text(
            "INSERT INTO lifelink_role_security_findings "
            "(rule_id, role_key, severity, status, summary, evidence, occurrences, correlation_id) "
            "VALUES ('RBAC-03', :role_key, 'high', 'open', "
            "'Role definition is outside the approved three-role registry', CAST(:evidence AS jsonb), 1, :correlation_id) "
            "ON CONFLICT (rule_id, role_key) "
            "WHERE status IN ('open', 'acknowledged', 'investigating') "
            "DO UPDATE SET last_seen_at = now(), "
            "occurrences = lifelink_role_security_findings.occurrences + CASE "
            "WHEN (lifelink_role_security_findings.evidence - 'response_history') "
            "IS DISTINCT FROM (EXCLUDED.evidence - 'response_history') THEN 1 ELSE 0 END, "
            "evidence = jsonb_set(EXCLUDED.evidence, '{response_history}', "
            "COALESCE(lifelink_role_security_findings.evidence->'response_history', '[]'::jsonb), true), "
            "correlation_id = CASE WHEN "
            "(lifelink_role_security_findings.evidence - 'response_history') "
            "IS DISTINCT FROM (EXCLUDED.evidence - 'response_history') "
            "OR lifelink_role_security_findings.correlation_id IS NULL "
            "THEN EXCLUDED.correlation_id ELSE lifelink_role_security_findings.correlation_id END"
        ), {"role_key": role_key, "evidence": evidence_json,
            "correlation_id": correlation_id})
        count += 1

    # Resolve unapproved-role findings only after the corresponding definition
    # has actually disappeared from the registry.
    existing_findings = await session.execute(text(
        "SELECT role_key FROM lifelink_role_security_findings "
        "WHERE rule_id = 'RBAC-03' AND status IN ('open', 'acknowledged', 'investigating')"
    ))
    for finding in existing_findings.mappings().all():
        role_key = finding["role_key"]
        if role_key not in approved_role_keys and role_key not in actual_by_role:
            await session.execute(text(
                "UPDATE lifelink_role_security_findings SET status = 'resolved', resolved_at = now() "
                "WHERE rule_id = 'RBAC-03' AND role_key = :role_key "
                "AND status IN ('open', 'acknowledged', 'investigating')"
            ), {"role_key": role_key})
    return count

@router.get("/security/role-integrity")
async def admin_role_integrity_findings(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("audit.read")),
    limit: int = Query(default=50, ge=1, le=100),
    offset: int = Query(default=0, ge=0),
    finding_status: str | None = Query(default=None, alias="status", pattern="^(open|acknowledged|investigating|resolved|false_positive)$"),
    correlation_id: str | None = Query(default=None, max_length=80),
):
    correlation_filter = correlation_id.strip() if correlation_id and correlation_id.strip() else None
    result = await session.execute(text(
        "SELECT id, rule_id, role_key, severity, status, summary, evidence, occurrences, "
        "created_at, last_seen_at, resolved_at, correlation_id "
        "FROM lifelink_role_security_findings "
        "WHERE (CAST(:status AS varchar) IS NULL OR status = CAST(:status AS varchar)) "
        "AND (CAST(:correlation_id AS varchar) IS NULL OR correlation_id = CAST(:correlation_id AS varchar)) "
        "ORDER BY CASE severity WHEN 'critical' THEN 0 WHEN 'high' THEN 1 WHEN 'medium' THEN 2 ELSE 3 END, "
        "last_seen_at DESC LIMIT :limit OFFSET :offset"
    ), {"status": finding_status, "correlation_id": correlation_filter, "limit": limit, "offset": offset})
    rows = result.mappings().all()
    total = int(await session.scalar(
        text(
            "SELECT count(*) FROM lifelink_role_security_findings "
            "WHERE (CAST(:status AS varchar) IS NULL OR status = CAST(:status AS varchar)) "
            "AND (CAST(:correlation_id AS varchar) IS NULL OR correlation_id = CAST(:correlation_id AS varchar))"
        ),
        {"status": finding_status, "correlation_id": correlation_filter},
    ) or 0)
    await _write_audit(
        session, principal.subject, "admin.security.role_integrity.read", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="role_security_findings",
        metadata={"limit": limit, "offset": offset, "status": finding_status, "correlation_id": correlation_filter},
    )
    await session.commit()
    return {
        "items": [
            {**dict(row), **{
                key: row[key].isoformat() if row[key] else None
                for key in ("created_at", "last_seen_at", "resolved_at")
            }, "evidence": _safe_audit_metadata(row["evidence"])}
            for row in rows
        ],
        "limit": limit,
        "offset": offset,
        "total": total,
        "has_more": offset + len(rows) < total,
    }


@router.patch("/security/role-integrity/{finding_id}")
async def admin_update_role_integrity_finding(
    finding_id: str,
    payload: AdminAlertUpdate,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.manage")),
    x_correlation_id: str | None = Header(default=None),
):
    """Record a role-policy investigation transition without changing the role registry."""
    if payload.status in {"resolved", "false_positive"} and not payload.reason:
        raise HTTPException(status_code=422, detail="A reason is required when closing a role policy finding")
    try:
        normalized_finding_id = str(UUID(finding_id))
    except ValueError:
        raise HTTPException(status_code=422, detail="Invalid role policy finding identifier") from None
    result = await session.execute(
        text(
            "UPDATE lifelink_role_security_findings SET status = :status, "
            "resolved_at = CASE WHEN :closed THEN now() ELSE resolved_at END, "
            "evidence = jsonb_set(COALESCE(evidence, '{}'::jsonb), '{response_history}', "
            "COALESCE(evidence->'response_history', '[]'::jsonb) || "
            "jsonb_build_array(jsonb_build_object('event', 'status_changed', "
            "'from_status', status, 'to_status', :status, 'reason', CAST(:reason AS text), "
            "'actor_id', CAST(:actor_id AS text), 'occurred_at', statement_timestamp())), true) "
            "WHERE id = CAST(:finding_id AS uuid) "
            "AND status IN ('open', 'acknowledged', 'investigating') "
            "RETURNING id, rule_id, role_key, status"
        ),
        {
            "status": payload.status,
            "closed": payload.status in {"resolved", "false_positive"},
            "reason": payload.reason,
            "actor_id": principal.subject,
            "finding_id": normalized_finding_id,
        },
    )
    row = result.mappings().first()
    if row is None:
        await session.rollback()
        raise HTTPException(status_code=404, detail="Open role policy finding not found")
    await _write_audit(
        session, principal.subject, "admin.security.role_integrity.update", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="role_security_finding", target_id=normalized_finding_id,
        correlation_id=_correlation_id(x_correlation_id),
        metadata={"rule_id": row["rule_id"], "role_key": row["role_key"],
                  "status": payload.status, "reason": payload.reason},
    )
    await session.commit()
    return {
        "id": str(row["id"]),
        "rule_id": row["rule_id"],
        "role_key": row["role_key"],
        "status": row["status"],
    }


@router.get("/security/scanner")
async def admin_security_scanner_health(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
):
    """Return persisted RBAC scanner health without exposing exception details."""
    result = await session.execute(text(
        "SELECT scanner_key, status, last_started_at, last_finished_at, last_succeeded_at, "
        "last_failed_at, last_findings, last_duration_ms, consecutive_failures, "
        "last_error_code, updated_at, "
        "CASE WHEN status = 'running' AND last_started_at IS NOT NULL "
        "THEN GREATEST(0, EXTRACT(EPOCH FROM (clock_timestamp() - last_started_at))) "
        "ELSE NULL END AS running_age_seconds, "
        "CASE WHEN status = 'succeeded' AND last_succeeded_at IS NOT NULL "
        "THEN GREATEST(0, EXTRACT(EPOCH FROM (clock_timestamp() - last_succeeded_at))) "
        "ELSE NULL END AS success_age_seconds "
        "FROM lifelink_security_scanner_runs WHERE scanner_key = 'rbac'"
    ))
    row = result.mappings().first()
    await _write_audit(
        session, principal.subject, "admin.security.scanner.read", request=request,
        session_id=principal.session_id, target_type="security_scanner", target_id="rbac",
    )
    await session.commit()
    try:
        configured_interval = float(os.getenv("LIFELINK_RBAC_SCAN_SECONDS", "300"))
        if not math.isfinite(configured_interval):
            raise ValueError("scan interval must be finite")
        scan_interval_seconds = min(86400, max(60, int(configured_interval)))
    except (ValueError, OverflowError):
        scan_interval_seconds = 300
    if row is None:
        return {"scanner_key": "rbac", "status": "never_run", "last_findings": 0,
                "consecutive_failures": 0, "last_error_code": None,
                "running_age_seconds": None, "success_age_seconds": None,
                "scan_interval_seconds": scan_interval_seconds}
    return {**dict(row), "scan_interval_seconds": scan_interval_seconds}


class AdminWebPushKeys(BaseModel):
    p256dh: str = Field(min_length=16, max_length=256)
    auth: str = Field(min_length=8, max_length=256)

    @staticmethod
    def _decode_key(value: str) -> bytes:
        try:
            return base64.b64decode(
                value + "=" * (-len(value) % 4),
                altchars=b"-_",
                validate=True,
            )
        except (binascii.Error, ValueError) as exc:
            raise ValueError("Web Push key must be valid base64url") from exc

    @field_validator("p256dh")
    @classmethod
    def validate_p256dh(cls, value: str) -> str:
        decoded = cls._decode_key(value)
        if len(decoded) != 65 or decoded[0] != 4:
            raise ValueError("Web Push p256dh must be an uncompressed P-256 public key")
        try:
            ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), decoded)
        except ValueError as exc:
            raise ValueError("Web Push p256dh must be a valid P-256 curve point") from exc
        return value

    @field_validator("auth")
    @classmethod
    def validate_auth(cls, value: str) -> str:
        if len(cls._decode_key(value)) != 16:
            raise ValueError("Web Push auth secret must decode to 16 bytes")
        return value


class AdminWebPushSubscriptionIn(BaseModel):
    model_config = {"extra": "forbid"}

    endpoint: str = Field(min_length=32, max_length=2048)
    keys: AdminWebPushKeys


def _supported_push_endpoint(endpoint: str) -> bool:
    try:
        parsed = urlsplit(endpoint)
        port = parsed.port
    except ValueError:
        return False
    host = (parsed.hostname or "").lower().rstrip(".")
    if parsed.scheme != "https" or port not in (None, 443) or not host or parsed.username or parsed.password:
        return False
    return (
        host == "fcm.googleapis.com"
        or host == "push.services.mozilla.com"
        or host.endswith(".push.services.mozilla.com")
        or host == "web.push.apple.com"
        or host.endswith(".push.apple.com")
    )


@router.get("/security/push/public-key")
async def admin_web_push_public_key(
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
):
    try:
        return {"public_key": admin_push.public_vapid_key()}
    except RuntimeError as exc:
        raise HTTPException(status_code=503, detail="Administrator push notifications are not configured") from exc


@router.put("/security/push/subscription")
async def register_admin_web_push_subscription(
    payload: AdminWebPushSubscriptionIn,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
):
    if not _supported_push_endpoint(payload.endpoint):
        raise HTTPException(status_code=422, detail="Unsupported browser push endpoint")
    try:
        encrypted = admin_push.encrypt_subscription({
            "endpoint": payload.endpoint,
            "keys": payload.keys.model_dump(),
        })
    except RuntimeError as exc:
        raise HTTPException(status_code=503, detail="Administrator push subscription encryption is not configured") from exc
    endpoint_hash = hashlib.sha256(payload.endpoint.encode("utf-8")).hexdigest()
    result = await session.execute(
        text(
            "INSERT INTO lifelink_admin_push_subscriptions "
            "(user_id, endpoint_hash, encrypted_subscription) "
            "VALUES (:user_id, :endpoint_hash, :encrypted_subscription) "
            "ON CONFLICT (endpoint_hash) DO UPDATE SET "
            "user_id = EXCLUDED.user_id, encrypted_subscription = EXCLUDED.encrypted_subscription, "
            "last_seen_at = now(), revoked_at = NULL RETURNING id"
        ),
        {
            "user_id": principal.subject,
            "endpoint_hash": endpoint_hash,
            "encrypted_subscription": encrypted,
        },
    )
    subscription_id = result.scalar_one()
    await _write_audit(
        session, principal.subject, "admin.security.push.subscription_registered",
        request=request, session_id=principal.session_id,
        target_type="admin_push_subscription", target_id=str(subscription_id),
        metadata={"provider_host": urlsplit(payload.endpoint).hostname},
    )
    await session.commit()
    return {"subscription_id": str(subscription_id), "enabled": True}


@router.get("/security/push/subscriptions")
async def list_admin_web_push_subscriptions(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
):
    result = await session.execute(
        text(
            "SELECT endpoint_hash, created_at, last_seen_at "
            "FROM lifelink_admin_push_subscriptions "
            "WHERE user_id = :user_id AND revoked_at IS NULL "
            "ORDER BY last_seen_at DESC"
        ),
        {"user_id": principal.subject},
    )
    rows = result.mappings().all()
    await _write_audit(
        session, principal.subject, "admin.security.push.subscriptions.read",
        request=request, session_id=principal.session_id,
        target_type="admin_push_subscription_inventory",
        metadata={"subscription_count": len(rows)},
    )
    await session.commit()
    return {
        "items": [
            {
                "endpoint_hash": row["endpoint_hash"],
                "created_at": row["created_at"],
                "last_seen_at": row["last_seen_at"],
            }
            for row in rows
        ]
    }


@router.delete("/security/push/subscriptions/{endpoint_hash}")
async def revoke_admin_web_push_subscription(
    endpoint_hash: str,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
):
    if not re.fullmatch(r"[a-f0-9]{64}", endpoint_hash):
        raise HTTPException(status_code=422, detail="Invalid subscription reference")
    result = await session.execute(
        text(
            "UPDATE lifelink_admin_push_subscriptions SET revoked_at = COALESCE(revoked_at, now()) "
            "WHERE user_id = :user_id AND endpoint_hash = :endpoint_hash "
            "RETURNING id"
        ),
        {"user_id": principal.subject, "endpoint_hash": endpoint_hash},
    )
    subscription_id = result.scalar_one_or_none()
    if subscription_id is None:
        raise HTTPException(status_code=404, detail="Push subscription not found")
    await _write_audit(
        session, principal.subject, "admin.security.push.subscription_revoked",
        request=request, session_id=principal.session_id,
        target_type="admin_push_subscription", target_id=str(subscription_id),
    )
    await session.commit()
    return {"enabled": False}


@router.get("/security/push/deliveries")
async def admin_web_push_delivery_health(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
    limit: int = Query(default=20, ge=1, le=50),
):
    counts_result = await session.execute(
        text(
            "SELECT delivery.status, count(*) AS total "
            "FROM lifelink_admin_notification_deliveries AS delivery "
            "GROUP BY delivery.status"
        )
    )
    counts = {row["status"]: int(row["total"]) for row in counts_result.mappings().all()}
    try:
        admin_push.public_vapid_key()
        provider_configuration = {"ready": True, "error_code": None}
    except RuntimeError:
        # Never serialize exception objects or their chained causes to clients.
        # A stable generic code avoids exposing stack traces, paths, or key data.
        provider_configuration = {
            "ready": False,
            "error_code": "web_push_configuration_unavailable",
        }
    unknown_outcomes = int(await session.scalar(
        text(
            "SELECT count(*) FROM lifelink_admin_notification_deliveries "
            "WHERE last_error_code = 'delivery_outcome_unknown'"
        )
    ) or 0)
    active_subscriptions = int(await session.scalar(
        text("SELECT count(*) FROM lifelink_admin_push_subscriptions WHERE revoked_at IS NULL")
    ) or 0)
    try:
        configured_interval = float(os.getenv("LIFELINK_ADMIN_PUSH_SWEEP_SECONDS", "15"))
        if not math.isfinite(configured_interval):
            raise ValueError("invalid worker interval")
        stale_after = max(45, int(min(300.0, max(5.0, configured_interval)) * 3))
    except (TypeError, ValueError, OverflowError):
        stale_after = 45
    worker_result = await session.execute(
        text(
            "SELECT worker_id::text AS worker_id, state, started_at, last_heartbeat_at, "
            "last_success_at, consecutive_failures, last_error_code, last_delivered_count, "
            "GREATEST(0, floor(EXTRACT(EPOCH FROM (clock_timestamp() - last_heartbeat_at))))::integer "
            "AS heartbeat_age_seconds "
            "FROM lifelink_admin_push_worker_heartbeats "
            "WHERE last_heartbeat_at >= clock_timestamp() - interval '7 days' "
            "ORDER BY last_heartbeat_at DESC LIMIT 20"
        )
    )
    worker_rows = worker_result.mappings().all()
    worker_instances = []
    for worker_row in worker_rows:
        item = dict(worker_row)
        age = int(item["heartbeat_age_seconds"] or 0)
        has_unresolved_failure = (
            int(item.get("consecutive_failures") or 0) > 0
            or bool(item.get("last_error_code"))
        )
        item["state"] = "stale" if age > stale_after else (
            "degraded" if item["state"] == "degraded" or has_unresolved_failure else "healthy"
        )
        for field in ("started_at", "last_heartbeat_at", "last_success_at"):
            item[field] = item[field].isoformat() if item[field] else None
        worker_instances.append(item)
    active_workers = [item for item in worker_instances if item["state"] != "stale"]
    if not worker_instances:
        worker_snapshot = admin_push.worker_health_snapshot()
    else:
        latest_worker = worker_instances[0]
        degraded_worker = next((item for item in active_workers if item["state"] == "degraded"), None)
        diagnostic_worker = degraded_worker or latest_worker
        summary_state = (
            "degraded" if degraded_worker
            else "healthy" if active_workers
            else "stale"
        )
        worker_snapshot = {
            "state": summary_state,
            "started_at": latest_worker["started_at"],
            "last_heartbeat_at": latest_worker["last_heartbeat_at"],
            "last_success_at": latest_worker["last_success_at"],
            "heartbeat_age_seconds": latest_worker["heartbeat_age_seconds"],
            "stale_after_seconds": stale_after,
            "consecutive_failures": diagnostic_worker["consecutive_failures"],
            "last_error_code": diagnostic_worker["last_error_code"],
            "last_delivered_count": diagnostic_worker["last_delivered_count"],
            "scope": "database_shared",
            "active_instances": len(active_workers),
            "stale_instances": len(worker_instances) - len(active_workers),
        }
    fcm_state_result = await session.execute(
        text(
            "SELECT state, count(*) AS total, COALESCE(sum(attempt_count), 0) AS attempts, "
            "max(last_attempt_at) AS last_attempt_at "
            "FROM lifelink_push_delivery_outcomes GROUP BY state"
        )
    )
    fcm_states = fcm_state_result.mappings().all()
    fcm_counts = {row["state"]: int(row["total"]) for row in fcm_states}
    fcm_attempts = sum(int(row["attempts"] or 0) for row in fcm_states)
    fcm_last_attempt = max(
        (row["last_attempt_at"] for row in fcm_states if row["last_attempt_at"]),
        default=None,
    )
    fcm_last_24h = int(await session.scalar(
        text(
            "SELECT count(*) FROM lifelink_push_delivery_outcomes "
            "WHERE last_attempt_at >= clock_timestamp() - interval '24 hours'"
        )
    ) or 0)
    rows_result = await session.execute(
        text(
            "SELECT source_type, status, attempt_count, last_error_code, created_at, sent_at "
            "FROM lifelink_admin_notification_deliveries "
            "ORDER BY created_at DESC LIMIT :limit"
        ),
        {"limit": limit},
    )
    rows = rows_result.mappings().all()
    await _write_audit(
        session, principal.subject, "admin.security.push.delivery_health.read",
        request=request, session_id=principal.session_id,
        target_type="admin_push_deliveries",
        metadata={"limit": limit, "delivery_count": len(rows)},
    )
    await session.commit()
    return {
        "counts": counts,
        "unknown_outcomes": unknown_outcomes,
        "active_subscriptions": active_subscriptions,
        "provider_configuration": provider_configuration,
        "worker": worker_snapshot,
        "worker_instances": worker_instances,
        "mobile_fcm": {
            "counts": fcm_counts,
            "attempts": fcm_attempts,
            "last_24h": fcm_last_24h,
            "last_attempt_at": fcm_last_attempt.isoformat() if fcm_last_attempt else None,
        },
        "items": [
            {
                **dict(row),
                "created_at": row["created_at"].isoformat() if row["created_at"] else None,
                "sent_at": row["sent_at"].isoformat() if row["sent_at"] else None,
            }
            for row in rows
        ],
    }


@router.get("/security/notifications")
async def admin_security_notifications(
    request: Request,
    after: datetime | None = Query(default=None),
    after_id: UUID = Query(default=UUID(int=0)),
    limit: int = Query(default=25, ge=1, le=50),
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
):
    """Return only new, non-sensitive alert metadata for opt-in browser notifications."""
    effective_after = after
    if effective_after is None:
        effective_after = await session.scalar(text("SELECT clock_timestamp()"))
    if effective_after is None:
        raise HTTPException(status_code=503, detail="Notification cursor time is unavailable")
    if effective_after.tzinfo is None or effective_after.utcoffset() is None:
        raise HTTPException(status_code=422, detail="Notification cursor must include a timezone")
    result = await session.execute(
        text(
            "SELECT id, rule_id, severity, created_at, source FROM ("
            "SELECT id::text AS id, rule_id, severity, created_at, 'alert'::text AS source "
            "FROM lifelink_security_alerts "
            "UNION ALL "
            "SELECT id::text AS id, rule_id, severity, created_at, 'role_policy'::text AS source "
            "FROM lifelink_role_security_findings"
            ") AS new_events WHERE (created_at, id) > (:after, :after_id) "
            "ORDER BY created_at ASC, id ASC LIMIT :limit"
        ),
        {"after": effective_after, "after_id": str(after_id), "limit": limit},
    )
    rows = result.mappings().all()
    items = [
        {
            "id": row["id"],
            "rule_id": row["rule_id"],
            "severity": row["severity"],
            "created_at": row["created_at"],
            "source": row["source"],
        }
        for row in rows
    ]
    cursor = (
        {"created_at": rows[-1]["created_at"], "id": rows[-1]["id"]}
        if rows else {"created_at": effective_after, "id": str(after_id)}
    )
    if items:
        await _write_audit(
            session, principal.subject, "admin.security.notifications.polled", request=request,
            session_id=principal.session_id, target_type="security_notifications",
            metadata={"returned_count": len(items), "source": "browser_notification_poll"},
        )
        await session.commit()
    return {"items": items, "cursor": cursor}


@router.get("/security/incidents")
async def admin_security_incidents(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
    limit: int = Query(default=50, ge=1, le=100),
    offset: int = Query(default=0, ge=0),
    user_id: str | None = Query(default=None, max_length=36),
    correlation_id: str | None = Query(default=None, max_length=80),
    session_id: str | None = Query(default=None, max_length=128),
    x_correlation_id: str | None = Header(default=None),
):
    """Return a unified, read-only timeline of IPS restrictions and related activity."""
    if user_id is not None:
        try:
            user_id = str(UUID(user_id))
        except ValueError as exc:
            raise HTTPException(status_code=422, detail="A valid user ID is required") from exc
    # Security alert readers may view ordinary IDS/RBAC alerts, but role-policy
    # evidence is restricted to administrators who separately hold audit.read.
    role_findings_allowed = bool(await session.scalar(text(
        "SELECT EXISTS (SELECT 1 FROM lifelink_user_roles ur "
        "JOIN lifelink_roles r ON r.id = ur.role_id "
        "JOIN lifelink_role_permissions rp ON rp.role_id = r.id "
        "JOIN lifelink_permissions p ON p.id = rp.permission_id "
        "WHERE ur.user_id = CAST(:user_id AS uuid) AND r.role_key = 'admin' "
        "AND p.permission_key = 'audit.read' "
        "AND (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp()))"
    ), {"user_id": principal.subject}))
    result = await session.execute(
        text(
            "WITH incident_events AS ("
            " SELECT sb.id::text AS event_id, 'restriction.created'::varchar AS event_type, "
            " sb.user_id::text AS user_id, sb.created_at AS occurred_at, "
            " 'Temporary application access restriction created'::text AS summary, "
            " jsonb_build_object('block_id', sb.id, 'blocked_until', sb.blocked_until, "
            " 'reason', sb.reason, 'created_by', sb.created_by) AS details, "
            " (SELECT ae.correlation_id FROM audit_events ae "
            "  WHERE ae.action = 'admin.user.access_restricted' AND ae.target_type = 'user' "
            "  AND ae.target_id = sb.user_id::text AND ae.metadata->>'block_id' = sb.id::text "
            "  ORDER BY ae.created_at DESC LIMIT 1), "
            " (SELECT ae.session_id FROM audit_events ae "
            "  WHERE ae.action = 'admin.user.access_restricted' AND ae.target_type = 'user' "
            "  AND ae.target_id = sb.user_id::text AND ae.metadata->>'block_id' = sb.id::text "
            "  ORDER BY ae.created_at DESC LIMIT 1) "
            " FROM lifelink_security_subject_blocks sb "
            " UNION ALL "
            " SELECT sb.id::text || ':revoked', "
            " CASE WHEN sb.revoked_by = 'system:expiry' THEN 'restriction.expired' ELSE 'restriction.revoked' END, "
            " sb.user_id::text, sb.revoked_at, "
            " CASE WHEN sb.revoked_by = 'system:expiry' THEN 'Temporary application access restriction expired' "
            " ELSE 'Temporary application access restriction revoked' END, "
            " jsonb_build_object('block_id', sb.id, 'revoked_by', sb.revoked_by) , (SELECT ae.correlation_id FROM audit_events ae "
            "  WHERE ae.action = 'admin.user.access_restored' AND ae.target_type = 'user' "
            "  AND ae.target_id = sb.user_id::text AND ae.metadata->>'block_id' = sb.id::text "
            "  ORDER BY ae.created_at DESC LIMIT 1), "
            " (SELECT ae.session_id FROM audit_events ae "
            "  WHERE ae.action = 'admin.user.access_restored' AND ae.target_type = 'user' "
            "  AND ae.target_id = sb.user_id::text AND ae.metadata->>'block_id' = sb.id::text "
            "  ORDER BY ae.created_at DESC LIMIT 1) "
            " FROM lifelink_security_subject_blocks sb WHERE sb.revoked_at IS NOT NULL "
            " UNION ALL "
            " SELECT sb.id::text || ':expired', 'restriction.expired', sb.user_id::text, "
            " sb.blocked_until, 'Temporary application access restriction expired', "
            " jsonb_build_object('block_id', sb.id), NULL::varchar, NULL::varchar "
            " FROM lifelink_security_subject_blocks sb "
            " WHERE sb.revoked_at IS NULL AND sb.blocked_until <= statement_timestamp() "
            " UNION ALL "
            " SELECT ae.id::text, 'access.blocked_attempt', ae.actor_id, ae.timestamp, "
            " 'Request denied by active temporary restriction', "
            " COALESCE(ae.metadata, '{}'::jsonb), ae.correlation_id, ae.session_id "
            " FROM audit_events ae WHERE ae.action = 'security.account.blocked_access' "
            " UNION ALL "
            " SELECT alert.id::text, CASE WHEN alert.rule_id LIKE 'IDS-%' "
            " THEN 'alert.ids' ELSE 'alert.rbac' END, alert.user_id, alert.created_at, "
            " alert.summary, jsonb_build_object('alert_id', alert.id, 'rule_id', alert.rule_id, "
            " 'severity', alert.severity, 'status', alert.status, 'occurrences', alert.occurrences, "
            " 'evidence', alert.evidence), alert.correlation_id, alert.session_id "
            " FROM lifelink_security_alerts alert "
            " WHERE alert.rule_id LIKE 'IDS-%' OR alert.rule_id IN ('RBAC-01', 'RBAC-02') "
            " UNION ALL "
            " SELECT finding.id::text, 'alert.role_policy', NULL::varchar, finding.created_at, "
            " finding.summary, jsonb_build_object('finding_id', finding.id, "
            " 'rule_id', finding.rule_id, 'role_key', finding.role_key, "
            " 'severity', finding.severity, 'status', finding.status, "
            " 'occurrences', finding.occurrences, 'evidence', finding.evidence), "
            " finding.correlation_id, NULL::varchar "
            " FROM lifelink_role_security_findings finding WHERE :role_findings_allowed "
            ") "
            "SELECT event_id, event_type, user_id, occurred_at, summary, details, correlation_id, session_id "
            "FROM incident_events "
            "WHERE (CAST(:user_id AS varchar) IS NULL OR user_id = CAST(:user_id AS varchar)) "
            "AND (CAST(:correlation_id AS varchar) IS NULL OR correlation_id = CAST(:correlation_id AS varchar)) "
            "AND (CAST(:session_id AS varchar) IS NULL OR session_id = CAST(:session_id AS varchar)) "
            "ORDER BY occurred_at DESC, event_id DESC LIMIT :fetch_limit OFFSET :offset"
        ),
        {"user_id": user_id, "correlation_id": correlation_id, "session_id": session_id, "role_findings_allowed": role_findings_allowed, "fetch_limit": limit + 1, "offset": offset},
    )
    fetched_rows = result.mappings().all()
    has_more = len(fetched_rows) > limit
    rows = fetched_rows[:limit]
    await _write_audit(
        session, principal.subject, "admin.security.incidents.read", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="security_incident_timeline",
        correlation_id=_correlation_id(x_correlation_id),
        metadata={"limit": limit, "offset": offset, "user_filtered": user_id is not None,
                  "correlation_filtered": correlation_id is not None, "session_filtered": session_id is not None, "returned_count": len(rows)},
    )
    await session.commit()
    return {
        "items": [
            {**dict(row),
             "occurred_at": row["occurred_at"].isoformat() if row["occurred_at"] else None,
             "details": _safe_audit_metadata(row["details"])}
            for row in rows
        ],
        "limit": limit,
        "offset": offset,
        "has_more": has_more,
    }


@router.get("/security/rules")
async def admin_security_rule_configuration(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
):
    """Return effective IDS thresholds and responses without exposing environment values."""
    rules = [
        ("IDS-03", "Repeated unauthorized Admin access", "high", 5, 10, "admin_surface_cooldown"),
        ("IDS-04", "Missing Admin session context", "medium", 3, 10, "authorization_denied"),
        ("IDS-05", "Revoked Admin session reuse", "high", 1, 10, "authorization_denied"),
        ("IDS-06", "Admin access without AAL2", "high", 3, 10, "admin_surface_cooldown"),
        ("IDS-07", "Admin access without two verified TOTP factors", "high", 3, 10, "admin_surface_cooldown"),
        ("IDS-08", "Denied per-route Admin permission", "medium", 3, 10, "admin_surface_cooldown"),
        ("IDS-09", "Repeated access to a temporarily restricted account", "high", 5, 10, "application_account_block"),
        ("IDS-10", "Distributed denied Admin access", "medium", 8, 10, "alert_only_shared_network_safe"),
        ("IDS-11", "Repeated unauthenticated API denials", "medium", 20, 10, "alert_only_shared_network_safe"),
        ("IDS-12", "Consecutive RBAC scanner failures", "high", 3, None, "scanner_health_alert"),
    ]
    response_labels = {
        "admin_surface_cooldown": "Admin-only cooldown",
        "authorization_denied": "Deny access and alert",
        "application_account_block": "Enforce temporary account restriction",
        "alert_only_shared_network_safe": "Alert only · no IP blocking",
        "scanner_health_alert": "Scanner health alert",
    }
    items = []
    for rule_id, name, severity, default_threshold, default_window, response in rules:
        window_minutes = (
            ids_rule_window_minutes(rule_id, default_window)
            if default_window is not None
            else None
        )
        cooldown_seconds = (
            ids_admin_cooldown_seconds()
            if rule_id in {"IDS-03", "IDS-06", "IDS-07", "IDS-08"}
            else None
        )
        items.append(
            {
                "rule_id": rule_id,
                "name": name,
                "severity": severity,
                "threshold": ids_rule_threshold(rule_id, default_threshold),
                "window_minutes": window_minutes,
                "cooldown_seconds": cooldown_seconds,
                "response": response,
                "response_label": response_labels[response],
            }
        )
    await _write_audit(
        session, principal.subject, "admin.security.rules.read", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="security_detection_policy", target_id="ids",
        metadata={"rule_count": len(items)},
    )
    await session.commit()
    return {"items": items, "configuration_source": "server_environment", "client_editable": False}


@router.get("/security/alerts/count")
async def admin_security_alert_count(
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
):
    """Return the minimal open-alert count used by the periodic navigation badge.

    This low-sensitivity polling read is intentionally not written to the audit
    log on every interval; opening the alert queue remains audited normally.
    """
    count = int(
        await session.scalar(
            text("SELECT count(*) FROM lifelink_security_alerts WHERE status = 'open'")
        )
        or 0
    )
    return {"open_count": count}


@router.get("/security/alerts")
async def admin_security_alerts(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.read")),
    limit: int = Query(default=50, ge=1, le=100),
    offset: int = Query(default=0, ge=0),
    alert_status: str | None = Query(default=None, alias="status", pattern="^(open|acknowledged|investigating|resolved|false_positive)$"),
    correlation_id: str | None = Query(default=None, max_length=80),
    rule_id: str | None = Query(default=None, pattern=r"^(?:IDS-[0-9]{2}|RBAC-0[12])$"),
    severity: str | None = Query(default=None, pattern=r"^(critical|high|medium|low)$"),
    x_correlation_id: str | None = Header(default=None),
):
    # Detection runs in the independent lifespan scanner. Keep this GET read-only:
    # alert retrieval must not trigger policy scans or mutate finding state.
    result = await session.execute(
        text(
            "SELECT id, rule_id, severity, status, user_id, session_id, summary, evidence, occurrences, "
            "created_at, last_seen_at, acknowledged_at, acknowledged_by, resolved_at, resolved_by, correlation_id "
            "FROM lifelink_security_alerts "
            "WHERE (CAST(:status AS varchar) IS NULL OR status = CAST(:status AS varchar)) "
            "AND (CAST(:correlation_id AS varchar) IS NULL OR correlation_id = CAST(:correlation_id AS varchar)) "
            "AND (CAST(:rule_id AS varchar) IS NULL OR rule_id = CAST(:rule_id AS varchar)) "
            "AND (CAST(:severity AS varchar) IS NULL OR severity = CAST(:severity AS varchar)) "
            "ORDER BY CASE severity WHEN 'critical' THEN 0 WHEN 'high' THEN 1 WHEN 'medium' THEN 2 ELSE 3 END, "
            "last_seen_at DESC LIMIT :limit OFFSET :offset"
        ),
        {"status": alert_status, "correlation_id": correlation_id, "rule_id": rule_id, "severity": severity, "limit": limit, "offset": offset},
    )
    rows = result.mappings().all()
    total = int(await session.scalar(
        text(
            "SELECT count(*) FROM lifelink_security_alerts "
            "WHERE (CAST(:status AS varchar) IS NULL OR status = CAST(:status AS varchar)) "
            "AND (CAST(:correlation_id AS varchar) IS NULL OR correlation_id = CAST(:correlation_id AS varchar)) "
            "AND (CAST(:rule_id AS varchar) IS NULL OR rule_id = CAST(:rule_id AS varchar)) "
            "AND (CAST(:severity AS varchar) IS NULL OR severity = CAST(:severity AS varchar))"
        ),
        {"status": alert_status, "correlation_id": correlation_id, "rule_id": rule_id, "severity": severity},
    ) or 0)
    await _write_audit(
        session, principal.subject, "admin.security.alerts.read", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="security_alerts", correlation_id=_correlation_id(x_correlation_id),
        metadata={"limit": limit, "offset": offset, "status": alert_status, "rule_id": rule_id, "severity": severity, "correlation_filtered": correlation_id is not None},
    )
    await session.commit()
    return {
        "items": [
            {**dict(row), **{
                key: row[key].isoformat() if row[key] else None
                for key in ("created_at", "last_seen_at", "acknowledged_at", "resolved_at")
            }, "evidence": _safe_audit_metadata(row["evidence"])}
            for row in rows
        ],
        "limit": limit,
        "offset": offset,
        "total": total,
        "has_more": offset + len(rows) < total,
    }


@router.patch("/security/alerts/{alert_id}")
async def admin_update_security_alert(
    alert_id: str,
    payload: AdminAlertUpdate,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.manage")),
    x_correlation_id: str | None = Header(default=None),
):
    if payload.status in {"resolved", "false_positive"} and not payload.reason:
        raise HTTPException(status_code=422, detail="A reason is required when closing an alert")
    try:
        normalized_alert_id = str(UUID(alert_id))
    except ValueError:
        raise HTTPException(status_code=422, detail="Invalid security alert identifier") from None

    if payload.status in {"acknowledged", "investigating"}:
        update_sql = (
            "UPDATE lifelink_security_alerts SET status = :status, "
            "acknowledged_at = COALESCE(acknowledged_at, now()), acknowledged_by = :actor_id, "
            "evidence = jsonb_set(COALESCE(evidence, '{}'::jsonb), '{response_history}', "
            "COALESCE(evidence->'response_history', '[]'::jsonb) || "
            "jsonb_build_array(jsonb_build_object('event', 'status_changed', "
            "'from_status', status, 'to_status', :status, 'reason', CAST(:reason AS text), "
            "'actor_id', CAST(:actor_id AS text), 'occurred_at', statement_timestamp())), true) "
            "WHERE id = CAST(:alert_id AS uuid) AND status IN ('open', 'acknowledged', 'investigating') "
            "RETURNING id, rule_id, status"
        )
    else:
        update_sql = (
            "UPDATE lifelink_security_alerts SET status = :status, "
            "resolved_at = now(), resolved_by = :actor_id, "
            "evidence = jsonb_set(COALESCE(evidence, '{}'::jsonb), '{response_history}', "
            "COALESCE(evidence->'response_history', '[]'::jsonb) || "
            "jsonb_build_array(jsonb_build_object('event', 'status_changed', "
            "'from_status', status, 'to_status', :status, 'reason', CAST(:reason AS text), "
            "'actor_id', CAST(:actor_id AS text), 'occurred_at', statement_timestamp())), true) "
            "WHERE id = CAST(:alert_id AS uuid) AND status IN ('open', 'acknowledged', 'investigating') "
            "RETURNING id, rule_id, status"
        )
    result = await session.execute(
        text(update_sql),
        {
            "status": payload.status,
            "reason": payload.reason,
            "actor_id": principal.subject,
            "alert_id": normalized_alert_id,
        },
    )
    row = result.mappings().first()
    if row is None:
        await session.rollback()
        raise HTTPException(status_code=404, detail="Open security alert not found")
    await _write_audit(
        session, principal.subject, "admin.security.alert.update", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="security_alert", target_id=normalized_alert_id,
        correlation_id=_correlation_id(x_correlation_id),
        metadata={"status": payload.status, "reason": payload.reason},
    )
    await session.commit()
    return {"id": str(row["id"]), "rule_id": row["rule_id"], "status": row["status"]}


@router.post("/security/alerts/{alert_id}/escalate")
async def admin_escalate_security_alert(
    alert_id: str,
    payload: AdminAlertEscalation,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.alerts.manage")),
    x_correlation_id: str | None = Header(default=None),
):
    """Raise alert severity with a required rationale and append-only response history."""
    try:
        normalized_alert_id = str(UUID(alert_id))
    except ValueError:
        raise HTTPException(status_code=422, detail="Invalid security alert identifier") from None

    result = await session.execute(
        text(
            "UPDATE lifelink_security_alerts "
            "SET severity = :severity, "
            "evidence = jsonb_set("
            "  COALESCE(evidence, '{}'::jsonb), "
            "  '{response_history}', "
            "  COALESCE(evidence->'response_history', '[]'::jsonb) || "
            "  jsonb_build_array(jsonb_build_object("
            "    'event', 'severity_escalated', "
            "    'from_severity', severity, "
            "    'to_severity', :severity, "
            "    'reason', CAST(:reason AS text), "
            "    'actor_id', CAST(:actor_id AS text), "
            "    'occurred_at', statement_timestamp()"
            "  )), "
            "  true"
            ") "
            "WHERE id = CAST(:alert_id AS uuid) "
            "AND status IN ('open', 'acknowledged', 'investigating') "
            "AND CASE severity WHEN 'low' THEN 0 WHEN 'medium' THEN 1 "
            "     WHEN 'high' THEN 2 WHEN 'critical' THEN 3 ELSE 3 END "
            "< CASE :severity WHEN 'high' THEN 2 WHEN 'critical' THEN 3 ELSE 3 END "
            "RETURNING id, rule_id, severity, status"
        ),
        {
            "severity": payload.severity,
            "reason": payload.reason,
            "actor_id": principal.subject,
            "alert_id": normalized_alert_id,
        },
    )
    row = result.mappings().first()
    if row is None:
        await session.rollback()
        raise HTTPException(
            status_code=409,
            detail="Alert is closed, unavailable, or already at the requested severity",
        )

    await _write_audit(
        session,
        principal.subject,
        "admin.security.alert.escalate",
        request=request,
        session_id=principal.session_id,
        session_expires_at=principal.session_expires_at,
        target_type="security_alert",
        target_id=normalized_alert_id,
        correlation_id=_correlation_id(x_correlation_id),
        metadata={
            "rule_id": row["rule_id"],
            "severity": payload.severity,
            "reason": payload.reason,
        },
    )
    await session.commit()
    return {
        "id": str(row["id"]),
        "rule_id": row["rule_id"],
        "severity": row["severity"],
        "status": row["status"],
    }


@router.get("/sessions")
async def admin_list_sessions(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.sessions.read")),
    limit: int = Query(default=50, ge=1, le=100),
    offset: int = Query(default=0, ge=0),
    correlation_id: str | None = Query(default=None, max_length=80),
    x_correlation_id: str | None = Header(default=None),
):
    result = await session.execute(
        text(
            "SELECT s.session_id, s.user_id, s.device_used, s.ip_address, s.created_at, s.last_seen_at, "
            "s.expires_at, s.revoked_at, s.revoked_by, s.status, "
            "COALESCE(matched.correlation_id, latest.correlation_id) AS last_correlation_id "
            "FROM lifelink_user_sessions s "
            "LEFT JOIN LATERAL ("
            "SELECT ae.correlation_id FROM audit_events ae "
            "WHERE ((ae.target_type = 'user_session' AND ae.target_id = CAST(s.session_id AS varchar)) OR ae.session_id = s.session_id) "
            "AND ae.correlation_id IS NOT NULL "
            "ORDER BY ae.timestamp DESC LIMIT 1"
            ") latest ON TRUE "
            "LEFT JOIN LATERAL ("
            "SELECT ae.correlation_id FROM audit_events ae "
            "WHERE ((ae.target_type = 'user_session' AND ae.target_id = CAST(s.session_id AS varchar)) OR ae.session_id = s.session_id) "
            "AND ae.correlation_id = CAST(:correlation_id AS varchar) "
            "ORDER BY ae.timestamp DESC LIMIT 1"
            ") matched ON TRUE "
            "WHERE (CAST(:correlation_id AS varchar) IS NULL OR matched.correlation_id IS NOT NULL) "
            "ORDER BY s.last_seen_at DESC LIMIT :limit OFFSET :offset"
        ),
        {"correlation_id": correlation_id, "limit": limit, "offset": offset},
    )
    rows = result.mappings().all()
    await _write_audit(
        session, principal.subject, "admin.sessions.list", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="session_list", correlation_id=_correlation_id(x_correlation_id),
        metadata={"limit": limit, "offset": offset, "correlation_filtered": correlation_id is not None},
    )
    await session.commit()
    return {
        "items": [
            {**dict(row), **{
                key: row[key].isoformat() if row[key] else None
                for key in ("created_at", "last_seen_at", "expires_at", "revoked_at")
            }}
            for row in rows
        ],
        "limit": limit,
        "offset": offset,
    }


@router.post("/sessions/{session_id}/revoke")
async def admin_revoke_session(
    session_id: str,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("security.sessions.revoke")),
    x_correlation_id: str | None = Header(default=None),
):
    if principal.session_id and session_id == principal.session_id:
        raise HTTPException(status_code=409, detail="Use sign-out to end your current administrator session")
    result = await session.execute(
        text(
            "UPDATE lifelink_user_sessions SET revoked_at = now(), revoked_by = :actor_id, "
            "status = 'revoked' WHERE session_id = :session_id AND revoked_at IS NULL "
            "RETURNING session_id, user_id"
        ),
        {"actor_id": principal.subject, "session_id": session_id},
    )
    row = result.mappings().first()
    if row is None:
        await session.rollback()
        raise HTTPException(status_code=404, detail="Active session not found")
    await _write_audit(
        session, principal.subject, "admin.session.revoke", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="user_session", target_id=session_id,
        correlation_id=_correlation_id(x_correlation_id),
        metadata={"affected_user_id": row["user_id"]},
    )
    await session.commit()
    return {"session_id": session_id, "status": "revoked"}


@router.get("/audit")
async def admin_audit_logs(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("audit.read")),
    limit: int = Query(default=50, ge=1, le=100),
    offset: int = Query(default=0, ge=0),
    action: str | None = Query(default=None, max_length=64),
    actor_id: str | None = Query(default=None, max_length=128),
    correlation_id: str | None = Query(default=None, max_length=128),
    log_id: str | None = Query(default=None, max_length=36),
    session_id: str | None = Query(default=None, max_length=128),
    ip_address: str | None = Query(default=None, max_length=64),
    x_correlation_id: str | None = Header(default=None),
):
    # Record the read before selecting the page; no endpoint permits audit mutation or deletion.
    await _write_audit(session, principal.subject, "admin.audit.read", request=request, session_id=principal.session_id, session_expires_at=principal.session_expires_at, target_type="audit_log",
                       correlation_id=_correlation_id(x_correlation_id),
                       metadata={"limit": limit, "offset": offset, "filtered": any(value is not None for value in (action, actor_id, correlation_id, log_id, session_id, ip_address))})
    query = (
        "SELECT id, log_id, actor_id, action, actions, description, session_id, ip_address, timestamp, device_used, "
            "metadata, created_at, outcome, target_type, target_id, correlation_id "
        "FROM audit_events WHERE (CAST(:action AS varchar) IS NULL OR action = CAST(:action AS varchar)) "
        "AND (CAST(:actor_id AS varchar) IS NULL OR actor_id = CAST(:actor_id AS varchar)) "
        "AND (CAST(:correlation_id AS varchar) IS NULL OR correlation_id = CAST(:correlation_id AS varchar)) "
        "AND (CAST(:log_id AS varchar) IS NULL OR log_id::text = CAST(:log_id AS varchar)) "
        "AND (CAST(:session_id AS varchar) IS NULL OR "
        "(session_id = CAST(:session_id AS varchar) "
        "OR (target_type = 'user_session' AND target_id = CAST(:session_id AS varchar)))) "
        "AND (CAST(:ip_address AS varchar) IS NULL OR ip_address = CAST(:ip_address AS varchar)) "
        "ORDER BY created_at DESC LIMIT :limit OFFSET :offset"
    )
    result = await session.execute(
        text(query),
        {"action": action, "actor_id": actor_id, "correlation_id": correlation_id, "log_id": log_id, "session_id": session_id, "ip_address": ip_address, "limit": limit, "offset": offset},
    )
    rows = result.mappings().all()
    total = int(await session.scalar(
        text(
            "SELECT count(*) FROM audit_events "
            "WHERE (CAST(:action AS varchar) IS NULL OR action = CAST(:action AS varchar)) "
            "AND (CAST(:actor_id AS varchar) IS NULL OR actor_id = CAST(:actor_id AS varchar)) "
            "AND (CAST(:correlation_id AS varchar) IS NULL OR correlation_id = CAST(:correlation_id AS varchar)) "
            "AND (CAST(:log_id AS varchar) IS NULL OR log_id::text = CAST(:log_id AS varchar)) "
            "AND (CAST(:session_id AS varchar) IS NULL OR "
            "(session_id = CAST(:session_id AS varchar) "
            "OR (target_type = 'user_session' AND target_id = CAST(:session_id AS varchar)))) "
            "AND (CAST(:ip_address AS varchar) IS NULL OR ip_address = CAST(:ip_address AS varchar))"
        ),
        {"action": action, "actor_id": actor_id, "correlation_id": correlation_id, "log_id": log_id, "session_id": session_id, "ip_address": ip_address},
    ) or 0)
    await session.commit()
    return {
        "items": [
            {**dict(row), "metadata": _safe_audit_metadata(row["metadata"]), "created_at": row["created_at"].isoformat() if row["created_at"] else None}
            for row in rows
        ],
        "limit": limit,
        "offset": offset,
        "total": total,
        "has_more": offset + len(rows) < total,
    }


@router.get("/errors")
async def admin_errors(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("audit.read")),
    limit: int = Query(default=50, ge=1, le=100),
    offset: int = Query(default=0, ge=0),
    correlation_id: str | None = Query(default=None, max_length=128),
):
    result = await session.execute(
        text(
            "SELECT id, log_id, actor_id, action, actions, description, session_id, ip_address, timestamp, device_used, "
            "metadata, created_at, outcome, target_type, target_id, correlation_id "
            "FROM audit_events WHERE (action LIKE 'error.%' OR outcome IN ('error', 'denied')) "
            "AND (CAST(:correlation_id AS varchar) IS NULL OR correlation_id = CAST(:correlation_id AS varchar)) "
            "ORDER BY created_at DESC LIMIT :limit OFFSET :offset"
        ),
        {"correlation_id": correlation_id, "limit": limit, "offset": offset},
    )
    rows = result.mappings().all()
    total = int(await session.scalar(
        text(
            "SELECT count(*) FROM audit_events "
            "WHERE (action LIKE 'error.%' OR outcome IN ('error', 'denied')) "
            "AND (CAST(:correlation_id AS varchar) IS NULL OR correlation_id = CAST(:correlation_id AS varchar))"
        ),
        {"correlation_id": correlation_id},
    ) or 0)
    await _write_audit(
        session, principal.subject, "admin.errors.read", request=request,
        session_id=principal.session_id, session_expires_at=principal.session_expires_at,
        target_type="error_log",
        metadata={"limit": limit, "offset": offset, "filtered": bool(correlation_id)},
    )
    await session.commit()
    return {
        "items": [
            {**dict(row), "metadata": _safe_audit_metadata(row["metadata"]),
             "created_at": row["created_at"].isoformat() if row["created_at"] else None}
            for row in rows
        ],
        "limit": limit,
        "offset": offset,
        "total": total,
        "has_more": offset + len(rows) < total,
    }


# RBAC management is deliberately gated by a separate server-side allowlist.
# Existing admin access does not automatically imply permission to grant roles.
def _configured_rbac_manager_ids() -> set[str]:
    return {
        item.strip()
        for item in os.getenv("LIFELINK_RBAC_MANAGER_USER_IDS", "").split(",")
        if item.strip()
    }


def _require_rbac_manager(principal: Principal) -> None:
    if principal.subject not in _configured_rbac_manager_ids():
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Role assignment requires a separately authorized RBAC manager",
        )


def _role_mismatch_reason(role_key: str, user_id: str, profile: dict | None) -> str | None:
    """Return why a role is not applicable to an account, if it is not."""
    admin_roles = {"admin"}
    if role_key == "requester":
        return None if profile and profile.get("can_request") else "requester_capability_missing"
    if role_key == "donor":
        return None if profile and (profile.get("can_donate") or profile.get("has_donor_profile")) else "donor_capability_missing"
    if role_key in admin_roles:
        if user_id not in _configured_admin_ids():
            return "account_not_in_admin_allowlist"
        return None
    return "role_has_no_applicability_policy"

async def _record_rbac_mismatch(
    session, principal, request: Request | None, user_id: str, role_key: str,
    reason: str, correlation_id: str | None = None,
) -> None:
    """Aggregate role-specific mismatches per user without overwriting sibling roles."""
    correlation_id = correlation_id or _correlation_id(
        request.headers.get("x-correlation-id")
        if request else get_audit_request_context().correlation_id
    )
    evidence_json = __import__("json").dumps({
        "role_key": role_key,
        "mismatch_reason": reason,
        "role_mismatches": {role_key: reason},
    })
    prior_evidence_changed = await session.scalar(text(
        "SELECT (evidence->'role_mismatches'->>:role_key IS DISTINCT FROM :reason) "
        "OR correlation_id IS NULL "
        "FROM lifelink_security_alerts WHERE rule_id = 'RBAC-01' AND user_id = :user_id "
        "AND status IN ('open', 'acknowledged', 'investigating') LIMIT 1"
    ), {"user_id": user_id, "role_key": role_key, "reason": reason})
    if prior_evidence_changed is None or prior_evidence_changed:
        await _write_audit(
            session, principal.subject, "security.rbac.role_mismatch", request=request,
            session_id=principal.session_id, outcome="denied", target_type="user",
            target_id=user_id, correlation_id=correlation_id,
            metadata={"role_key": role_key, "mismatch_reason": reason, "rule_id": "RBAC-01"},
        )
    await session.execute(text(
        "INSERT INTO lifelink_security_alerts "
        "(rule_id, severity, status, user_id, session_id, summary, evidence, occurrences, correlation_id) "
        "VALUES ('RBAC-01', 'high', 'open', CAST(:user_id AS varchar), :session_id, "
        "'Role assignment is not applicable to this account', CAST(:evidence AS jsonb), 1, :correlation_id) "
        "ON CONFLICT (rule_id, user_id) WHERE status IN ('open', 'acknowledged', 'investigating') "
        "DO UPDATE SET last_seen_at = now(), "
        "occurrences = lifelink_security_alerts.occurrences + CASE "
        "WHEN lifelink_security_alerts.evidence->'role_mismatches'->>:role_key "
        "IS DISTINCT FROM :reason THEN 1 ELSE 0 END, "
        "evidence = jsonb_set(jsonb_set("
        "COALESCE(lifelink_security_alerts.evidence, '{}'::jsonb) || EXCLUDED.evidence, "
        "'{role_mismatches}', "
        "COALESCE(lifelink_security_alerts.evidence->'role_mismatches', jsonb_build_object(lifelink_security_alerts.evidence->>'role_key', lifelink_security_alerts.evidence->>'mismatch_reason'), '{}'::jsonb) "
        "|| jsonb_build_object(:role_key, :reason), true), "
        "'{response_history}', COALESCE(lifelink_security_alerts.evidence->'response_history', '[]'::jsonb), true), "
        "correlation_id = CASE WHEN "
         "lifelink_security_alerts.evidence->'role_mismatches'->>:role_key IS DISTINCT FROM :reason "
         "OR lifelink_security_alerts.correlation_id IS NULL THEN EXCLUDED.correlation_id "
         "ELSE lifelink_security_alerts.correlation_id END"
    ), {
        "user_id": user_id, "role_key": role_key, "reason": reason,
        "session_id": principal.session_id, "evidence": evidence_json,
        "correlation_id": correlation_id or (
            _correlation_id(request.headers.get("x-correlation-id")) if request else None
        ),
    })


async def _resolve_rbac_mismatch_role(session, user_id: str, role_key: str) -> None:
    await session.execute(text(
        "UPDATE lifelink_security_alerts "
        "SET evidence = jsonb_set("
        "COALESCE(evidence, '{}'::jsonb), '{role_mismatches}', "
        "COALESCE(evidence->'role_mismatches', "
        "jsonb_build_object(evidence->>'role_key', evidence->>'mismatch_reason')) - :role_key, true), "
        "status = CASE WHEN ("
        "COALESCE(evidence->'role_mismatches', "
        "jsonb_build_object(evidence->>'role_key', evidence->>'mismatch_reason')) - :role_key) = '{}'::jsonb "
        "THEN 'resolved' ELSE status END, "
        "resolved_at = CASE WHEN ("
        "COALESCE(evidence->'role_mismatches', "
        "jsonb_build_object(evidence->>'role_key', evidence->>'mismatch_reason')) - :role_key) = '{}'::jsonb "
        "THEN now() ELSE resolved_at END "
        "WHERE rule_id = 'RBAC-01' AND user_id = :user_id "
        "AND status IN ('open', 'acknowledged', 'investigating') "
        "AND COALESCE(evidence->'role_mismatches', "
        "jsonb_build_object(evidence->>'role_key', evidence->>'mismatch_reason')) ? :role_key"
    ), {"user_id": user_id, "role_key": role_key})


async def _resolve_rbac_permission_mismatch_role(session, user_id: str, role_key: str) -> None:
    await session.execute(text(
        "UPDATE lifelink_security_alerts "
        "SET evidence = jsonb_set("
        "COALESCE(evidence, '{}'::jsonb), '{permission_mismatches}', "
        "COALESCE(evidence->'permission_mismatches', "
        "jsonb_build_object(evidence->>'role_key', jsonb_build_object("
        "'missing_permission_keys', evidence->'missing_permission_keys', "
        "'unexpected_permission_keys', evidence->'unexpected_permission_keys'))) - :role_key, true), "
        "status = CASE WHEN ("
        "COALESCE(evidence->'permission_mismatches', "
        "jsonb_build_object(evidence->>'role_key', jsonb_build_object("
        "'missing_permission_keys', evidence->'missing_permission_keys', "
        "'unexpected_permission_keys', evidence->'unexpected_permission_keys'))) - :role_key) = '{}'::jsonb "
        "THEN 'resolved' ELSE status END, "
        "resolved_at = CASE WHEN ("
        "COALESCE(evidence->'permission_mismatches', "
        "jsonb_build_object(evidence->>'role_key', jsonb_build_object("
        "'missing_permission_keys', evidence->'missing_permission_keys', "
        "'unexpected_permission_keys', evidence->'unexpected_permission_keys'))) - :role_key) = '{}'::jsonb "
        "THEN now() ELSE resolved_at END "
        "WHERE rule_id = 'RBAC-02' AND user_id = :user_id "
        "AND status IN ('open', 'acknowledged', 'investigating') "
        "AND COALESCE(evidence->'permission_mismatches', "
        "jsonb_build_object(evidence->>'role_key', jsonb_build_object("
        "'missing_permission_keys', evidence->'missing_permission_keys', "
        "'unexpected_permission_keys', evidence->'unexpected_permission_keys'))) ? :role_key"
    ), {"user_id": user_id, "role_key": role_key})


class AdminUserRolesUpdate(BaseModel):
    # An empty list is a deliberate revoke-all operation; it must remain possible
    # to remove stale or excessive role assignments without assigning a replacement.
    role_keys: list[str] = Field(max_length=3)


@router.get("/roles")
async def admin_list_roles(
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("roles.read")),
):
    result = await session.execute(
        text(
            "SELECT r.role_key, r.display_name, r.description, "
            "COALESCE(array_agg(p.permission_key ORDER BY p.permission_key) "
            "FILTER (WHERE p.permission_key IS NOT NULL), ARRAY[]::varchar[]) AS permissions "
            "FROM lifelink_roles r "
            "LEFT JOIN lifelink_role_permissions rp ON rp.role_id = r.id "
            "LEFT JOIN lifelink_permissions p ON p.id = rp.permission_id "
            "GROUP BY r.id ORDER BY r.display_name"
        )
    )
    rows = result.mappings().all()
    await _write_audit(
        session, principal.subject, "admin.roles.list", request=request,
        session_id=principal.session_id, target_type="role_registry",
    )
    await session.commit()
    return {"items": [dict(row) for row in rows]}


@router.get("/users/{user_id}/roles")
async def admin_get_user_roles(
    user_id: str,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin_permission("roles.read")),
):
    try:
        normalized_user_id = str(UUID(user_id))
    except ValueError as exc:
        raise HTTPException(status_code=422, detail="A valid user ID is required") from exc
    user_exists = await session.scalar(
        text("SELECT EXISTS (SELECT 1 FROM auth.users WHERE id = CAST(:user_id AS uuid))"),
        {"user_id": normalized_user_id},
    )
    if not user_exists:
        raise HTTPException(status_code=404, detail="User account not found")
    result = await session.execute(
        text(
            "SELECT r.role_key, r.display_name, ur.assigned_at, ur.expires_at "
            "FROM lifelink_user_roles ur JOIN lifelink_roles r ON r.id = ur.role_id "
            "WHERE ur.user_id = CAST(:user_id AS uuid) "
            "AND (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp()) "
            "ORDER BY r.display_name"
        ),
        {"user_id": normalized_user_id},
    )
    rows = result.mappings().all()
    await _write_audit(
        session, principal.subject, "admin.user.roles.read", request=request,
        session_id=principal.session_id, target_type="user_roles", target_id=normalized_user_id,
    )
    await session.commit()
    return {"user_id": normalized_user_id, "items": [dict(row) for row in rows]}


@router.put("/users/{user_id}/roles")
async def admin_replace_user_roles(
    user_id: str,
    payload: AdminUserRolesUpdate,
    request: Request,
    session: AsyncSession = Depends(get_db_session),
    principal: Principal = Depends(require_admin),
):
    try:
        normalized_user_id = str(UUID(user_id))
    except ValueError as exc:
        raise HTTPException(status_code=422, detail="A valid user ID is required") from exc
    _require_rbac_manager(principal)
    if normalized_user_id == principal.subject:
        raise HTTPException(status_code=409, detail="RBAC managers cannot change their own role assignments")
    role_keys = sorted(set(payload.role_keys))
    if len(role_keys) != len(payload.role_keys):
        raise HTTPException(status_code=422, detail="Duplicate role keys are not allowed")
    allowed = await session.execute(
        text("SELECT role_key FROM lifelink_roles WHERE role_key = ANY(:role_keys)"),
        {"role_keys": role_keys},
    )
    known = {row[0] for row in allowed.all()}
    unknown = sorted(set(role_keys) - known)
    if unknown:
        await _write_audit(
            session, principal.subject, "security.rbac.unknown_role_assignment", request=request,
            session_id=principal.session_id, outcome="denied", target_type="user", target_id=normalized_user_id,
            metadata={"unknown_role_keys": unknown},
        )
        await session.commit()
        raise HTTPException(status_code=422, detail="One or more requested roles do not exist")
    user_exists = await session.scalar(
        text("SELECT EXISTS (SELECT 1 FROM auth.users WHERE id = CAST(:user_id AS uuid))"),
        {"user_id": normalized_user_id},
    )
    if not user_exists:
        raise HTTPException(status_code=404, detail="User account not found")
    profile_row = await session.execute(
        text(
            "SELECT COALESCE(p.can_request, false) AS can_request, "
            "COALESCE(p.can_donate, false) AS can_donate, "
            "EXISTS (SELECT 1 FROM donor_profiles dp WHERE dp.user_id = CAST(:user_id AS varchar)) "
            "OR EXISTS (SELECT 1 FROM donors d WHERE d.user_id = CAST(:user_id AS varchar)) AS has_donor_profile "
            "FROM (SELECT 1) seed LEFT JOIN lifelink_profiles p ON p.user_id = CAST(:user_id AS varchar)"
        ), {"user_id": normalized_user_id},
    )
    profile = dict(profile_row.mappings().one())
    mismatches = [
        (role_key, reason) for role_key in role_keys
        if (reason := _role_mismatch_reason(role_key, normalized_user_id, profile)) is not None
    ]
    if mismatches:
        for role_key, reason in mismatches:
            await _record_rbac_mismatch(
                session, principal, request, normalized_user_id, role_key, reason,
                _correlation_id(request.headers.get("x-correlation-id")),
            )
        await session.commit()
        raise HTTPException(status_code=409, detail={
            "message": "One or more roles are not applicable to this account",
            "mismatches": [{"role_key": role_key, "reason": reason} for role_key, reason in mismatches],
        })
    before_result = await session.execute(
        text(
            "SELECT r.role_key FROM lifelink_user_roles ur "
            "JOIN lifelink_roles r ON r.id = ur.role_id "
            "WHERE ur.user_id = CAST(:user_id AS uuid) "
            "AND (ur.expires_at IS NULL OR ur.expires_at > statement_timestamp())"
        ),
        {"user_id": normalized_user_id},
    )
    before = sorted(row[0] for row in before_result.all())
    await session.execute(
        text("DELETE FROM lifelink_user_roles WHERE user_id = CAST(:user_id AS uuid)"),
        {"user_id": normalized_user_id},
    )
    if role_keys:
        await session.execute(
            text(
                "INSERT INTO lifelink_user_roles (user_id, role_id, assigned_by) "
                "SELECT CAST(:user_id AS uuid), id, CAST(:actor_id AS uuid) "
                "FROM lifelink_roles WHERE role_key = ANY(:role_keys)"
            ),
            {"user_id": normalized_user_id, "actor_id": principal.subject, "role_keys": role_keys},
        )
    await _write_audit(
        session, principal.subject, "admin.user.roles.update", request=request,
        session_id=principal.session_id, target_type="user", target_id=normalized_user_id,
        metadata={"before_role_keys": before, "after_role_keys": role_keys},
    )
    await session.commit()
    return {"user_id": normalized_user_id, "role_keys": role_keys}
