"""Regression tests for Web Push worker cancellation and duplicate suppression."""
from __future__ import annotations

import asyncio
import base64
import sys
from types import SimpleNamespace

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec


def configure_vapid(monkeypatch, private_key_file, *, mismatched=False):
    private_key = ec.generate_private_key(ec.SECP256R1())
    public_key = ec.generate_private_key(ec.SECP256R1()) if mismatched else private_key
    private_key_file.write_bytes(private_key.private_bytes(
        encoding=serialization.Encoding.PEM,
        format=serialization.PrivateFormat.PKCS8,
        encryption_algorithm=serialization.NoEncryption(),
    ))
    public_bytes = public_key.public_key().public_bytes(
        encoding=serialization.Encoding.X962,
        format=serialization.PublicFormat.UncompressedPoint,
    )
    monkeypatch.setenv("LIFELINK_WEB_PUSH_VAPID_PRIVATE_KEY", str(private_key_file))
    monkeypatch.setenv("LIFELINK_WEB_PUSH_VAPID_PUBLIC_KEY", base64.urlsafe_b64encode(public_bytes).decode("ascii").rstrip("="))
    monkeypatch.setenv("LIFELINK_WEB_PUSH_VAPID_SUBJECT", "mailto:security@example.invalid")
    monkeypatch.setenv(
        "LIFELINK_WEB_PUSH_ENCRYPTION_KEY",
        base64.urlsafe_b64encode(b"0123456789abcdef0123456789abcdef").decode("ascii").rstrip("="),
    )


def test_cancelled_provider_call_is_terminal_and_not_retried(monkeypatch, tmp_path):
    from app import admin_push

    class FakeRows:
        def __init__(self, values):
            self.values = values

        def mappings(self):
            return self

        def all(self):
            return self.values

        def first(self):
            return self.values[0] if self.values else None

        def scalars(self):
            return self

    class FakeSession:
        def __init__(self):
            self.calls = []
            self.commits = 0
            self.rollbacks = 0

        async def execute(self, statement, params=None):
            sql = str(statement)
            values = params or {}
            self.calls.append((sql, values))
            if "ORDER BY delivery.next_attempt_at" in sql:
                return FakeRows([{
                    "id": "delivery-cancelled",
                    "payload": {"title": "Security alert", "body": "Review the Admin Console."},
                    "attempt_count": 0,
                    "subscription_id": "subscription-1",
                    "encrypted_subscription": encrypted_subscription,
                }])
            if "SELECT delivery.id, subscription.user_id, subscription.encrypted_subscription" in sql:
                return FakeRows([{
                    "id": "delivery-cancelled",
                    "user_id": "admin-1",
                    "encrypted_subscription": encrypted_subscription,
                }])
            if "SELECT user_role.user_id, user_role.role_id FROM lifelink_user_roles" in sql:
                return FakeRows(["role-assignment-1"])
            if "SELECT mfa_factor.id FROM auth.mfa_factors" in sql:
                return FakeRows(["factor-1", "factor-2"])
            return FakeRows([])

        async def commit(self):
            self.commits += 1

        async def rollback(self):
            self.rollbacks += 1

    class FakeWebPushException(Exception):
        pass

    private_key_file = tmp_path / "vapid-private.pem"
    configure_vapid(monkeypatch, private_key_file)
    encrypted_subscription = admin_push.encrypt_subscription({
        "endpoint": "https://push.example.invalid/send/token",
        "keys": {"p256dh": "public", "auth": "secret"},
    })
    monkeypatch.setitem(
        sys.modules,
        "pywebpush",
        SimpleNamespace(WebPushException=FakeWebPushException, webpush=lambda **_kwargs: None),
    )

    async def cancelled_to_thread(*_args, **_kwargs):
        raise asyncio.CancelledError()

    monkeypatch.setattr(admin_push.asyncio, "to_thread", cancelled_to_thread)

    cleanup_session = FakeSession()

    class CleanupContext:
        async def __aenter__(self):
            return cleanup_session

        async def __aexit__(self, *_args):
            return False

    from app import db
    monkeypatch.setattr(db, "AsyncSessionLocal", lambda: CleanupContext())

    async def run():
        session = FakeSession()
        with pytest.raises(asyncio.CancelledError):
            await admin_push.deliver_pending(session, {"admin-1"})

        assert session.commits == 2
        assert session.rollbacks == 1
        terminal = [
            (sql, params)
            for sql, params in cleanup_session.calls
            if "WHERE id = :delivery_id AND status = 'sending' AND attempt_count = :attempt" in sql and "last_error_code = 'delivery_outcome_unknown'" in sql
        ]
        assert len(terminal) == 1
        assert cleanup_session.commits == 1
        assert terminal[0][1] == {
            "delivery_id": "delivery-cancelled",
            "attempt": 1,
        }
        claim = next(sql for sql, _ in session.calls if "ORDER BY delivery.next_attempt_at" in sql)
        assert "delivery.last_error_code IS DISTINCT FROM 'delivery_outcome_unknown'" in claim

        # Both stale-subscription cleanup queries, delivery claiming, and the
        # final locked ownership check must enforce the same two-factor rule.
        eligibility_queries = [
            sql for sql, _ in session.calls
            if "auth.mfa_factors AS mfa_factor" in sql and "HAVING count(*) >= 2" in sql
        ]
        assert len(eligibility_queries) == 4
        for sql in eligibility_queries:
            assert "mfa_factor.factor_type = 'totp'" in sql
            assert "mfa_factor.status = 'verified'" in sql
            assert "HAVING count(*) >= 2" in sql
            assert "assigned_role.role_key = 'admin'" in sql
            assert "user_role.expires_at IS NULL OR user_role.expires_at > statement_timestamp()" in sql

        cleanup_queries = [
            sql for sql in eligibility_queries
            if sql.lstrip().startswith("UPDATE lifelink_admin_")
        ]
        assert len(cleanup_queries) == 2
        for sql in cleanup_queries:
            assert "subscription.user_id <> ALL(CAST(:allowed_admin_ids AS varchar[]))" in sql
            assert "OR NOT EXISTS (" in sql

        delivery_gates = [
            sql for sql in eligibility_queries
            if sql.lstrip().startswith("SELECT delivery.id")
        ]
        assert len(delivery_gates) == 2
        for sql in delivery_gates:
            assert "subscription.revoked_at IS NULL" in sql
            assert "subscription.user_id = ANY(CAST(:allowed_admin_ids AS varchar[]))" in sql

        ownership = next(sql for sql in delivery_gates if "FOR UPDATE OF subscription, delivery" in sql)
        assert "subscription.id = :subscription_id" in ownership
        assert "delivery.attempt_count = :attempt" in ownership

    asyncio.run(run())



def test_mismatched_vapid_keypair_fails_closed_before_database_mutation(monkeypatch, tmp_path):
    from app import admin_push

    class UntouchedSession:
        def __init__(self):
            self.calls = []

        async def execute(self, statement, params=None):
            self.calls.append((str(statement), params or {}))
            raise AssertionError("database must not be touched with invalid VAPID configuration")

    configure_vapid(monkeypatch, tmp_path / "vapid-private.pem", mismatched=True)

    async def run():
        session = UntouchedSession()
        assert await admin_push.deliver_pending(session, {"admin-1"}) == 0
        assert session.calls == []

    asyncio.run(run())


def test_worker_heartbeat_persists_only_fixed_error_codes_and_bounded_counts():
    from app import admin_push

    class Session:
        def __init__(self):
            self.statement = None
            self.parameters = None
            self.commits = 0

        async def execute(self, statement, parameters=None):
            self.statement = str(statement)
            self.parameters = parameters or {}

        async def commit(self):
            self.commits += 1

    async def run():
        session = Session()
        await admin_push.persist_worker_heartbeat(
            session,
            state="degraded",
            delivered_count=999999,
            error_code="secret provider response with endpoint",
        )
        assert "lifelink_admin_push_worker_heartbeats" in session.statement
        assert session.statement.count("CAST(:state AS varchar)") == 3
        assert session.parameters["state"] == "degraded"
        assert session.parameters["error_code"] == "worker_sweep_failed"
        assert session.parameters["delivered_count"] == 1000
        assert session.commits == 1
        assert len(session.parameters["worker_id"]) == 36

    asyncio.run(run())


def test_worker_heartbeat_rejects_unknown_states_before_database_write():
    from app import admin_push

    class UntouchedSession:
        async def execute(self, *_args, **_kwargs):
            raise AssertionError("invalid state must not reach the database")

    async def run():
        with pytest.raises(ValueError, match="invalid_worker_state"):
            await admin_push.persist_worker_heartbeat(
                UntouchedSession(),
                state="stopped",
            )

    asyncio.run(run())

@pytest.mark.parametrize("status_code", [200, 201, 202, 204])
def test_web_push_requires_and_returns_successful_provider_status(monkeypatch, status_code):
    import requests

    from app import admin_push

    class Session:
        max_redirects = None

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

    monkeypatch.setattr(requests, "Session", Session)
    response = SimpleNamespace(status_code=status_code)
    result = admin_push._send_web_push(
        lambda **_kwargs: response,
        {"endpoint": "https://push.example.invalid/send"},
        {"title": "Security alert"},
        "/private/vapid.pem",
        "mailto:security@example.invalid",
    )
    assert result == status_code


@pytest.mark.parametrize("status_code", [None, 0, 199, 300, 302, 429, 500])
def test_web_push_rejects_missing_or_non_success_provider_status(monkeypatch, status_code):
    import requests

    from app import admin_push

    class Session:
        max_redirects = None

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            return False

    monkeypatch.setattr(requests, "Session", Session)
    response = SimpleNamespace(status_code=status_code)
    with pytest.raises(RuntimeError, match="web_push_provider_non_success_response") as caught:
        admin_push._send_web_push(
            lambda **_kwargs: response,
            {"endpoint": "https://push.example.invalid/send"},
            {"title": "Security alert"},
            "/private/vapid.pem",
            "mailto:security@example.invalid",
        )
    assert caught.value.response.status_code == status_code




def test_vapid_pem_is_loaded_as_py_vapid_key_object(monkeypatch, tmp_path):
    from py_vapid import Vapid01

    from app import admin_push

    private_key_file = tmp_path / "vapid-private.pem"
    configure_vapid(monkeypatch, private_key_file)

    key = admin_push._load_vapid_private_key(str(private_key_file))

    assert isinstance(key, Vapid01)
    assert key.private_key.curve.name == "secp256r1"
    assert admin_push.public_vapid_key()


def test_vapid_readiness_rejects_keys_pywebpush_cannot_load(monkeypatch, tmp_path):
    from app import admin_push

    private_key_file = tmp_path / "vapid-private.pem"
    configure_vapid(monkeypatch, private_key_file)

    def reject_key(_path):
        raise RuntimeError("py-vapid parser rejected key")

    monkeypatch.setattr(admin_push, "_load_vapid_private_key", reject_key)

    with pytest.raises(RuntimeError, match="web_push_vapid_keypair_invalid"):
        admin_push.public_vapid_key()
