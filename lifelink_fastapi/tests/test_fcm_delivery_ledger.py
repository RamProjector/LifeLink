from __future__ import annotations

import asyncio
from types import SimpleNamespace


class FakeSession:
    def __init__(self, *, fail: bool = False):
        self.calls = []
        self.commits = 0
        self.rollbacks = 0
        self.fail = fail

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
