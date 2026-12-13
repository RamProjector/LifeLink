from __future__ import annotations

import asyncio
from types import SimpleNamespace


class FakeSession:
    def __init__(self, *, fail: bool = False):
        self.calls = []
        self.commits = 0
        self.rollbacks = 0
        self.fail = fail

    def begin_nested(self):
        return self

    async def __aenter__(self):
        return self

    async def __aexit__(self, exc_type, exc, traceback):
        if exc_type is not None:
            self.rollbacks += 1
        return False

    async def execute(self, statement, params):
        self.calls.append((str(statement), dict(params)))
        if self.fail:
            raise RuntimeError("synthetic database failure")

    async def commit(self):
        self.commits += 1

    async def rollback(self):
        self.rollbacks += 1


def test_fcm_outcomes_are_persisted_without_registration_tokens():
    from app.main_postgres import _persist_fcm_delivery_outcomes

    session = FakeSession()
    outcomes = [
        SimpleNamespace(
            owner_id="user-a",
            state="sent",
            http_status=200,
            error_code=None,
        ),
        SimpleNamespace(
            owner_id="user-b",
            state="transient_failure",
            http_status=503,
            error_code="provider_unavailable",
        ),
    ]

    asyncio.run(
        _persist_fcm_delivery_outcomes(
            session,
            event_type="contact_request",
            event_key="request-123",
            outcomes=outcomes,
        )
    )

    assert len(session.calls) == 2
    assert session.commits == 1
    assert session.rollbacks == 0
    for statement, params in session.calls:
        assert "lifelink_push_delivery_outcomes" in statement
        assert "attempt_count" in statement
        assert params["event_type"] == "contact_request"
        assert params["event_key"] == "request-123"
        assert "token" not in repr(params).lower()


def test_fcm_outcome_persistence_failure_is_nonfatal_and_rolled_back():
    from app.main_postgres import _persist_fcm_delivery_outcomes

    session = FakeSession(fail=True)
    outcome = SimpleNamespace(
        owner_id="user-a",
        state="sent",
        http_status=200,
        error_code=None,
    )

    asyncio.run(
        _persist_fcm_delivery_outcomes(
            session,
            event_type="contact_request",
            event_key="request-123",
            outcomes=[outcome],
        )
    )

    assert session.commits == 0
    assert session.rollbacks == 1


def test_fcm_outcome_persistence_rejects_unapproved_event_type():
    from app.main_postgres import _persist_fcm_delivery_outcomes

    session = FakeSession()
    try:
        asyncio.run(
            _persist_fcm_delivery_outcomes(
                session,
                event_type="arbitrary",
                event_key="request-123",
                outcomes=[SimpleNamespace(owner_id="user-a", state="sent", http_status=200, error_code=None)],
            )
        )
    except ValueError as exc:
        assert str(exc) == "invalid_push_delivery_event"
    else:
        raise AssertionError("unapproved event type must be rejected")
    assert session.calls == []

def test_delivery_ledger_accepts_each_supported_mobile_event_type():
    from app.main_postgres import _persist_fcm_delivery_outcomes

    for event_type in ("contact_request", "donor_response", "location_share", "message", "contact_share"):
        session = FakeSession()
        asyncio.run(
            _persist_fcm_delivery_outcomes(
                session,
                event_type=event_type,
                event_key="stable-event-key",
                outcomes=[
                    SimpleNamespace(
                        owner_id="recipient",
                        state="sent",
                        http_status=200,
                        error_code=None,
                    )
                ],
            )
        )
        assert session.commits == 1
        assert session.calls[0][1]["event_type"] == event_type


def test_send_and_record_fcm_cleans_and_persists_outcomes(monkeypatch):
    from app import main_postgres

    session = FakeSession()
    recipients = [("recipient", "device-secret")]
    outcome = SimpleNamespace(
        owner_id="recipient",
        state="invalid_token",
        http_status=404,
        error_code="unregistered",
    )
    calls = []

    async def send(_recipients, _title, _body, _data):
        calls.append(("send", list(_recipients), dict(_data)))
        return [outcome]

    async def clear(_session, _recipients, outcomes):
        calls.append(("clear", list(outcomes)))
        return 1

    async def persist(_session, **kwargs):
        calls.append(("persist", kwargs))

    monkeypatch.setattr(main_postgres, "send_push_safely", send)
    monkeypatch.setattr(main_postgres, "_clear_unregistered_fcm_tokens", clear)
    monkeypatch.setattr(main_postgres, "_persist_fcm_delivery_outcomes", persist)

    asyncio.run(
        main_postgres._send_and_record_fcm(
            session,
            event_type="message",
            event_key="message-123",
            recipients=recipients,
            title="New message",
            body="Open LifeLink",
            data={"type": "message", "event_id": "untrusted-client-event"},
        )
    )

    assert [item[0] for item in calls] == ["send", "clear", "persist"]
    assert calls[0][1] == recipients
    # The server-generated event identity must override any client-supplied value
    # and remain stable across the initial delivery and the retry ledger key.
    assert calls[0][2]["event_id"] == "message:message-123"
    assert calls[0][2]["type"] == "message"
    assert calls[1][1] == [outcome]
    assert calls[2][1]["event_type"] == "message"
    assert calls[2][1]["event_key"] == "message-123"
    assert "device-secret" not in repr(calls[2])

def test_send_and_record_fcm_hashes_oversized_event_keys(monkeypatch):
    import hashlib

    from app import main_postgres

    persisted = {}

    async def send(*_args):
        return [SimpleNamespace(
            owner_id="recipient",
            state="sent",
            http_status=200,
            error_code=None,
        )]

    async def clear(*_args):
        return 0

    async def persist(_session, **kwargs):
        persisted.update(kwargs)

    monkeypatch.setattr(main_postgres, "send_push_safely", send)
    monkeypatch.setattr(main_postgres, "_clear_unregistered_fcm_tokens", clear)
    monkeypatch.setattr(main_postgres, "_persist_fcm_delivery_outcomes", persist)

    oversized_key = "event:" + ("x" * 300)
    asyncio.run(
        main_postgres._send_and_record_fcm(
            FakeSession(),
            event_type="message",
            event_key=oversized_key,
            recipients=[("recipient", "device-secret")],
            title="New message",
            body="Open LifeLink",
            data={"type": "message"},
        )
    )

    assert persisted["event_key"] == hashlib.sha256(oversized_key.encode("utf-8")).hexdigest()
    assert len(persisted["event_key"]) == 64
    assert oversized_key not in repr(persisted)



def test_transient_fcm_outcome_persists_retry_schedule_and_releases_claim():
    from app.main_postgres import _persist_fcm_delivery_outcomes

    session = FakeSession()
    asyncio.run(
        _persist_fcm_delivery_outcomes(
            session,
            event_type="message",
            event_key="message-stable",
            outcomes=[
                SimpleNamespace(
                    owner_id="recipient",
                    state="transient_failure",
                    http_status=503,
                    error_code="provider_unavailable",
                )
            ],
        )
    )
    statement = session.calls[0][0]
    assert "next_attempt_at" in statement
    assert "claimed_until = NULL" in statement
    assert "power(2" in statement
    assert "random()" in statement
    assert session.commits == 1


def test_fcm_retry_copy_is_generic_and_supported_events_are_explicit():
    from app.main_postgres import _fcm_retry_notification_copy

    for event_type in (
        "contact_request", "donor_response", "location_share", "message", "contact_share"
    ):
        title, body = _fcm_retry_notification_copy(event_type)
        assert title
        assert body
        assert "message body" not in body.lower()
    assert _fcm_retry_notification_copy("unknown") is None


def test_fcm_authorization_rejection_is_not_retried():
    import httpx

    from app.fcm import _classify_response

    response = httpx.Response(403, json={"error": {"status": "PERMISSION_DENIED"}})
    assert _classify_response(response) == ("permanent_failure", "provider_authorization")


def test_fcm_unavailable_and_rate_limit_are_retryable():
    import httpx

    from app.fcm import _classify_response

    assert _classify_response(httpx.Response(503)) == (
        "transient_failure", "provider_unavailable"
    )
    assert _classify_response(httpx.Response(429)) == (
        "transient_failure", "provider_unavailable"
    )



def test_fcm_retry_skips_notifications_already_read():
    from app.main_postgres import _fcm_notification_should_retry

    assert _fcm_notification_should_retry({"read_at": None}) is True
    assert _fcm_notification_should_retry({"read_at": "2026-12-11T12:00:00Z"}) is False
