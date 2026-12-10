from __future__ import annotations

import asyncio
from datetime import datetime, timezone
from types import SimpleNamespace

import pytest
from fastapi import HTTPException

from app.security import Principal, get_active_postgres_principal


class _Result:
    def __init__(self, value):
        self.value = value

    def scalar_one_or_none(self):
        return self.value

    def mappings(self):
        return self

    def first(self):
        return None


class _Session:
    def __init__(self, result_value="session-1"):
        self.result_value = result_value
        self.statement = ""
        self.statements = []
        self.params = {}
        self.params_history = []
        self.execute_count = 0
        self.committed = False
        self.commit_calls = 0
        self.rolled_back = False

    async def execute(self, statement, params):
        self.statement = str(statement)
        self.statements.append(self.statement)
        self.params = params
        self.params_history.append(params)
        self.execute_count += 1
        return _Result(self.result_value if self.execute_count == 1 else None)

    async def commit(self):
        self.commit_calls += 1
        self.committed = True

    async def rollback(self):
        self.rolled_back = True


def _request():
    return SimpleNamespace(
        headers={"user-agent": "LifeLink test client"},
        client=SimpleNamespace(host="127.0.0.1"),
    )


def test_active_principal_registers_session_before_request():
    session = _Session()
    principal = Principal(
        subject="user-1",
        session_id="session-1",
        session_expires_at=datetime(2026, 12, 1, tzinfo=timezone.utc),
    )

    result = asyncio.run(
        get_active_postgres_principal(_request(), principal, session)
    )

    assert result is principal
    registry_sql = session.statements[0]
    assert "INSERT INTO lifelink_user_sessions" in registry_sql
    assert "FROM auth.sessions AS supabase_session" in registry_sql
    assert "supabase_session.id::varchar = CAST(:session_id AS varchar)" in registry_sql
    assert "supabase_session.user_id::varchar = CAST(:user_id AS varchar)" in registry_sql
    assert "supabase_session.not_after IS NULL OR supabase_session.not_after > :now" in registry_sql
    assert "ON CONFLICT (session_id) DO UPDATE" in registry_sql
    assert "lifelink_user_sessions.revoked_at IS NULL" in registry_sql
    assert "lifelink_user_sessions.status <> 'revoked'" in registry_sql
    assert session.params_history[0]["user_id"] == "user-1"
    assert session.params_history[0]["session_id"] == "session-1"
    assert session.committed is True
    assert session.rolled_back is False


def test_active_principal_rejects_revoked_or_mismatched_session():
    session = _Session(result_value=None)
    principal = Principal(subject="user-1", session_id="revoked-session")

    with pytest.raises(HTTPException) as error:
        asyncio.run(get_active_postgres_principal(_request(), principal, session))

    assert error.value.status_code == 401
    assert session.rolled_back is True
    assert session.committed is False


def test_active_principal_rejects_expired_supabase_session():
    session = _Session(result_value=None)
    principal = Principal(
        subject="user-1",
        session_id="expired-session",
        session_expires_at=datetime(2026, 12, 1, tzinfo=timezone.utc),
    )

    with pytest.raises(HTTPException) as error:
        asyncio.run(get_active_postgres_principal(_request(), principal, session))

    assert error.value.status_code == 401
    assert "supabase_session.not_after IS NULL OR supabase_session.not_after > :now" in session.statement
    assert session.params["now"].tzinfo == timezone.utc
    assert session.rolled_back is True
    assert session.committed is False


def test_active_principal_rejects_missing_session_identifier():
    session = _Session()
    principal = Principal(subject="user-1")

    with pytest.raises(HTTPException) as error:
        asyncio.run(get_active_postgres_principal(_request(), principal, session))

    assert error.value.status_code == 401
    assert session.statement == ""
    assert session.committed is False


def test_development_principal_bypasses_registry_only_for_local_mode():
    session = _Session()
    principal = Principal(subject="development-user")

    result = asyncio.run(
        get_active_postgres_principal(_request(), principal, session)
    )

    assert result is principal
    assert session.statement == ""
    assert session.committed is False


class _BlockedResult:
    def __init__(self, row):
        self.row = row

    def mappings(self):
        return self

    def first(self):
        return self.row


class _BlockedSession(_Session):
    def __init__(self):
        super().__init__()
        self.scalar_calls = 0

    async def execute(self, statement, params):
        self.statement = str(statement)
        self.statements.append(self.statement)
        self.params = params
        self.params_history.append(params)
        self.execute_count += 1
        if self.execute_count == 1:
            return _Result("session-1")
        if self.execute_count == 2:
            return _BlockedResult({
                "id": "block-1",
                "blocked_until": datetime(2026, 12, 2, tzinfo=timezone.utc),
            })
        return _Result(None)

    async def scalar(self, statement, params=None):
        self.scalar_calls += 1
        return 5


class _PhoneRequiredSession(_Session):
    def __init__(self, phone_verified):
        super().__init__()
        self.phone_verified = phone_verified

    async def execute(self, statement, params):
        self.statement = str(statement)
        self.statements.append(self.statement)
        self.params = params
        self.params_history.append(params)
        self.execute_count += 1
        if self.execute_count == 1:
            return _Result(self.phone_verified)
        if self.execute_count == 2:
            return _Result("session-1")
        return _BlockedResult(None)


def test_active_principal_rejects_new_account_without_verified_phone():
    session = _PhoneRequiredSession(False)
    principal = Principal(
        subject="user-1",
        session_id="session-1",
        phone_verification_required=True,
    )

    with pytest.raises(HTTPException) as error:
        asyncio.run(get_active_postgres_principal(_request(), principal, session))

    assert error.value.status_code == 403
    assert error.value.detail == "Phone number is not verified"
    assert "FROM auth.users" in session.statements[0]
    assert len(session.statements) == 1
    assert session.committed is False


def test_active_principal_allows_phone_verified_new_account():
    session = _PhoneRequiredSession(True)
    principal = Principal(
        subject="user-1",
        session_id="session-1",
        phone_verification_required=True,
    )

    result = asyncio.run(get_active_postgres_principal(_request(), principal, session))

    assert result is principal
    assert "FROM auth.users" in session.statements[0]
    assert "INSERT INTO lifelink_user_sessions" in session.statements[1]
    assert session.committed is True


def test_blocked_access_refresh_preserves_operator_response_history():
    from app.audit_context import reset_audit_request_context, set_audit_request_context

    session = _BlockedSession()
    principal = Principal(
        subject="user-1",
        session_id="session-1",
        session_expires_at=datetime(2026, 12, 1, tzinfo=timezone.utc),
    )

    request = _request()
    request.headers["x-correlation-id"] = "blocked-request-correlation"
    context_token = set_audit_request_context(correlation_id="blocked-request-correlation")
    try:
        with pytest.raises(HTTPException) as error:
            asyncio.run(get_active_postgres_principal(request, principal, session))
    finally:
        reset_audit_request_context(context_token)

    assert error.value.status_code == 403
    alert_sql = session.statements[-1]
    assert "evidence = jsonb_set(EXCLUDED.evidence, '{response_history}'" in alert_sql
    assert "COALESCE(lifelink_security_alerts.evidence->'response_history', '[]'::jsonb)" in alert_sql
    assert session.params_history[2]["correlation_id"] == "blocked-request-correlation"
    assert session.params_history[3]["correlation_id"] == "blocked-request-correlation"
    assert session.committed is True
    assert session.commit_calls == 2
