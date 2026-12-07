"""Encrypted subscription storage and bounded Web Push delivery for LifeLink admins."""
from __future__ import annotations

import asyncio
import base64
import json
import logging
import os
import secrets
from datetime import datetime, timezone
from pathlib import Path
from typing import Any
from uuid import uuid4

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncSession

logger = logging.getLogger("lifelink.admin_push")
_worker_id = uuid4()
_AAD = b"lifelink-admin-web-push:v1"
_MAX_ATTEMPTS = 5
_BATCH_SIZE = 10

# Process-local liveness telemetry. It deliberately contains no recipient,
# subscription, endpoint, payload, or provider response data. It is not a
# durable history or a cross-instance consensus signal.
_worker_health: dict[str, Any] = {
    "started_at": datetime.now(timezone.utc),
    "last_heartbeat_at": None,
    "last_success_at": None,
    "consecutive_failures": 0,
    "last_error_code": None,
    "last_delivered_count": 0,
}


def touch_worker_heartbeat() -> None:
    """Refresh liveness while a bounded sweep or provider batch is in progress."""
    _worker_health["last_heartbeat_at"] = datetime.now(timezone.utc)


def record_worker_heartbeat(*, delivered_count: int = 0, error_code: str | None = None) -> None:
    """Record one completed worker sweep using fixed, sanitized error codes."""
    now = datetime.now(timezone.utc)
    _worker_health["last_heartbeat_at"] = now
    if error_code:
        _worker_health["consecutive_failures"] = min(
            100000, int(_worker_health["consecutive_failures"]) + 1
        )
        _worker_health["last_error_code"] = (
            error_code if error_code in {"worker_sweep_failed"} else "worker_sweep_failed"
        )
        _worker_health["last_delivered_count"] = 0
    else:
        _worker_health["last_success_at"] = now
        _worker_health["consecutive_failures"] = 0
        _worker_health["last_error_code"] = None
        _worker_health["last_delivered_count"] = max(0, min(1000, int(delivered_count)))


def worker_health_snapshot() -> dict[str, Any]:
    """Return sanitized process-local worker liveness and freshness."""
    try:
        configured = float(os.getenv("LIFELINK_ADMIN_PUSH_SWEEP_SECONDS", "15"))
        interval = min(300.0, max(5.0, configured)) if configured > 0 else 15.0
    except (TypeError, ValueError, OverflowError):
        interval = 15.0
    now = datetime.now(timezone.utc)
    heartbeat = _worker_health["last_heartbeat_at"]
    age = max(0, int((now - heartbeat).total_seconds())) if heartbeat else None
    if heartbeat is None:
        state = "starting"
    elif age is not None and age > max(45, int(interval * 3)):
        state = "stale"
    elif int(_worker_health["consecutive_failures"]) > 0:
        state = "degraded"
    else:
        state = "healthy"
    return {
        "state": state,
        "started_at": _worker_health["started_at"].isoformat(),
        "last_heartbeat_at": heartbeat.isoformat() if heartbeat else None,
        "last_success_at": _worker_health["last_success_at"].isoformat()
        if _worker_health["last_success_at"] else None,
        "heartbeat_age_seconds": age,
        "stale_after_seconds": max(45, int(interval * 3)),
        "consecutive_failures": int(_worker_health["consecutive_failures"]),
        "last_error_code": _worker_health["last_error_code"],
        "last_delivered_count": int(_worker_health["last_delivered_count"]),
        "scope": "process_local",
    }



async def persist_worker_heartbeat(
    session: AsyncSession,
    *,
    state: str,
    delivered_count: int = 0,
    error_code: str | None = None,
) -> None:
    """Persist this process's sanitized heartbeat for cross-instance visibility."""
    if state not in {"running", "healthy", "degraded"}:
        raise ValueError("invalid_worker_state")
    safe_error_code = "worker_sweep_failed" if error_code else None
    await session.execute(
        text(
            "INSERT INTO lifelink_admin_push_worker_heartbeats "
            "(worker_id, state, started_at, last_heartbeat_at, last_success_at, "
            "consecutive_failures, last_error_code, last_delivered_count, updated_at) "
            "VALUES (:worker_id, CAST(:state AS varchar), now(), now(), "
            "CASE WHEN CAST(:state AS varchar) = 'healthy' THEN now() ELSE NULL END, "
            "CASE WHEN CAST(:state AS varchar) = 'degraded' THEN 1 ELSE 0 END, :error_code, "
            ":delivered_count, now()) "
            "ON CONFLICT (worker_id) DO UPDATE SET "
            "state = EXCLUDED.state, last_heartbeat_at = now(), "
            "last_success_at = CASE WHEN EXCLUDED.state = 'healthy' "
            "THEN now() ELSE lifelink_admin_push_worker_heartbeats.last_success_at END, "
            "consecutive_failures = CASE WHEN EXCLUDED.state = 'degraded' "
            "THEN lifelink_admin_push_worker_heartbeats.consecutive_failures + 1 "
            "WHEN EXCLUDED.state = 'healthy' THEN 0 "
            "ELSE lifelink_admin_push_worker_heartbeats.consecutive_failures END, "
            "last_error_code = CASE WHEN EXCLUDED.state = 'degraded' "
            "THEN EXCLUDED.last_error_code WHEN EXCLUDED.state = 'healthy' THEN NULL "
            "ELSE lifelink_admin_push_worker_heartbeats.last_error_code END, "
            "last_delivered_count = CASE WHEN EXCLUDED.state = 'healthy' "
            "THEN EXCLUDED.last_delivered_count "
            "ELSE lifelink_admin_push_worker_heartbeats.last_delivered_count END, "
            "updated_at = now()"
        ),
        {
            "worker_id": str(_worker_id),
            "state": state,
            "error_code": safe_error_code,
            "delivered_count": max(0, min(1000, int(delivered_count))),
        },
    )
    await session.commit()

def _encryption_key() -> bytes:
    configured = os.getenv("LIFELINK_WEB_PUSH_ENCRYPTION_KEY", "").strip()
    if not configured:
        raise RuntimeError("web_push_encryption_key_missing")
    try:
        key = base64.urlsafe_b64decode(configured + "=" * (-len(configured) % 4))
    except Exception as exc:
        raise RuntimeError("web_push_encryption_key_invalid") from exc
    if len(key) != 32:
        raise RuntimeError("web_push_encryption_key_invalid")
    return key


def encrypt_subscription(subscription: dict[str, Any]) -> str:
    nonce = secrets.token_bytes(12)
    ciphertext = AESGCM(_encryption_key()).encrypt(
        nonce,
        json.dumps(subscription, separators=(",", ":"), ensure_ascii=True).encode("utf-8"),
        _AAD,
    )
    return base64.urlsafe_b64encode(nonce + ciphertext).decode("ascii")


def decrypt_subscription(encrypted: str) -> dict[str, Any]:
    raw = base64.urlsafe_b64decode(encrypted.encode("ascii"))
    if len(raw) < 29:
        raise ValueError("encrypted_subscription_invalid")
    plaintext = AESGCM(_encryption_key()).decrypt(raw[:12], raw[12:], _AAD)
    value = json.loads(plaintext.decode("utf-8"))
    if not isinstance(value, dict) or not isinstance(value.get("endpoint"), str):
        raise ValueError("encrypted_subscription_invalid")
    return value


def _vapid_private_key_pem() -> bytes:
    private_key_path = os.getenv("LIFELINK_WEB_PUSH_VAPID_PRIVATE_KEY", "").strip()
    if not private_key_path:
        raise RuntimeError("web_push_vapid_private_key_unavailable")
    path = Path(private_key_path)
    if not path.is_file() or not os.access(path, os.R_OK):
        raise RuntimeError("web_push_vapid_private_key_unavailable")
    try:
        return path.read_bytes()
    except OSError as exc:
        raise RuntimeError("web_push_vapid_private_key_unavailable") from exc


def _load_vapid_private_key(private_key_path: str):
    """Load a PEM key using py-vapid's supported key object, not PEM text as DER."""
    try:
        from py_vapid import Vapid

        return Vapid.from_file(private_key_file=private_key_path)
    except Exception as exc:
        raise RuntimeError("web_push_vapid_private_key_invalid") from exc


def public_vapid_key() -> str:
    value = os.getenv("LIFELINK_WEB_PUSH_VAPID_PUBLIC_KEY", "").strip()
    private_key_path = os.getenv("LIFELINK_WEB_PUSH_VAPID_PRIVATE_KEY", "").strip()
    subject = os.getenv("LIFELINK_WEB_PUSH_VAPID_SUBJECT", "").strip()
    if not value or not private_key_path or not subject:
        raise RuntimeError("web_push_delivery_configuration_incomplete")
    if not (subject.startswith("mailto:") or subject.startswith("https://")):
        raise RuntimeError("web_push_vapid_subject_invalid")
    private_key_pem = _vapid_private_key_pem()
    try:
        private_key = serialization.load_pem_private_key(
            private_key_pem,
            password=None,
        )
        public_bytes = base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
        if not isinstance(private_key, ec.EllipticCurvePrivateKey) or not isinstance(private_key.curve, ec.SECP256R1):
            raise ValueError("unsupported_vapid_private_key")
        if len(public_bytes) != 65 or public_bytes[0] != 4:
            raise ValueError("invalid_vapid_public_key")
        configured_public_key = ec.EllipticCurvePublicKey.from_encoded_point(
            ec.SECP256R1(), public_bytes
        )
        if configured_public_key.public_numbers() != private_key.public_key().public_numbers():
            raise ValueError("vapid_keypair_mismatch")
        # Readiness must validate the same key representation the worker passes
        # to pywebpush, not only that cryptography can parse the PEM.
        _load_vapid_private_key(private_key_path)
    except Exception as exc:
        raise RuntimeError("web_push_vapid_keypair_invalid") from exc
    _encryption_key()
    return value


def _send_web_push(
    webpush,
    subscription: dict,
    payload: dict,
    private_key: Any,
    subject: str,
    web_push_exception=None,
):
    """Return only after the push service provides an explicit successful HTTP response."""
    from types import SimpleNamespace

    import requests

    with requests.Session() as push_session:
        # Do not follow a push-service redirect to an arbitrary host.
        push_session.max_redirects = 0
        try:
            response = webpush(
                subscription_info=subscription,
                data=json.dumps(payload, separators=(",", ":")),
                vapid_private_key=private_key,
                vapid_claims={"sub": subject},
                ttl=300,
                timeout=15,
                requests_session=push_session,
            )
        except Exception as exc:
            if web_push_exception is not None and isinstance(exc, web_push_exception):
                exception_status = getattr(getattr(exc, "response", None), "status_code", None)
                if isinstance(exception_status, int) and 200 <= exception_status < 300:
                    return exception_status
            raise
    status_code = getattr(response, "status_code", None)
    if not isinstance(status_code, int) or not 200 <= status_code < 300:
        # Retain only the numeric status for bounded retry classification.
        # Never propagate provider response bodies or headers into logs/audit rows.
        error = RuntimeError("web_push_provider_non_success_response")
        error.response = SimpleNamespace(status_code=status_code)
        raise error
    return status_code


async def deliver_pending(session: AsyncSession, allowed_admin_ids: set[str]) -> int:
    """Deliver only to allowlisted admins with an active admin role and two verified TOTP factors."""
    allowed_ids = sorted({str(item).strip() for item in allowed_admin_ids if str(item).strip()})
    if not allowed_ids:
        # Fail closed without mutating subscriptions if the server allowlist is absent.
        return 0

    # Web Push is optional. Check configuration before touching the optional
    # outbox schema so deployments with the feature disabled remain bootable.
    subject = os.getenv("LIFELINK_WEB_PUSH_VAPID_SUBJECT", "").strip()
    private_key = os.getenv("LIFELINK_WEB_PUSH_VAPID_PRIVATE_KEY", "").strip()
    try:
        # Validate the complete public/private P-256 keypair and encryption
        # configuration before any subscription or outbox rows are mutated.
        public_vapid_key()
        if not private_key:
            return 0
        vapid_key = _load_vapid_private_key(private_key)
        from pywebpush import WebPushException, webpush
    except (RuntimeError, ImportError):
        return 0

    # Revoke stale subscriptions and terminate their queued deliveries before any
    # provider call. A user removed from the server-managed Admin allowlist must
    # not continue receiving security-event notifications.
    await session.execute(
        text(
            "UPDATE lifelink_admin_notification_deliveries SET status = 'failed', "
            "next_attempt_at = now(), updated_at = now(), last_error_code = 'admin_access_revoked' "
            "WHERE status IN ('queued', 'failed', 'sending') AND subscription_id IN ("
            "SELECT subscription.id FROM lifelink_admin_push_subscriptions AS subscription "
            "WHERE subscription.revoked_at IS NULL AND ("
            "subscription.user_id <> ALL(CAST(:allowed_admin_ids AS varchar[])) OR NOT EXISTS ("
            "SELECT 1 FROM lifelink_user_roles AS user_role "
            "JOIN lifelink_roles AS assigned_role ON assigned_role.id = user_role.role_id "
            "WHERE user_role.user_id::text = subscription.user_id "
            "AND assigned_role.role_key = 'admin' "
            "AND (user_role.expires_at IS NULL OR user_role.expires_at > statement_timestamp())"
            ") OR NOT EXISTS (SELECT 1 FROM auth.mfa_factors AS mfa_factor "
            "WHERE mfa_factor.user_id::text = subscription.user_id "
            "AND mfa_factor.factor_type = 'totp' AND mfa_factor.status = 'verified' "
            "GROUP BY mfa_factor.user_id HAVING count(*) >= 2))"
            ")"
        ),
        {"allowed_admin_ids": allowed_ids},
    )
    await session.execute(
        text(
            "UPDATE lifelink_admin_push_subscriptions AS subscription SET revoked_at = now() "
            "WHERE subscription.revoked_at IS NULL AND ("
            "subscription.user_id <> ALL(CAST(:allowed_admin_ids AS varchar[])) OR NOT EXISTS ("
            "SELECT 1 FROM lifelink_user_roles AS user_role "
            "JOIN lifelink_roles AS assigned_role ON assigned_role.id = user_role.role_id "
            "WHERE user_role.user_id::text = subscription.user_id "
            "AND assigned_role.role_key = 'admin' "
            "AND (user_role.expires_at IS NULL OR user_role.expires_at > statement_timestamp())"
            ") OR NOT EXISTS (SELECT 1 FROM auth.mfa_factors AS mfa_factor "
            "WHERE mfa_factor.user_id::text = subscription.user_id "
            "AND mfa_factor.factor_type = 'totp' AND mfa_factor.status = 'verified' "
            "GROUP BY mfa_factor.user_id HAVING count(*) >= 2))"
        ),
        {"allowed_admin_ids": allowed_ids},
    )
    # A crashed worker may leave a delivery in 'sending'. Once its final
    # attempt is stale, do not silently strand it forever or send it again:
    # finalize it with an explicitly unknown provider outcome.
    await session.execute(
        text(
            "UPDATE lifelink_admin_notification_deliveries "
            "SET status = 'failed', next_attempt_at = now(), updated_at = now(), "
            "last_error_code = 'delivery_outcome_unknown' "
            "WHERE status = 'sending' AND updated_at <= now() - interval '2 minutes' "
            "AND attempt_count >= :max_attempts"
        ),
        {"max_attempts": _MAX_ATTEMPTS},
    )
    await session.commit()

    result = await session.execute(
        text(
            "SELECT delivery.id, delivery.payload, delivery.attempt_count, subscription.id AS subscription_id, "
            "subscription.encrypted_subscription FROM lifelink_admin_notification_deliveries AS delivery "
            "JOIN lifelink_admin_push_subscriptions AS subscription "
            "ON subscription.id = delivery.subscription_id "
            "WHERE (delivery.status IN ('queued', 'failed') "
            "OR (delivery.status = 'sending' AND delivery.updated_at <= now() - interval '2 minutes')) "
            "AND delivery.next_attempt_at <= now() AND delivery.attempt_count < :max_attempts "
            "AND delivery.last_error_code IS DISTINCT FROM 'delivery_outcome_unknown' "
            "AND subscription.revoked_at IS NULL "
            "AND subscription.user_id = ANY(CAST(:allowed_admin_ids AS varchar[])) "
            "AND EXISTS (SELECT 1 FROM lifelink_user_roles AS user_role "
            "JOIN lifelink_roles AS assigned_role ON assigned_role.id = user_role.role_id "
            "WHERE user_role.user_id::text = subscription.user_id "
            "AND assigned_role.role_key = 'admin' "
            "AND (user_role.expires_at IS NULL OR user_role.expires_at > statement_timestamp())) "
            "AND EXISTS (SELECT 1 FROM auth.mfa_factors AS mfa_factor "
            "WHERE mfa_factor.user_id::text = subscription.user_id "
            "AND mfa_factor.factor_type = 'totp' AND mfa_factor.status = 'verified' "
            "GROUP BY mfa_factor.user_id HAVING count(*) >= 2) "
            "ORDER BY delivery.next_attempt_at, delivery.created_at "
            "LIMIT :batch_size FOR UPDATE OF delivery SKIP LOCKED"
        ),
        {"max_attempts": _MAX_ATTEMPTS, "batch_size": _BATCH_SIZE, "allowed_admin_ids": allowed_ids},
    )
    rows = result.mappings().all()
    if not rows:
        return 0

    claimed: list[dict[str, Any]] = []
    for row in rows:
        attempt = int(row["attempt_count"]) + 1
        await session.execute(
            text(
                "UPDATE lifelink_admin_notification_deliveries "
                "SET status = 'sending', attempt_count = :attempt, updated_at = now(), last_error_code = NULL "
                "WHERE id = :delivery_id"
            ),
            {"attempt": attempt, "delivery_id": row["id"]},
        )
        claimed.append({**dict(row), "attempt": attempt})
    await session.commit()

    delivered = 0
    for row in claimed:
        touch_worker_heartbeat()
        delivery_id = row["id"]
        subscription_id = row["subscription_id"]
        attempt = int(row["attempt"])
        # Hold subscription/delivery locks and authorization-row share locks
        # through the provider call. This closes the race where an admin role
        # or verified TOTP factor is revoked after the eligibility query.
        ownership = await session.execute(
            text(
                "SELECT delivery.id, subscription.user_id, subscription.encrypted_subscription "
                "FROM lifelink_admin_notification_deliveries AS delivery "
                "JOIN lifelink_admin_push_subscriptions AS subscription "
                "ON subscription.id = delivery.subscription_id "
                "WHERE delivery.id = :delivery_id AND delivery.status = 'sending' "
                "AND delivery.attempt_count = :attempt "
                "AND subscription.id = :subscription_id AND subscription.revoked_at IS NULL "
                "AND subscription.user_id = ANY(CAST(:allowed_admin_ids AS varchar[])) "
                "AND EXISTS (SELECT 1 FROM lifelink_user_roles AS user_role "
                "JOIN lifelink_roles AS assigned_role ON assigned_role.id = user_role.role_id "
                "WHERE user_role.user_id::text = subscription.user_id "
                "AND assigned_role.role_key = 'admin' "
                "AND (user_role.expires_at IS NULL OR user_role.expires_at > statement_timestamp())) "
                "AND EXISTS (SELECT 1 FROM auth.mfa_factors AS mfa_factor "
                "WHERE mfa_factor.user_id::text = subscription.user_id "
                "AND mfa_factor.factor_type = 'totp' AND mfa_factor.status = 'verified' "
                "GROUP BY mfa_factor.user_id HAVING count(*) >= 2) "
                "FOR UPDATE OF subscription, delivery"
            ),
            {
                "delivery_id": delivery_id,
                "attempt": attempt,
                "subscription_id": subscription_id,
                "allowed_admin_ids": allowed_ids,
            },
        )
        owned = ownership.mappings().first()
        if owned is None:
            await session.execute(
                text(
                    "UPDATE lifelink_admin_notification_deliveries "
                    "SET status = 'failed', next_attempt_at = now(), updated_at = now(), "
                    "last_error_code = 'subscription_revoked' "
                    "WHERE id = :delivery_id AND status = 'sending' AND attempt_count = :attempt"
                ),
                {"delivery_id": delivery_id, "attempt": attempt},
            )
            await session.commit()
            continue

        # FOR SHARE blocks concurrent updates/deletes of the authorization rows
        # until this transaction commits after the provider attempt.
        user_id = str(owned["user_id"])
        role_locks = await session.execute(
            text(
                "SELECT user_role.user_id, user_role.role_id FROM lifelink_user_roles AS user_role "
                "JOIN lifelink_roles AS assigned_role ON assigned_role.id = user_role.role_id "
                "WHERE user_role.user_id::text = :user_id "
                "AND assigned_role.role_key = 'admin' "
                "AND (user_role.expires_at IS NULL OR user_role.expires_at > statement_timestamp()) "
                "FOR SHARE OF user_role"
            ),
            {"user_id": user_id},
        )
        factor_locks = await session.execute(
            text(
                "SELECT mfa_factor.id FROM auth.mfa_factors AS mfa_factor "
                "WHERE mfa_factor.user_id::text = :user_id "
                "AND mfa_factor.factor_type = 'totp' AND mfa_factor.status = 'verified' "
                "FOR SHARE OF mfa_factor"
            ),
            {"user_id": user_id},
        )
        if not role_locks.scalars().all() or len(factor_locks.scalars().all()) < 2:
            await session.execute(
                text(
                    "UPDATE lifelink_admin_notification_deliveries "
                    "SET status = 'failed', next_attempt_at = now(), updated_at = now(), "
                    "last_error_code = 'admin_access_revoked' "
                    "WHERE id = :delivery_id AND status = 'sending' AND attempt_count = :attempt"
                ),
                {"delivery_id": delivery_id, "attempt": attempt},
            )
            await session.commit()
            continue
        try:
            subscription = decrypt_subscription(owned["encrypted_subscription"])
            payload = row["payload"] if isinstance(row["payload"], dict) else {}
            await asyncio.to_thread(
                _send_web_push,
                webpush,
                subscription,
                payload,
                vapid_key,
                subject,
                WebPushException,
            )
            await session.execute(
                text(
                    "UPDATE lifelink_admin_notification_deliveries "
                    "SET status = 'sent', sent_at = now(), updated_at = now(), last_error_code = NULL "
                    "WHERE id = :delivery_id AND status = 'sending' AND attempt_count = :attempt"
                ),
                {"delivery_id": delivery_id, "attempt": attempt},
            )
            await session.execute(
                text(
                    "UPDATE lifelink_admin_push_subscriptions SET last_seen_at = now() "
                    "WHERE id = :subscription_id AND revoked_at IS NULL"
                ),
                {"subscription_id": subscription_id},
            )
            delivered += 1
        except asyncio.CancelledError:
            # The provider call runs in a worker thread and may finish after this
            # coroutine is cancelled. Its delivery outcome is therefore unknown.
            # The in-flight transaction may have been invalidated by cancellation;
            # recover it first, then use an independent session for terminalization.
            try:
                await asyncio.shield(session.rollback())
            except BaseException:
                logger.warning("Could not roll back cancelled push transaction; using a fresh session")
            async def mark_unknown_outcome(delivery_id=delivery_id, attempt=attempt) -> None:
                from .db import AsyncSessionLocal

                async with AsyncSessionLocal() as cleanup_session:
                    await cleanup_session.execute(
                        text(
                            "UPDATE lifelink_admin_notification_deliveries "
                            "SET status = 'failed', next_attempt_at = now(), updated_at = now(), "
                            "last_error_code = 'delivery_outcome_unknown' "
                            "WHERE id = :delivery_id AND status = 'sending' AND attempt_count = :attempt"
                        ),
                        {"delivery_id": delivery_id, "attempt": attempt},
                    )
                    await cleanup_session.commit()
            try:
                await asyncio.shield(mark_unknown_outcome())
            except BaseException:
                # Never replace the original cancellation with a cleanup failure.
                logger.exception("Could not persist unknown admin push delivery outcome")
            logger.warning("Admin push delivery cancelled; outcome is unknown")
            raise
        except Exception as exc:
            response = getattr(exc, "response", None)
            status_code = getattr(response, "status_code", None)
            if status_code in (404, 410):
                await session.execute(
                    text(
                        "UPDATE lifelink_admin_push_subscriptions SET revoked_at = now() "
                        "WHERE id = :subscription_id AND revoked_at IS NULL"
                    ),
                    {"subscription_id": subscription_id},
                )
                # A gone endpoint can never receive another send. Finalize all
                # unsent rows, including queued deliveries outside this batch.
                await session.execute(
                    text(
                        "UPDATE lifelink_admin_notification_deliveries "
                        "SET status = 'failed', next_attempt_at = now(), updated_at = now(), "
                        "last_error_code = 'subscription_gone' "
                        "WHERE subscription_id = :subscription_id AND status <> 'sent'"
                    ),
                    {"subscription_id": subscription_id},
                )
                error_code = "subscription_gone"
                next_attempt = None
            else:
                error_code = "provider_rejected" if isinstance(exc, WebPushException) else "provider_error"
                delay_seconds = min(3600, 30 * (2 ** (int(row["attempt"]) - 1)))
                next_attempt = f"{delay_seconds} seconds" if int(row["attempt"]) < _MAX_ATTEMPTS else None
            if next_attempt is None:
                await session.execute(
                    text(
                        "UPDATE lifelink_admin_notification_deliveries "
                        "SET status = 'failed', next_attempt_at = now(), updated_at = now(), last_error_code = :error_code "
                        "WHERE id = :delivery_id AND status = 'sending' AND attempt_count = :attempt"
                    ),
                    {"error_code": error_code, "delivery_id": delivery_id, "attempt": attempt},
                )
            else:
                await session.execute(
                    text(
                        "UPDATE lifelink_admin_notification_deliveries "
                        "SET status = 'failed', next_attempt_at = now() + CAST(:delay AS interval), updated_at = now(), "
                        "last_error_code = :error_code WHERE id = :delivery_id AND status = 'sending' AND attempt_count = :attempt"
                    ),
                    {"delay": next_attempt, "error_code": error_code, "delivery_id": delivery_id, "attempt": attempt},
                )
            logger.warning("Admin push delivery failed; code=%s", error_code)
        await session.commit()
    return delivered
