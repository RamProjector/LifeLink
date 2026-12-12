from app.db import async_database_url, engine


def test_hosted_postgres_sslmode_is_converted_for_asyncpg(monkeypatch):
    monkeypatch.setenv(
        "LIFELINK_DATABASE_URL",
        "postgresql://user:password@db.example.test:5432/postgres?sslmode=require&application_name=lifelink",
    )
    assert async_database_url() == (
        "postgresql+asyncpg://user:password@db.example.test:5432/postgres?"
        "application_name=lifelink&ssl=require"
    )


def test_pooler_password_with_reserved_characters_is_percent_encoded(monkeypatch):
    # A Supabase pooler password containing '@' and '#' must be encoded, or the
    # URL parses the host as "ss" and the connection fails with "failed to connect".
    monkeypatch.setenv(
        "LIFELINK_DATABASE_URL",
        "postgresql://postgres.abcdefghijklmnop:p@ss#1@aws-0-ap-southeast-1.pooler.supabase.com:6543/postgres?sslmode=require",
    )
    assert async_database_url() == (
        "postgresql+asyncpg://postgres.abcdefghijklmnop:p%40ss%231@"
        "aws-0-ap-southeast-1.pooler.supabase.com:6543/postgres?ssl=require"
    )


def test_already_encoded_password_is_not_double_encoded(monkeypatch):
    monkeypatch.setenv(
        "LIFELINK_DATABASE_URL",
        "postgresql://postgres.abcdefghijklmnop:p%40ss%231@aws-0-ap-southeast-1.pooler.supabase.com:6543/postgres",
    )
    assert async_database_url() == (
        "postgresql+asyncpg://postgres.abcdefghijklmnop:p%40ss%231@"
        "aws-0-ap-southeast-1.pooler.supabase.com:6543/postgres"
    )


def test_password_without_reserved_characters_is_unchanged(monkeypatch):
    monkeypatch.setenv(
        "LIFELINK_DATABASE_URL",
        "postgresql://postgres.abcdefghijklmnop:simplepassword@aws-0-ap-southeast-1.pooler.supabase.com:5432/postgres",
    )
    assert async_database_url() == (
        "postgresql+asyncpg://postgres.abcdefghijklmnop:simplepassword@"
        "aws-0-ap-southeast-1.pooler.supabase.com:5432/postgres"
    )



def test_sqlalchemy_hides_bound_parameters_from_logs_and_exceptions():
    assert engine.sync_engine.hide_parameters is True

def test_production_schema_requires_conversation_state_migrations(monkeypatch):
    import asyncio

    import pytest

    from app import db

    required_tables = {"conversation_read_states", "conversation_typing_states"}
    required_private_functions = {
        "can_access_conversation",
        "can_receive_conversation_broadcast",
        "can_receive_conversation_access_event",
    }
    required_private_trigger_functions = {
        "broadcast_conversation_read_state",
        "broadcast_conversation_typing_state",
        "broadcast_conversation_access_revoked",
    }
    required_indexes = {
        "ix_conversation_read_states_user_conversation",
        "ix_conversation_typing_states_expires_at",
    }
    required_constraints = {
        "uq_conversation_read_states_conversation_user",
        "uq_conversation_typing_states_conversation_user",
    }
    required_columns = {
        "conversation_read_states": {
            "id", "conversation_id", "user_id", "last_read_message_id",
            "last_read_at", "updated_at",
        },
        "conversation_typing_states": {
            "id", "conversation_id", "user_id", "expires_at", "updated_at",
        },
    }

    class FakeResult:
        def __init__(self, rows=()):
            self.rows = list(rows)

        def fetchall(self):
            return self.rows

    class FakeConnection:
        async def __aenter__(self):
            return self

        async def __aexit__(self, *_args):
            return False

        async def execute(self, statement, params=None):
            sql = str(statement)
            params = params or {}
            if "to_regclass" in sql or "relation.relrowsecurity" in sql:
                return FakeResult((name,) for name in sorted(required_tables))
            if "required.function_name" in sql and "()" in sql:
                return FakeResult((name,) for name in sorted(required_private_trigger_functions))
            if "required.function_name" in sql:
                return FakeResult((name,) for name in sorted(required_private_functions))
            if "required.index_name" in sql:
                return FakeResult((name,) for name in sorted(required_indexes))
            if "required.constraint_name" in sql:
                return FakeResult(
                    (table, constraint)
                    for table, constraint in zip(
                        params["table_names"], params["constraint_names"], strict=True
                    )
                    if constraint in required_constraints
                )
            if "information_schema.columns" in sql:
                table = params["table_name"]
                return FakeResult((name,) for name in sorted(required_columns.get(table, set())))
            if "backend_role.rolname = current_user" in sql:
                return FakeResult((name,) for name in sorted(required_tables))
            return FakeResult()

        async def scalar(self, statement, *_args, **_kwargs):
            sql = str(statement)
            if "pg_index" in sql:
                return True
            if "lifelink_security_subject_blocks" in sql:
                return "uuid"
            if "rate_limit_counters" in sql:
                return "bigint"
            return None

    class FakeEngine:
        def connect(self):
            return FakeConnection()

    monkeypatch.setattr(db, "engine", FakeEngine())

    with pytest.raises(RuntimeError) as error:
        asyncio.run(db.verify_production_schema())

    message = str(error.value)
    for table in required_tables:
        assert f"table:{table}" in message
        assert f"rls:{table}" in message
        assert f"rls_backend_access:{table}" in message
    for index in required_indexes:
        assert f"index:{index}" in message
    for constraint in required_constraints:
        assert constraint in message
    assert "column:conversation_read_states.last_read_message_id" in message
    assert "column:conversation_typing_states.expires_at" in message
    assert "private_function:can_receive_conversation_broadcast" in message
    assert "private_function:can_receive_conversation_access_event" in message
    assert "private_function:broadcast_conversation_read_state" in message
    assert "realtime_function:realtime.send" in message
    assert "realtime_rls:messages" in message
    assert "realtime_policy:lifelink_participants_receive_private_conversation_message_hints" in message
    assert "realtime_authorization_grants:participant_only" in message

