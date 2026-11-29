from __future__ import annotations

from contextvars import ContextVar, Token
from dataclasses import dataclass, replace


@dataclass(frozen=True)
class AuditRequestContext:
    session_id: str | None = None
    ip_address: str | None = None
    device_used: str = "unknown"


_CONTEXT: ContextVar[AuditRequestContext] = ContextVar(
    "lifelink_audit_request_context",
    default=AuditRequestContext(),
)


def set_audit_request_context(
    *,
    session_id: str | None = None,
    ip_address: str | None = None,
    device_used: str | None = None,
) -> Token[AuditRequestContext]:
    """Set request-scoped audit attribution without trusting forwarded headers."""
    return _CONTEXT.set(
        AuditRequestContext(
            session_id=session_id,
            ip_address=ip_address,
            device_used=device_used or "unknown",
        )
    )


def update_audit_request_context(
    *,
    session_id: str | None = None,
    ip_address: str | None = None,
    device_used: str | None = None,
) -> None:
    current = _CONTEXT.get()
    _CONTEXT.set(
        replace(
            current,
            session_id=session_id if session_id is not None else current.session_id,
            ip_address=ip_address if ip_address is not None else current.ip_address,
            device_used=device_used if device_used is not None else current.device_used,
        )
    )


def reset_audit_request_context(token: Token[AuditRequestContext]) -> None:
    _CONTEXT.reset(token)


def get_audit_request_context() -> AuditRequestContext:
    return _CONTEXT.get()


def normalized_audit_action(action: str) -> str:
    """Map detailed event names to CRUD actions without mistaking resource names for verbs."""
    import re

    tokens = set(re.split(r"[^a-z]+", action.lower()))
    if tokens.intersection(
        {"delete", "deleted", "remove", "removed", "revoke", "revoked", "unsave", "unsaved"}
    ):
        return "DELETE"
    if tokens.intersection(
        {
            "edit", "edited", "update", "updated", "patch", "patched", "change", "changed",
            "toggle", "toggled", "cancel", "cancelled", "fulfill", "fulfilled", "respond",
            "response", "presence", "availability", "acknowledge", "acknowledged", "resolve",
            "resolved", "expire", "expired", "suspend", "suspended", "unsuspend", "unsuspended",
            "broadcast",
        }
    ):
        return "EDIT"
    if tokens.intersection(
        {
            "add", "added", "create", "created", "insert", "inserted", "requested", "share",
            "shared", "send", "sent", "save", "saved", "block", "blocked", "report",
            "reported", "repost", "reposted", "assign", "assigned", "enroll", "enrolled",
        }
    ):
        return "ADD"
    return "OTHER"
