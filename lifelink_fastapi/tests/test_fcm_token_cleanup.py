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
        self.statement_objects = []
        self.parameters = []
        self.commits = 0

    async def execute(self, statement):
        self.statements.append(str(statement))
        self.statement_objects.append(statement)
        self.parameters.append(statement.compile().params)
        return FakeResult(self.rowcount)

    async def commit(self):
        self.commits += 1

    async def rollback(self):
        self.rollbacks = getattr(self, "rollbacks", 0) + 1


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
    bound_values = set(session.parameters[0].values())
    assert "alice" in bound_values
    assert "old-token" in bound_values
    assert "healthy-token" not in bound_values
    assert None in bound_values
    assert len(session.statement_objects) == 1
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
    bound_values = set(session.parameters[0].values())
    assert "alice" in bound_values
    assert "old-token" in bound_values
    assert None in bound_values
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

def test_token_cleanup_database_failure_is_nonfatal_and_rolled_back():
    from app.main_postgres import _clear_unregistered_fcm_tokens

    class BrokenSession(FakeSession):
        async def execute(self, statement):
            raise RuntimeError("synthetic cleanup failure")

    session = BrokenSession(rowcount=0)
    invalid = [SimpleNamespace(owner_id="alice", state="invalid_token")]

    result = asyncio.run(
        _clear_unregistered_fcm_tokens(session, [("alice", "old-token")], invalid)
    )

    assert result == 0
    assert session.commits == 0
    assert session.rollbacks == 1


def test_two_invalid_owners_clear_only_the_exact_rejected_tokens():
    from app.main_postgres import _clear_unregistered_fcm_tokens

    session = FakeSession(rowcount=1)
    recipients = [
        ("alice", "alice-old-token"),
        ("bob", "bob-old-token"),
        ("carol", "carol-healthy-token"),
    ]
    outcomes = [
        SimpleNamespace(owner_id="alice", state="invalid_token"),
        SimpleNamespace(owner_id="bob", state="invalid_token"),
        SimpleNamespace(owner_id="carol", state="transient_failure"),
    ]

    invalidated = asyncio.run(_clear_unregistered_fcm_tokens(session, recipients, outcomes))

    assert invalidated == 2
    assert len(session.statement_objects) == 2
    bound_values = [set(params.values()) for params in session.parameters]
    assert any("alice" in values and "alice-old-token" in values for values in bound_values)
    assert any("bob" in values and "bob-old-token" in values for values in bound_values)
    assert all("carol" not in values and "carol-healthy-token" not in values for values in bound_values)
    assert all(None in values for values in bound_values)
    assert session.commits == 1
