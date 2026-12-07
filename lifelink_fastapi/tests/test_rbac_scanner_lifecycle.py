from __future__ import annotations

import asyncio
from datetime import datetime, timezone

import pytest

SCANNER_STARTED_AT = datetime(2026, 11, 28, 12, 0, tzinfo=timezone.utc)


class ScannerResult:
    def scalar_one(self):
        return SCANNER_STARTED_AT

    def scalar_one_or_none(self):
        return 1


class ScannerSession:
    def __init__(self, lock_acquired: bool):
        self.lock_acquired = lock_acquired
        self.statements: list[str] = []
        self.parameters: list[dict] = []
        self.committed = False
        self.rolled_back = False

    async def scalar(self, statement):
        self.statements.append(str(statement))
        return self.lock_acquired

    async def execute(self, statement, params=None):
        statement_text = str(statement)
        self.statements.append(statement_text)
        self.parameters.append(params or {})
        if "RETURNING last_started_at" in statement_text or "RETURNING consecutive_failures" in statement_text:
            return ScannerResult()

    async def commit(self):
        self.committed = True

    async def rollback(self):
        self.rolled_back = True


class ScannerSessionContext:
    def __init__(self, session: ScannerSession):
        self.session = session

    async def __aenter__(self):
        return self.session

    async def __aexit__(self, exc_type, exc, tb):
        return False


@pytest.mark.parametrize("lock_acquired", [False, True])
def test_background_rbac_scanner_respects_advisory_lock_and_cancels_cleanly(
    monkeypatch, lock_acquired
):
    from app import admin_api, db, main_postgres

    session = ScannerSession(lock_acquired)
    monkeypatch.setattr(db, "AsyncSessionLocal", lambda: ScannerSessionContext(session))
    calls = []

    async def scan(session_arg, principal, request):
        from app.audit_context import get_audit_request_context
        calls.append((
            session_arg, principal.subject, request,
            get_audit_request_context().correlation_id,
        ))
        return 2

    monkeypatch.setattr(admin_api, "_scan_rbac_discrepancies", scan)

    async def cancel_on_interval(_delay):
        raise asyncio.CancelledError

    monkeypatch.setattr(main_postgres.asyncio, "sleep", cancel_on_interval)
    monkeypatch.setenv("LIFELINK_RBAC_SCAN_SECONDS", "60")

    with pytest.raises(asyncio.CancelledError):
        asyncio.run(main_postgres._scan_rbac_discrepancies_forever())

    assert "pg_try_advisory_xact_lock(728194620114)" in session.statements[0]
    if lock_acquired:
        assert len(calls) == 1
        assert calls[0][0] is session
        assert calls[0][1:3] == ("system:rbac-scanner", None)
        assert calls[0][3] is not None
        from uuid import UUID
        UUID(calls[0][3])
        assert "SET LOCAL statement_timeout = '15000ms'" in session.statements
        scan_started_at_values = [
            params["scan_started_at"]
            for params in session.parameters
            if params.get("scan_started_at") is not None
        ]
        assert len(scan_started_at_values) == 1
        assert scan_started_at_values[0] == SCANNER_STARTED_AT
        assert any(
            "clock_timestamp()" in statement and "RETURNING last_started_at" in statement
            for statement in session.statements
        )
        assert session.committed is True
        assert session.rolled_back is False
    else:
        assert calls == []
        assert session.rolled_back is True
        assert session.committed is False


def test_background_rbac_scanner_failure_only_updates_its_own_run(monkeypatch):
    from app import admin_api, db, main_postgres

    scan_session = ScannerSession(lock_acquired=True)
    running_health_session = ScannerSession(lock_acquired=True)
    failure_health_session = ScannerSession(lock_acquired=True)
    sessions = iter((scan_session, running_health_session, failure_health_session))

    class SessionFactory:
        def __call__(self):
            return ScannerSessionContext(next(sessions))

    monkeypatch.setattr(db, "AsyncSessionLocal", SessionFactory())

    captured_correlation_ids = []

    async def fail_scan(session_arg, principal, request):
        from app.audit_context import get_audit_request_context
        captured_correlation_ids.append(get_audit_request_context().correlation_id)
        raise RuntimeError("synthetic scanner failure")

    monkeypatch.setattr(admin_api, "_scan_rbac_discrepancies", fail_scan)
    monkeypatch.setattr(
        main_postgres, "ids_rule_threshold",
        lambda rule_id, default: 1 if rule_id == "IDS-12" else default,
    )

    async def cancel_on_interval(_delay):
        raise asyncio.CancelledError

    monkeypatch.setattr(main_postgres.asyncio, "sleep", cancel_on_interval)
    monkeypatch.setenv("LIFELINK_RBAC_SCAN_SECONDS", "60")

    with pytest.raises(asyncio.CancelledError):
        asyncio.run(main_postgres._scan_rbac_discrepancies_forever())

    running_write = next(
        statement for statement in running_health_session.statements
        if "RETURNING last_started_at" in statement
    )
    assert "clock_timestamp()" in running_write
    assert running_health_session.committed is True

    failure_write = next(
        (statement, params)
        for statement, params in zip(
            failure_health_session.statements,
            failure_health_session.parameters,
            strict=True,
        )
        if "last_error_code = 'scan_failed'" in statement
    )
    statement, parameters = failure_write
    assert "AND status = 'running'" in statement
    assert "AND last_started_at = :scan_started_at" in statement
    assert parameters["scan_started_at"] == SCANNER_STARTED_AT
    assert len(captured_correlation_ids) == 1
    from uuid import UUID
    UUID(captured_correlation_ids[0])
    alert_write = next(
        (statement, params)
        for statement, params in zip(
            failure_health_session.statements,
            failure_health_session.parameters,
            strict=True,
        )
        if "INSERT INTO lifelink_security_alerts" in statement
    )
    assert "correlation_id" in alert_write[0]
    assert alert_write[1]["correlation_id"] == captured_correlation_ids[0]
    assert failure_health_session.committed is True



def test_rbac_mismatch_evidence_aggregates_multiple_roles_and_preserves_history():
    from types import SimpleNamespace

    from app import admin_api

    class Session:
        def __init__(self):
            self.statements = []
            self.parameters = []

        async def scalar(self, statement, params=None):
            self.statements.append(str(statement))
            self.parameters.append(params or {})
            return True

        async def execute(self, statement, params=None):
            self.statements.append(str(statement))
            self.parameters.append(params or {})

    async def scenario():
        session = Session()
        principal = SimpleNamespace(subject="admin-1", session_id="session-1")
        await admin_api._record_rbac_mismatch(
            session, principal, None, "user-1", "requester",
            "role_not_applicable", "correlation-1",
        )
        await admin_api._record_rbac_mismatch(
            session, principal, None, "user-1", "donor",
            "role_not_applicable", "correlation-2",
        )

        upserts = [statement for statement in session.statements if "ON CONFLICT (rule_id, user_id)" in statement]
        assert len(upserts) == 2
        assert all("jsonb_build_object(:role_key, :reason)" in statement for statement in upserts)
        assert all("'{response_history}'" in statement for statement in upserts)
        assert [
            params["role_key"] for params in session.parameters if "evidence" in params
        ] == ["requester", "donor"]

        await admin_api._resolve_rbac_mismatch_role(session, "user-1", "requester")
        resolution_sql = session.statements[-1]
        assert " = '{}'::jsonb" in resolution_sql
        assert "jsonb_object_length" not in resolution_sql
        assert "? :role_key" in resolution_sql

    asyncio.run(scenario())



def test_rbac_scan_prunes_each_role_and_keeps_only_current_allowlist_provisioning_findings(monkeypatch):
    from types import SimpleNamespace

    from app import admin_api

    class Rows:
        def mappings(self):
            return self

        def all(self):
            return []

    class Session:
        def __init__(self):
            self.statements = []

        async def execute(self, statement, params=None):
            self.statements.append((str(statement), params or {}))
            return Rows()

    async def no_role_policy_findings(_session, _principal, _request, correlation_id=None):
        from uuid import UUID
        assert correlation_id is not None
        UUID(correlation_id)
        return 0

    async def scenario():
        session = Session()
        monkeypatch.setattr(admin_api, "_configured_admin_ids", lambda: {"admin-1"})
        monkeypatch.setattr(admin_api, "_scan_rbac_role_policy_integrity", no_role_policy_findings)
        await admin_api._scan_rbac_discrepancies(
            session, SimpleNamespace(subject="scanner"), None
        )
        cleanup = [
            (statement, params)
            for statement, params in session.statements
            if "WITH reconciled AS" in statement
        ]
        assert len(cleanup) == 2
        rbac01, rbac02 = cleanup
        assert rbac01[1]["admin_ids"] == ["admin-1"]
        assert "auth.users account" in rbac01[0]
        assert "admin_allowlist_account_missing" in rbac01[0]
        assert "admin_role_assignment_missing" in rbac01[0]
        assert "jsonb_object_agg" in rbac01[0]
        assert "response_history" not in rbac01[0]  # jsonb_set preserves all other evidence keys
        assert "jsonb_each(" in rbac02[0]
        assert "jsonb_object_agg" in rbac02[0]
        assert all("jsonb_object_length" not in statement for statement, _ in cleanup)

    asyncio.run(scenario())
