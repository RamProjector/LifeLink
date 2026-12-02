from __future__ import annotations

import asyncio
import json
import logging
import os
from dataclasses import dataclass
from typing import Any

import httpx

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class PushSendResult:
    """Transport outcome only; FCM acceptance is not proof of device delivery."""

    attempted: int = 0
    accepted: int = 0
    failed: int = 0
    skipped: int = 0
    failure_categories: tuple[str, ...] = ()


def _service_account() -> dict[str, Any] | None:
    raw = os.getenv("FIREBASE_SERVICE_ACCOUNT_JSON", "").strip()
    if not raw:
        return None
    try:
        value = json.loads(raw)
    except json.JSONDecodeError:
        logger.error("FIREBASE_SERVICE_ACCOUNT_JSON is not valid JSON")
        return None
    return value if isinstance(value, dict) else None


def _access_token(account: dict[str, Any]) -> tuple[str, str] | None:
    try:
        from google.auth.transport.requests import Request
        from google.oauth2 import service_account

        credentials = service_account.Credentials.from_service_account_info(
            account,
            scopes=["https://www.googleapis.com/auth/firebase.messaging"],
        )
        credentials.refresh(Request())
        project_id = account.get("project_id")
        if not credentials.token or not project_id:
            return None
        return credentials.token, project_id
    except Exception:
        logger.exception("Unable to obtain a Firebase access token")
        return None


def enabled() -> bool:
    return _service_account() is not None


async def send_push(
    recipients: list[tuple[str, str]],
    title: str,
    body: str,
    data: dict[str, str],
) -> PushSendResult:
    unique_recipients = {
        (owner.strip(), token.strip())
        for owner, token in recipients
        if owner.strip() and token.strip()
    }
    skipped = max(0, len(recipients) - len(unique_recipients))
    if not unique_recipients:
        return PushSendResult(skipped=skipped)

    account = _service_account()
    if not account:
        return PushSendResult(skipped=skipped + len(unique_recipients), failure_categories=("not_configured",))

    auth = await asyncio.to_thread(_access_token, account)
    if not auth:
        attempted = len(unique_recipients)
        logger.warning("FCM authentication unavailable; attempted=%s", attempted)
        return PushSendResult(
            attempted=attempted,
            failed=attempted,
            skipped=skipped,
            failure_categories=("authentication",),
        )

    access_token, project_id = auth
    url = f"https://fcm.googleapis.com/v1/projects/{project_id}/messages:send"
    headers = {"Authorization": f"Bearer {access_token}"}
    accepted = 0
    failed = 0
    failure_categories: set[str] = set()
    async with httpx.AsyncClient(timeout=10) as client:
        for owner_id, token in unique_recipients:
            payload = {
                "message": {
                    "token": token,
                    # Data-only delivery lets Android verify the signed-in owner before display.
                    "data": {**data, "user_id": owner_id, "title": title, "body": body},
                    "android": {"priority": "high"},
                }
            }
            delivered_to_provider = False
            network_failed = False
            for attempt in range(3):
                try:
                    response = await client.post(url, headers=headers, json=payload)
                    if response.is_success:
                        delivered_to_provider = True
                        break
                    # Retry only transient provider responses. Permanent token,
                    # project, and payload errors should not be repeated.
                    if response.status_code not in {429, 500, 502, 503, 504} or attempt == 2:
                        failed += 1
                        failure_categories.add("provider_rejected")
                        logger.warning("FCM rejected a message with HTTP %s", response.status_code)
                        break
                except httpx.HTTPError as error:
                    network_failed = True
                    if attempt == 2:
                        failed += 1
                        failure_categories.add("network")
                        logger.warning("FCM request failed after retries (%s)", type(error).__name__)
                        break
                await asyncio.sleep(0.25 * (2 ** attempt))
            if delivered_to_provider:
                accepted += 1

    result = PushSendResult(
        attempted=len(unique_recipients),
        accepted=accepted,
        failed=failed,
        skipped=skipped,
        failure_categories=tuple(sorted(failure_categories)),
    )
    logger.info(
        "FCM request summary: attempted=%s accepted=%s failed=%s skipped=%s",
        result.attempted,
        result.accepted,
        result.failed,
        result.skipped,
    )
    return result


async def send_push_safely(
    recipients: list[tuple[str, str]],
    title: str,
    body: str,
    data: dict[str, str],
) -> PushSendResult:
    try:
        return await send_push(recipients, title, body, data)
    except Exception as error:
        logger.exception("FCM delivery failed without affecting the API request")
        valid_recipients = {
            (owner.strip(), token.strip())
            for owner, token in recipients
            if owner.strip() and token.strip()
        }
        return PushSendResult(
            attempted=len(valid_recipients),
            failed=len(valid_recipients),
            skipped=max(0, len(recipients) - len(valid_recipients)),
            failure_categories=(type(error).__name__.lower(),),
        )
