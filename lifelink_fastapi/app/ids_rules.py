"""Bounded environment configuration for IDS/IPS detection and prevention rules.

Thresholds are server-side deployment settings. Invalid values fall back to the
reviewed defaults; values outside the supported range are clamped. Client input
never controls detection thresholds or prevention windows.
"""
from __future__ import annotations

import os
import re


_RULE_ID = re.compile(r"IDS-[0-9]{2}\\Z")


def _bounded_integer(name: str, default: int, minimum: int, maximum: int) -> int:
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return default
    try:
        value = int(raw.strip())
    except (TypeError, ValueError, OverflowError):
        return default
    return min(maximum, max(minimum, value))


def ids_rule_threshold(rule_id: str, default: int) -> int:
    """Return the configured event-count threshold for a known IDS rule."""
    if not _RULE_ID.fullmatch(rule_id):
        return default
    return _bounded_integer(
        f"LIFELINK_{rule_id.replace('-', '_')}_THRESHOLD",
        default,
        1,
        10000,
    )


def ids_rule_window_minutes(rule_id: str, default: int) -> int:
    """Return the configured rolling detection window for a known IDS rule."""
    if not _RULE_ID.fullmatch(rule_id):
        return default
    return _bounded_integer(
        f"LIFELINK_{rule_id.replace('-', '_')}_WINDOW_MINUTES",
        default,
        1,
        1440,
    )


def ids_admin_cooldown_seconds() -> int:
    """Return the bounded server-side cooldown for repeated Admin denials."""
    return _bounded_integer(
        "LIFELINK_IDS_ADMIN_COOLDOWN_SECONDS",
        600,
        60,
        3600,
    )
