from __future__ import annotations

import asyncio
import json
import logging
import os
import re
from dataclasses import dataclass
from typing import Any, Literal

import httpx

logger = logging.getLogger(__name__)

DeliveryState = Literal["sent", "invalid_token", "transient_failure", "permanent_failure"]


@dataclass(frozen=True)
class PushDeliveryResult:
    """Privacy-safe per-device result; never contains a registration token or provider body."""

    owner_id: str
    state: DeliveryState
    http_status: int | None = None
    error_code: str | None = None


def _service_account() -> dict[str, Any] | None:
    raw = os.getenv("FIREBASE_SERVICE_ACCOUNT_JSON", "").strip()
    if not raw:
        return None
    try:
        value = json.loads(raw)
    except json.JSONDecodeError:
        logger.error("FIREBASE_SERVICE_ACCOUNT_JSON is not valid JSON")
        return None
    if not isinstance(value, dict):
        return None
    project_id = value.get("project_id")
    if not isinstance(project_id, str) or not re.fullmatch(r"[a-z][a-z0-9-]{4,28}[a-z0-9]", project_id):
        logger.error("Firebase service-account project_id is invalid")
        return None
    return value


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
        if not credentials.token or not isinstance(project_id, str):
            return None
        return credentials.token, project_id
    except Exception:
        logger.exception("Unable to obtain a Firebase access token")
        return None


def enabled() -> bool:
    return _service_account() is not None


def _provider_error_code(response: httpx.Response) -> str | None:
    try:
        payload = response.json()
        error = payload.get("error", {}) if isinstance(payload, dict) else {}
        details = error.get("details", []) if isinstance(error, dict) else []
        for detail in details if isinstance(details, list) else []:
            if not isinstance(detail, dict):
                continue
            code = detail.get("errorCode")
            if isinstance(code, str) and re.fullmatch(r"[A-Z_]{2,64}", code):
                return code
        status = error.get("status") if isinstance(error, dict) else None
        if isinstance(status, str) and re.fullmatch(r"[A-Z_]{2,64}", status):
            return status
    except (ValueError, TypeError):
        pass
    return None


def _classify_response(response: httpx.Response) -> tuple[DeliveryState, str | None]:
    if response.is_success:
        return "sent", None
    provider_code = _provider_error_code(response)
    if provider_code == "UNREGISTERED":
        return "invalid_token", provider_code.lower()
    if response.status_code == 429 or response.status_code == 408 or response.status_code >= 500:
        return "transient_failure", "provider_unavailable"
    if response.status_code in {401, 403}:
        # FCM documents authorization failures as non-retryable; retrying a
        # misconfigured service account only amplifies load without recovery.
        return "permanent_failure", "provider_authorization"
    return "permanent_failure", "provider_rejected"


async def send_push_detailed(
    recipients: list[tuple[str, str]],
    title: str,
    body: str,
    data: dict[str, str],
) -> list[PushDeliveryResult]:
    """Send data-only FCM messages and retain safe per-recipient outcomes for callers.

    This function intentionally does not persist retries or mutate token registrations.
    Callers that need durable delivery must store these outcomes in their own transaction.
    """
    unique_recipients = sorted({
        (owner.strip(), token.strip())
        for owner, token in recipients
        if isinstance(owner, str) and isinstance(token, str) and owner.strip() and token.strip()
    })
    if not unique_recipients:
        return []
    account = _service_account()
    if not account:
        return [
            PushDeliveryResult(owner, "transient_failure", error_code="provider_not_configured")
            for owner, _ in unique_recipients
        ]
    auth = await asyncio.to_thread(_access_token, account)
    if not auth:
        return [
            PushDeliveryResult(owner, "transient_failure", error_code="provider_authorization")
            for owner, _ in unique_recipients
        ]
    access_token, project_id = auth
    url = f"https://fcm.googleapis.com/v1/projects/{project_id}/messages:send"
    headers = {"Authorization": f"Bearer {access_token}"}
    results: list[PushDeliveryResult] = []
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
            try:
                response = await client.post(url, headers=headers, json=payload)
                state, error_code = _classify_response(response)
                results.append(
                    PushDeliveryResult(owner_id, state, response.status_code, error_code)
                )
                if state != "sent":
                    logger.warning(
                        "FCM delivery outcome=%s status=%s code=%s",
                        state,
                        response.status_code,
                        error_code or "none",
                    )
            except httpx.HTTPError:
                results.append(
                    PushDeliveryResult(owner_id, "transient_failure", error_code="network_error")
                )
                logger.warning("FCM delivery request failed due to a network error")
    return results


async def send_push(recipients: list[tuple[str, str]], title: str, body: str, data: dict[str, str]) -> int:
    results = await send_push_detailed(recipients, title, body, data)
    return sum(result.state == "sent" for result in results)


async def send_push_safely(
    recipients: list[tuple[str, str]], title: str, body: str, data: dict[str, str]
) -> list[PushDeliveryResult]:
    """Return safe delivery outcomes while keeping notification failure non-fatal."""
    try:
        return await send_push_detailed(recipients, title, body, data)
    except Exception:
        logger.exception("FCM delivery failed without affecting the API request")
        owners = sorted({
            owner.strip()
            for owner, token in recipients
            if isinstance(owner, str) and isinstance(token, str) and owner.strip() and token.strip()
        })
        return [
            PushDeliveryResult(owner, "transient_failure", error_code="delivery_unavailable")
            for owner in owners
        ]
