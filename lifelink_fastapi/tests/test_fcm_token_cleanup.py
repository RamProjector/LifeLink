from __future__ import annotations

import asyncio
from types import SimpleNamespace


class FakeResult:
    def __init__(self, rowcount: int):
        self.rowcount = rowcount


class FakeSession:
    def __init__(self, rowcount: int):
        self.rowcount = rowcount
        self.statements = []
        self.commits = 0

    async def execute(self, statement):
        self.statements.append(str(statement))
        return FakeResult(self.rowcount)

    async def commit(self):
        self.commits += 1


def test_only_provider_confirmed_unregistered_token_is_cleared():
    from app.main_postgres import _clear_unregistered_fcm_tokens

    session = FakeSession(rowcount=1)
    recipients = [("alice", "old-token"), ("bob", "healthy-token")]
    outcomes = [
        SimpleNamespace(owner_id="alice", state="invalid_token"),
        SimpleNamespace(owner_id="bob", state="transient_failure"),
    ]

    invalidated = asyncio.run(_clear_unregistered_fcm_tokens(session, recipients, outcomes))

    assert invalidated == 1
    assert len(session.statements) == 1
    assert "fcm_token" in session.statements[0]
    assert session.commits == 1


def test_token_rotation_race_does_not_commit_or_clear_new_token():
    from app.main_postgres import _clear_unregistered_fcm_tokens

    # A rowcount of zero models the owner registering a new token before cleanup.
    session = FakeSession(rowcount=0)
    outcomes = [SimpleNamespace(owner_id="alice", state="invalid_token")]

    invalidated = asyncio.run(
        _clear_unregistered_fcm_tokens(session, [("alice", "old-token")], outcomes)
    )

    assert invalidated == 0
    assert len(session.statements) == 1
    assert session.commits == 0


def test_non_invalid_delivery_outcomes_never_trigger_token_cleanup():
    from app.main_postgres import _clear_unregistered_fcm_tokens

    session = FakeSession(rowcount=1)
    outcomes = [
        SimpleNamespace(owner_id="alice", state="transient_failure"),
        SimpleNamespace(owner_id="bob", state="permanent_failure"),
        SimpleNamespace(owner_id="carol", state="sent"),
    ]

    invalidated = asyncio.run(
        _clear_unregistered_fcm_tokens(
            session,
            [("alice", "token-a"), ("bob", "token-b"), ("carol", "token-c")],
            outcomes,
        )
    )

    assert invalidated == 0
    assert session.statements == []
    assert session.commits == 0
