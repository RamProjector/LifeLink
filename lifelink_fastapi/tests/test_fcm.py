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
    count = asyncio.run(fcm.send_push(
        [("alice", "device-a"), ("bob", "device-b"), ("alice", "device-a"), (" ", "unowned-device")],
        "Request update", "Open LifeLink", {"request_id": "request-1", "user_id": "must-not-be-reused"},
    ))
    assert count == 2
    assert {message["token"]: message["data"]["user_id"] for message in payloads} == {"device-a": "alice", "device-b": "bob"}
    for message in payloads:
        assert "notification" not in message  # OS auto-display would bypass the app's owner check.
        assert message["data"]["request_id"] == "request-1"
        assert message["data"]["title"] == "Request update"
        assert message["data"]["body"] == "Open LifeLink"


def test_push_failure_does_not_fail_the_api_request(monkeypatch):
    async def fail(*args):
        raise RuntimeError("synthetic delivery failure")

    monkeypatch.setattr(fcm, "send_push_detailed", fail)
    outcomes = asyncio.run(
        fcm.send_push_safely(
            [("alice", "device-a"), ("bob", "device-b")], "Update", "Body", {}
        )
    )
    assert [(item.owner_id, item.state, item.error_code) for item in outcomes] == [
        ("alice", "transient_failure", "delivery_unavailable"),
        ("bob", "transient_failure", "delivery_unavailable"),
    ]
    assert all(not hasattr(item, "token") for item in outcomes)


def test_fcm_provider_errors_are_classified_without_exposing_provider_payloads():
    unregistered = httpx.Response(
        404,
        json={
            "error": {
                "status": "NOT_FOUND",
                "details": [{"errorCode": "UNREGISTERED"}],
            }
        },
    )
    malformed_payload = httpx.Response(
        400,
        json={
            "error": {
                "status": "INVALID_ARGUMENT",
                "details": [{"errorCode": "INVALID_ARGUMENT"}],
            }
        },
    )
    unavailable = httpx.Response(503, json={"error": {"status": "UNAVAILABLE"}})

    assert fcm._classify_response(unregistered) == ("invalid_token", "unregistered")
    # INVALID_ARGUMENT may describe a bad payload, so it must not cause token deletion.
    assert fcm._classify_response(malformed_payload) == ("permanent_failure", "provider_rejected")
    assert fcm._classify_response(unavailable) == ("transient_failure", "provider_unavailable")


def test_detailed_fcm_results_never_include_registration_tokens(monkeypatch):
    def receive(request):
        message = json.loads(request.content)["message"]
        if message["token"] == "stale-device-token":
            return httpx.Response(
                404,
                json={"error": {"status": "NOT_FOUND", "details": [{"errorCode": "UNREGISTERED"}]}},
            )
        return httpx.Response(200, json={"name": "synthetic-message"})

    client = httpx.AsyncClient
    monkeypatch.setattr(fcm, "_service_account", lambda: {"project_id": "synthetic-project"})
    monkeypatch.setattr(fcm, "_access_token", lambda _: ("synthetic-token", "synthetic-project"))
    monkeypatch.setattr(
        fcm.httpx,
        "AsyncClient",
        lambda **kwargs: client(transport=httpx.MockTransport(receive), **kwargs),
    )

    results = asyncio.run(
        fcm.send_push_detailed(
            [("alice", "stale-device-token"), ("bob", "healthy-device-token")],
            "Security alert",
            "Open LifeLink",
            {"alert_id": "opaque-alert-id"},
        )
    )

    assert [(item.owner_id, item.state) for item in results] == [
        ("alice", "invalid_token"),
        ("bob", "sent"),
    ]
    assert all(not hasattr(item, "token") for item in results)
    assert all(item.error_code != "stale-device-token" for item in results)
