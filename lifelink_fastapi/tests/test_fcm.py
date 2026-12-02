import asyncio
import json

import httpx

from app import fcm


def test_pushes_keep_each_token_bound_to_its_authenticated_recipient(monkeypatch):
    payloads = []

    def receive(request):
        payloads.append(json.loads(request.content)["message"])
        return httpx.Response(200, json={"name": "synthetic-message"})

    client = httpx.AsyncClient
    monkeypatch.setattr(fcm, "_service_account", lambda: {"project_id": "synthetic-project"})
    monkeypatch.setattr(fcm, "_access_token", lambda _: ("synthetic-token", "synthetic-project"))
    monkeypatch.setattr(fcm.httpx, "AsyncClient", lambda **kwargs: client(transport=httpx.MockTransport(receive), **kwargs))
    result = asyncio.run(fcm.send_push(
        [("alice", "device-a"), ("bob", "device-b"), ("alice", "device-a"), (" ", "unowned-device")],
        "Request update", "Open LifeLink", {"request_id": "request-1", "user_id": "must-not-be-reused"},
    ))
    assert result.attempted == 2
    assert result.accepted == 2
    assert result.failed == 0
    assert result.skipped == 2
    assert {message["token"]: message["data"]["user_id"] for message in payloads} == {"device-a": "alice", "device-b": "bob"}
    for message in payloads:
        assert "notification" not in message  # OS auto-display would bypass the app's owner check.
        assert message["data"]["request_id"] == "request-1"
        assert message["data"]["title"] == "Request update"
        assert message["data"]["body"] == "Open LifeLink"


def test_push_result_distinguishes_fcm_acceptance_from_provider_rejection(monkeypatch):
    responses = iter([httpx.Response(200), httpx.Response(404)])

    async def receive(request):
        return next(responses)

    client = httpx.AsyncClient
    monkeypatch.setattr(fcm, "_service_account", lambda: {"project_id": "synthetic-project"})
    monkeypatch.setattr(fcm, "_access_token", lambda _: ("synthetic-token", "synthetic-project"))
    monkeypatch.setattr(fcm.httpx, "AsyncClient", lambda **kwargs: client(transport=httpx.MockTransport(receive), **kwargs))
    result = asyncio.run(fcm.send_push(
        [("alice", "device-a"), ("bob", "device-b")],
        "Request update", "Open LifeLink", {},
    ))
    assert result.attempted == 2
    assert result.accepted == 1
    assert result.failed == 1
    assert result.failure_categories == ("provider_rejected",)


def test_push_failure_does_not_fail_the_api_request_and_returns_outcome(monkeypatch):
    async def fail(*args):
        raise RuntimeError("synthetic delivery failure")

    monkeypatch.setattr(fcm, "send_push", fail)
    result = asyncio.run(fcm.send_push_safely([("alice", "device-a")], "Update", "Body", {}))
    assert result.attempted == 1
    assert result.accepted == 0
    assert result.failed == 1
    assert result.failure_categories == ("runtimeerror",)


def test_push_retries_transient_provider_failures_then_accepts(monkeypatch):
    calls = []

    def receive(request):
        calls.append(request)
        if len(calls) == 1:
            return httpx.Response(503)
        return httpx.Response(200, json={"name": "synthetic-message"})

    client = httpx.AsyncClient
    original_sleep = asyncio.sleep
    monkeypatch.setattr(fcm, "_service_account", lambda: {"project_id": "synthetic-project"})
    monkeypatch.setattr(fcm, "_access_token", lambda _: ("synthetic-token", "synthetic-project"))
    monkeypatch.setattr(fcm.asyncio, "sleep", lambda _: original_sleep(0))
    monkeypatch.setattr(
        fcm.httpx,
        "AsyncClient",
        lambda **kwargs: client(transport=httpx.MockTransport(receive), **kwargs),
    )
    result = asyncio.run(
        fcm.send_push([("alice", "device-a")], "Update", "Open LifeLink", {})
    )
    assert len(calls) == 2
    assert result.attempted == 1
    assert result.accepted == 1
    assert result.failed == 0


def test_push_does_not_retry_permanent_provider_rejections(monkeypatch):
    calls = []

    def receive(request):
        calls.append(request)
        return httpx.Response(404)

    client = httpx.AsyncClient
    monkeypatch.setattr(fcm, "_service_account", lambda: {"project_id": "synthetic-project"})
    monkeypatch.setattr(fcm, "_access_token", lambda _: ("synthetic-token", "synthetic-project"))
    monkeypatch.setattr(
        fcm.httpx,
        "AsyncClient",
        lambda **kwargs: client(transport=httpx.MockTransport(receive), **kwargs),
    )
    result = asyncio.run(
        fcm.send_push([("alice", "device-a")], "Update", "Open LifeLink", {})
    )
    assert len(calls) == 1
    assert result.accepted == 0
    assert result.failed == 1
    assert result.failure_categories == ("provider_rejected",)
