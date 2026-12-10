from __future__ import annotations

import os
import re
from dataclasses import dataclass
from datetime import datetime, timezone
from functools import lru_cache

import jwt
from fastapi import Depends, Header, HTTPException, Request, status
from jwt import PyJWKClient
from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncSession

from .audit_context import get_audit_request_context, update_audit_request_context
from .db import get_db_session
from .ids_rules import ids_rule_threshold, ids_rule_window_minutes
from .settings import env_bool


@dataclass(frozen=True)
class Principal:
    subject: str
    email: str | None = None
    role: str | None = None
    # None means "the issuer did not state it"; False means explicitly unverified.
    email_verified: bool | None = None
    session_id: str | None = None
    session_expires_at: datetime | None = None
    # Supabase treats a missing AAL claim as aal1. Unknown values remain explicit
    # so later admin enforcement can fail closed.
    assurance_level: str = "aal1"
    # Server-managed Supabase app_metadata controls whether phone OTP is mandatory.
    phone_verification_required: bool = False


def device_class(user_agent: str | None) -> str:
    """Reduce an untrusted user-agent to a coarse OS/device label for audit use.

    Browser/OS versions, model identifiers, and arbitrary header text are not
    persisted. This is descriptive telemetry, never an authentication signal.
    """
    value = (user_agent or "").lower()
    if "android" in value:
        return "Android device"
    if any(token in value for token in ("iphone", "ipad", "ipod")) or re.search(r"(?<![a-z0-9])ios(?![a-z0-9])", value):
        return "iOS device"
    if "windows" in value:
        return "Windows device"
    if any(token in value for token in ("macintosh", "mac os", "macos")):
        return "macOS device"
    if "linux" in value:
        return "Linux device"
    return "Unknown device"


def auth_required(default: bool = True) -> bool:
    return env_bool("LIFELINK_AUTH_REQUIRED", default)


def _supabase_url() -> str:
    return os.getenv("SUPABASE_URL", "").rstrip("/")


@lru_cache(maxsize=1)
def _jwks_client() -> PyJWKClient:
    url = _supabase_url()
    if not url:
        raise RuntimeError("SUPABASE_URL must be configured when LIFELINK_AUTH_REQUIRED=true")
    return PyJWKClient(f"{url}/auth/v1/.well-known/jwks.json", cache_keys=True)


def _verify_supabase_token(token: str) -> Principal:
    url = _supabase_url()
    if not url:
        raise HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail="Supabase authentication is not configured",
        )
    try:
        signing_key = _jwks_client().get_signing_key_from_jwt(token)
        claims = jwt.decode(
            token,
            signing_key.key,
            algorithms=["ES256", "RS256"],
            audience=os.getenv("SUPABASE_JWT_AUDIENCE", "authenticated"),
            issuer=os.getenv("SUPABASE_JWT_ISSUER", f"{url}/auth/v1"),
            options={"require": ["exp", "iat", "sub"]},
        )
    except Exception as exc:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid or expired Supabase access token",
            headers={"WWW-Authenticate": "Bearer"},
        ) from exc

    subject = claims.get("sub")
    if not isinstance(subject, str) or not subject:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Token subject is missing")

    # Defense in depth: an unverified account must never be treated as an
    # authenticated principal. Supabase already refuses to issue a session to an
    # unverified user (mailer_allow_unverified_email_sign_ins=false), so this is
    # a second gate that also covers a custom access-token hook that surfaces the
    # claim. A token that carries no verification claim at all is left to the
    # issuer's own enforcement rather than being rejected outright.
    if _claim_says_unverified(claims):
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Email address is not verified",
        )

    user_metadata = claims.get("user_metadata") or {}
    app_metadata = claims.get("app_metadata") or {}
    return Principal(
        subject=subject,
        email=claims.get("email"),
        role=app_metadata.get("role") or user_metadata.get("role"),
        email_verified=not _claim_says_unverified(claims) if _has_verification_claim(claims) else None,
        phone_verification_required=(
            app_metadata.get("lifelink_phone_verification_required") is True
            or bool(claims.get("phone"))
        ),
        session_id=claims.get("session_id") if isinstance(claims.get("session_id"), str) else None,
        session_expires_at=datetime.fromtimestamp(claims["exp"], timezone.utc)
        if isinstance(claims.get("exp"), (int, float)) else None,
        assurance_level=claims.get("aal")
        if claims.get("aal") in ("aal1", "aal2") else ("aal1" if "aal" not in claims else "unknown"),
    )


def _has_verification_claim(claims: dict) -> bool:
    return any(key in claims for key in ("email_verified", "email_confirmed", "email_confirmed_at"))


def _claim_says_unverified(claims: dict) -> bool:
    """True only when the token explicitly states the email is not verified.

    Supabase access tokens do not carry ``email_confirmed_at`` by default, so an
    absent claim is treated as "unknown" (the issuer enforces verification) and
    only an explicit ``false`` is rejected.
    """
    for key in ("email_verified", "email_confirmed"):
        value = claims.get(key)
        if value is False:
            return True
    return claims.get("email_confirmed_at") is None and "email_confirmed_at" in claims


def _get_principal(
    authorization: str | None, required: bool, verify_when_present: bool = False
) -> Principal:
    if not authorization:
        if required:
            raise HTTPException(
                status_code=status.HTTP_401_UNAUTHORIZED,
                detail="Bearer authentication required",
                headers={"WWW-Authenticate": "Bearer"},
            )
        return Principal(subject="development-user")

    scheme, _, token = authorization.partition(" ")
    if scheme.lower() != "bearer" or not token.strip():
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Use a Bearer access token")

    # A supplied Bearer token is ALWAYS verified when the caller asks for it.
    # Trusting the raw token string as the subject (the old behaviour when auth
    # was not required) let anyone impersonate any user id by sending
    # ``Authorization: Bearer <victim-user-id>``.
    if required or verify_when_present:
        return _verify_supabase_token(token.strip())
    return Principal(subject=token.strip())


def get_principal(authorization: str | None = Header(default=None)) -> Principal:
    """Authentication is required by default; anonymous access is allowed only when LIFELINK_AUTH_REQUIRED is explicitly false."""
    return _get_principal(authorization, auth_required())


def get_postgres_principal(authorization: str | None = Header(default=None)) -> Principal:
    """Production dependency; authentication is required unless explicitly disabled for local testing.

    Even when authentication is disabled for local testing, a Bearer token that
    is actually supplied is still verified rather than trusted verbatim.
    """
    return _get_principal(authorization, auth_required(default=True), verify_when_present=True)


async def get_active_postgres_principal(
    request: Request,
    principal: Principal = Depends(get_postgres_principal),
    session: AsyncSession = Depends(get_db_session),
) -> Principal:
    """Verify and register the Supabase session before serving application APIs.

    Supabase JWT validation proves that the access token was issued and has not
    expired. The Supabase session table rejects signed-out sessions, while the application
    registry adds immediate administrator revocation across all protected API routes.
    """
    device_used = device_class(request.headers.get("user-agent"))
    peer_ip = request.client.host if request.client else None
    update_audit_request_context(ip_address=peer_ip, device_used=device_used)
    if principal.subject == "development-user":
        return principal
    if not principal.session_id:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Session context is missing. Sign in again to establish a secure session.",
            headers={"WWW-Authenticate": "Bearer"},
        )

    if principal.phone_verification_required:
        phone_result = await session.execute(
            text(
                "SELECT phone_confirmed_at IS NOT NULL "
                "FROM auth.users WHERE id::varchar = CAST(:user_id AS varchar)"
            ),
            {"user_id": principal.subject},
        )
        if phone_result.scalar_one_or_none() is not True:
            raise HTTPException(
                status_code=status.HTTP_403_FORBIDDEN,
                detail="Phone number is not verified",
            )

    now = datetime.now(timezone.utc)
    result = await session.execute(
        text(
            "INSERT INTO lifelink_user_sessions "
            "(session_id, user_id, device_used, ip_address, created_at, last_seen_at, expires_at, status) "
            "SELECT CAST(:session_id AS varchar), CAST(:user_id AS varchar), :device_used, :ip_address, :now, :now, :expires_at, 'active' "
            "WHERE EXISTS (SELECT 1 FROM auth.sessions AS supabase_session "
            "WHERE supabase_session.id::varchar = CAST(:session_id AS varchar) "
            "AND supabase_session.user_id::varchar = CAST(:user_id AS varchar) "
            "AND (supabase_session.not_after IS NULL OR supabase_session.not_after > :now)) "
            "ON CONFLICT (session_id) DO UPDATE SET "
            "last_seen_at = EXCLUDED.last_seen_at, device_used = EXCLUDED.device_used, "
            "ip_address = COALESCE(EXCLUDED.ip_address, lifelink_user_sessions.ip_address), "
            "expires_at = EXCLUDED.expires_at, status = 'active' "
            "WHERE lifelink_user_sessions.user_id = EXCLUDED.user_id "
            "AND lifelink_user_sessions.revoked_at IS NULL "
            "AND lifelink_user_sessions.status <> 'revoked' "
            "AND (EXCLUDED.expires_at IS NULL OR EXCLUDED.expires_at > now()) "
            "RETURNING session_id"
        ),
        {
            "session_id": principal.session_id,
            "user_id": principal.subject,
            "device_used": device_used,
            "ip_address": peer_ip,
            "now": now,
            "expires_at": principal.session_expires_at,
        },
    )
    if result.scalar_one_or_none() is None:
        await session.rollback()
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="This session is no longer active. Sign in again.",
            headers={"WWW-Authenticate": "Bearer"},
        )
    # Persist the registry record before the business handler runs. A later
    # handler failure must not leave a successfully authenticated session
    # invisible to the administrator's session inventory.
    await session.commit()
    # IPS containment applies after the Supabase session has been validated and
    # registered. It covers every authenticated application route, not only Admin.
    # The restriction is separate from Supabase Auth suspension.
    block_result = await session.execute(
        text(
            "SELECT id, blocked_until FROM lifelink_security_subject_blocks "
            "WHERE user_id = CAST(:user_id AS uuid) AND revoked_at IS NULL "
            "AND blocked_until > statement_timestamp() ORDER BY created_at DESC LIMIT 1"
        ),
        {"user_id": principal.subject},
    )
    active_block = block_result.mappings().first() if block_result is not None else None
    if active_block is not None:
        await session.execute(
            text(
                "INSERT INTO audit_events "
                "(id, log_id, actor_id, action, actions, description, session_id, ip_address, "
                "timestamp, device_used, metadata, created_at, outcome, target_type, target_id, correlation_id) "
                "VALUES (gen_random_uuid()::varchar, gen_random_uuid(), :actor_id, "
                "'security.account.blocked_access', 'OTHER', "
                "'Access denied by temporary application security block', :session_id, :ip_address, "
                ":event_time, :device_used, CAST(:metadata AS jsonb), :event_time, 'denied', "
                "'account_access_block', CAST(:block_id AS varchar), :correlation_id)"
            ),
            {
                "actor_id": principal.subject,
                "session_id": principal.session_id,
                "ip_address": peer_ip,
                "event_time": now,
                "device_used": device_used,
                "correlation_id": get_audit_request_context().correlation_id,
                "block_id": str(active_block["id"]),
                "metadata": __import__("json").dumps({
                    "block_id": str(active_block["id"]),
                    "blocked_until": active_block["blocked_until"].isoformat(),
                    "enforcement": "application_api_access_denied",
                }),
            },
        )
        ids09_threshold = ids_rule_threshold("IDS-09", 5)
        ids09_window_minutes = ids_rule_window_minutes("IDS-09", 10)
        blocked_attempts = await session.scalar(
            text(
                "SELECT count(*) FROM audit_events "
                "WHERE actor_id = :actor_id AND action = 'security.account.blocked_access' "
                "AND outcome = 'denied' AND timestamp >= :window_start"
            ),
            {"actor_id": principal.subject, "window_start": now - __import__("datetime").timedelta(minutes=ids09_window_minutes)},
        ) or 0
        if blocked_attempts >= ids09_threshold:
            correlation = get_audit_request_context().correlation_id
            await session.execute(
                text(
                    "INSERT INTO lifelink_security_alerts "
                    "(rule_id, severity, status, user_id, session_id, summary, evidence, occurrences, correlation_id) "
                    "VALUES ('IDS-09', 'high', 'open', :user_id, :session_id, "
                    "'Repeated attempts to access an account under temporary security restriction', "
                    "CAST(:evidence AS jsonb), :occurrences, :correlation_id) "
                    "ON CONFLICT (rule_id, user_id) WHERE status IN ('open', 'acknowledged', 'investigating') "
                    "DO UPDATE SET last_seen_at = now(), "
                    "occurrences = GREATEST(lifelink_security_alerts.occurrences, EXCLUDED.occurrences), "
                    "evidence = jsonb_set(EXCLUDED.evidence, '{response_history}', "
                    "COALESCE(lifelink_security_alerts.evidence->'response_history', '[]'::jsonb), true), "
                    "correlation_id = COALESCE(EXCLUDED.correlation_id, lifelink_security_alerts.correlation_id)"
                ),
                {
                    "user_id": principal.subject,
                    "session_id": principal.session_id,
                    "evidence": __import__("json").dumps({
                        "rule_id": "IDS-09",
                        "window_minutes": ids09_window_minutes,
                        "blocked_attempts": int(blocked_attempts),
                        "block_id": str(active_block["id"]),
                    }),
                    "occurrences": int(blocked_attempts),
                    "correlation_id": correlation,
                },
            )
        await session.commit()
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="This account's application access is temporarily restricted. Contact an administrator.",
        )
    update_audit_request_context(session_id=principal.session_id)
    return principal


def require_verified_email(principal: Principal) -> None:
    """Reject a principal whose token explicitly marks the email unverified.

    ``_verify_supabase_token`` already enforces this for real tokens; this helper
    lets an endpoint re-assert the rule for principals built by other paths.
    """
    if getattr(principal, "email_verified", None) is False:
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN,
            detail="Email address is not verified",
        )


def require_owner(principal: Principal, resource_owner_id: str) -> None:
    if auth_required() and principal.subject != resource_owner_id:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="You do not own this resource")


def require_role(principal: Principal, *roles: str) -> None:
    if auth_required() and principal.role not in roles:
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="This action requires an authorized role")
