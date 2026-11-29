from __future__ import annotations

import re
from contextvars import ContextVar, Token
from dataclasses import dataclass, replace


@dataclass(frozen=True)
class AuditRequestContext:
    session_id: str | None = None
    ip_address: str | None = None
    device_used: str = "unknown"
    correlation_id: str | None = None


_CONTEXT: ContextVar[AuditRequestContext | None] = ContextVar(
    "lifelink_audit_request_context",
    default=None,
)


def set_audit_request_context(
    *,
    session_id: str | None = None,
    ip_address: str | None = None,
    device_used: str | None = None,
    correlation_id: str | None = None,
) -> Token[AuditRequestContext]:
    """Set request-scoped audit attribution without trusting forwarded headers."""
    return _CONTEXT.set(
        AuditRequestContext(
            session_id=session_id,
            ip_address=ip_address,
            device_used=device_used or "unknown",
            correlation_id=correlation_id,
        )
    )


def update_audit_request_context(
    *,
    session_id: str | None = None,
    ip_address: str | None = None,
    device_used: str | None = None,
    correlation_id: str | None = None,
) -> None:
    current = _CONTEXT.get() or AuditRequestContext()
    _CONTEXT.set(
        replace(
            current,
            session_id=session_id if session_id is not None else current.session_id,
            ip_address=ip_address if ip_address is not None else current.ip_address,
            device_used=device_used if device_used is not None else current.device_used,
            correlation_id=correlation_id if correlation_id is not None else current.correlation_id,
        )
    )


def reset_audit_request_context(token: Token[AuditRequestContext]) -> None:
    _CONTEXT.reset(token)


def get_audit_request_context() -> AuditRequestContext:
    return _CONTEXT.get() or AuditRequestContext()


def normalized_audit_action(action: str) -> str:
    """Map detailed event names to the normalized CRUD action vocabulary."""
    tokens = set(re.split(r"[^a-z]+", action.lower()))
    # Read events take precedence over resource nouns such as "saved" in
    # conversation_saved_messages_viewed. They must never become ADD events.
    if tokens.intersection({"view", "viewed", "read", "listed", "retrieved", "fetched", "opened"}):
        return "OTHER"
    if tokens.intersection(
        {
            "edit",
            "edited",
            "update",
            "updated",
            "patch",
            "patched",
            "change",
            "changed",
            "toggle",
            "toggled",
            "cancel",
            "cancelled",
            "expire",
            "expired",
            "fulfill",
            "fulfilled",
            "respond",
            "response",
            "presence",
            "availability",
            "broadcast",
            "suspend",
            "suspended",
            "unsuspend",
            "unsuspended",
            "acknowledge",
            "acknowledged",
            "resolve",
            "resolved",
        }
    ):
        return "EDIT"
    if tokens.intersection(
        {"delete", "deleted", "remove", "removed", "revoke", "revoked", "unsave", "unsaved"}
    ):
        return "DELETE"
    if tokens.intersection(
        {
            "add",
            "added",
            "create",
            "created",
            "insert",
            "inserted",
            "request",
            "requested",
            "share",
            "shared",
            "send",
            "sent",
            "save",
            "saved",
            "block",
            "blocked",
            "report",
            "reported",
            "assign",
            "assigned",
            "enroll",
            "enrolled",
        }
    ):
        return "ADD"
    return "OTHER"
