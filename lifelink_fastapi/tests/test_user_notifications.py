from __future__ import annotations

import asyncio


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


def test_user_notifications_are_persisted_for_recipients_without_device_tokens():
    from app.main_postgres import _persist_user_notifications

    session = FakeSession()
    asyncio.run(
        _persist_user_notifications(
            session,
            event_type="contact_request",
            event_key="request-123",
            recipients=[
                ("donor-a", ""),
                ("donor-b", "device-secret"),
                ("donor-a", "duplicate-device"),
            ],
            request_id="request-123",
            conversation_id=None,
        )
    )

    assert len(session.calls) == 2
    assert session.commits == 1
    assert session.rollbacks == 0
    for statement, params in session.calls:
        assert "lifelink_user_notifications" in statement
        assert "ON CONFLICT (recipient_user_id, event_type, event_key) DO NOTHING" in statement
        assert params["id"] == "contact_request:request-123"
        assert params["event_type"] == "contact_request"
        assert params["request_id"] == "request-123"
        assert params["conversation_id"] is None
        assert "device-secret" not in repr(params)


def test_user_notifications_are_idempotent_and_include_conversation_reference():
    from app.main_postgres import _persist_user_notifications

    session = FakeSession()
    asyncio.run(
        _persist_user_notifications(
            session,
            event_type="message",
            event_key="message-456",
            recipients=[("recipient", "")],
            request_id="request-123",
            conversation_id="conversation-789",
        )
    )

    statement, params = session.calls[0]
    assert "ON CONFLICT (recipient_user_id, event_type, event_key) DO NOTHING" in statement
    assert params["id"] == "message:message-456"
    assert params["conversation_id"] == "conversation-789"


def test_user_notification_persistence_rejects_unknown_event_types():
    from app.main_postgres import _persist_user_notifications

    session = FakeSession()
    try:
        asyncio.run(
            _persist_user_notifications(
                session,
                event_type="arbitrary",
                event_key="event-123",
                recipients=[("recipient", "")],
                request_id=None,
                conversation_id=None,
            )
        )
    except ValueError as exc:
        assert str(exc) == "invalid_user_notification_event"
    else:
        raise AssertionError("unknown notification event types must be rejected")
    assert session.calls == []


def test_user_notification_database_failure_is_nonfatal_and_rolled_back():
    from app.main_postgres import _persist_user_notifications

    session = FakeSession(fail=True)
    asyncio.run(
        _persist_user_notifications(
            session,
            event_type="donor_response",
            event_key="request:donor",
            recipients=[("requester", "")],
            request_id="request",
            conversation_id=None,
        )
    )

    assert session.commits == 0
    assert session.rollbacks == 1


class QueryResult:
    rowcount = 1

    def mappings(self):
        return self

    def all(self):
        return []

    def first(self):
        return ("notification-id",)


class EndpointSession:
    def __init__(self):
        self.calls = []

    async def execute(self, statement, params):
        self.calls.append((str(statement), dict(params)))
        return QueryResult()

    async def commit(self):
        return None


def test_notification_endpoints_always_scope_queries_to_authenticated_principal():
    from app.main_postgres import (
        list_user_notifications,
        mark_all_user_notifications_read,
        mark_user_notification_read,
    )
    from app.security import Principal

    session = EndpointSession()
    principal = Principal(subject="account-a")

    items = asyncio.run(list_user_notifications(500, session, principal))
    assert items == []
    assert session.calls[-1][1] == {"recipient_user_id": "account-a", "limit": 100}
    assert "WHERE recipient_user_id = :recipient_user_id" in session.calls[-1][0]

    asyncio.run(mark_user_notification_read("contact_request:event", session, principal))
    assert session.calls[-1][1] == {
        "id": "contact_request:event",
        "recipient_user_id": "account-a",
    }
    assert "AND recipient_user_id = :recipient_user_id" in session.calls[-1][0]

    asyncio.run(mark_all_user_notifications_read(session, principal))
    assert session.calls[-1][1] == {"recipient_user_id": "account-a"}
    assert "WHERE recipient_user_id = :recipient_user_id" in session.calls[-1][0]

