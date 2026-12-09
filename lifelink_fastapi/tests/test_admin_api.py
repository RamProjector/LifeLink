from __future__ import annotations

import asyncio
from types import SimpleNamespace

import pytest
from fastapi import HTTPException
from pydantic import ValidationError

from app import db
from app.admin_api import (
    AdminMfaAuditEvent,
    _configured_admin_ids,
    _correlation_id,
    admin_identity_preflight,
    require_admin,
    require_admin_identity,
)
from app.security import Principal


class FakeSession:
    def __init__(self, scalar_values=None, execute_rows=None, denial_rows=None):
        self.scalar_values = list(scalar_values or [0])
        self.execute_rows = list(execute_rows if execute_rows is not None else [
            ("00000000-0000-0000-0000-000000000011",),
            ("00000000-0000-0000-0000-000000000012",),
        ])
        self.denial_rows = list(denial_rows or [])
        self.statements = []
        self.executed = []
        self.scalar_statements = []
        self.scalar_parameters = []
        self.commit_calls = 0
        self.rollback_calls = 0

    async def execute(self, statement, params=None):
        sql = str(statement)
        self.statements.append(sql)
        self.executed.append((sql, params or {}))
        if "RETURNING operator_user_id" in sql:
            return SimpleNamespace(fetchall=lambda: list(self.execute_rows))
        if "AS retry_after_seconds FROM audit_events" in sql:
            return SimpleNamespace(mappings=lambda: SimpleNamespace(all=lambda: self.denial_rows))
        if "SELECT consumed_at, expires_at > statement_timestamp() AS is_active" in sql:
            return SimpleNamespace(
                mappings=lambda: SimpleNamespace(first=lambda: {
                    "consumed_at": None,
                    "is_active": True,
                })
            )
        return None

    async def scalar(self, statement, params=None):
        self.scalar_statements.append(str(statement))
        self.scalar_parameters.append(params or {})
        return self.scalar_values.pop(0) if self.scalar_values else 0

    async def commit(self):
        self.commit_calls += 1

    async def rollback(self):
        self.rollback_calls += 1


def _request_context():
    return SimpleNamespace(
        url=SimpleNamespace(path="/v1/admin/test"),
        method="GET",
        client=None,
        headers={},
    )



def test_admin_identity_preflight_returns_no_operational_data_and_audits():
    async def check():
        session = FakeSession()
        result = await admin_identity_preflight(
            request=_request_context(),
            session=session,
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
            x_correlation_id="mfa-enrollment-check",
        )
        assert result == {"authorized": True, "mfa_required": True}
        assert len(session.statements) == 2
        assert all("INSERT INTO" in statement for statement in session.statements)

    asyncio.run(check())


def test_admin_allowlist_is_server_configured_not_user_claim(monkeypatch):
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1, admin-2")
    monkeypatch.setenv("LIFELINK_ADDITIONAL_ADMIN_USER_IDS", "admin-3")
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS_EXTRA", "admin-4, admin-1")
    assert _configured_admin_ids() == {"admin-1", "admin-2", "admin-3", "admin-4"}

    async def check():
        with pytest.raises(HTTPException) as error:
            await require_admin(
                principal=Principal(subject="regular-user", role="admin", email_verified=True, assurance_level="aal2"),
                session=FakeSession(),
                request=_request_context(),
            )
        assert error.value.status_code == 403

    asyncio.run(check())


def test_admin_requires_real_authenticated_subject(monkeypatch):
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "development-user")

    async def check():
        with pytest.raises(HTTPException) as error:
            await require_admin(
                principal=Principal(subject="development-user", email_verified=True),
                session=FakeSession(),
                request=_request_context(),
            )
        assert error.value.status_code == 401

    asyncio.run(check())


def test_admin_allowlist_grants_only_configured_subject(monkeypatch):
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")

    async def check():
        principal = await require_admin(
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1", assurance_level="aal2"),
            session=FakeSession([0, 2]),
            request=_request_context(),
        )
        assert principal.subject == "admin-1"

    asyncio.run(check())


def test_admin_surface_cooldown_blocks_an_allowlisted_identity(monkeypatch):
    from app import admin_api

    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")
    monkeypatch.setattr(admin_api, "ids_admin_cooldown_seconds", lambda: 600)
    monkeypatch.setattr(
        admin_api,
        "ids_rule_threshold",
        lambda rule_id, default: 5 if rule_id == "IDS-03" else default,
    )

    async def check():
        session = FakeSession(
            denial_rows=[{
                "action": "security.admin_access.denied",
                "attempts": 5,
                "retry_after_seconds": 347,
            }]
        )
        with pytest.raises(HTTPException) as error:
            await require_admin_identity(
                request=_request_context(),
                principal=Principal(
                    subject="admin-1",
                    email_verified=True,
                    session_id="session-1",
                ),
                session=session,
            )
        assert error.value.status_code == 429
        assert error.value.headers["Retry-After"] == "347"
        assert "temporarily rate-limited" in error.value.detail
        assert len(session.statements) == 1

    asyncio.run(check())


def test_admin_rejects_revoked_session(monkeypatch):
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")

    async def check():
        with pytest.raises(HTTPException) as error:
            await require_admin(
                principal=Principal(subject="admin-1", email_verified=True, session_id="session-revoked", assurance_level="aal2"),
                session=FakeSession([1, 0]),
                request=_request_context(),
            )
        assert error.value.status_code == 401

    asyncio.run(check())


def test_admin_requires_session_context(monkeypatch):
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")

    async def check():
        with pytest.raises(HTTPException) as error:
            await require_admin(
                principal=Principal(subject="admin-1", email_verified=True),
                session=FakeSession(),
                request=_request_context(),
            )
        assert error.value.status_code == 401
        assert "Session context" in error.value.detail

    asyncio.run(check())


@pytest.mark.parametrize("assurance_level", ["aal1", "unknown", "aal3"])
def test_admin_rejects_sessions_without_verified_aal2_and_audits(monkeypatch, assurance_level):
    from app import admin_api

    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")
    recorded = {}

    async def capture_denial(session, principal, request, **kwargs):
        recorded.update(kwargs)

    monkeypatch.setattr(admin_api, "_record_denied_admin_attempt", capture_denial)

    async def check():
        with pytest.raises(HTTPException) as error:
            await require_admin(
                principal=Principal(
                    subject="admin-1",
                    email_verified=True,
                    session_id="session-1",
                    assurance_level=assurance_level,
                ),
                session=FakeSession([0]),
                request=_request_context(),
            )
        assert error.value.status_code == 403
        assert "multi-factor" in error.value.detail.lower()
        assert recorded["rule_id"] == "IDS-06"
        assert recorded["action"] == "security.admin_mfa.assurance_denied"
        assert recorded["severity"] == "high"

    asyncio.run(check())


def test_admin_allows_aal2_after_identity_and_revocation_checks(monkeypatch):
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")

    async def check():
        principal = await require_admin(
            principal=Principal(
                subject="admin-1",
                email_verified=True,
                session_id="session-1",
                assurance_level="aal2",
            ),
            session=FakeSession([0, 2]),
            request=_request_context(),
        )
        assert principal.assurance_level == "aal2"

    asyncio.run(check())


def test_admin_rejects_aal2_with_only_one_verified_totp_factor(monkeypatch):
    from app import admin_api

    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")
    recorded = {}

    async def capture_denial(session, principal, request, **kwargs):
        recorded.update(kwargs)

    monkeypatch.setattr(admin_api, "_record_denied_admin_attempt", capture_denial)

    async def check():
        session = FakeSession([0, 1])
        with pytest.raises(HTTPException) as error:
            await require_admin(
                principal=Principal(
                    subject="admin-1",
                    email_verified=True,
                    session_id="session-1",
                    assurance_level="aal2",
                ),
                session=session,
                request=_request_context(),
            )
        assert error.value.status_code == 403
        assert "two verified totp" in error.value.detail.lower()
        assert recorded["rule_id"] == "IDS-07"
        assert recorded["action"] == "security.admin_mfa.factor_count_denied"
        factor_query = session.scalar_statements[-1]
        assert "FROM auth.mfa_factors" in factor_query
        assert "user_id::varchar = CAST(:user_id AS varchar)" in factor_query
        assert "factor_type = 'totp'" in factor_query
        assert "status = 'verified'" in factor_query

    asyncio.run(check())


def test_mfa_audit_dependency_allows_first_factor_receipt_after_aal2(monkeypatch):
    from app.admin_api import require_admin_mfa_event

    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")

    async def check():
        principal = await require_admin_mfa_event(
            principal=Principal(
                subject="admin-1",
                email_verified=True,
                session_id="session-1",
                assurance_level="aal2",
            ),
            session=FakeSession([0]),
            request=_request_context(),
        )
        assert principal.subject == "admin-1"

    asyncio.run(check())


def test_identity_preflight_allows_allowlisted_aal1_without_operational_access(monkeypatch):
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")

    async def check():
        principal = await require_admin_identity(
            principal=Principal(
                subject="admin-1",
                email_verified=True,
                session_id="session-1",
                assurance_level="aal1",
            ),
            session=FakeSession([0]),
            request=_request_context(),
        )
        assert principal.subject == "admin-1"
        assert principal.assurance_level == "aal1"

    asyncio.run(check())


def test_every_admin_route_uses_aal2_guard_except_identity_preflight():
    from app.admin_api import router

    protected = []
    for route in router.routes:
        if not hasattr(route, "dependant"):
            continue
        dependency_names = {dependency.call.__name__ for dependency in route.dependant.dependencies}
        if route.path == "/v1/admin/preflight":
            assert "require_admin_identity" in dependency_names
            assert "require_admin" not in dependency_names
        elif route.path == "/v1/admin/mfa/events":
            assert "require_admin_mfa_event" in dependency_names
            assert "require_admin" not in dependency_names
            protected.append(route.path)
        else:
            assert "require_admin" in dependency_names, route.path
            protected.append(route.path)
    assert protected


def test_mfa_lifecycle_audit_records_only_bounded_non_secret_metadata(monkeypatch):
    from app import admin_api

    recorded = {}

    async def capture_audit(session, actor_id, action, **kwargs):
        recorded.update(actor_id=actor_id, action=action, **kwargs)

    monkeypatch.setattr(admin_api, "_write_audit", capture_audit)

    async def check():
        session = FakeSession([2, None, 2])
        result = await admin_api.admin_mfa_event(
            payload=admin_api.AdminMfaAuditEvent(
                event_type="recovery_reenrollment_verified",
                verified_factor_count=2,
                ticket_reference="SEC-2026-104",
            ),
            request=_request_context(),
            session=session,
            principal=Principal(
                subject="admin-1",
                email_verified=True,
                session_id="session-1",
                assurance_level="aal2",
            ),
            x_correlation_id="web:mfa-recovery",
        )
        assert result == {"recorded": True}
        assert recorded["action"] == "admin.mfa.recovery_reenrollment_verified"
        assert recorded["target_type"] == "admin_mfa"
        assert recorded["metadata"] == {
            "event_type": "recovery_reenrollment_verified",
            "verified_factor_count": 2,
            "client_reported_factor_count": 2,
            "evidence_source": "server_confirmed_supabase_auth_factor_inventory",
            "ticket_reference": "SEC-2026-104",
        }
        assert "code" not in recorded["metadata"]
        assert "secret" not in recorded["metadata"]
        assert "token" not in recorded["metadata"]
        assert any("UPDATE lifelink_admin_mfa_recovery_approvals" in statement for statement in session.statements)
        assert any("pg_advisory_xact_lock" in statement for statement in session.scalar_statements)
        assert any("FROM auth.mfa_factors" in statement for statement in session.scalar_statements)
        assert "user_id::varchar = CAST(:user_id AS varchar)" in session.scalar_statements[0]

    asyncio.run(check())


@pytest.mark.parametrize(
    ("event_type", "client_count", "server_count", "ticket", "expected_status", "expected_detail"),
    [
        ("factor_enrollment_verified", 1, 0, None, 409, "Supabase's verified authenticator inventory"),
        ("backup_factor_verified", 2, 1, None, 409, "Supabase's verified authenticator inventory"),
        ("factor_replacement_verified", 2, 1, None, 409, "Supabase's verified authenticator inventory"),
        ("factor_removal_requested", 3, 2, None, 409, "Supabase's verified authenticator inventory"),
        ("recovery_reenrollment_verified", 2, 0, "SEC-2026-104", 409, "Supabase's verified authenticator inventory"),
        ("recovery_reenrollment_verified", 2, 2, None, 422, "ticket reference"),
    ],
)
def test_mfa_lifecycle_audit_rejects_unverified_inventory_or_missing_ticket(
    event_type, client_count, server_count, ticket, expected_status, expected_detail
):
    from app import admin_api

    async def check():
        with pytest.raises(HTTPException) as error:
            await admin_api.admin_mfa_event(
                payload=admin_api.AdminMfaAuditEvent(
                    event_type=event_type,
                    verified_factor_count=client_count,
                    ticket_reference=ticket,
                ),
                request=_request_context(),
                session=FakeSession([server_count]),
                principal=Principal(
                    subject="admin-1",
                    email_verified=True,
                    session_id="session-1",
                    assurance_level="aal2",
                ),
            )
        assert error.value.status_code == expected_status
        assert expected_detail.lower() in error.value.detail.lower()

    asyncio.run(check())


def test_mfa_lifecycle_audit_ignores_forged_client_factor_count():
    from app import admin_api

    async def check():
        session = FakeSession([1])
        with pytest.raises(HTTPException) as error:
            await admin_api.admin_mfa_event(
                payload=admin_api.AdminMfaAuditEvent(
                    event_type="backup_factor_verified",
                    verified_factor_count=10,
                ),
                request=_request_context(),
                session=session,
                principal=Principal(
                    subject="admin-1",
                    email_verified=True,
                    session_id="session-1",
                    assurance_level="aal2",
                ),
            )
        assert error.value.status_code == 409
        assert "Supabase's verified authenticator inventory" in error.value.detail
        assert "FROM auth.mfa_factors" in session.scalar_statements[0]

    asyncio.run(check())


def test_mfa_recovery_receipt_rolls_back_if_fewer_than_two_approvals_are_consumed():
    from app import admin_api

    async def check():
        session = FakeSession(
            [2, None, 2],
            execute_rows=[("00000000-0000-0000-0000-000000000011",)],
        )
        with pytest.raises(HTTPException) as error:
            await admin_api.admin_mfa_event(
                payload=admin_api.AdminMfaAuditEvent(
                    event_type="recovery_reenrollment_verified",
                    verified_factor_count=2,
                    ticket_reference="SEC-2026-104",
                ),
                request=_request_context(),
                session=session,
                principal=Principal(
                    subject="00000000-0000-0000-0000-000000000001",
                    email_verified=True,
                    session_id="session-1",
                    assurance_level="aal2",
                ),
            )
        assert error.value.status_code == 409
        assert "Two distinct" in error.value.detail
        assert any("RETURNING operator_user_id" in statement for statement in session.statements)
        assert session.rollback_calls == 1
        assert session.commit_calls == 0

    asyncio.run(check())


def test_mfa_recovery_receipt_rejects_only_one_operator_approval():
    from app import admin_api

    async def check():
        session = FakeSession([2, None, 1])
        with pytest.raises(HTTPException) as error:
            await admin_api.admin_mfa_event(
                payload=admin_api.AdminMfaAuditEvent(
                    event_type="recovery_reenrollment_verified",
                    verified_factor_count=2,
                    ticket_reference="SEC-2026-104",
                ),
                request=_request_context(),
                session=session,
                principal=Principal(
                    subject="00000000-0000-0000-0000-000000000001",
                    email_verified=True,
                    session_id="session-1",
                    assurance_level="aal2",
                ),
            )
        assert error.value.status_code == 409
        assert "Two distinct" in error.value.detail
        assert not any("UPDATE lifelink_admin_mfa_recovery_approvals" in statement for statement in session.statements)

    asyncio.run(check())

def test_mfa_recovery_ticket_reference_is_strictly_bounded():
    with pytest.raises(ValidationError):
        AdminMfaAuditEvent(
            event_type="recovery_reenrollment_verified",
            verified_factor_count=2,
            ticket_reference="ticket with spaces and unbounded context",
        )


def test_correlation_id_is_bounded_and_sanitized():
    assert _correlation_id("web:request-1") == "web:request-1"
    generated = _correlation_id("bad\nforged")
    assert generated != "bad\nforged"
    assert len(generated) <= 36


class _FakeConnection:
    def __init__(self):
        self.statements: list[str] = []

    async def __aenter__(self):
        return self

    async def __aexit__(self, exc_type, exc, traceback):
        return False

    async def run_sync(self, callback):
        # Schema creation itself is covered by database integration tests.
        # This unit test focuses on additive SQL issued during startup.
        return None

    async def execute(self, statement, *args, **kwargs):
        self.statements.append(str(statement))

    async def scalar(self, statement, *args, **kwargs):
        self.statements.append(str(statement))
        # This unit fixture models an already-migrated schema. Dedicated
        # PostgreSQL tests cover the first-start backfill path.
        return True


class _FakeEngine:
    def __init__(self, connection):
        self.connection = connection

    def begin(self):
        return self.connection


def test_startup_adds_admin_audit_columns_and_indexes(monkeypatch):
    connection = _FakeConnection()
    monkeypatch.setattr(db, "engine", _FakeEngine(connection))

    asyncio.run(db.create_all_tables())

    statements = "\n".join(connection.statements)
    for column in (
        "outcome", "target_type", "target_id", "correlation_id", "log_id",
        "actions", "description", "session_id", "ip_address", "timestamp", "device_used",
    ):
        assert f"ADD COLUMN IF NOT EXISTS {column}" in statements
    assert "ix_audit_events_created_at" in statements
    assert "ix_audit_events_action_created_at" in statements
    assert "ux_audit_events_log_id" in statements
    assert "CREATE TABLE IF NOT EXISTS lifelink_user_sessions" in statements
    assert "ix_lifelink_user_sessions_user_seen" in statements
    assert "CREATE TABLE IF NOT EXISTS lifelink_security_alerts" in statements
    assert "ux_lifelink_security_alerts_open_rule_user" in statements
    assert "CREATE TABLE IF NOT EXISTS lifelink_role_security_findings" in statements
    assert "ux_lifelink_role_security_findings_open_rule_role" in statements
    assert "ALTER TABLE lifelink_role_security_findings ENABLE ROW LEVEL SECURITY" in statements
    assert "CREATE TABLE IF NOT EXISTS lifelink_security_scanner_runs" in statements
    assert "ALTER TABLE lifelink_security_scanner_runs ENABLE ROW LEVEL SECURITY" in statements
    assert "REVOKE ALL ON TABLE lifelink_security_scanner_runs FROM PUBLIC" in statements
    assert "REVOKE ALL ON TABLE lifelink_security_scanner_runs FROM anon" in statements
    assert "REVOKE ALL ON TABLE lifelink_security_scanner_runs FROM authenticated" in statements


from app.admin_api import _safe_audit_metadata


def test_admin_audit_metadata_redacts_sensitive_fields_recursively():
    metadata = {
        "operation": "admin.user.update",
        "nested": {"email": "private@example.test", "authorization": "Bearer secret", "count": 2},
        "location": {"latitude": 14.0, "longitude": 121.0},
    }

    safe = _safe_audit_metadata(metadata)

    assert safe["operation"] == "admin.user.update"
    assert safe["nested"]["email"] == "[REDACTED]"
    assert safe["nested"]["authorization"] == "[REDACTED]"
    assert safe["nested"]["count"] == 2
    assert safe["location"] == "[REDACTED]"


def test_admin_audit_metadata_is_bounded():
    safe = _safe_audit_metadata({"items": list(range(60)), "details": "x" * 1200})

    assert len(safe["items"]) == 51
    assert safe["items"][-1] == "[TRUNCATED]"
    assert len(safe["details"]) == 1000

@pytest.mark.parametrize(
    ("method", "path", "payload"),
    [
        ("GET", "/v1/admin/me", None),
        ("GET", "/v1/admin/dashboard", None),
        ("GET", "/v1/admin/users", None),
        ("GET", "/v1/admin/audit", None),
        ("GET", "/v1/admin/sessions", None),
        ("GET", "/v1/admin/security/alerts", None),
        ("GET", "/v1/admin/security/role-integrity", None),
        ("GET", "/v1/admin/security/scanner", None),
        ("GET", "/v1/admin/security/notifications", None),
        ("GET", "/v1/admin/security/push/public-key", None),
        ("GET", "/v1/admin/security/push/deliveries", None),
        ("GET", "/v1/admin/security/push/subscriptions", None),
        ("PUT", "/v1/admin/security/push/subscription", {
            "endpoint": "https://fcm.googleapis.com/fcm/send/test-endpoint",
            "keys": {"p256dh": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "auth": "BBBBBBBBBBBBBBBB"},
        }),
        ("DELETE", "/v1/admin/security/push/subscriptions/" + "a" * 64, None),
        ("PATCH", "/v1/admin/security/alerts/00000000-0000-0000-0000-000000000001", {"status": "resolved"}),
        ("GET", "/v1/admin/errors", None),
        ("PATCH", "/v1/admin/users/another-user", {
            "role": "donor",
            "can_request": True,
            "can_donate": True,
        }),
    ],
)
def test_non_admin_is_denied_by_every_admin_endpoint(monkeypatch, method, path, payload):
    """Exercise the HTTP boundary, not just the authorization helper."""
    import httpx

    from app.db import get_db_session
    from app.main_postgres import app
    from app.security import get_active_postgres_principal, get_postgres_principal

    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")

    async def fake_session():
        yield FakeSession()

    app.dependency_overrides[get_db_session] = fake_session
    app.dependency_overrides[get_postgres_principal] = lambda: Principal(
        subject="regular-user", email="regular@example.test", email_verified=True
    )
    app.dependency_overrides[get_active_postgres_principal] = lambda: Principal(
        subject="regular-user", email="regular@example.test", email_verified=True
    )

    async def make_request():
        transport = httpx.ASGITransport(app=app, raise_app_exceptions=False)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
            if method == "PATCH":
                return await client.patch(path, json=payload)
            if method == "PUT":
                return await client.put(path, json=payload)
            if method == "DELETE":
                return await client.delete(path)
            return await client.get(path)

    try:
        response = asyncio.run(make_request())
        assert response.status_code == 403, f"{method} {path}: {response.text}"
    finally:
        app.dependency_overrides.clear()




@pytest.mark.parametrize(
    ("action", "expected"),
    [
        ("user.create", "ADD"),
        ("admin.user.update", "EDIT"),
        ("account.delete", "DELETE"),
        ("admin.dashboard.view", "OTHER"),
        ("admin.audit.read", "OTHER"),
    ],
)
def test_audit_action_kind_normalizes_crud_actions(action, expected):
    from app.admin_api import _audit_action_kind

    assert _audit_action_kind(action) == expected




def test_repeated_denied_admin_access_creates_deduplicated_alert(monkeypatch):
    monkeypatch.setenv("LIFELINK_IDS_03_THRESHOLD", "5")
    monkeypatch.setenv("LIFELINK_IDS_03_WINDOW_MINUTES", "1")
    monkeypatch.setattr(__import__("app.admin_api", fromlist=["ids_admin_cooldown_seconds"]), "ids_admin_cooldown_seconds", lambda: 600)
    from app.admin_api import _record_denied_admin_attempt

    session = FakeSession([5])
    request = _request_context()

    async def check():
        await _record_denied_admin_attempt(
            session,
            Principal(subject="regular-user", email_verified=True),
            request,
            rule_id="IDS-03",
            action="security.admin_access.denied",
            severity="high",
            threshold=5,
            summary="Repeated unauthorized admin access",
        )

    with pytest.raises(HTTPException) as error:
        asyncio.run(check())
    assert error.value.status_code == 429
    statements = "\n".join(session.statements)
    assert "INSERT INTO audit_events" in statements
    assert "INSERT INTO lifelink_security_alerts" in statements
    assert any(
        params.get("outcome") == "denied"
        for _statement, params in session.executed
    )
    assert "SELECT count(*) FROM audit_events" in session.scalar_statements[-1]
    assert session.scalar_parameters[-1]["window_seconds"] == 600


def test_rbac_manager_uses_separate_server_allowlist(monkeypatch):
    from app.admin_api import _configured_rbac_manager_ids, _require_rbac_manager

    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "ordinary-admin")
    monkeypatch.setenv("LIFELINK_RBAC_MANAGER_USER_IDS", "security-owner, security-backup")
    assert _configured_rbac_manager_ids() == {"security-owner", "security-backup"}

    with pytest.raises(HTTPException) as error:
        _require_rbac_manager(Principal(subject="ordinary-admin"))
    assert error.value.status_code == 403

    _require_rbac_manager(Principal(subject="security-owner"))


def test_rbac_manager_allowlist_defaults_to_empty(monkeypatch):
    from app.admin_api import _configured_rbac_manager_ids

    monkeypatch.delenv("LIFELINK_RBAC_MANAGER_USER_IDS", raising=False)
    assert _configured_rbac_manager_ids() == set()



def test_rbac_role_update_allows_explicit_revoke_all():
    from app.admin_api import AdminUserRolesUpdate

    payload = AdminUserRolesUpdate(role_keys=[])
    assert payload.role_keys == []


def test_rbac_role_update_limits_assignment_count():
    from pydantic import ValidationError

    from app.admin_api import AdminUserRolesUpdate

    with pytest.raises(ValidationError):
        AdminUserRolesUpdate(role_keys=[f"role-{index}" for index in range(9)])



def test_ordinary_admin_cannot_assign_roles_through_http(monkeypatch):
    import httpx

    from app.db import get_db_session
    from app.main_postgres import app
    from app.security import get_postgres_principal

    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "ordinary-admin")
    monkeypatch.delenv("LIFELINK_RBAC_MANAGER_USER_IDS", raising=False)

    async def fake_session():
        yield FakeSession([0, 2])

    app.dependency_overrides[get_db_session] = fake_session
    app.dependency_overrides[get_postgres_principal] = lambda: Principal(
        subject="ordinary-admin",
        email_verified=True,
        session_id="ordinary-admin-session",
        assurance_level="aal2",
    )
    from app.security import get_active_postgres_principal
    app.dependency_overrides[get_active_postgres_principal] = lambda: Principal(
        subject="ordinary-admin",
        email_verified=True,
        session_id="ordinary-admin-session",
        assurance_level="aal2",
    )

    async def make_request():
        transport = httpx.ASGITransport(app=app, raise_app_exceptions=False)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
            return await client.put(
                "/v1/admin/users/00000000-0000-0000-0000-000000000001/roles",
                json={"role_keys": ["admin"]},
            )

    try:
        response = asyncio.run(make_request())
        assert response.status_code == 403
        assert "RBAC manager" in response.json()["detail"]
    finally:
        app.dependency_overrides.clear()


def test_rbac_policy_rejects_roles_not_applicable_to_user(monkeypatch):
    from app.admin_api import _role_mismatch_reason
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "approved-admin")
    monkeypatch.setenv("LIFELINK_RBAC_MANAGER_USER_IDS", "security-owner")
    profile = {"can_request": True, "can_donate": False, "has_donor_profile": False}
    assert _role_mismatch_reason("requester", "regular-user", profile) is None
    assert _role_mismatch_reason("donor", "regular-user", profile) == "donor_capability_missing"
    assert _role_mismatch_reason("admin", "regular-user", profile) == "account_not_in_admin_allowlist"
    assert _role_mismatch_reason("admin", "approved-admin", profile) is None


def test_audit_action_kind_classifies_application_crud_verbs():
    from app.admin_api import _audit_action_kind
    assert _audit_action_kind("api.added.emergency_request") == "ADD"
    assert _audit_action_kind("api.updated.donor_profile") == "EDIT"
    assert _audit_action_kind("api.deleted.donor_profile") == "DELETE"
    assert _audit_action_kind("admin.dashboard.view") == "OTHER"



def test_api_activity_methods_map_to_crud_categories():
    from app.main_postgres import _operation_audit_kind
    assert _operation_audit_kind("POST") == ("ADD", "added")
    assert _operation_audit_kind("PUT") == ("EDIT", "updated")
    assert _operation_audit_kind("PATCH") == ("EDIT", "updated")
    assert _operation_audit_kind("DELETE") == ("DELETE", "deleted")
    assert _operation_audit_kind("GET") == ("OTHER", "viewed")


def test_admin_audit_query_explicitly_types_nullable_action_filter():
    from app.admin_api import admin_audit_logs

    class EmptyRows:
        def mappings(self):
            return self

        def all(self):
            return []

    class AuditQuerySession(FakeSession):
        async def execute(self, statement, params=None):
            sql = str(statement)
            self.statements.append(sql)
            if "FROM audit_events WHERE" in sql:
                assert params["action"] is None
                assert params["actor_id"] == "user-42"
                assert params["correlation_id"] is None
                assert params["log_id"] == "00000000-0000-4000-8000-000000000001"
                return EmptyRows()
            return None

    session = AuditQuerySession()

    async def check():
        await admin_audit_logs(
            request=_request_context(),
            session=session,
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
            limit=50,
            offset=0,
            action=None,
            actor_id="user-42",
            correlation_id=None,
            log_id="00000000-0000-4000-8000-000000000001",
            x_correlation_id=None,
        )

    asyncio.run(check())
    audit_query = next(statement for statement in session.statements if "FROM audit_events WHERE" in statement)
    assert "CAST(:action AS varchar) IS NULL" in audit_query
    assert "action = CAST(:action AS varchar)" in audit_query
    assert "CAST(:actor_id AS varchar) IS NULL" in audit_query
    assert "actor_id = CAST(:actor_id AS varchar)" in audit_query
    assert "CAST(:correlation_id AS varchar) IS NULL" in audit_query
    assert "correlation_id = CAST(:correlation_id AS varchar)" in audit_query
    assert "CAST(:log_id AS varchar) IS NULL" in audit_query
    assert "log_id::text = CAST(:log_id AS varchar)" in audit_query


@pytest.mark.parametrize(
    ("alert_status", "correlation_id"),
    [(None, None), ("open", "web:alert-123")],
)
def test_security_alert_query_explicitly_types_nullable_filters(monkeypatch, alert_status, correlation_id):
    from app import admin_api

    class EmptyRows:
        def mappings(self):
            return self

        def all(self):
            return []

    class AlertQuerySession(FakeSession):
        async def execute(self, statement, params=None):
            sql = str(statement)
            self.statements.append(sql)
            if "FROM lifelink_security_alerts" in sql:
                assert params["status"] == alert_status
                assert params["correlation_id"] == correlation_id
                return EmptyRows()
            return None

    async def no_rbac_scan(*args, **kwargs):
        return 0

    async def no_audit(*args, **kwargs):
        return None

    monkeypatch.setattr(admin_api, "_scan_rbac_discrepancies", no_rbac_scan)
    monkeypatch.setattr(admin_api, "_write_audit", no_audit)
    session = AlertQuerySession()

    async def check():
        response = await admin_api.admin_security_alerts(
            request=_request_context(),
            session=session,
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
            limit=50,
            offset=0,
            alert_status=alert_status,
            correlation_id=correlation_id,
            x_correlation_id="web:alerts-list",
        )
        assert response["items"] == []

    asyncio.run(check())
    alert_query = next(statement for statement in session.statements if "FROM lifelink_security_alerts" in statement)
    assert "CAST(:status AS varchar) IS NULL" in alert_query
    assert "status = CAST(:status AS varchar)" in alert_query
    assert "CAST(:correlation_id AS varchar) IS NULL" in alert_query
    assert "correlation_id = CAST(:correlation_id AS varchar)" in alert_query


@pytest.mark.parametrize("correlation_id", [None, "web:error-123"])
def test_admin_errors_query_explicitly_types_nullable_correlation_filter(monkeypatch, correlation_id):
    from app import admin_api

    class EmptyRows:
        def mappings(self):
            return self

        def all(self):
            return []

    class ErrorQuerySession(FakeSession):
        async def execute(self, statement, params=None):
            sql = str(statement)
            self.statements.append(sql)
            if "FROM audit_events WHERE (action LIKE 'error.%'" in sql:
                assert params["correlation_id"] == correlation_id
                return EmptyRows()
            return None

    async def no_audit(*args, **kwargs):
        return None

    monkeypatch.setattr(admin_api, "_write_audit", no_audit)
    session = ErrorQuerySession()

    async def check():
        response = await admin_api.admin_errors(
            request=_request_context(),
            session=session,
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
            limit=50,
            offset=0,
            correlation_id=correlation_id,
        )
        assert response["items"] == []

    asyncio.run(check())
    error_query = next(
        statement for statement in session.statements
        if "FROM audit_events WHERE (action LIKE 'error.%'" in statement
    )
    assert "CAST(:correlation_id AS varchar) IS NULL" in error_query
    assert "correlation_id = CAST(:correlation_id AS varchar)" in error_query


@pytest.mark.parametrize("correlation_id", [None, "web:session-123"])
def test_admin_sessions_query_exposes_and_filters_related_correlation(monkeypatch, correlation_id):
    from app import admin_api

    class EmptyRows:
        def mappings(self):
            return self

        def all(self):
            return []

    class SessionQuerySession(FakeSession):
        async def execute(self, statement, params=None):
            sql = str(statement)
            self.statements.append(sql)
            if "FROM lifelink_user_sessions s" in sql:
                assert params["correlation_id"] == correlation_id
                return EmptyRows()
            return None

    async def no_audit(*args, **kwargs):
        return None

    monkeypatch.setattr(admin_api, "_write_audit", no_audit)
    session = SessionQuerySession()

    async def check():
        response = await admin_api.admin_list_sessions(
            request=_request_context(),
            session=session,
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
            limit=50,
            offset=0,
            correlation_id=correlation_id,
            x_correlation_id="web:sessions-list",
        )
        assert response["items"] == []

    asyncio.run(check())
    query = next(statement for statement in session.statements if "FROM lifelink_user_sessions s" in statement)
    assert "COALESCE(matched.correlation_id, latest.correlation_id) AS last_correlation_id" in query
    assert "LEFT JOIN LATERAL" in query
    assert "CAST(:correlation_id AS varchar) IS NULL" in query
    assert "ae.correlation_id = CAST(:correlation_id AS varchar)" in query
    assert "ae.target_type = 'user_session'" in query
    assert "ae.target_id = CAST(s.session_id AS varchar)" in query
    assert "ae.session_id = s.session_id" in query
    assert "matched.correlation_id IS NOT NULL" in query
    assert "COALESCE(matched.correlation_id, latest.correlation_id)" in query


def test_security_alert_status_change_audit_uses_request_correlation(monkeypatch):
    from app import admin_api

    class UpdatedRow:
        def mappings(self):
            return self

        def first(self):
            return {"id": "00000000-0000-0000-0000-000000000001", "rule_id": "IDS-03", "status": "resolved"}

    class AlertUpdateSession(FakeSession):
        async def execute(self, statement, params=None):
            self.statements.append(str(statement))
            return UpdatedRow()

    recorded = {}

    async def capture_audit(*args, **kwargs):
        recorded.update(kwargs)

    monkeypatch.setattr(admin_api, "_write_audit", capture_audit)
    session = AlertUpdateSession()

    async def check():
        response = await admin_api.admin_update_security_alert(
            alert_id="00000000-0000-0000-0000-000000000001",
            payload=admin_api.AdminAlertUpdate(status="resolved", reason="Reviewed and resolved after incident containment."),
            request=_request_context(),
            session=session,
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
            x_correlation_id="web:alert-close",
        )
        assert response == {"id": "00000000-0000-0000-0000-000000000001", "rule_id": "IDS-03", "status": "resolved"}

    asyncio.run(check())
    assert recorded["correlation_id"] == "web:alert-close"
    assert recorded["target_id"] == "00000000-0000-0000-0000-000000000001"

def test_security_alert_reads_do_not_trigger_rbac_scans(monkeypatch):
    """Alert retrieval is read-only; the independent lifespan task owns detection."""
    from app.admin_api import admin_security_alerts

    class EmptyRows:
        def mappings(self):
            return self

        def all(self):
            return []

    class Session:
        async def execute(self, statement, params=None):
            return EmptyRows()

        async def scalar(self, statement, params=None):
            return 0

        async def commit(self):
            return None

    scan_calls = 0

    async def scan(session, principal, request):
        nonlocal scan_calls
        scan_calls += 1
        return 0

    audit_filter_flags = []

    async def write_audit(*args, **kwargs):
        audit_filter_flags.append(kwargs["metadata"]["correlation_filtered"])

    monkeypatch.setattr("app.admin_api._scan_rbac_discrepancies", scan)
    monkeypatch.setattr("app.admin_api._write_audit", write_audit)

    async def check():
        request = _request_context()
        principal = Principal(subject="admin-1", session_id="admin-session")
        filtered = await admin_security_alerts(
            request=request,
            session=Session(),
            principal=principal,
            limit=50,
            offset=0,
            alert_status=None,
            correlation_id="previous-alert-correlation",
            rule_id=None,
            severity=None,
            x_correlation_id="filter-request-correlation",
        )
        assert filtered["items"] == []
        assert scan_calls == 0
        assert audit_filter_flags == [True]

        # An explicitly empty filter also remains read-only.
        empty_filtered = await admin_security_alerts(
            request=request,
            session=Session(),
            principal=principal,
            limit=50,
            offset=0,
            alert_status=None,
            correlation_id="",
            rule_id=None,
            severity=None,
            x_correlation_id="empty-filter-request-correlation",
        )
        assert empty_filtered["items"] == []
        assert scan_calls == 0
        assert audit_filter_flags == [True, True]

        await admin_security_alerts(
            request=request,
            session=Session(),
            principal=principal,
            limit=50,
            offset=0,
            alert_status=None,
            correlation_id=None,
            rule_id=None,
            severity=None,
            x_correlation_id="unfiltered-request-correlation",
        )
        assert scan_calls == 0
        assert audit_filter_flags == [True, True, False]

    asyncio.run(check())


@pytest.mark.parametrize(
    ("include_aal", "aal_claim", "expected"),
    [
        (False, None, "aal1"),
        (True, None, "unknown"),
        (True, "aal1", "aal1"),
        (True, "aal2", "aal2"),
        (True, "aal3", "unknown"),
        (True, "", "unknown"),
        (True, False, "unknown"),
        (True, 2, "unknown"),
    ],
)
def test_verified_supabase_principal_preserves_authenticator_assurance(
    monkeypatch, include_aal, aal_claim, expected
):
    """Preserve only recognized Supabase AAL values; absent AAL is AAL1."""
    from app import security

    monkeypatch.setenv("SUPABASE_URL", "https://example.supabase.co")
    monkeypatch.setattr(
        security,
        "_jwks_client",
        lambda: SimpleNamespace(
            get_signing_key_from_jwt=lambda token: SimpleNamespace(key="test-signing-key")
        ),
    )
    claims = {
        "sub": "admin-1",
        "email": "admin@example.test",
        "email_verified": True,
        "session_id": "session-1",
        "exp": 2_000_000_000,
        "iat": 1_900_000_000,
        "iss": "https://example.supabase.co/auth/v1",
        "aud": "authenticated",
    }
    if include_aal:
        claims["aal"] = aal_claim
    monkeypatch.setattr(security.jwt, "decode", lambda *args, **kwargs: claims)

    principal = security._verify_supabase_token("signed-test-token")

    assert principal.assurance_level == expected


def test_background_rbac_finding_uses_system_actor_without_request_context():
    from app.admin_api import _record_rbac_mismatch

    class CaptureSession(FakeSession):
        def __init__(self):
            super().__init__()
            self.executed = []

        async def execute(self, statement, params=None):
            self.executed.append((str(statement), params or {}))
            return await super().execute(statement, params)

    session = CaptureSession()
    session.scalar_values = [None]
    principal = Principal(subject="system:rbac-scanner", email_verified=True)

    asyncio.run(
        _record_rbac_mismatch(
            session,
            principal,
            None,
            "00000000-0000-0000-0000-000000000001",
            "donor",
            "donor_capability_missing",
        )
    )

    audit_insert = next(statement for statement in session.statements if "INSERT INTO audit_events" in statement)
    assert "(id, log_id, actor_id, action, actions, description, session_id" in audit_insert
    alert_insert = next(statement for statement in session.statements if "INSERT INTO lifelink_security_alerts" in statement)
    audit_params = next(params for statement, params in session.executed if "INSERT INTO audit_events" in statement)
    assert audit_params["actor_id"] == "system:rbac-scanner"
    assert audit_params["session_id"] is None
    assert "lifelink_security_alerts.evidence->'role_mismatches'->>:role_key" in alert_insert
    assert "IS DISTINCT FROM :reason THEN 1 ELSE 0 END" in alert_insert
    assert "jsonb_build_object(:role_key, :reason)" in alert_insert
    assert "'{response_history}'" in alert_insert


def test_rbac_alert_occurrences_do_not_increase_for_identical_evidence():
    from app.admin_api import _record_rbac_mismatch

    session = FakeSession()
    principal = Principal(subject="system:rbac-scanner", email_verified=True)

    asyncio.run(
        _record_rbac_mismatch(
            session,
            principal,
            None,
            "00000000-0000-0000-0000-000000000001",
            "donor",
            "donor_capability_missing",
        )
    )

    alert_insert = next(statement for statement in session.statements if "INSERT INTO lifelink_security_alerts" in statement)
    assert "IS DISTINCT FROM :reason" in alert_insert
    assert "ELSE 0 END" in alert_insert


def test_rbac_scanner_runs_without_http_request_context():
    from app.admin_api import _scan_rbac_discrepancies

    class Rows:
        def __init__(self, rows):
            self.rows = rows

        def mappings(self):
            return self

        def all(self):
            return self.rows

    class ScanSession(FakeSession):
        async def execute(self, statement, params=None):
            sql = str(statement)
            self.statements.append(sql)
            if "FROM lifelink_roles r" in sql:
                return Rows([
                    {"role_key": "requester", "permissions": []},
                    {"role_key": "donor", "permissions": []},
                    {"role_key": "admin", "permissions": ["dashboard.read", "users.read", "users.update", "users.suspend", "requests.read", "operations.read", "audit.read", "security.alerts.read", "security.alerts.manage", "security.sessions.read", "security.sessions.revoke", "roles.read", "reports.read", "security.mfa.recovery.approve"]},
                ])
            return Rows([])

    session = ScanSession()
    principal = Principal(subject="system:rbac-scanner", email_verified=True)

    findings = asyncio.run(_scan_rbac_discrepancies(session, principal, None))

    assert findings == 0
    assert any("FROM lifelink_user_roles ur" in statement for statement in session.statements)

def test_rbac_permission_policy_has_exactly_three_product_roles():
    from app.admin_api import RBAC_APPROVED_PERMISSION_MATRIX, _rbac_permission_mismatch

    assert set(RBAC_APPROVED_PERMISSION_MATRIX) == {"requester", "donor", "admin"}
    assert _rbac_permission_mismatch("requester", set()) == ([], [])
    assert _rbac_permission_mismatch("donor", set()) == ([], [])
    admin_grants = RBAC_APPROVED_PERMISSION_MATRIX["admin"]
    assert "users.read" in admin_grants
    assert "security.alerts.manage" in admin_grants
    assert "audit.read" in admin_grants
    assert "permissions.manage" not in admin_grants
    assert "settings.update" not in admin_grants
    assert _rbac_permission_mismatch("admin", set(admin_grants)) == ([], [])
    assert _rbac_permission_mismatch("admin", set(admin_grants) | {"unexpected.permission"}) == ([], ["unexpected.permission"])
    assert _rbac_permission_mismatch("security_admin", set()) is None


def test_role_policy_integrity_accepts_exactly_three_roles():
    from app.admin_api import RBAC_APPROVED_PERMISSION_MATRIX, _scan_rbac_role_policy_integrity

    expected = sorted(RBAC_APPROVED_PERMISSION_MATRIX["admin"])

    class Rows:
        def mappings(self):
            return self

        def all(self):
            return [
                {"role_key": "requester", "permissions": []},
                {"role_key": "donor", "permissions": []},
                {"role_key": "admin", "permissions": expected},
            ]

    class Session:
        def __init__(self):
            self.statements = []

        async def execute(self, statement, params=None):
            self.statements.append((str(statement), params or {}))
            return Rows()

    session = Session()
    principal = Principal(subject="system:rbac-scanner", email_verified=True)
    findings = asyncio.run(_scan_rbac_role_policy_integrity(session, principal, None))

    assert findings == 0
    assert "FROM lifelink_roles r" in session.statements[0][0]
    assert "lifelink_user_roles" not in session.statements[0][0]
    assert not any("INSERT INTO lifelink_role_security_findings" in sql for sql, _ in session.statements)


def test_role_policy_integrity_detects_missing_admin_role_definition():
    from app.admin_api import _scan_rbac_role_policy_integrity

    class Rows:
        def mappings(self):
            return self

        def all(self):
            return [
                {"role_key": "requester", "permissions": []},
                {"role_key": "donor", "permissions": []},
            ]

    class Session:
        def __init__(self):
            self.statements = []

        async def execute(self, statement, params=None):
            self.statements.append((str(statement), params or {}))
            return Rows()

        async def scalar(self, statement, params=None):
            return None

    session = Session()
    principal = Principal(subject="system:rbac-scanner", email_verified=True)
    findings = asyncio.run(_scan_rbac_role_policy_integrity(session, principal, None))

    assert findings == 1
    inserts = [(sql, params) for sql, params in session.statements if "INSERT INTO lifelink_role_security_findings" in sql]
    assert len(inserts) == 1
    assert inserts[0][1]["role_key"] == "admin"
    assert '"role_definition_missing": true' in inserts[0][1]["evidence"]


def test_role_policy_integrity_detects_unapproved_role_definition():
    from app.admin_api import RBAC_APPROVED_PERMISSION_MATRIX, _scan_rbac_role_policy_integrity

    class Rows:
        def mappings(self):
            return self

        def all(self):
            return [
                {"role_key": "requester", "permissions": []},
                {"role_key": "donor", "permissions": []},
                {"role_key": "admin", "permissions": sorted(RBAC_APPROVED_PERMISSION_MATRIX["admin"])},
                {"role_key": "auditor", "permissions": ["audit.read"]},
            ]

    class Session:
        def __init__(self):
            self.statements = []

        async def execute(self, statement, params=None):
            self.statements.append((str(statement), params or {}))
            return Rows()

        async def scalar(self, statement, params=None):
            return None

    session = Session()
    principal = Principal(subject="system:rbac-scanner", email_verified=True)
    findings = asyncio.run(_scan_rbac_role_policy_integrity(session, principal, None))

    assert findings == 1
    inserts = [(sql, params) for sql, params in session.statements if "INSERT INTO lifelink_role_security_findings" in sql]
    assert len(inserts) == 1
    assert inserts[0][1]["role_key"] == "auditor"
    assert '"role_definition_unapproved": true' in inserts[0][1]["evidence"]


def test_admin_permission_guard_defaults_to_legacy_compatible_observe_mode(monkeypatch):
    from app import admin_api

    require_admin_permission = admin_api.require_admin_permission

    monkeypatch.delenv("LIFELINK_RBAC_ENFORCEMENT_MODE", raising=False)
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")
    session = FakeSession([0, 2])

    async def check():
        request = _request_context()
        principal = Principal(
            subject="admin-1", email_verified=True, session_id="session-1", assurance_level="aal2"
        )
        await admin_api.require_admin(request=request, principal=principal, session=session)
        principal = await require_admin_permission("users.read")(
            request=request, principal=principal, session=session
        )
        assert principal.subject == "admin-1"

    asyncio.run(check())
    assert len(session.scalar_statements) == 2
    assert all("lifelink_user_roles" not in statement for statement in session.scalar_statements)


def test_admin_permission_guard_enforces_exact_active_role_permission(monkeypatch):
    from app import admin_api

    require_admin_permission = admin_api.require_admin_permission
    monkeypatch.setenv("LIFELINK_RBAC_ENFORCEMENT_MODE", " enforce ")
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")
    session = FakeSession([0, 2, 1])

    async def check():
        request = _request_context()
        principal = Principal(
            subject="admin-1", email_verified=True, session_id="session-1", assurance_level="aal2"
        )
        await admin_api.require_admin(request=request, principal=principal, session=session)
        principal = await require_admin_permission("users.read")(
            request=request, principal=principal, session=session
        )
        assert principal.subject == "admin-1"

    asyncio.run(check())
    permission_query = session.scalar_statements[-1]
    assert "FROM lifelink_user_roles ur" in permission_query
    assert "LEFT JOIN lifelink_role_permissions rp" in permission_query
    assert "LEFT JOIN lifelink_permissions p" in permission_query
    assert "p.permission_key = :permission_key" in permission_query
    assert "ur.expires_at > statement_timestamp()" in permission_query


def test_admin_permission_guard_denies_missing_permission_and_records_ids08(monkeypatch):
    from app import admin_api

    monkeypatch.setenv("LIFELINK_RBAC_ENFORCEMENT_MODE", "enforce")
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")
    recorded = {}

    async def capture_denial(session, principal, request, **kwargs):
        recorded.update(kwargs)

    monkeypatch.setattr(admin_api, "_record_denied_admin_attempt", capture_denial)
    session = FakeSession([0, 2, 0])

    async def check():
        request = _request_context()
        principal = Principal(
            subject="admin-1", email_verified=True, session_id="session-1", assurance_level="aal2"
        )
        await admin_api.require_admin(request=request, principal=principal, session=session)
        with pytest.raises(HTTPException) as error:
            await admin_api.require_admin_permission("security.sessions.revoke")(
                request=request, principal=principal, session=session
            )
        assert error.value.status_code == 403
        assert "does not grant" in error.value.detail

    asyncio.run(check())
    assert recorded["rule_id"] == "IDS-08"
    assert recorded["action"] == "security.admin_permission.denied"
    assert recorded["severity"] == "medium"


def test_admin_permission_guard_fails_closed_on_invalid_mode(monkeypatch):
    from app import admin_api

    require_admin_permission = admin_api.require_admin_permission

    monkeypatch.setenv("LIFELINK_RBAC_ENFORCEMENT_MODE", "typo")
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")

    async def check():
        request = _request_context()
        principal = Principal(
            subject="admin-1", email_verified=True, session_id="session-1", assurance_level="aal2"
        )
        session = FakeSession([0, 2])
        await admin_api.require_admin(request=request, principal=principal, session=session)
        with pytest.raises(HTTPException) as error:
            await require_admin_permission("audit.read")(
                request=request, principal=principal, session=session
            )
        assert error.value.status_code == 503

    asyncio.run(check())



def test_admin_scanner_health_returns_persisted_status_without_error_details(monkeypatch):
    from app import admin_api
    monkeypatch.setenv("LIFELINK_RBAC_SCAN_SECONDS", "inf")

    class Rows:
        def mappings(self):
            return self

        def first(self):
            return {
                "scanner_key": "rbac",
                "status": "failed",
                "last_findings": 3,
                "last_duration_ms": 121,
                "consecutive_failures": 2,
                "last_error_code": "scan_failed",
                "running_age_seconds": None,
                "success_age_seconds": None,
            }

    class Session(FakeSession):
        async def execute(self, statement, params=None):
            self.statements.append(str(statement))
            return Rows()

    async def no_audit(*args, **kwargs):
        return None

    monkeypatch.setattr(admin_api, "_write_audit", no_audit)
    session = Session()

    async def check():
        result = await admin_api.admin_security_scanner_health(
            request=_request_context(),
            session=session,
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
        )
        assert result["status"] == "failed"
        assert result["last_findings"] == 3
        assert result["last_duration_ms"] == 121
        assert result["scan_interval_seconds"] == 300
        assert result["consecutive_failures"] == 2
        assert result["last_error_code"] == "scan_failed"
        assert result["running_age_seconds"] is None
        assert result["success_age_seconds"] is None
        assert "clock_timestamp() - last_started_at" in session.statements[0]
        assert "clock_timestamp() - last_succeeded_at" in session.statements[0]
        assert "exception" not in result
        assert "SELECT scanner_key, status" in session.statements[0]

    asyncio.run(check())


def test_admin_scanner_health_reports_never_run_when_no_status_exists(monkeypatch):
    monkeypatch.delenv("LIFELINK_RBAC_SCAN_SECONDS", raising=False)
    from app import admin_api

    class Rows:
        def mappings(self):
            return self

        def first(self):
            return None

    class Session(FakeSession):
        async def execute(self, statement, params=None):
            self.statements.append(str(statement))
            return Rows()

    async def no_audit(*args, **kwargs):
        return None

    monkeypatch.setattr(admin_api, "_write_audit", no_audit)

    async def check():
        result = await admin_api.admin_security_scanner_health(
            request=_request_context(),
            session=Session(),
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
        )
        assert result == {
            "scanner_key": "rbac", "status": "never_run", "last_findings": 0,
            "consecutive_failures": 0, "last_error_code": None,
            "running_age_seconds": None, "success_age_seconds": None,
            "scan_interval_seconds": 300,
        }

    asyncio.run(check())



def test_admin_routes_declare_the_expected_permission_matrix():
    from app.admin_api import router

    expected = {
        ("GET", "/v1/admin/me"): "dashboard.read",
        ("GET", "/v1/admin/dashboard"): "dashboard.read",
        ("GET", "/v1/admin/users"): "users.read",
        ("PATCH", "/v1/admin/users/{user_id}"): "users.update",
        ("GET", "/v1/admin/security/role-integrity"): "audit.read",
        ("GET", "/v1/admin/security/scanner"): "security.alerts.read",
        ("GET", "/v1/admin/security/notifications"): "security.alerts.read",
        ("GET", "/v1/admin/security/alerts"): "security.alerts.read",
        ("PATCH", "/v1/admin/security/alerts/{alert_id}"): "security.alerts.manage",
        ("GET", "/v1/admin/sessions"): "security.sessions.read",
        ("POST", "/v1/admin/sessions/{session_id}/revoke"): "security.sessions.revoke",
        ("GET", "/v1/admin/audit"): "audit.read",
        ("GET", "/v1/admin/errors"): "audit.read",
        ("GET", "/v1/admin/roles"): "roles.read",
        ("GET", "/v1/admin/users/{user_id}/roles"): "roles.read",
    }
    actual = {}
    for route in router.routes:
        route_keys = {(method, route.path) for method in getattr(route, "methods", set())}
        for route_key in route_keys.intersection(expected):
            guard = next(
                dependency.call for dependency in route.dependant.dependencies
                if dependency.call.__name__ == "require_admin"
            )
            actual[route_key] = getattr(guard, "permission_key", None)
    assert actual == expected



def test_admin_security_notification_feed_returns_only_safe_event_metadata(monkeypatch):
    from datetime import datetime, timezone

    from app import admin_api

    event_time = datetime(2026, 11, 27, 13, 0, tzinfo=timezone.utc)

    class Rows:
        def mappings(self):
            return self

        def all(self):
            return [{
                "id": "00000000-0000-0000-0000-000000000001",
                "rule_id": "IDS-03",
                "severity": "high",
                "created_at": event_time,
                "source": "alert",
            }]

    class Session(FakeSession):
        async def execute(self, statement, params=None):
            self.statements.append(str(statement))
            return Rows()

    async def no_audit(*args, **kwargs):
        return None

    monkeypatch.setattr(admin_api, "_write_audit", no_audit)
    session = Session()

    async def check():
        result = await admin_api.admin_security_notifications(
            request=_request_context(),
            after=datetime(2026, 11, 27, 12, 59, tzinfo=timezone.utc),
            after_id="00000000-0000-0000-0000-000000000000",
            limit=25,
            session=session,
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
        )
        assert result["items"] == [{
            "id": "00000000-0000-0000-0000-000000000001",
            "rule_id": "IDS-03",
            "severity": "high",
            "created_at": event_time,
            "source": "alert",
        }]
        assert result["cursor"] == {
            "created_at": event_time, "id": "00000000-0000-0000-0000-000000000001"
        }
        assert "lifelink_security_alerts" in session.statements[0]
        assert "lifelink_role_security_findings" in session.statements[0]
        assert "evidence" not in result["items"][0]
        assert "summary" not in result["items"][0]

    asyncio.run(check())



def test_admin_security_notification_feed_uses_server_time_when_cursor_is_omitted():
    from datetime import datetime, timezone
    from uuid import UUID

    from app import admin_api

    database_now = datetime(2026, 11, 28, 3, 45, tzinfo=timezone.utc)

    class Rows:
        def mappings(self):
            return self

        def all(self):
            return []

    class Session(FakeSession):
        def __init__(self):
            super().__init__()
            self.parameters = []

        async def scalar(self, statement, params=None):
            self.scalar_statements.append(str(statement))
            self.scalar_parameters.append(params or {})
            return database_now

        async def execute(self, statement, params=None):
            self.statements.append(str(statement))
            self.parameters.append(params or {})
            return Rows()

    session = Session()

    async def check():
        result = await admin_api.admin_security_notifications(
            request=_request_context(),
            after=None,
            after_id=UUID(int=0),
            limit=25,
            session=session,
            principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
        )
        assert result["cursor"] == {"created_at": database_now, "id": str(UUID(int=0))}
        assert session.scalar_statements == ["SELECT clock_timestamp()"]
        assert session.parameters[0]["after"] == database_now

    asyncio.run(check())


def test_admin_security_notification_feed_rejects_timezone_naive_cursor():
    from datetime import datetime

    from app import admin_api

    async def check():
        with pytest.raises(HTTPException) as error:
            await admin_api.admin_security_notifications(
                request=_request_context(),
                after=datetime(2026, 11, 27, 13, 0),
                after_id="00000000-0000-0000-0000-000000000000",
                limit=25,
                session=FakeSession(),
                principal=Principal(subject="admin-1", email_verified=True, session_id="session-1"),
            )
        assert error.value.status_code == 422

    asyncio.run(check())


def test_admin_permission_enforcement_uses_single_admin_product_role(monkeypatch):
    from app import admin_api

    monkeypatch.setenv("LIFELINK_RBAC_ENFORCEMENT_MODE", "enforce")
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")
    session = FakeSession([0, 2, 1])

    async def check():
        request = _request_context()
        principal = Principal(
            subject="admin-1", email_verified=True, session_id="session-1", assurance_level="aal2"
        )
        await admin_api.require_admin(request=request, principal=principal, session=session)
        principal = await admin_api.require_admin_permission("security.alerts.read")(
            request=request, principal=principal, session=session
        )
        assert principal.subject == "admin-1"

    asyncio.run(check())
    query = session.scalar_statements[-1]
    assert "r.role_key = 'admin'" in query
    assert "p.permission_key = :permission_key" in query
    assert "super_admin" not in query


def test_admin_permission_is_denied_without_an_active_admin_role_grant(monkeypatch):
    from app import admin_api

    monkeypatch.setenv("LIFELINK_RBAC_ENFORCEMENT_MODE", "enforce")
    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "admin-1")
    session = FakeSession([0, 2, 0])
    recorded = {}

    async def capture_denial(session, principal, request, **kwargs):
        recorded.update(kwargs)

    monkeypatch.setattr(admin_api, "_record_denied_admin_attempt", capture_denial)

    async def check():
        request = _request_context()
        principal = Principal(
            subject="admin-1", email_verified=True, session_id="session-1", assurance_level="aal2"
        )
        await admin_api.require_admin(request=request, principal=principal, session=session)
        with pytest.raises(HTTPException) as error:
            await admin_api.require_admin_permission("security.alerts.read")(
                request=request, principal=principal, session=session
            )
        assert error.value.status_code == 403

    asyncio.run(check())
    assert "r.role_key = 'admin'" in session.scalar_statements[-1]
    assert "is_rbac_manager" not in session.scalar_statements[-1]
    assert recorded["rule_id"] == "IDS-08"


def test_admin_user_inventory_includes_auth_accounts_and_effective_rbac_permissions():
    from datetime import datetime, timezone

    from app.admin_api import admin_list_users

    class Rows:
        def mappings(self):
            return self

        def all(self):
            return [{
                "user_id": "user-1",
                "email": "user@example.test",
                "account_state": "active",
                "email_confirmed": True,
                "is_anonymous": False,
                "role": "requester",
                "display_name": None,
                "can_request": True,
                "can_donate": False,
                "created_at": datetime(2026, 1, 1, tzinfo=timezone.utc),
                "has_profile": True,
                "rbac_roles": ["requester"],
                "rbac_permissions": [],
            }]

    class UserInventorySession(FakeSession):
        async def execute(self, statement, params=None):
            sql = str(statement)
            self.statements.append(sql)
            if "FROM auth.users u" in sql:
                return Rows()
            return None

    session = UserInventorySession([42])

    async def check():
        result = await admin_list_users(
            request=_request_context(),
            session=session,
            principal=Principal(subject="admin-1", email_verified=True),
            limit=25,
            offset=0,
            x_correlation_id=None,
        )
        assert result["total"] == 42
        assert result["items"][0]["user_id"] == "user-1"
        assert result["items"][0]["account_state"] == "active"
        assert result["items"][0]["email_confirmed"] is True
        assert result["items"][0]["is_anonymous"] is False
        assert result["items"][0]["has_profile"] is True
        assert result["items"][0]["rbac_roles"] == ["requester"]
        assert result["items"][0]["rbac_permissions"] == []
        query = next(sql for sql in session.statements if "FROM auth.users u" in sql)
        assert "LEFT JOIN lifelink_profiles" in query
        assert "LEFT JOIN lifelink_user_roles" in query
        assert "LEFT JOIN lifelink_role_permissions" in query
        assert "to_jsonb(u) ? 'deleted_at'" in query
        assert "to_jsonb(u) ? 'banned_until'" in query
        assert "to_jsonb(u) ? 'email_confirmed_at'" in query
        assert "to_jsonb(u) ? 'is_anonymous'" in query
        assert "THEN 'unknown' WHEN" in query
        assert "ur.expires_at > statement_timestamp()" in query
        assert "array_agg(DISTINCT perm.permission_key" in query

    asyncio.run(check())




def test_admin_user_inventory_hides_rbac_assignments_without_roles_read_in_enforce_mode(monkeypatch):
    from datetime import datetime, timezone

    from app import admin_api

    monkeypatch.setenv("LIFELINK_RBAC_ENFORCEMENT_MODE", "enforce")

    class Rows:
        def mappings(self):
            return self

        def all(self):
            return [{
                "user_id": "user-1",
                "email": "user@example.test",
                "account_state": "active",
                "email_confirmed": True,
                "is_anonymous": False,
                "role": "requester",
                "display_name": None,
                "can_request": True,
                "can_donate": False,
                "created_at": datetime(2026, 1, 1, tzinfo=timezone.utc),
                "has_profile": True,
                "rbac_roles": ["requester"],
                "rbac_permissions": ["requests.read"],
            }]

    class UserInventorySession(FakeSession):
        async def execute(self, statement, params=None):
            sql = str(statement)
            self.statements.append(sql)
            if "FROM auth.users u" in sql:
                return Rows()
            return None

    session = UserInventorySession([42, False])

    async def check():
        result = await admin_api.admin_list_users(
            request=_request_context(),
            session=session,
            principal=Principal(subject="admin-1", email_verified=True),
            limit=25,
            offset=0,
            x_correlation_id=None,
        )
        assert result["total"] == 42
        assert "rbac_roles" not in result["items"][0]
        assert "rbac_permissions" not in result["items"][0]
        assert "p.permission_key = 'roles.read'" in session.scalar_statements[-1]

    asyncio.run(check())



def test_rbac_discrepancy_scan_uses_statement_time_for_active_assignments(monkeypatch):
    from app import admin_api

    async def no_role_policy_scan(*args, **kwargs):
        return 0

    monkeypatch.setattr(admin_api, "_scan_rbac_role_policy_integrity", no_role_policy_scan)

    class Rows:
        def mappings(self):
            return self

        def all(self):
            return []

    class Session:
        def __init__(self):
            self.statements = []

        async def execute(self, statement, params=None):
            self.statements.append(str(statement))
            return Rows()

    session = Session()
    principal = Principal(subject="system:rbac-scanner", email_verified=True)

    count = asyncio.run(admin_api._scan_rbac_discrepancies(session, principal, None))

    assert count == 0
    assignment_query = next(
        statement for statement in session.statements
        if "FROM lifelink_user_roles ur" in statement
    )
    assert "ur.expires_at > statement_timestamp()" in assignment_query
    assert "ur.expires_at > now()" not in assignment_query



def test_rbac_role_policy_integrity_flags_unapproved_unassigned_role():
    from app.admin_api import RBAC_APPROVED_PERMISSION_MATRIX, _scan_rbac_role_policy_integrity

    class Rows:
        def __init__(self, values):
            self.values = values

        def mappings(self):
            return self

        def all(self):
            return self.values

        def first(self):
            return self.values[0] if self.values else None

    class CaptureSession:
        def __init__(self):
            self.calls = []

        async def execute(self, statement, params=None):
            sql = str(statement)
            values = params or {}
            self.calls.append((sql, values))
            if "FROM lifelink_roles r" in sql:
                roles = [
                    {"role_key": key, "permissions": sorted(permissions)}
                    for key, permissions in RBAC_APPROVED_PERMISSION_MATRIX.items()
                ]
                roles.append({"role_key": "legacy_admin", "permissions": ["users.read"]})
                return Rows(roles)
            if "SELECT role_key FROM lifelink_role_security_findings" in sql:
                return Rows([])
            return Rows([])

        async def scalar(self, statement, params=None):
            return None

    session = CaptureSession()
    principal = Principal(subject="system:rbac-scanner", email_verified=True)

    findings = asyncio.run(_scan_rbac_role_policy_integrity(session, principal, None))

    assert findings == 1
    insert = next(
        (sql, params)
        for sql, params in session.calls
        if "INSERT INTO lifelink_role_security_findings" in sql
    )
    assert insert[1]["role_key"] == "legacy_admin"
    assert '"role_definition_unapproved": true' in insert[1]["evidence"]


def test_rbac_role_policy_integrity_resolves_removed_unapproved_role():
    from app.admin_api import RBAC_APPROVED_PERMISSION_MATRIX, _scan_rbac_role_policy_integrity

    class Rows:
        def __init__(self, values):
            self.values = values

        def mappings(self):
            return self

        def all(self):
            return self.values

    class CaptureSession:
        def __init__(self):
            self.calls = []

        async def execute(self, statement, params=None):
            sql = str(statement)
            values = params or {}
            self.calls.append((sql, values))
            if "FROM lifelink_roles r" in sql:
                roles = [
                    {"role_key": key, "permissions": sorted(permissions)}
                    for key, permissions in RBAC_APPROVED_PERMISSION_MATRIX.items()
                ]
                return Rows(roles)
            if "SELECT role_key FROM lifelink_role_security_findings" in sql:
                return Rows([{"role_key": "legacy_admin"}])
            return Rows([])

    session = CaptureSession()
    principal = Principal(subject="system:rbac-scanner", email_verified=True)

    findings = asyncio.run(_scan_rbac_role_policy_integrity(session, principal, None))

    assert findings == 0
    assert any(
        "UPDATE lifelink_role_security_findings SET status = 'resolved'" in sql
        and params["role_key"] == "legacy_admin"
        for sql, params in session.calls
    )


def test_admin_web_push_endpoint_allowlist_rejects_arbitrary_hosts():
    from app.admin_api import _supported_push_endpoint

    assert _supported_push_endpoint("https://fcm.googleapis.com/fcm/send/example")
    assert _supported_push_endpoint("https://updates.push.services.mozilla.com/wpush/v2/example")
    assert not _supported_push_endpoint("http://fcm.googleapis.com/fcm/send/example")
    assert not _supported_push_endpoint("https://127.0.0.1/admin")
    assert not _supported_push_endpoint("https://attacker.example/push")
    assert not _supported_push_endpoint("https://fcm.googleapis.com:8443/fcm/send/example")
    assert not _supported_push_endpoint("https://notify.windows.com/push/example")


def test_admin_web_push_subscription_encryption_round_trip(monkeypatch):
    import base64

    from app.admin_push import decrypt_subscription, encrypt_subscription

    key = base64.urlsafe_b64encode(b"0123456789abcdef0123456789abcdef").decode("ascii").rstrip("=")
    monkeypatch.setenv("LIFELINK_WEB_PUSH_ENCRYPTION_KEY", key)
    subscription = {
        "endpoint": "https://fcm.googleapis.com/fcm/send/example",
        "keys": {"p256dh": "public-key-material", "auth": "auth-secret"},
    }
    encrypted = encrypt_subscription(subscription)
    assert "auth-secret" not in encrypted
    assert decrypt_subscription(encrypted) == subscription


def test_admin_web_push_encryption_fails_closed_without_key(monkeypatch):
    from app.admin_push import encrypt_subscription

    monkeypatch.delenv("LIFELINK_WEB_PUSH_ENCRYPTION_KEY", raising=False)
    with pytest.raises(RuntimeError, match="web_push_encryption_key_missing"):
        encrypt_subscription({"endpoint": "https://fcm.googleapis.com/example"})


def _configure_test_vapid(monkeypatch, tmp_path):
    """Create an ephemeral, internally consistent VAPID keypair for delivery tests."""
    import base64

    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ec

    private_key = ec.generate_private_key(ec.SECP256R1())
    private_key_file = tmp_path / "vapid-private.pem"
    private_key_file.write_bytes(private_key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ))
    public_bytes = private_key.public_key().public_bytes(
        serialization.Encoding.X962,
        serialization.PublicFormat.UncompressedPoint,
    )
    public_key = base64.urlsafe_b64encode(public_bytes).decode("ascii").rstrip("=")
    monkeypatch.setenv("LIFELINK_WEB_PUSH_VAPID_PRIVATE_KEY", str(private_key_file))
    monkeypatch.setenv("LIFELINK_WEB_PUSH_VAPID_PUBLIC_KEY", public_key)
    monkeypatch.setenv("LIFELINK_WEB_PUSH_VAPID_SUBJECT", "mailto:security@example.invalid")
    monkeypatch.setenv(
        "LIFELINK_WEB_PUSH_ENCRYPTION_KEY",
        base64.urlsafe_b64encode(b"0123456789abcdef0123456789abcdef").decode("ascii").rstrip("="),
    )
    return private_key_file


def test_admin_web_push_delivery_is_scoped_to_current_admin_allowlist(monkeypatch, tmp_path):
    import sys
    from types import SimpleNamespace

    from app.admin_push import deliver_pending

    class EmptyResult:
        def mappings(self):
            return self

        def all(self):
            return []

    class CaptureSession:
        def __init__(self):
            self.statements = []
            self.parameters = []
            self.commits = 0

        async def execute(self, statement, params=None):
            self.statements.append(str(statement))
            self.parameters.append(params or {})
            return EmptyResult()

        async def commit(self):
            self.commits += 1

    _configure_test_vapid(monkeypatch, tmp_path)
    monkeypatch.setitem(
        sys.modules,
        "pywebpush",
        SimpleNamespace(WebPushException=type("WebPushException", (Exception,), {}), webpush=lambda **kwargs: None),
    )

    async def check():
        session = CaptureSession()
        assert await deliver_pending(session, set()) == 0
        assert session.statements == []

        assert await deliver_pending(session, {"admin-1"}) == 0
        assert session.commits == 1
        assert any(
            "user_id <> ALL(CAST(:allowed_admin_ids AS varchar[]))" in sql
            for sql in session.statements
        )
        assert any("admin_access_revoked" in sql for sql in session.statements)
        assert any(
            "delivery_outcome_unknown" in sql and "attempt_count >= :max_attempts" in sql
            for sql in session.statements
        )
        selection = next(sql for sql in session.statements if "FROM lifelink_admin_notification_deliveries AS delivery" in sql)
        assert "subscription.user_id = ANY(CAST(:allowed_admin_ids AS varchar[]))" in selection
        assert selection.index("LIMIT :batch_size") < selection.index("FOR UPDATE OF delivery SKIP LOCKED")

    asyncio.run(check())


@pytest.mark.parametrize(
    ("provider_status", "expected_delivered", "expected_error", "expected_delay"),
    [
        (None, 1, None, None),
        (204, 1, None, None),
        (503, 0, "provider_rejected", "30 seconds"),
        (404, 0, "subscription_gone", None),
        (410, 0, "subscription_gone", None),
    ],
)
def test_admin_web_push_delivery_persists_success_retry_and_gone_states(
    monkeypatch, tmp_path, provider_status, expected_delivered, expected_error, expected_delay
):
    import asyncio
    import sys
    from types import SimpleNamespace

    from app.admin_push import deliver_pending, encrypt_subscription

    class FakeWebPushException(Exception):
        def __init__(self, response):
            super().__init__("provider response")
            self.response = response

    def fake_webpush(**kwargs):
        assert kwargs["ttl"] == 300
        assert getattr(kwargs["vapid_private_key"], "private_key", None) is not None
        assert kwargs["vapid_claims"]["sub"] == "mailto:security@example.invalid"
        if provider_status is not None:
            raise FakeWebPushException(SimpleNamespace(status_code=provider_status))
        return SimpleNamespace(status_code=201)

    class FakeRequestsSession:
        max_redirects = 30

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

    monkeypatch.setitem(
        sys.modules,
        "pywebpush",
        SimpleNamespace(WebPushException=FakeWebPushException, webpush=fake_webpush),
    )
    monkeypatch.setitem(sys.modules, "requests", SimpleNamespace(Session=FakeRequestsSession))
    _configure_test_vapid(monkeypatch, tmp_path)
    encrypted = encrypt_subscription({
        "endpoint": "https://fcm.googleapis.com/fcm/send/example",
        "keys": {"p256dh": "public-key-material", "auth": "auth-secret"},
    })

    class Rows:
        def __init__(self, values):
            self.values = values

        def mappings(self):
            return self

        def all(self):
            return self.values

        def first(self):
            return self.values[0] if self.values else None

        def scalars(self):
            return ScalarRows([
                next(iter(value.values())) if isinstance(value, dict) else value
                for value in self.values
            ])

    class ScalarRows:
        def __init__(self, values):
            self.values = values

        def all(self):
            return self.values

    class CaptureSession:
        def __init__(self):
            self.calls = []
            self.commits = 0

        async def execute(self, statement, params=None):
            sql = str(statement)
            values = params or {}
            self.calls.append((sql, values))
            if "SELECT delivery.id, subscription.user_id" in sql:
                return Rows([{
                    "id": "delivery-1",
                    "user_id": "admin-1",
                    "encrypted_subscription": encrypted,
                }])
            if "FROM lifelink_admin_notification_deliveries AS delivery" in sql:
                return Rows([{
                    "id": "delivery-1",
                    "payload": {
                        "title": "LifeLink security event",
                        "body": "A new security event requires review in the Admin Console.",
                        "url": "/",
                    },
                    "attempt_count": 0,
                    "subscription_id": "subscription-1",
                    "encrypted_subscription": encrypted,
                }])
            if "FROM lifelink_user_roles AS user_role" in sql:
                return Rows([{"user_id": "admin-1", "role_id": "admin"}])
            if "FROM auth.mfa_factors AS mfa_factor" in sql:
                return Rows([{"id": "factor-1"}, {"id": "factor-2"}])
            return Rows([])

        async def commit(self):
            self.commits += 1

    async def check():
        session = CaptureSession()
        delivered = await deliver_pending(session, {"admin-1"})
        assert delivered == expected_delivered
        assert session.commits == 3
        assert any("SET status = 'sending'" in sql for sql, _ in session.calls)

        if expected_error is None:
            assert any("SET status = 'sent'" in sql for sql, _ in session.calls)
            assert any("SET last_seen_at = now()" in sql for sql, _ in session.calls)
        else:
            failure = next(
                (sql, params)
                for sql, params in session.calls
                if "last_error_code = :error_code" in sql
            )
            assert failure[1]["error_code"] == expected_error
            if expected_delay is not None:
                assert failure[1]["delay"] == expected_delay
            if provider_status in (404, 410):
                assert any("SET revoked_at = now()" in sql for sql, _ in session.calls)
                gone_cleanup = next(
                    sql for sql, _ in session.calls
                    if "WHERE subscription_id = :subscription_id AND status <> 'sent'" in sql
                )
                assert "last_error_code = 'subscription_gone'" in gone_cleanup

    asyncio.run(check())


def test_admin_web_push_delivery_rejects_mismatched_vapid_pair_before_database_mutation(monkeypatch, tmp_path):
    import base64

    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ec

    from app.admin_push import deliver_pending

    _configure_test_vapid(monkeypatch, tmp_path)
    other_key = ec.generate_private_key(ec.SECP256R1())
    other_public = other_key.public_key().public_bytes(
        serialization.Encoding.X962,
        serialization.PublicFormat.UncompressedPoint,
    )
    monkeypatch.setenv(
        "LIFELINK_WEB_PUSH_VAPID_PUBLIC_KEY",
        base64.urlsafe_b64encode(other_public).decode("ascii").rstrip("="),
    )

    class Session:
        def __init__(self):
            self.statements = []
            self.commits = 0

        async def execute(self, statement, params=None):
            self.statements.append(str(statement))

        async def commit(self):
            self.commits += 1

    async def check():
        session = Session()
        assert await deliver_pending(session, {"admin-1"}) == 0
        assert session.statements == []
        assert session.commits == 0

    asyncio.run(check())


def test_admin_web_push_public_key_requires_complete_delivery_configuration(monkeypatch, tmp_path):
    import base64

    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ec

    from app.admin_push import public_vapid_key

    monkeypatch.delenv("LIFELINK_WEB_PUSH_VAPID_PUBLIC_KEY", raising=False)
    monkeypatch.delenv("LIFELINK_WEB_PUSH_VAPID_PRIVATE_KEY", raising=False)
    monkeypatch.delenv("LIFELINK_WEB_PUSH_VAPID_SUBJECT", raising=False)
    monkeypatch.delenv("LIFELINK_WEB_PUSH_ENCRYPTION_KEY", raising=False)
    with pytest.raises(RuntimeError, match="web_push_delivery_configuration_incomplete"):
        public_vapid_key()

    private_key = ec.generate_private_key(ec.SECP256R1())
    private_key_path = tmp_path / "vapid-private.pem"
    private_key_path.write_bytes(private_key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ))
    public_bytes = private_key.public_key().public_bytes(
        serialization.Encoding.X962,
        serialization.PublicFormat.UncompressedPoint,
    )
    public_key = base64.urlsafe_b64encode(public_bytes).decode("ascii").rstrip("=")
    monkeypatch.setenv("LIFELINK_WEB_PUSH_VAPID_PUBLIC_KEY", public_key)
    monkeypatch.setenv("LIFELINK_WEB_PUSH_VAPID_PRIVATE_KEY", str(private_key_path))
    monkeypatch.setenv("LIFELINK_WEB_PUSH_VAPID_SUBJECT", "mailto:security@example.invalid")
    monkeypatch.setenv(
        "LIFELINK_WEB_PUSH_ENCRYPTION_KEY",
        base64.urlsafe_b64encode(b"0123456789abcdef0123456789abcdef").decode("ascii").rstrip("="),
    )
    assert public_vapid_key() == public_key

    mismatched_key = ec.generate_private_key(ec.SECP256R1())
    mismatched_public = base64.urlsafe_b64encode(
        mismatched_key.public_key().public_bytes(
            serialization.Encoding.X962,
            serialization.PublicFormat.UncompressedPoint,
        )
    ).decode("ascii").rstrip("=")
    monkeypatch.setenv("LIFELINK_WEB_PUSH_VAPID_PUBLIC_KEY", mismatched_public)
    with pytest.raises(RuntimeError, match="web_push_vapid_keypair_invalid"):
        public_vapid_key()


@pytest.mark.parametrize(
    ("action", "expected"),
    [
        ("emergency_request_created", "ADD"),
        ("contact_requested", "ADD"),
        ("emergency_request_reposted", "ADD"),
        ("role_assigned", "ADD"),
        ("request_updated", "EDIT"),
        ("request_cancelled", "EDIT"),
        ("request_fulfilled", "EDIT"),
        ("request_expired", "EDIT"),
        ("request_manual_broadcast", "EDIT"),
        ("security_alert_acknowledged", "EDIT"),
        ("session_revoked", "DELETE"),
        ("user_deleted", "DELETE"),
        ("conversation_messages_viewed", "OTHER"),
    ],
)
def test_normalized_audit_action_uses_event_verb_not_resource_name(action, expected):
    from app.audit_context import normalized_audit_action

    assert normalized_audit_action(action) == expected


def test_audit_request_context_propagates_correlation_to_orm_events():
    from app.audit_context import reset_audit_request_context, set_audit_request_context
    from app.db_models import AuditEvent, _populate_audit_event_contract

    token = set_audit_request_context(
        session_id="session-1",
        ip_address="192.0.2.10",
        device_used="android",
        correlation_id="corr-123",
    )
    try:
        event = AuditEvent(
            id="audit-1",
            actor_id="user-1",
            action="request_cancelled",
            request_id="request-1",
        )
        _populate_audit_event_contract(None, None, event)
        assert event.actions == "EDIT"
        assert event.session_id == "session-1"
        assert event.ip_address == "192.0.2.10"
        assert event.device_used == "android"
        assert event.correlation_id == "corr-123"
        assert event.timestamp == event.created_at
    finally:
        reset_audit_request_context(token)


def test_authenticated_startup_validates_schema_without_running_ddl(monkeypatch):
    from unittest.mock import AsyncMock

    monkeypatch.setenv("LIFELINK_AUTH_REQUIRED", "true")
    monkeypatch.delenv("LIFELINK_ALLOW_SCHEMA_BOOTSTRAP", raising=False)
    validator = AsyncMock()
    monkeypatch.setattr(db, "verify_production_schema", validator)

    asyncio.run(db.create_all_tables())

    validator.assert_awaited_once()


def test_render_startup_rejects_schema_bootstrap_override(monkeypatch):
    monkeypatch.setenv("RENDER", "true")
    monkeypatch.setenv("LIFELINK_AUTH_REQUIRED", "true")
    monkeypatch.setenv("LIFELINK_ALLOW_SCHEMA_BOOTSTRAP", "true")

    with pytest.raises(RuntimeError, match="schema bootstrap is forbidden on Render"):
        asyncio.run(db.create_all_tables())


def test_authenticated_non_render_startup_rejects_schema_bootstrap_override(monkeypatch):
    monkeypatch.delenv("RENDER", raising=False)
    monkeypatch.delenv("RENDER_SERVICE_ID", raising=False)
    monkeypatch.setenv("LIFELINK_AUTH_REQUIRED", "true")
    monkeypatch.setenv("LIFELINK_ALLOW_SCHEMA_BOOTSTRAP", "true")

    with pytest.raises(
        RuntimeError,
        match="schema bootstrap is forbidden when authentication is required",
    ):
        asyncio.run(db.create_all_tables())


def test_production_schema_verification_reports_missing_tables_and_columns(monkeypatch):
    class Result:
        def __init__(self, rows):
            self.rows = rows

        def fetchall(self):
            return self.rows

    class Connection:
        async def scalar(self, statement, parameters=None):
            if "rate_limit_counters" in str(statement):
                return "integer"
            return "uuid"

        async def execute(self, statement, parameters=None):
            sql = str(statement)
            if "to_regclass" in sql:
                return Result([("messages",)])
            if "pg_trigger" in sql:
                return Result([("lifelink_security_alerts", "trg_lifelink_alert_admin_push")])
            if "pg_constraint" in sql:
                return Result([("audit_events", "ck_audit_events_actions")])
            if "has_table_privilege" in sql:
                return Result([])
            if "information_schema.columns" in sql:
                table_name = parameters["table_name"]
                if table_name == "audit_events":
                    return Result([("log_id",)])
                if table_name == "lifelink_admin_mfa_recovery_approvals":
                    return Result([("operator_user_id",)])
                return Result([])
            return Result([])

    class ConnectionContext:
        async def __aenter__(self):
            return Connection()

        async def __aexit__(self, *_args):
            return False

    class Engine:
        def connect(self):
            return ConnectionContext()

    monkeypatch.setattr(db, "engine", Engine())

    with pytest.raises(RuntimeError) as error:
        asyncio.run(db.verify_production_schema())

    assert "table:messages" in str(error.value)
    assert "trigger:lifelink_security_alerts.trg_lifelink_alert_admin_push" in str(error.value)
    assert "column:audit_events.log_id" in str(error.value)
    assert "column:lifelink_admin_mfa_recovery_approvals.operator_user_id" in str(error.value)
    assert "column_type:rate_limit_counters.window_start=bigint" in str(error.value)


def test_mfa_recovery_requires_two_distinct_operators_and_consumes_approvals(monkeypatch):
    from app import admin_api

    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "00000000-0000-0000-0000-000000000001")
    recorded = {}

    async def capture_audit(session, actor_id, action, **kwargs):
        recorded.update(actor_id=actor_id, action=action, **kwargs)

    monkeypatch.setattr(admin_api, "_write_audit", capture_audit)

    async def check():
        session = FakeSession([2])
        result = await admin_api.admin_mfa_recovery_approval(
            payload=admin_api.AdminMfaRecoveryApproval(
                target_admin_id="00000000-0000-0000-0000-000000000001",
                ticket_reference="SEC-2026-104",
            ),
            request=_request_context(),
            session=session,
            principal=Principal(
                subject="00000000-0000-0000-0000-000000000002",
                email_verified=True,
                session_id="operator-session",
                assurance_level="aal2",
            ),
            x_correlation_id="test:recovery-approval",
        )
        assert result == {"recorded": True, "distinct_approvals": 2, "required_approvals": 2}
        assert "ON CONFLICT (ticket_reference, target_user_id, operator_user_id) DO UPDATE" in session.statements[0]
        assert "consumed_at IS NULL" in session.statements[0]
        assert "expires_at <= statement_timestamp()" in session.statements[0]
        assert recorded["action"] == "admin.mfa.recovery_operator_approved"
        assert recorded["metadata"]["distinct_operator_approvals"] == 2

    asyncio.run(check())


def test_mfa_recovery_operator_cannot_approve_self(monkeypatch):
    from app import admin_api

    monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", "00000000-0000-0000-0000-000000000001")

    async def check():
        with pytest.raises(HTTPException) as error:
            await admin_api.admin_mfa_recovery_approval(
                payload=admin_api.AdminMfaRecoveryApproval(
                    target_admin_id="00000000-0000-0000-0000-000000000001",
                    ticket_reference="SEC-2026-104",
                ),
                request=_request_context(),
                session=FakeSession(),
                principal=Principal(
                    subject="00000000-0000-0000-0000-000000000001",
                    email_verified=True,
                    session_id="target-session",
                    assurance_level="aal2",
                ),
            )
        assert error.value.status_code == 403

    asyncio.run(check())

def test_admin_push_delivery_health_reports_ambiguous_provider_outcomes(monkeypatch):
    from app import admin_api

    async def capture_audit(*_args, **_kwargs):
        return None

    monkeypatch.setattr(admin_api, "_write_audit", capture_audit)

    class Rows:
        def __init__(self, values):
            self.values = values

        def mappings(self):
            return self

        def all(self):
            return self.values

    class Session:
        def __init__(self):
            self.scalar_values = iter([3, 2, 0])
            self.statements = []

        async def execute(self, statement, params=None):
            sql = str(statement)
            self.statements.append(sql)
            if "GROUP BY delivery.status" in sql:
                return Rows([{"status": "failed", "total": 4}, {"status": "sent", "total": 8}])
            if "ORDER BY created_at DESC LIMIT :limit" in sql:
                return Rows([{
                    "source_type": "security_alert",
                    "status": "failed",
                    "attempt_count": 2,
                    "last_error_code": "delivery_outcome_unknown",
                    "created_at": None,
                    "sent_at": None,
                }])
            return Rows([])

        async def scalar(self, statement):
            self.statements.append(str(statement))
            return next(self.scalar_values)

        async def commit(self):
            return None

    async def check():
        session = Session()
        result = await admin_api.admin_web_push_delivery_health(
            request=_request_context(),
            session=session,
            principal=Principal(
                subject="admin-1",
                email_verified=True,
                session_id="admin-session",
                assurance_level="aal2",
            ),
            limit=20,
        )
        assert result["counts"] == {"failed": 4, "sent": 8}
        assert result["unknown_outcomes"] == 3
        assert result["active_subscriptions"] == 2
        assert result["mobile_fcm"] == {
            "counts": {}, "attempts": 0, "last_24h": 0, "last_attempt_at": None
        }
        assert any("delivery_outcome_unknown" in sql for sql in session.statements)
        assert any("SELECT count(*) FROM lifelink_push_delivery_outcomes" in sql and "24 hours" in sql for sql in session.statements)

    asyncio.run(check())

@pytest.mark.parametrize(
    ("p256dh", "auth"),
    [
        ("not-base64-url-material" * 4, "AAECAwQFBgcICQoLDA0ODw"),
        ("BAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0-P0BBQkNERUZHSElKS0xNTk8", "AAECAwQFBgcICQoLDA0ODw"),
        ("BAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0-P0BBQkNERUZHSElKS0xNTk8", "short"),
    ],
)
def test_admin_web_push_subscription_rejects_malformed_key_material(p256dh, auth):
    from pydantic import ValidationError

    from app.admin_api import AdminWebPushKeys

    with pytest.raises(ValidationError):
        AdminWebPushKeys(p256dh=p256dh, auth=auth)


def test_admin_web_push_subscription_accepts_browser_key_shapes():
    import base64

    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ec

    from app.admin_api import AdminWebPushKeys

    public_key = ec.generate_private_key(ec.SECP256R1()).public_key()
    encoded_key = public_key.public_bytes(
        serialization.Encoding.X962,
        serialization.PublicFormat.UncompressedPoint,
    )
    p256dh = base64.urlsafe_b64encode(encoded_key).decode("ascii").rstrip("=")
    auth = base64.urlsafe_b64encode(bytes(range(16))).decode("ascii").rstrip("=")
    keys = AdminWebPushKeys(p256dh=p256dh, auth=auth)

    assert keys.p256dh == p256dh
    assert keys.auth == auth


def test_admin_web_push_subscription_rejects_invalid_curve_point():
    import base64

    from pydantic import ValidationError

    from app.admin_api import AdminWebPushKeys

    invalid_point = bytes([4]) + bytes(64)
    p256dh = base64.urlsafe_b64encode(invalid_point).decode("ascii").rstrip("=")
    auth = base64.urlsafe_b64encode(bytes(16)).decode("ascii").rstrip("=")

    with pytest.raises(ValidationError, match="valid P-256 curve point"):
        AdminWebPushKeys(p256dh=p256dh, auth=auth)



def test_admin_surface_cooldown_blocks_requests_after_repeated_denials(monkeypatch):
    from types import SimpleNamespace

    from app import admin_api

    class Result:
        def mappings(self):
            return self

        def all(self):
            return [{"action": "security.admin_access.denied", "attempts": 5, "retry_after_seconds": 512}]

    class Session:
        def __init__(self):
            self.statement = None
            self.parameters = None

        async def execute(self, statement, parameters):
            self.statement = str(statement)
            self.parameters = parameters
            return Result()

    async def scenario():
        session = Session()
        monkeypatch.setattr(admin_api, "ids_admin_cooldown_seconds", lambda: 600)
        monkeypatch.setattr(admin_api, "ids_rule_threshold", lambda _rule, default: default)
        with pytest.raises(HTTPException) as denied:
            await admin_api._enforce_admin_surface_cooldown(
                session, SimpleNamespace(subject="user-1")
            )
        assert denied.value.status_code == 429
        assert denied.value.headers["Retry-After"] == "512"
        assert "outcome = 'denied'" in session.statement
        assert "security.admin_permission.denied" in session.statement
        assert session.parameters["actor_id"] == "user-1"

    asyncio.run(scenario())


def test_incident_timeline_hides_role_policy_evidence_without_audit_read():
    from app.admin_api import admin_security_incidents

    class IncidentSession(FakeSession):
        def __init__(self):
            super().__init__(scalar_values=[0])
            self.incident_params = None

        async def execute(self, statement, params=None):
            sql = str(statement)
            result = await super().execute(statement, params)
            if "WITH incident_events AS" in sql:
                self.incident_params = params
                return SimpleNamespace(
                    mappings=lambda: SimpleNamespace(all=lambda: [])
                )
            return result

    async def check():
        session = IncidentSession()
        result = await admin_security_incidents(
            request=_request_context(),
            session=session,
            principal=Principal(
                subject="admin-1",
                email_verified=True,
                session_id="admin-session",
                assurance_level="aal2",
            ),
            limit=25,
            offset=0,
            user_id=None,
            correlation_id=None,
            session_id=None,
            x_correlation_id=None,
        )
        assert result["items"] == []
        assert session.incident_params["role_findings_allowed"] is False
        timeline_sql = next(
            statement for statement in session.statements if "WITH incident_events AS" in statement
        )
        assert "FROM lifelink_security_alerts alert" in timeline_sql
        assert "FROM lifelink_role_security_findings finding WHERE :role_findings_allowed" in timeline_sql
        assert session.commit_calls == 1

    asyncio.run(check())


def test_role_integrity_findings_filter_and_return_correlation_id():
    import asyncio

    from app.admin_api import admin_role_integrity_findings

    class Rows:
        def __init__(self, values):
            self.values = values

        def mappings(self):
            return self

        def all(self):
            return self.values

    class Session:
        def __init__(self):
            self.executions = []
            self.scalar_queries = []

        async def execute(self, statement, params=None):
            sql = str(statement)
            values = params or {}
            self.executions.append((sql, values))
            if "SELECT id, rule_id, role_key" in sql:
                return Rows([{
                    "id": "00000000-0000-4000-8000-000000000001",
                    "rule_id": "RBAC-03",
                    "role_key": "admin",
                    "severity": "high",
                    "status": "open",
                    "summary": "Role permission mapping differs",
                    "evidence": {"missing_permission_keys": ["audit.read"]},
                    "occurrences": 1,
                    "created_at": None,
                    "last_seen_at": None,
                    "resolved_at": None,
                    "correlation_id": "scan-correlation-1",
                }])
            return Rows([])

        async def scalar(self, statement, params=None):
            self.scalar_queries.append((str(statement), params or {}))
            return 1

        async def commit(self):
            return None

    async def check():
        session = Session()
        result = await admin_role_integrity_findings(
            request=_request_context(),
            session=session,
            principal=Principal(
                subject="admin-1",
                email_verified=True,
                session_id="session-1",
                assurance_level="aal2",
            ),
            limit=50,
            offset=0,
            finding_status="open",
            correlation_id="scan-correlation-1",
        )
        assert result["total"] == 1
        assert result["items"][0]["correlation_id"] == "scan-correlation-1"
        select_sql, select_params = next(
            (sql, params) for sql, params in session.executions
            if "SELECT id, rule_id, role_key" in sql
        )
        assert "correlation_id = CAST(:correlation_id AS varchar)" in select_sql
        assert select_params["correlation_id"] == "scan-correlation-1"
        count_sql, count_params = session.scalar_queries[0]
        assert "correlation_id = CAST(:correlation_id AS varchar)" in count_sql
        assert count_params["correlation_id"] == "scan-correlation-1"

    asyncio.run(check())


def test_role_policy_findings_emit_a_correlated_audit_event():
    import asyncio

    from app.admin_api import (
        RBAC_APPROVED_PERMISSION_MATRIX,
        _scan_rbac_role_policy_integrity,
    )

    role_key = "admin"
    expected = set(RBAC_APPROVED_PERMISSION_MATRIX[role_key])
    actual_permissions = sorted(expected - {sorted(expected)[0]})

    class Rows:
        def __init__(self, values):
            self.values = values

        def mappings(self):
            return self

        def all(self):
            return self.values

    class Session:
        def __init__(self):
            self.executions = []
            self.scalar_queries = []

        async def execute(self, statement, params=None):
            sql = str(statement)
            values = params or {}
            self.executions.append((sql, values))
            if "SELECT r.role_key" in sql:
                return Rows([
                    {
                        "role_key": configured_role,
                        "permissions": (
                            actual_permissions if configured_role == role_key
                            else sorted(RBAC_APPROVED_PERMISSION_MATRIX[configured_role])
                        ),
                    }
                    for configured_role in RBAC_APPROVED_PERMISSION_MATRIX
                ])
            return Rows([])

        async def scalar(self, statement, params=None):
            self.scalar_queries.append((str(statement), params or {}))
            return None

    async def check():
        session = Session()
        correlation_id = "scan-correlation-42"
        count = await _scan_rbac_role_policy_integrity(
            session,
            Principal(subject="system:rbac-scanner", email_verified=True),
            None,
            correlation_id=correlation_id,
        )
        assert count == 1
        audit_write = next(
            (sql, params) for sql, params in session.executions
            if "INSERT INTO audit_events" in sql
        )
        assert audit_write[1]["action"] == "security.rbac.role_policy_mismatch"
        assert audit_write[1]["correlation_id"] == correlation_id
        finding_write = next(
            (sql, params) for sql, params in session.executions
            if "INSERT INTO lifelink_role_security_findings" in sql
        )
        assert finding_write[1]["correlation_id"] == correlation_id
        assert "correlation_id IS NULL" in session.scalar_queries[0][0]

    asyncio.run(check())


def test_admin_user_update_persists_donor_restriction_separately():
    from app import admin_api
    from app.admin_api import AdminProfileUpdate
    from app.db_models import LifeLinkRoleEnum

    profile = SimpleNamespace(
        user_id="target-user",
        role=LifeLinkRoleEnum.REQUESTER,
        can_request=True,
        can_donate=False,
        donor_access_restricted=False,
        updated_at=None,
    )

    class ProfileSession(FakeSession):
        async def get(self, model, user_id):
            assert user_id == "target-user"
            return profile

    session = ProfileSession()

    async def check():
        principal = Principal(
            subject="admin-1",
            email_verified=True,
            session_id="admin-session",
            assurance_level="aal2",
        )
        requester_only = await admin_api.admin_update_user(
            user_id="target-user",
            payload=AdminProfileUpdate(
                role="requester",
                can_request=False,
                can_donate=False,
                donor_access_restricted=False,
            ),
            request=_request_context(),
            session=session,
            principal=principal,
            x_correlation_id="donor-restriction-test",
        )
        assert requester_only["can_donate"] is False
        assert profile.donor_access_restricted is False
        assert session.commit_calls == 1

        disabled = await admin_api.admin_update_user(
            user_id="target-user",
            payload=AdminProfileUpdate(
                role="requester",
                can_request=True,
                can_donate=False,
                donor_access_restricted=True,
            ),
            request=_request_context(),
            session=session,
            principal=principal,
            x_correlation_id="donor-restriction-test",
        )
        assert disabled["can_donate"] is False
        assert profile.donor_access_restricted is True
        assert session.commit_calls == 2
        assert '"donor_access_restricted": true' in session.executed[-1][1]["metadata"]

        enabled = await admin_api.admin_update_user(
            user_id="target-user",
            payload=AdminProfileUpdate(
                role="requester",
                can_request=True,
                can_donate=True,
                donor_access_restricted=False,
            ),
            request=_request_context(),
            session=session,
            principal=principal,
            x_correlation_id="donor-restriction-test",
        )
        assert enabled["can_donate"] is True
        assert profile.donor_access_restricted is False
        assert session.commit_calls == 3
        assert '"donor_access_restricted": false' in session.executed[-1][1]["metadata"]

        # A migrated legacy row can have can_donate=true while the persisted
        # administrator restriction is true. Explicit restore must clear it.
        profile.donor_access_restricted = True
        restored = await admin_api.admin_update_user(
            user_id="target-user",
            payload=AdminProfileUpdate(
                role="requester",
                can_request=True,
                can_donate=True,
                donor_access_restricted=False,
            ),
            request=_request_context(),
            session=session,
            principal=principal,
            x_correlation_id="donor-restriction-test",
        )
        assert restored["donor_access_restricted"] is False
        assert profile.donor_access_restricted is False
        assert session.commit_calls == 4

    asyncio.run(check())
