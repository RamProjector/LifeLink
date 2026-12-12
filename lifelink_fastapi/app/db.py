from __future__ import annotations

import os
from collections.abc import AsyncGenerator
from urllib.parse import parse_qsl, quote, unquote, urlencode, urlsplit, urlunsplit

from sqlalchemy import text
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker, create_async_engine

from .db_models import Base
from .settings import env_bool


def async_database_url() -> str:
    # Prefer an explicit LifeLink/PostgreSQL URL. Some hosting environments
    # expose DATABASE_URL for a different database engine, so do not pass a
    # MySQL URL to the asyncpg dialect by accident.
    url = os.getenv("LIFELINK_DATABASE_URL") or os.getenv("DATABASE_URL")
    if not url or not (url.startswith("postgresql://") or url.startswith("postgres://") or url.startswith("postgresql+asyncpg://")):
        url = "postgresql+asyncpg://lifelink:lifelink@localhost:5432/lifelink"
    if url.startswith("postgresql://"):
        url = url.replace("postgresql://", "postgresql+asyncpg://", 1)
    elif url.startswith("postgres://"):
        url = url.replace("postgres://", "postgresql+asyncpg://", 1)

    # Supabase and several hosted PostgreSQL providers document URLs with
    # sslmode=require. asyncpg expects the equivalent ssl=require parameter.
    url = _encode_password(url)
    parts = urlsplit(url)
    query = dict(parse_qsl(parts.query, keep_blank_values=True))
    if query.pop("sslmode", None) == "require":
        query["ssl"] = "require"
    return urlunsplit((parts.scheme, parts.netloc, parts.path, urlencode(query), parts.fragment))


def _encode_password(url: str) -> str:
    """Percent-encode a raw password in a connection string.

    Supabase pooler passwords are frequently generated with URL-reserved
    characters such as ``@``, ``#``, ``/``, ``:`` or ``?``. Pasted raw into a
    connection string they break the URL: ``postgresql://postgres.abc:p@ss#1@
    aws-0-region.pooler.supabase.com:6543/postgres`` is truncated at the ``#``
    (a fragment delimiter) and the host parses as ``ss``, so the connection
    fails with "failed to connect". The password must be percent-encoded.

    The password is the text between the first ``:`` after the scheme and the
    LAST ``@`` before the host. Encoding happens on the raw string, before
    ``urlsplit``, so a ``#`` or ``/`` inside the password cannot truncate the
    URL first. An already-encoded password is decoded first so the operation is
    idempotent and never double-encodes a ``%``.
    """
    scheme, sep, rest = url.partition("://")
    if not sep:
        return url
    at = rest.rfind("@")
    if at == -1:
        return url
    userinfo = rest[:at]
    remainder = rest[at + 1:]
    if ":" not in userinfo:
        return url
    user, _, password = userinfo.partition(":")
    if not password:
        return url
    return f"{scheme}://{user}:{quote(unquote(password), safe='')}@{remainder}"


engine = create_async_engine(
    async_database_url(),
    pool_pre_ping=True,
    # Database exceptions can include SQL parameters; keep user/contact data out
    # of SQLAlchemy logs and exception representations.
    hide_parameters=True,
    pool_size=int(os.getenv("DB_POOL_SIZE", "5")),
    max_overflow=int(os.getenv("DB_MAX_OVERFLOW", "10")),
)

AsyncSessionLocal = async_sessionmaker(
    bind=engine,
    class_=AsyncSession,
    expire_on_commit=False,
    autoflush=False,
)


async def get_db_session() -> AsyncGenerator[AsyncSession, None]:
    async with AsyncSessionLocal() as session:
        yield session


async def _ensure_rbac_assigned_by_index(connection) -> None:
    """Create the assignment-actor index only after the RBAC table exists."""
    rbac_user_roles_exists = await connection.scalar(text(
        "SELECT to_regclass('public.lifelink_user_roles') IS NOT NULL"
    ))
    if rbac_user_roles_exists:
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_lifelink_user_roles_assigned_by "
            "ON public.lifelink_user_roles (assigned_by)"
        ))


async def verify_production_schema() -> None:
    """Fail closed when an authenticated deployment is missing reviewed migrations.

    Production startup must never create or alter application tables. Schema
    changes are applied explicitly from the versioned SQL migration directory.
    """
    required_columns = {
        "audit_events": {
            "log_id", "actions", "description", "session_id", "ip_address",
            "timestamp", "device_used", "outcome", "target_type", "target_id",
            "correlation_id",
        },
        "rate_limit_counters": {"bucket_key", "window_start", "hits"},
        # Request create/update paths require this migration-owned column.
        "emergency_requests": {"requester_location_source"},
        "conversation_read_states": {
            "id", "conversation_id", "user_id", "last_read_message_id",
            "last_read_at", "updated_at",
        },
        "conversation_typing_states": {
            "id", "conversation_id", "user_id", "expires_at", "updated_at",
        },
        "lifelink_role_security_findings": {
            "id", "rule_id", "role_key", "severity", "status", "summary",
            "evidence", "occurrences", "created_at", "last_seen_at",
            "resolved_at", "correlation_id",
        },
        "lifelink_security_scanner_runs": {
            "scanner_key", "status", "last_started_at", "last_finished_at",
            "last_succeeded_at", "last_failed_at", "last_findings",
            "last_duration_ms", "consecutive_failures", "last_error_code",
            "updated_at",
        },
        "lifelink_admin_push_subscriptions": {
            "id", "user_id", "endpoint_hash", "encrypted_subscription",
            "encryption_key_version", "created_at", "last_seen_at", "revoked_at",
        },
        "lifelink_admin_notification_deliveries": {
            "id", "source_type", "source_id", "subscription_id", "payload",
            "status", "attempt_count", "next_attempt_at", "created_at",
            "updated_at", "sent_at", "last_error_code",
        },
        "lifelink_admin_mfa_recovery_approvals": {
            "id", "ticket_reference", "target_user_id", "operator_user_id",
            "approved_at", "expires_at", "consumed_at",
        },
        "lifelink_security_subject_blocks": {
            "id", "user_id", "blocked_until", "reason", "created_by",
            "created_at", "revoked_at", "revoked_by",
        },
        "lifelink_admin_push_worker_heartbeats": {
            "worker_id", "state", "started_at", "last_heartbeat_at",
            "last_success_at", "consecutive_failures", "last_error_code",
            "last_delivered_count", "updated_at",
        },
        "lifelink_push_delivery_outcomes": {
            "delivery_id", "event_type", "event_key", "recipient_user_id",
            "state", "http_status", "error_code", "attempt_count",
            "first_attempt_at", "last_attempt_at", "last_success_at",
            "updated_at",
        },
    }
    required_triggers = {
        ("audit_events", "trg_lifelink_normalize_audit_event"),
        ("lifelink_security_alerts", "trg_lifelink_alert_admin_push"),
        ("lifelink_role_security_findings", "trg_lifelink_role_finding_admin_push"),
        ("messages", "trg_lifelink_private_message_broadcast"),
        ("conversation_read_states", "trg_lifelink_conversation_read_state_broadcast"),
        ("conversation_typing_states", "trg_lifelink_conversation_typing_state_broadcast"),
        ("conversation_blocks", "trg_lifelink_conversation_access_revoked_broadcast"),
    }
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
    required_tables = {
        "lifelink_profiles",
        "donors",
        "donor_profiles",
        "facilities",
        "emergency_requests",
        "request_matches",
        "donor_contact_requests",
        "donor_location_shares",
        "conversations",
        "messages",
        "conversation_read_states",
        "conversation_typing_states",
        "rate_limit_counters",
        "saved_messages",
        "contact_shares",
        "conversation_blocks",
        "lifelink_user_sessions",
        "lifelink_security_alerts",
        "lifelink_role_security_findings",
        "lifelink_security_scanner_runs",
        "lifelink_admin_push_subscriptions",
        "lifelink_admin_push_worker_heartbeats",
        "lifelink_push_delivery_outcomes",
        "lifelink_admin_notification_deliveries",
        "lifelink_roles",
        "lifelink_role_permissions",
        "lifelink_permissions",
        "lifelink_user_roles",
        "lifelink_admin_mfa_recovery_approvals",
        "lifelink_security_subject_blocks",
    }
    required_indexes = {
        "ix_rate_limit_counters_window_start",
        "ux_audit_events_log_id",
        "ix_audit_events_actions_timestamp",
        "ix_audit_events_session_id",
        "ix_audit_events_correlation_id",
        "ix_audit_events_denied_peer_time",
        "ix_audit_events_denied_actor_action_time",
        "ix_lifelink_user_roles_assigned_by",
        "ix_lifelink_recovery_active_approvals",
        "ix_lifelink_security_subject_blocks_expiry",
        "ix_lifelink_admin_push_worker_heartbeat",
        "ix_lifelink_push_delivery_outcomes_recent",
        "ix_lifelink_push_delivery_outcomes_retry",
        "ix_lifelink_security_scanner_runs_status",
        "ix_lifelink_admin_push_subscriptions_user_active",
        "ix_lifelink_admin_notification_delivery_due",
        "ix_conversation_read_states_user_conversation",
        "ix_conversation_typing_states_expires_at",
    }
    required_constraints = {
        ("audit_events", "ck_audit_events_actions"),
        ("audit_events", "ck_audit_events_outcome"),
        ("lifelink_admin_mfa_recovery_approvals", "ck_lifelink_recovery_expiry"),
        ("lifelink_admin_mfa_recovery_approvals", "ck_lifelink_recovery_operator_not_target"),
        ("lifelink_admin_mfa_recovery_approvals", "uq_lifelink_recovery_operator_ticket"),
        ("conversation_read_states", "uq_conversation_read_states_conversation_user"),
        ("conversation_typing_states", "uq_conversation_typing_states_conversation_user"),
    }
    required_rls_tables = {
        "audit_events",
        "rate_limit_counters",
        "lifelink_admin_push_worker_heartbeats",
        "lifelink_push_delivery_outcomes",
        "lifelink_admin_mfa_recovery_approvals",
        "lifelink_admin_notification_deliveries",
        "lifelink_admin_push_subscriptions",
        "lifelink_permissions",
        "lifelink_role_permissions",
        "lifelink_roles",
        "lifelink_role_security_findings",
        "lifelink_security_alerts",
        "lifelink_security_scanner_runs",
        "lifelink_security_subject_blocks",
        "lifelink_user_roles",
        "lifelink_user_sessions",
        "conversation_read_states",
        "conversation_typing_states",
    }
    async with engine.connect() as connection:
        missing_tables = await connection.execute(
            text(
                "SELECT required.table_name FROM unnest(CAST(:table_names AS text[])) "
                "AS required(table_name) "
                "WHERE to_regclass('public.' || required.table_name) IS NULL "
                "ORDER BY required.table_name"
            ),
            {"table_names": sorted(required_tables)},
        )
        missing = [f"table:{row[0]}" for row in missing_tables.fetchall()]
        rls_result = await connection.execute(
            text(
                "SELECT required.table_name FROM unnest(CAST(:table_names AS text[])) "
                "AS required(table_name) "
                "WHERE NOT EXISTS ("
                "SELECT 1 FROM pg_class relation "
                "JOIN pg_namespace namespace ON namespace.oid = relation.relnamespace "
                "WHERE namespace.nspname = 'public' AND relation.relname = required.table_name "
                "AND relation.relrowsecurity"
                ") ORDER BY required.table_name"
            ),
            {"table_names": sorted(required_rls_tables)},
        )
        missing.extend(f"rls:{row[0]}" for row in rls_result.fetchall())
        client_grants = await connection.execute(
            text(
                "SELECT required.table_name, client_role.rolname "
                "FROM unnest(CAST(:table_names AS text[])) AS required(table_name) "
                "JOIN pg_class relation ON relation.relname = required.table_name "
                "JOIN pg_namespace namespace ON namespace.oid = relation.relnamespace "
                "AND namespace.nspname = 'public' "
                "CROSS JOIN pg_roles client_role "
                "WHERE client_role.rolname IN ('anon', 'authenticated') "
                "AND ("
                "has_table_privilege(client_role.oid, relation.oid, 'SELECT') OR "
                "has_table_privilege(client_role.oid, relation.oid, 'INSERT') OR "
                "has_table_privilege(client_role.oid, relation.oid, 'UPDATE') OR "
                "has_table_privilege(client_role.oid, relation.oid, 'DELETE') OR "
                "has_table_privilege(client_role.oid, relation.oid, 'TRUNCATE') OR "
                "has_table_privilege(client_role.oid, relation.oid, 'REFERENCES') OR "
                "has_table_privilege(client_role.oid, relation.oid, 'TRIGGER')"
                ") ORDER BY required.table_name, client_role.rolname"
            ),
            {"table_names": sorted(required_rls_tables)},
        )
        missing.extend(
            f"grant:{row[0]}.{row[1]}" for row in client_grants.fetchall()
        )
        restriction_index = await connection.scalar(text(
            "SELECT EXISTS ("
            "SELECT 1 FROM pg_index i "
            "JOIN pg_class idx ON idx.oid = i.indexrelid "
            "JOIN pg_class tbl ON tbl.oid = i.indrelid "
            "JOIN pg_namespace ns ON ns.oid = tbl.relnamespace "
            "JOIN pg_attribute a ON a.attrelid = tbl.oid AND a.attnum = i.indkey[0] "
            "WHERE ns.nspname = 'public' AND tbl.relname = 'lifelink_security_subject_blocks' "
            "AND idx.relkind = 'i' AND i.indisunique AND i.indisvalid AND i.indisready "
            "AND i.indnkeyatts = 1 AND a.attname = 'user_id' "
            "AND regexp_replace(pg_get_expr(i.indpred, i.indrelid), '[()\\s]', '', 'g') "
            "IN ('revoked_atISNULL', 'revoked_atISNULL::boolean')"
            ")"
        ))
        if not restriction_index:
            missing.append("index:lifelink_security_subject_blocks(user_id) WHERE revoked_at IS NULL")
        missing_indexes = await connection.execute(
            text(
                "SELECT required.index_name FROM unnest(CAST(:index_names AS text[])) "
                "AS required(index_name) "
                "WHERE NOT EXISTS ("
                "SELECT 1 FROM pg_class index_row "
                "JOIN pg_namespace namespace ON namespace.oid = index_row.relnamespace "
                "JOIN pg_index index_definition ON index_definition.indexrelid = index_row.oid "
                "WHERE namespace.nspname = 'public' AND index_row.relname = required.index_name "
                "AND index_definition.indisvalid AND index_definition.indisready"
                ") ORDER BY required.index_name"
            ),
            {"index_names": sorted(required_indexes)},
        )
        missing.extend(f"index:{row[0]}" for row in missing_indexes.fetchall())
        missing_constraints = await connection.execute(
            text(
                "SELECT required.table_name, required.constraint_name "
                "FROM unnest(CAST(:table_names AS text[]), CAST(:constraint_names AS text[])) "
                "AS required(table_name, constraint_name) "
                "WHERE NOT EXISTS ("
                "SELECT 1 FROM pg_constraint constraint_row "
                "JOIN pg_class relation ON relation.oid = constraint_row.conrelid "
                "JOIN pg_namespace namespace ON namespace.oid = relation.relnamespace "
                "WHERE namespace.nspname = 'public' AND relation.relname = required.table_name "
                "AND constraint_row.conname = required.constraint_name "
                "AND constraint_row.convalidated"
                ") ORDER BY required.table_name, required.constraint_name"
            ),
            {
                "table_names": [item[0] for item in sorted(required_constraints)],
                "constraint_names": [item[1] for item in sorted(required_constraints)],
            },
        )
        missing.extend(
            f"constraint:{row[0]}.{row[1]}" for row in missing_constraints.fetchall()
        )
        backend_rls_access = await connection.execute(
            text(
                "WITH required(table_name, privileges) AS (VALUES "
                "('audit_events', ARRAY['SELECT', 'INSERT']::text[]), "
                "('rate_limit_counters', ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE']::text[]), "
                "('lifelink_admin_push_worker_heartbeats', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('lifelink_push_delivery_outcomes', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('lifelink_admin_mfa_recovery_approvals', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('lifelink_admin_notification_deliveries', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('lifelink_admin_push_subscriptions', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('lifelink_permissions', ARRAY['SELECT']::text[]), "
                "('lifelink_role_permissions', ARRAY['SELECT']::text[]), "
                "('lifelink_roles', ARRAY['SELECT']::text[]), "
                "('lifelink_role_security_findings', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('lifelink_security_alerts', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('lifelink_security_scanner_runs', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('lifelink_security_subject_blocks', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('lifelink_user_roles', ARRAY['SELECT']::text[]), "
                "('lifelink_user_sessions', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('conversation_read_states', ARRAY['SELECT', 'INSERT', 'UPDATE']::text[]), "
                "('conversation_typing_states', ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE']::text[])) "
                "SELECT required.table_name FROM required "
                "JOIN pg_class relation ON relation.relname = required.table_name "
                "JOIN pg_namespace namespace ON namespace.oid = relation.relnamespace "
                "AND namespace.nspname = 'public' "
                "CROSS JOIN pg_roles backend_role "
                "WHERE backend_role.rolname = current_user AND ("
                "(NOT (backend_role.rolsuper OR backend_role.rolbypassrls OR "
                "(pg_has_role(backend_role.oid, relation.relowner, 'USAGE') AND NOT relation.relforcerowsecurity))) "
                "OR EXISTS (SELECT 1 FROM unnest(required.privileges) AS privilege(name) "
                "WHERE NOT has_table_privilege(backend_role.oid, relation.oid, privilege.name))) "
                "ORDER BY required.table_name"
            )
        )
        missing.extend(
            f"rls_backend_access:{row[0]}" for row in backend_rls_access.fetchall()
        )
        missing_triggers = await connection.execute(
            text(
                "SELECT required.table_name, required.trigger_name "
                "FROM unnest(CAST(:trigger_table_names AS text[]), "
                "CAST(:trigger_names AS text[])) AS required(table_name, trigger_name) "
                "WHERE NOT EXISTS ("
                "SELECT 1 FROM pg_trigger AS trigger_row "
                "JOIN pg_class AS relation ON relation.oid = trigger_row.tgrelid "
                "JOIN pg_namespace AS namespace ON namespace.oid = relation.relnamespace "
                "WHERE namespace.nspname = 'public' "
                "AND relation.relname = required.table_name "
                "AND trigger_row.tgname = required.trigger_name "
                "AND NOT trigger_row.tgisinternal "
                "AND trigger_row.tgenabled IN ('O', 'A')"
                ") ORDER BY required.table_name, required.trigger_name"
            ),
            {
                "trigger_table_names": [item[0] for item in sorted(required_triggers)],
                "trigger_names": [item[1] for item in sorted(required_triggers)],
            },
        )
        missing.extend(
            f"trigger:{row[0]}.{row[1]}" for row in missing_triggers.fetchall()
        )
        missing_private_functions = await connection.execute(
            text(
                "SELECT required.function_name FROM unnest(CAST(:function_names AS text[])) "
                "AS required(function_name) "
                "WHERE to_regprocedure('lifelink_private.' || required.function_name || '(text)') IS NULL "
                "ORDER BY required.function_name"
            ),
            {"function_names": sorted(required_private_functions)},
        )
        missing.extend(
            f"private_function:{row[0]}" for row in missing_private_functions.fetchall()
        )
        missing_private_trigger_functions = await connection.execute(
            text(
                "SELECT required.function_name FROM unnest(CAST(:function_names AS text[])) "
                "AS required(function_name) "
                "WHERE to_regprocedure('lifelink_private.' || required.function_name || '()') IS NULL "
                "ORDER BY required.function_name"
            ),
            {"function_names": sorted(required_private_trigger_functions)},
        )
        missing.extend(
            f"private_function:{row[0]}" for row in missing_private_trigger_functions.fetchall()
        )

        realtime_send_available = await connection.scalar(text(
            "SELECT to_regprocedure('realtime.send(jsonb,text,text,boolean)') IS NOT NULL"
        ))
        if not realtime_send_available:
            missing.append("realtime_function:realtime.send")
        realtime_rls_enabled = await connection.scalar(text(
            "SELECT COALESCE((SELECT relrowsecurity FROM pg_class "
            "WHERE oid = to_regclass('realtime.messages')), false)"
        ))
        if not realtime_rls_enabled:
            missing.append("realtime_rls:messages")
        realtime_policy_exists = await connection.scalar(text(
            "SELECT EXISTS (SELECT 1 FROM pg_policies "
            "WHERE schemaname = 'realtime' AND tablename = 'messages' "
            "AND policyname = 'lifelink_participants_receive_private_conversation_message_hints' "
            "AND cmd = 'SELECT' AND roles @> ARRAY['authenticated']::name[])"
        ))
        if not realtime_policy_exists:
            missing.append("realtime_policy:lifelink_participants_receive_private_conversation_message_hints")
        realtime_authorization_grants = await connection.scalar(text(
            "SELECT "
            "COALESCE(has_table_privilege('authenticated', to_regclass('realtime.messages'), 'SELECT'), false) "
            "AND COALESCE(has_function_privilege('authenticated', to_regprocedure('realtime.topic()'), 'EXECUTE'), false) "
            "AND COALESCE(has_schema_privilege('authenticated', to_regnamespace('realtime'), 'USAGE'), false) "
            "AND COALESCE(has_schema_privilege('authenticated', to_regnamespace('lifelink_private'), 'USAGE'), false) "
            "AND COALESCE(has_function_privilege('authenticated', to_regprocedure('lifelink_private.can_receive_conversation_broadcast(text)'), 'EXECUTE'), false) "
            "AND COALESCE(has_function_privilege('authenticated', to_regprocedure('lifelink_private.can_receive_conversation_access_event(text)'), 'EXECUTE'), false) "
            "AND NOT COALESCE(has_schema_privilege('anon', to_regnamespace('lifelink_private'), 'USAGE'), false) "
            "AND NOT COALESCE(has_function_privilege('anon', to_regprocedure('lifelink_private.can_receive_conversation_broadcast(text)'), 'EXECUTE'), false) "
            "AND NOT COALESCE(has_function_privilege('anon', to_regprocedure('lifelink_private.can_receive_conversation_access_event(text)'), 'EXECUTE'), false)"
        ))
        if not realtime_authorization_grants:
            missing.append("realtime_authorization_grants:participant_only")

        for table_name, columns in required_columns.items():
            result = await connection.execute(
                text(
                    "SELECT required.column_name FROM unnest(CAST(:column_names AS text[])) "
                    "AS required(column_name) "
                    "WHERE NOT EXISTS (SELECT 1 FROM information_schema.columns "
                    "WHERE table_schema = 'public' AND table_name = :table_name "
                    "AND column_name = required.column_name) "
                    "ORDER BY required.column_name"
                ),
                {"table_name": table_name, "column_names": sorted(columns)},
            )
            missing.extend(f"column:{table_name}.{row[0]}" for row in result.fetchall())
        restriction_identity_type = await connection.scalar(text(
            "SELECT data_type FROM information_schema.columns "
            "WHERE table_schema = 'public' "
            "AND table_name = 'lifelink_security_subject_blocks' AND column_name = 'user_id'"
        ))
        if restriction_identity_type != "uuid":
            missing.append("column_type:lifelink_security_subject_blocks.user_id=uuid")
        rate_limit_window_type = await connection.scalar(text(
            "SELECT data_type FROM information_schema.columns "
            "WHERE table_schema = 'public' "
            "AND table_name = 'rate_limit_counters' AND column_name = 'window_start'"
        ))
        if rate_limit_window_type != "bigint":
            missing.append("column_type:rate_limit_counters.window_start=bigint")
    if missing:
        details = ", ".join(missing)
        raise RuntimeError(
            "LifeLink production database schema is incomplete. Apply and reconcile "
            "the reviewed SQL migrations before starting the authenticated API. "
            f"Missing objects: {details}"
        )


async def create_all_tables() -> None:
    # An authenticated deployment is treated as production. It may opt into
    # schema bootstrap only through an explicit emergency/development override.
    # The default production path validates the reviewed schema and performs no DDL.
    auth_required = env_bool("LIFELINK_AUTH_REQUIRED", True)
    bootstrap_allowed = env_bool("LIFELINK_ALLOW_SCHEMA_BOOTSTRAP", False)
    is_render = bool(os.getenv("RENDER_SERVICE_ID")) or env_bool("RENDER", False)
    if is_render and bootstrap_allowed:
        raise RuntimeError(
            "LifeLink schema bootstrap is forbidden on Render. Apply reviewed SQL "
            "migrations before deployment instead."
        )
    if auth_required and bootstrap_allowed:
        raise RuntimeError(
            "LifeLink schema bootstrap is forbidden when authentication is required. "
            "Apply reviewed SQL migrations before starting the authenticated API."
        )
    if auth_required or is_render:
        await verify_production_schema()
        return
    async with engine.begin() as connection:
        await connection.run_sync(Base.metadata.create_all)
        # A fresh database may not have applied the RBAC registry migration yet.
        await _ensure_rbac_assigned_by_index(connection)
        # create_all() creates new tables but does not add columns to tables that
        # already exist. Keep the requester location-source upgrade here as well
        # as sql/014_requester_location_source.sql so existing Render databases
        # receive it during the normal API startup path.
        await connection.execute(text(
            "ALTER TABLE emergency_requests "
            "ADD COLUMN IF NOT EXISTS requester_location_source VARCHAR(32) "
            "NOT NULL DEFAULT 'unknown'"
        ))
        request_source_constraint_exists = await connection.scalar(text(
            "SELECT EXISTS (SELECT 1 FROM pg_constraint "
            "WHERE conname = 'ck_emergency_requests_requester_location_source' "
            "AND conrelid = 'emergency_requests'::regclass)"
        ))
        if not request_source_constraint_exists:
            await connection.execute(text(
                "ALTER TABLE emergency_requests "
                "ADD CONSTRAINT ck_emergency_requests_requester_location_source "
                "CHECK (requester_location_source IN "
                "('fused', 'gps', 'network', 'passive', 'unknown', "
                "'manual_pin', 'manual_coordinates', 'facility'))"
            ))
        await connection.execute(text(
            "ALTER TABLE lifelink_profiles ADD COLUMN IF NOT EXISTS fcm_token VARCHAR(4096)"
        ))
        await connection.execute(text(
            "ALTER TABLE donors "
            "ADD COLUMN IF NOT EXISTS user_id VARCHAR(128), "
            "ADD COLUMN IF NOT EXISTS last_location_precision_meters INTEGER NOT NULL DEFAULT 500, "
            "ADD COLUMN IF NOT EXISTS donor_note TEXT NOT NULL DEFAULT '', "
            "ADD COLUMN IF NOT EXISTS preferred_contact_method VARCHAR(32) NOT NULL DEFAULT 'in_app', "
            "ADD COLUMN IF NOT EXISTS pause_reason VARCHAR(240), "
            "ADD COLUMN IF NOT EXISTS profile_visible BOOLEAN NOT NULL DEFAULT TRUE, "
            "ADD COLUMN IF NOT EXISTS map_visible BOOLEAN NOT NULL DEFAULT FALSE, "
            "ADD COLUMN IF NOT EXISTS map_visibility_updated_at TIMESTAMPTZ, "
            "ADD COLUMN IF NOT EXISTS exact_location_sharing_enabled BOOLEAN NOT NULL DEFAULT FALSE, "
            "ADD COLUMN IF NOT EXISTS last_presence_at TIMESTAMPTZ, "
            "ADD COLUMN IF NOT EXISTS last_location_provider VARCHAR(24)"
        ))
        provider_constraint_exists = await connection.scalar(text(
            "SELECT EXISTS (SELECT 1 FROM pg_constraint "
            "WHERE conname = 'ck_donors_last_location_provider')"
        ))
        if not provider_constraint_exists:
            await connection.execute(text(
                "ALTER TABLE donors ADD CONSTRAINT ck_donors_last_location_provider "
                "CHECK (last_location_provider IS NULL OR "
                "last_location_provider IN ('fused', 'gps', 'network', 'passive', 'unknown'))"
            ))
        # Legacy availability timestamps are not evidence of a GPS fix. Keep
        # last_presence_at NULL until the server records an actual presence update.
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_donors_last_presence_at ON donors (last_presence_at)"
        ))
        await connection.execute(text(
            "ALTER TABLE lifelink_profiles "
            "ADD COLUMN IF NOT EXISTS fcm_token VARCHAR(4096), "
            "ADD COLUMN IF NOT EXISTS can_request BOOLEAN NOT NULL DEFAULT TRUE, "
            "ADD COLUMN IF NOT EXISTS can_donate BOOLEAN NOT NULL DEFAULT FALSE"
        ))
        await connection.execute(text(
            "UPDATE lifelink_profiles SET can_donate = TRUE WHERE role = 'donor' AND can_donate = FALSE"
        ))
        # Admin API audit queries require these additive columns. Keep this
        # idempotent startup migration aligned with sql/011_admin_audit_metadata.sql
        # because this service currently performs schema upgrades during startup.
        await connection.execute(text(
            "ALTER TABLE audit_events "
            "ADD COLUMN IF NOT EXISTS outcome VARCHAR(16) NOT NULL DEFAULT 'success', "
            "ADD COLUMN IF NOT EXISTS target_type VARCHAR(64), "
            "ADD COLUMN IF NOT EXISTS target_id VARCHAR(128), "
            "ADD COLUMN IF NOT EXISTS correlation_id VARCHAR(80)"
        ))
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_audit_events_created_at "
            "ON audit_events (created_at DESC)"
        ))
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_audit_events_action_created_at "
            "ON audit_events (action, created_at DESC)"
        ))
        # Add the required IDS/IPS audit context while preserving the existing
        # audit_events identifiers and query compatibility.
        await connection.execute(text(
            "ALTER TABLE audit_events "
            "ADD COLUMN IF NOT EXISTS log_id UUID, "
            "ADD COLUMN IF NOT EXISTS actions VARCHAR(16) NOT NULL DEFAULT 'OTHER', "
            "ADD COLUMN IF NOT EXISTS description TEXT NOT NULL DEFAULT '', "
            "ADD COLUMN IF NOT EXISTS session_id VARCHAR(128), "
            "ADD COLUMN IF NOT EXISTS ip_address VARCHAR(64), "
            "ADD COLUMN IF NOT EXISTS timestamp TIMESTAMPTZ, "
            "ADD COLUMN IF NOT EXISTS device_used VARCHAR(255) NOT NULL DEFAULT 'unknown'"
        ))
        await connection.execute(text(
            "UPDATE audit_events SET log_id = gen_random_uuid() WHERE log_id IS NULL"
        ))
        await connection.execute(text(
            "UPDATE audit_events SET timestamp = created_at WHERE timestamp IS NULL"
        ))
        await connection.execute(text(
            "ALTER TABLE audit_events "
            "ALTER COLUMN log_id SET NOT NULL, "
            "ALTER COLUMN timestamp SET DEFAULT now(), "
            "ALTER COLUMN timestamp SET NOT NULL"
        ))
        await connection.execute(text(
            "CREATE UNIQUE INDEX IF NOT EXISTS ux_audit_events_log_id ON audit_events (log_id)"
        ))
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_audit_events_session_timestamp "
            "ON audit_events (session_id, timestamp DESC)"
        ))
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_audit_events_actor_timestamp "
            "ON audit_events (actor_id, timestamp DESC)"
        ))
        # Server-observed sessions support administrator session inventory and
        # immediate application-level revocation on protected admin endpoints.
        await connection.execute(text(
            "CREATE TABLE IF NOT EXISTS lifelink_user_sessions ("
            "session_id VARCHAR(128) PRIMARY KEY, "
            "user_id VARCHAR(128) NOT NULL, "
            "device_used VARCHAR(255) NOT NULL DEFAULT 'unknown', "
            "ip_address VARCHAR(64), "
            "created_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
            "last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
            "expires_at TIMESTAMPTZ, "
            "revoked_at TIMESTAMPTZ, "
            "revoked_by VARCHAR(128), "
            "status VARCHAR(16) NOT NULL DEFAULT 'active' "
            "CHECK (status IN ('active', 'revoked', 'expired')))"
        ))
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_lifelink_user_sessions_user_seen "
            "ON lifelink_user_sessions (user_id, last_seen_at DESC)"
        ))
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_lifelink_user_sessions_status_seen "
            "ON lifelink_user_sessions (status, last_seen_at DESC)"
        ))
        await connection.execute(text(
            "CREATE TABLE IF NOT EXISTS lifelink_security_alerts ("
            "id UUID PRIMARY KEY DEFAULT gen_random_uuid(), "
            "rule_id VARCHAR(64) NOT NULL, "
            "severity VARCHAR(16) NOT NULL CHECK (severity IN ('critical', 'high', 'medium', 'low')), "
            "status VARCHAR(20) NOT NULL DEFAULT 'open' CHECK "
            "(status IN ('open', 'acknowledged', 'investigating', 'resolved', 'false_positive')), "
            "user_id VARCHAR(128) NOT NULL, "
            "session_id VARCHAR(128), "
            "summary TEXT NOT NULL, "
            "evidence JSONB NOT NULL DEFAULT '{}'::jsonb, "
            "occurrences INTEGER NOT NULL DEFAULT 1, "
            "created_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
            "last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
            "acknowledged_at TIMESTAMPTZ, "
            "acknowledged_by VARCHAR(128), "
            "resolved_at TIMESTAMPTZ, "
            "resolved_by VARCHAR(128), "
            "correlation_id VARCHAR(80))"
        ))
        await connection.execute(text(
            "CREATE UNIQUE INDEX IF NOT EXISTS ux_lifelink_security_alerts_open_rule_user "
            "ON lifelink_security_alerts (rule_id, user_id) "
            "WHERE status IN ('open', 'acknowledged', 'investigating')"
        ))
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_lifelink_security_alerts_status_created "
            "ON lifelink_security_alerts (status, created_at DESC)"
        ))
        # Role-scoped RBAC-03 findings remain separate from user-scoped alerts.
        # Keep startup schema creation aligned with migration 021 for idempotent deploys.
        await connection.execute(text(
            "CREATE TABLE IF NOT EXISTS lifelink_role_security_findings ("
            "id UUID PRIMARY KEY DEFAULT gen_random_uuid(), "
            "rule_id VARCHAR(64) NOT NULL, "
            "role_key VARCHAR(64) NOT NULL, "
            "severity VARCHAR(16) NOT NULL CHECK (severity IN ('critical', 'high', 'medium', 'low')), "
            "status VARCHAR(20) NOT NULL DEFAULT 'open' CHECK "
            "(status IN ('open', 'acknowledged', 'investigating', 'resolved', 'false_positive')), "
            "summary TEXT NOT NULL, "
            "evidence JSONB NOT NULL DEFAULT '{}'::jsonb, "
            "occurrences INTEGER NOT NULL DEFAULT 1 CHECK (occurrences >= 1), "
            "created_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
            "last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
            "resolved_at TIMESTAMPTZ, "
            "correlation_id VARCHAR(80))"
        ))
        await connection.execute(text(
            "CREATE UNIQUE INDEX IF NOT EXISTS ux_lifelink_role_security_findings_open_rule_role "
            "ON lifelink_role_security_findings (rule_id, role_key) "
            "WHERE status IN ('open', 'acknowledged', 'investigating')"
        ))
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_lifelink_role_security_findings_status_created "
            "ON lifelink_role_security_findings (status, created_at DESC)"
        ))
        await connection.execute(text(
            "ALTER TABLE lifelink_role_security_findings ENABLE ROW LEVEL SECURITY"
        ))
        await connection.execute(text(
            "REVOKE ALL ON TABLE lifelink_role_security_findings FROM PUBLIC"
        ))
        if await connection.scalar(text("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon')")):
            await connection.execute(text(
                "REVOKE ALL ON TABLE lifelink_role_security_findings FROM anon"
            ))
        if await connection.scalar(text("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated')")):
            await connection.execute(text(
                "REVOKE ALL ON TABLE lifelink_role_security_findings FROM authenticated"
            ))
        # Persist scanner health independently of process logs so administrators
        # can distinguish a healthy zero-finding scan from a scanner that stopped.
        await connection.execute(text(
            "CREATE TABLE IF NOT EXISTS lifelink_security_scanner_runs ("
            "scanner_key VARCHAR(64) PRIMARY KEY, "
            "status VARCHAR(16) NOT NULL DEFAULT 'never_run' CHECK "
            "(status IN ('never_run', 'running', 'succeeded', 'failed')), "
            "last_started_at TIMESTAMPTZ, "
            "last_finished_at TIMESTAMPTZ, "
            "last_succeeded_at TIMESTAMPTZ, "
            "last_failed_at TIMESTAMPTZ, "
            "last_findings INTEGER NOT NULL DEFAULT 0 CHECK (last_findings >= 0), "
            "last_duration_ms INTEGER CHECK (last_duration_ms IS NULL OR last_duration_ms >= 0), "
            "consecutive_failures INTEGER NOT NULL DEFAULT 0 CHECK (consecutive_failures >= 0), "
            "last_error_code VARCHAR(64), "
            "updated_at TIMESTAMPTZ NOT NULL DEFAULT now())"
        ))
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_lifelink_security_scanner_runs_status "
            "ON lifelink_security_scanner_runs (status, updated_at DESC)"
        ))
        await connection.execute(text(
            "ALTER TABLE lifelink_security_scanner_runs ENABLE ROW LEVEL SECURITY"
        ))
        await connection.execute(text(
            "REVOKE ALL ON TABLE lifelink_security_scanner_runs FROM PUBLIC"
        ))
        if await connection.scalar(text("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon')")):
            await connection.execute(text(
                "REVOKE ALL ON TABLE lifelink_security_scanner_runs FROM anon"
            ))
        if await connection.scalar(text("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated')")):
            await connection.execute(text(
                "REVOKE ALL ON TABLE lifelink_security_scanner_runs FROM authenticated"
            ))
        # Temporary account containment is backend-only and applies across
        # requester, donor, and Admin API routes after authenticated identity.
        await connection.execute(text(
            "CREATE TABLE IF NOT EXISTS lifelink_security_subject_blocks ("
            "id UUID PRIMARY KEY DEFAULT gen_random_uuid(), "
            "user_id UUID NOT NULL, blocked_until TIMESTAMPTZ NOT NULL, "
            "reason VARCHAR(500) NOT NULL, created_by VARCHAR(128) NOT NULL, "
            "created_at TIMESTAMPTZ NOT NULL DEFAULT now(), revoked_at TIMESTAMPTZ, "
            "revoked_by VARCHAR(128), CHECK (length(btrim(reason)) >= 5), "
            "CHECK ((revoked_at IS NULL AND revoked_by IS NULL) OR "
            "(revoked_at IS NOT NULL AND revoked_by IS NOT NULL)))"
        ))
        await connection.execute(text(
            "CREATE UNIQUE INDEX IF NOT EXISTS ux_lifelink_security_subject_blocks_unrevoked_user "
            "ON lifelink_security_subject_blocks (user_id) WHERE revoked_at IS NULL"
        ))
        await connection.execute(text(
            "CREATE INDEX IF NOT EXISTS ix_lifelink_security_subject_blocks_expiry "
            "ON lifelink_security_subject_blocks (blocked_until) WHERE revoked_at IS NULL"
        ))
        await connection.execute(text(
            "ALTER TABLE lifelink_security_subject_blocks ENABLE ROW LEVEL SECURITY"
        ))
        await connection.execute(text(
            "REVOKE ALL ON TABLE lifelink_security_subject_blocks FROM PUBLIC"
        ))
        if await connection.scalar(text("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon')")):
            await connection.execute(text(
                "REVOKE ALL ON TABLE lifelink_security_subject_blocks FROM anon"
            ))
        if await connection.scalar(text("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated')")):
            await connection.execute(text(
                "REVOKE ALL ON TABLE lifelink_security_subject_blocks FROM authenticated"
            ))
        if await connection.scalar(text("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role')")):
            await connection.execute(text(
                "GRANT SELECT, INSERT, UPDATE ON TABLE lifelink_security_subject_blocks TO service_role"
            ))
