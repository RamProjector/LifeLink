"""Real PostgreSQL integration tests for selected LifeLink security migrations 021-048.

Run locally from lifelink_fastapi with:
    pip install -r requirements-dev.txt
    pip install pgserver
    pytest -q tests/test_security_migrations_postgres.py

The fixture starts an isolated, temporary PostgreSQL server. It creates only
synthetic auth identities and audit rows; it never connects to Supabase.
"""
from __future__ import annotations

import asyncio
import tempfile
import uuid
from datetime import datetime
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import parse_qs, urlsplit

import pytest

ROOT = Path(__file__).resolve().parents[1]
pgserver = pytest.importorskip("pgserver")
import asyncpg
from sqlalchemy import text
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine


@pytest.fixture(scope="module")
def pg_url():
    server = pgserver.get_server(tempfile.mkdtemp(prefix="lifelink-migrations-"))
    host = parse_qs(urlsplit(server.get_uri()).query)["host"][0]
    yield f"postgresql://postgres@/postgres?host={host}"
    server.cleanup()


async def connect(pg_url: str):
    host = parse_qs(urlsplit(pg_url).query)["host"][0]
    return await asyncpg.connect(user="postgres", database="postgres", host=host)


async def reset_database(conn, *, seed_legacy_audit: bool = False) -> None:
    # Roles are cluster-scoped; create the Supabase-like roles once per server.
    for role_sql in (
        "CREATE ROLE anon NOLOGIN",
        "CREATE ROLE authenticated NOLOGIN",
        "CREATE ROLE service_role NOLOGIN BYPASSRLS",
    ):
        role_name = role_sql.split()[2]
        exists = await conn.fetchval("SELECT 1 FROM pg_roles WHERE rolname = $1", role_name)
        if not exists:
            await conn.execute(role_sql)

    await conn.execute("DROP SCHEMA IF EXISTS public CASCADE")
    await conn.execute("CREATE SCHEMA public")
    await conn.execute("GRANT USAGE ON SCHEMA public TO service_role")
    await conn.execute("DROP SCHEMA IF EXISTS auth CASCADE")
    await conn.execute("CREATE SCHEMA auth")
    await conn.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT ALL ON TABLES TO service_role")
    await conn.execute("""
        CREATE TABLE auth.users (
            id UUID PRIMARY KEY,
            email TEXT UNIQUE,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now()
        )
    """)

    # Recreate the actual application prerequisites used by migrations 017-034.
    await conn.execute((ROOT / "sql" / "005_audit_events.sql").read_text(encoding="utf-8"))
    if seed_legacy_audit:
        await conn.execute("""
            INSERT INTO public.audit_events
                (id, actor_id, action, metadata, created_at)
            VALUES
                ('legacy-created', 'synthetic-user', 'user.created',
                 '{"session_id":"legacy-session","correlation_id":"legacy-correlation"}',
                 '2026-01-02T03:04:05Z'),
                ('legacy-viewed', 'synthetic-user', 'request.viewed', '{}',
                 '2026-01-02T03:05:05Z')
        """)
    for filename in (
        "017_ids_ips_audit_foundation.sql",
        "018_user_session_registry.sql",
        "019_security_alerts.sql",
        "020_rbac_role_permission_registry.sql",
    ):
        await conn.execute((ROOT / "sql" / filename).read_text(encoding="utf-8"))


async def apply(conn, filename: str) -> None:
    await conn.execute((ROOT / "sql" / filename).read_text(encoding="utf-8"))


def test_031_rejects_an_existing_index_with_the_wrong_definition(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            for filename in (
                "021_role_policy_integrity_findings.sql",
                "022_security_scanner_health.sql",
                "023_rbac_assigned_by_index.sql",
                "024_three_product_roles.sql",
                "025_admin_web_push_delivery.sql",
                "026_audit_event_contract.sql",
                "027_admin_mfa_two_operator_recovery.sql",
                "028_admin_mfa_recovery_permission.sql",
                "029_security_subject_blocks.sql",
                "030_security_alerts_and_sessions_rls.sql",
            ):
                await apply(conn, filename)
            await conn.execute(
                "CREATE INDEX ix_audit_events_denied_peer_time "
                "ON public.audit_events (actor_id) WHERE outcome = 'denied'"
            )
            with pytest.raises(asyncpg.RaiseError, match="unexpected table, access method"):
                await apply(conn, "031_ids_ips_audit_correlation_indexes.sql")
        finally:
            await conn.close()

    asyncio.run(scenario())



def test_031_rejects_an_existing_index_with_wrong_sort_direction(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            for filename in (
                "021_role_policy_integrity_findings.sql",
                "022_security_scanner_health.sql",
                "023_rbac_assigned_by_index.sql",
                "024_three_product_roles.sql",
                "025_admin_web_push_delivery.sql",
                "026_audit_event_contract.sql",
                "027_admin_mfa_two_operator_recovery.sql",
                "028_admin_mfa_recovery_permission.sql",
                "029_security_subject_blocks.sql",
                "030_security_alerts_and_sessions_rls.sql",
            ):
                await apply(conn, filename)
            await conn.execute(
                "CREATE INDEX ix_audit_events_denied_peer_time "
                'ON public.audit_events (ip_address ASC, "timestamp" ASC) '
                "INCLUDE (actor_id, action) "
                "WHERE outcome = 'denied' AND ip_address IS NOT NULL"
            )
            with pytest.raises(asyncpg.RaiseError, match="sort direction"):
                await apply(conn, "031_ids_ips_audit_correlation_indexes.sql")
        finally:
            await conn.close()

    asyncio.run(scenario())

def test_security_migrations_apply_twice_and_enforce_contracts(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            # Seed legacy rows before 017 adds NOT NULL envelope columns.
            await reset_database(conn, seed_legacy_audit=True)

            migrations = [f"{number:03d}_{name}.sql" for number, name in (
                (21, "role_policy_integrity_findings"),
                (22, "security_scanner_health"),
                (23, "rbac_assigned_by_index"),
                (24, "three_product_roles"),
                (25, "admin_web_push_delivery"),
                (26, "audit_event_contract"),
                (27, "admin_mfa_two_operator_recovery"),
                (28, "admin_mfa_recovery_permission"),
                (29, "security_subject_blocks"),
                (30, "security_alerts_and_sessions_rls"),
                (31, "ids_ips_audit_correlation_indexes"),
                (32, "admin_push_worker_heartbeats"),
                (33, "push_delivery_outcomes"),
                (34, "security_subject_block_uuid_identity"),
                (45, "fcm_delivery_retry_schedule"),
                (48, "admin_foreign_key_indexes"),
            )]
            # Migration 049 targets the core application tables and policies;
            # its dedicated test below builds those prerequisites explicitly.
            for filename in migrations[:6]:
                await apply(conn, filename)

            # Existing migrations above receive the fixture's baseline grants.
            # Revoke future defaults before 027 so its explicit service_role grant
            # is independently exercised rather than inherited from the fixture.
            await conn.execute(
                "ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON TABLES FROM service_role"
            )
            for filename in migrations[6:]:
                if filename == "030_security_alerts_and_sessions_rls.sql":
                    await conn.execute(
                        "GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE "
                        "public.lifelink_user_sessions, public.lifelink_security_alerts, "
                        "public.lifelink_roles, public.lifelink_permissions, "
                        "public.lifelink_user_roles, public.lifelink_role_permissions "
                        "TO anon, authenticated"
                    )
                elif filename == "032_admin_push_worker_heartbeats.sql":
                    # Seed default client grants for both new push tables. Their
                    # migrations must explicitly revoke those inherited privileges.
                    await conn.execute(
                        "ALTER DEFAULT PRIVILEGES IN SCHEMA public "
                        "GRANT SELECT, INSERT, UPDATE ON TABLES TO anon, authenticated"
                    )
                await apply(conn, filename)

            # All seventeen migrations must be safe to replay on the same schema.
            for filename in migrations:
                await apply(conn, filename)
            # Named subject-block constraints are part of the security contract.
            assert await conn.fetchval("""
                SELECT count(*) FROM pg_constraint
                WHERE conrelid = 'public.lifelink_security_subject_blocks'::regclass
                  AND conname IN (
                    'ck_lifelink_security_subject_block_reason',
                    'ck_lifelink_security_subject_block_revocation_pair'
                  )
            """) == 2

            # Explicit service_role grants must survive revoked default privileges.
            runtime_tables = (
                "lifelink_role_security_findings",
                "lifelink_security_scanner_runs",
                "lifelink_admin_push_subscriptions",
                "lifelink_admin_notification_deliveries",
            )
            for table in runtime_tables:
                await conn.execute(
                    f"REVOKE SELECT, INSERT, UPDATE ON TABLE public.{table} FROM service_role"
                )
            for filename in (
                "021_role_policy_integrity_findings.sql",
                "022_security_scanner_health.sql",
                "025_admin_web_push_delivery.sql",
            ):
                await apply(conn, filename)
            for table in runtime_tables:
                for privilege in ("SELECT", "INSERT", "UPDATE"):
                    assert await conn.fetchval(
                        "SELECT has_table_privilege('service_role', $1, $2)",
                        f"public.{table}",
                        privilege,
                    ) is True

            role_keys = await conn.fetch(
                "SELECT role_key FROM public.lifelink_roles ORDER BY role_key"
            )
            assert [row["role_key"] for row in role_keys] == ["admin", "donor", "requester"]

            recovery_permission = await conn.fetchval("""
                SELECT count(*)
                FROM public.lifelink_role_permissions rp
                JOIN public.lifelink_roles r ON r.id = rp.role_id
                JOIN public.lifelink_permissions p ON p.id = rp.permission_id
                WHERE r.role_key = 'admin'
                  AND p.permission_key = 'security.mfa.recovery.approve'
            """)
            assert recovery_permission == 1

            audit = await conn.fetch("""
                SELECT id, actions, description, session_id, correlation_id, outcome
                FROM public.audit_events ORDER BY id
            """)
            by_id = {row["id"]: row for row in audit}
            assert by_id["legacy-created"]["actions"] == "ADD"
            assert by_id["legacy-created"]["session_id"] == "legacy-session"
            assert by_id["legacy-created"]["correlation_id"] == "legacy-correlation"
            assert by_id["legacy-viewed"]["actions"] == "OTHER"
            assert by_id["legacy-created"]["outcome"] == "success"

            correlation_indexes = await conn.fetch("""
                SELECT idx.relname AS indexname,
                       pg_get_indexdef(i.indexrelid) AS indexdef,
                       i.indisvalid AS is_valid,
                       i.indisready AS is_ready
                FROM pg_index i
                JOIN pg_class idx ON idx.oid = i.indexrelid
                JOIN pg_class tbl ON tbl.oid = i.indrelid
                JOIN pg_namespace n ON n.oid = tbl.relnamespace
                WHERE n.nspname = 'public'
                  AND idx.relname IN (
                    'ix_audit_events_denied_peer_time',
                    'ix_audit_events_denied_actor_action_time'
                  )
                ORDER BY idx.relname
            """)
            assert [row["indexname"] for row in correlation_indexes] == [
                "ix_audit_events_denied_actor_action_time",
                "ix_audit_events_denied_peer_time",
            ]
            assert all(row["is_valid"] and row["is_ready"] for row in correlation_indexes)
            assert all("outcome" in row["indexdef"] and "'denied'" in row["indexdef"] for row in correlation_indexes)

            restriction_user_id_type = await conn.fetchval("""
                SELECT data_type FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'lifelink_security_subject_blocks'
                  AND column_name = 'user_id'
            """)
            assert restriction_user_id_type == "uuid"

            protected_tables = (
                "lifelink_role_security_findings",
                "lifelink_security_scanner_runs",
                "lifelink_admin_push_subscriptions",
                "lifelink_admin_notification_deliveries",
                "audit_events",
                "lifelink_admin_mfa_recovery_approvals",
                "lifelink_security_subject_blocks",
                "lifelink_user_sessions",
                "lifelink_security_alerts",
                "lifelink_roles",
                "lifelink_permissions",
                "lifelink_user_roles",
                "lifelink_role_permissions",
                "lifelink_admin_push_worker_heartbeats",
                "lifelink_push_delivery_outcomes",
            )
            for table in protected_tables:
                enabled = await conn.fetchval("""
                    SELECT relrowsecurity FROM pg_class
                    WHERE oid = format('public.%s', $1::text)::regclass
                """, table)
                assert enabled is True, f"RLS is disabled on {table}"
                assert await conn.fetchval(
                    "SELECT has_table_privilege('anon', $1, 'SELECT')", f"public.{table}"
                ) is False, f"anon can SELECT {table}"
                assert await conn.fetchval(
                    "SELECT has_table_privilege('authenticated', $1, 'SELECT')",
                    f"public.{table}",
                ) is False, f"authenticated can SELECT {table}"

            client_privileges = await conn.fetchval("""
                SELECT count(*)
                FROM information_schema.table_privileges
                WHERE table_schema = 'public'
                  AND grantee IN ('PUBLIC', 'anon', 'authenticated')
                  AND table_name = ANY($1::text[])
            """, [
                "lifelink_user_sessions",
                "lifelink_security_alerts",
                "lifelink_roles",
                "lifelink_permissions",
                "lifelink_user_roles",
                "lifelink_role_permissions",
                "lifelink_admin_push_worker_heartbeats",
                "lifelink_push_delivery_outcomes",
            ])
            assert client_privileges == 0, "client roles retain direct privileges on sensitive IDS/IPS state"

            client_sequence_privileges = await conn.fetchval("""
                SELECT count(*)
                FROM pg_class c
                JOIN pg_namespace n ON n.oid = c.relnamespace
                CROSS JOIN LATERAL aclexplode(
                    COALESCE(c.relacl, acldefault('s', c.relowner))
                ) AS acl
                LEFT JOIN pg_roles grantee ON grantee.oid = acl.grantee
                WHERE n.nspname = 'public'
                  AND c.relkind = 'S'
                  AND c.relname = 'lifelink_push_delivery_outcomes_delivery_id_seq'
                  AND (acl.grantee = 0 OR grantee.rolname IN ('anon', 'authenticated'))
                  AND acl.privilege_type IN ('USAGE', 'SELECT', 'UPDATE')
            """)
            assert client_sequence_privileges == 0, (
                "client roles retain direct privileges on the FCM delivery identity sequence"
            )

            for table in (
                "lifelink_admin_push_worker_heartbeats",
                "lifelink_push_delivery_outcomes",
            ):
                assert await conn.fetchval(
                    "SELECT has_table_privilege('service_role', $1, 'SELECT')",
                    f"public.{table}",
                ) is True, f"service_role cannot SELECT {table}"
                assert await conn.fetchval(
                    "SELECT has_table_privilege('service_role', $1, 'INSERT')",
                    f"public.{table}",
                ) is True, f"service_role cannot INSERT {table}"
                assert await conn.fetchval(
                    "SELECT has_table_privilege('service_role', $1, 'UPDATE')",
                    f"public.{table}",
                ) is True, f"service_role cannot UPDATE {table}"
            retry_columns = await conn.fetch(
                """
                SELECT column_name, data_type
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'lifelink_push_delivery_outcomes'
                  AND column_name IN ('next_attempt_at', 'claimed_until')
                ORDER BY column_name
                """
            )
            assert [(row["column_name"], row["data_type"]) for row in retry_columns] == [
                ("claimed_until", "timestamp with time zone"),
                ("next_attempt_at", "timestamp with time zone"),
            ]

            retry_index = await conn.fetchrow(
                """
                SELECT pg_get_indexdef(i.indexrelid) AS definition,
                       i.indisvalid AS is_valid,
                       i.indisready AS is_ready
                FROM pg_index i
                JOIN pg_class idx ON idx.oid = i.indexrelid
                WHERE idx.relname = 'ix_lifelink_push_delivery_outcomes_due'
                """
            )
            assert retry_index is not None
            assert retry_index["is_valid"] is True
            assert retry_index["is_ready"] is True
            assert "next_attempt_at, delivery_id" in retry_index["definition"]
            assert "transient_failure" in retry_index["definition"]

            fk_indexes = await conn.fetch("""
                SELECT idx.relname AS index_name,
                       tbl.relname AS table_name,
                       array_agg(att.attname ORDER BY key_col.ordinality) AS key_columns,
                       i.indisvalid AS is_valid,
                       i.indisready AS is_ready
                FROM pg_index i
                JOIN pg_class idx ON idx.oid = i.indexrelid
                JOIN pg_class tbl ON tbl.oid = i.indrelid
                JOIN pg_namespace ns ON ns.oid = tbl.relnamespace
                JOIN LATERAL unnest(i.indkey::smallint[]) WITH ORDINALITY
                    AS key_col(attnum, ordinality)
                    ON key_col.ordinality <= i.indnkeyatts
                JOIN pg_attribute att
                    ON att.attrelid = tbl.oid AND att.attnum = key_col.attnum
                WHERE ns.nspname = 'public'
                  AND idx.relname IN (
                    'ix_lifelink_admin_mfa_recovery_approvals_operator_user_id',
                    'ix_lifelink_admin_mfa_recovery_approvals_target_user_id',
                    'ix_lifelink_admin_notification_deliveries_subscription_id'
                  )
                GROUP BY idx.relname, tbl.relname, i.indisvalid, i.indisready
                ORDER BY idx.relname
            """)
            assert [(row["index_name"], row["table_name"], row["key_columns"]) for row in fk_indexes] == [
                ("ix_lifelink_admin_mfa_recovery_approvals_operator_user_id",
                 "lifelink_admin_mfa_recovery_approvals", ["operator_user_id"]),
                ("ix_lifelink_admin_mfa_recovery_approvals_target_user_id",
                 "lifelink_admin_mfa_recovery_approvals", ["target_user_id"]),
                ("ix_lifelink_admin_notification_deliveries_subscription_id",
                 "lifelink_admin_notification_deliveries", ["subscription_id"]),
            ]
            assert all(row["is_valid"] and row["is_ready"] for row in fk_indexes)
            assert await conn.fetchval(
                "SELECT relrowsecurity FROM pg_class "
                "WHERE oid = 'public.lifelink_push_delivery_outcomes'::regclass"
            ) is True
            for role in ("anon", "authenticated"):
                assert await conn.fetchval(
                    "SELECT has_table_privilege($1, 'public.lifelink_push_delivery_outcomes', 'SELECT')",
                    role,
                ) is False
            for privilege in ("SELECT", "INSERT", "UPDATE"):
                assert await conn.fetchval(
                    "SELECT has_table_privilege('service_role', 'public.lifelink_push_delivery_outcomes', $1)",
                    privilege,
                ) is True

            assert await conn.fetchval(
                "SELECT has_sequence_privilege('service_role', $1, 'USAGE')",
                "public.lifelink_push_delivery_outcomes_delivery_id_seq",
            ) is True

            assert await conn.fetchval("""
                SELECT
                    has_table_privilege('service_role', 'public.lifelink_admin_mfa_recovery_approvals', 'SELECT')
                    AND has_table_privilege('service_role', 'public.lifelink_admin_mfa_recovery_approvals', 'INSERT')
                    AND has_table_privilege('service_role', 'public.lifelink_admin_mfa_recovery_approvals', 'UPDATE')
            """) is True
            for table in ("lifelink_role_security_findings", "lifelink_security_scanner_runs"):
                assert await conn.fetchval(
                    "SELECT has_table_privilege('service_role', $1, 'SELECT')",
                    f"public.{table}",
                ) is True, f"service_role cannot SELECT {table}"

            # The push triggers must enqueue one durable delivery per active
            # subscription and remain deduplicated on repeated source inserts.
            subscription_id = await conn.fetchval("""
                INSERT INTO public.lifelink_admin_push_subscriptions
                    (user_id, endpoint_hash, encrypted_subscription)
                VALUES ('synthetic-admin', repeat('a', 64), 'encrypted-fixture')
                RETURNING id
            """)
            alert_id = await conn.fetchval("""
                INSERT INTO public.lifelink_security_alerts
                    (rule_id, severity, user_id, summary)
                VALUES ('test-rule', 'high', 'synthetic-user', 'Synthetic alert')
                RETURNING id
            """)
            deliveries = await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_admin_notification_deliveries
                WHERE source_type = 'security_alert' AND source_id = $1
                  AND subscription_id = $2
            """, str(alert_id), subscription_id)
            assert deliveries == 1
            alert_payload = await conn.fetchrow("""
                SELECT payload->>'tag' AS tag, payload->>'sourceType' AS source_type,
                       payload->>'sourceId' AS source_id
                FROM public.lifelink_admin_notification_deliveries
                WHERE source_type = 'security_alert' AND source_id = $1
                  AND subscription_id = $2
            """, str(alert_id), subscription_id)
            assert alert_payload["tag"] == f"lifelink-security-event:security_alert:{alert_id}"
            assert alert_payload["source_type"] == "security_alert"
            assert alert_payload["source_id"] == str(alert_id)

            finding_id = await conn.fetchval("""
                INSERT INTO public.lifelink_role_security_findings
                    (rule_id, role_key, severity, summary)
                VALUES ('test-role-rule', 'admin', 'medium', 'Synthetic role finding')
                RETURNING id
            """)
            role_deliveries = await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_admin_notification_deliveries
                WHERE source_type = 'role_policy' AND source_id = $1
                  AND subscription_id = $2
            """, str(finding_id), subscription_id)
            assert role_deliveries == 1
            finding_payload = await conn.fetchrow("""
                SELECT payload->>'tag' AS tag, payload->>'sourceType' AS source_type,
                       payload->>'sourceId' AS source_id
                FROM public.lifelink_admin_notification_deliveries
                WHERE source_type = 'role_policy' AND source_id = $1
                  AND subscription_id = $2
            """, str(finding_id), subscription_id)
            assert finding_payload["tag"] == f"lifelink-security-event:role_policy:{finding_id}"
            assert finding_payload["source_type"] == "role_policy"
            assert finding_payload["source_id"] == str(finding_id)

            # Two distinct operators can approve one target; the target cannot
            # approve itself and duplicate operator/ticket approvals are blocked.
            target, operator_a, operator_b = uuid.uuid4(), uuid.uuid4(), uuid.uuid4()
            await conn.executemany(
                "INSERT INTO auth.users (id, email) VALUES ($1, $2)",
                [
                    (target, "target@example.test"),
                    (operator_a, "operator-a@example.test"),
                    (operator_b, "operator-b@example.test"),
                ],
            )
            ticket = "INC-LOCAL-001"
            await conn.execute("SET ROLE service_role")
            await conn.execute("""
                INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                    (ticket_reference, target_user_id, operator_user_id, expires_at)
                VALUES ($1, $2, $3, now() + interval '1 day'),
                       ($1, $2, $4, now() + interval '1 day')
            """, ticket, target, operator_a, operator_b)
            approvals = await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2
                  AND consumed_at IS NULL AND expires_at > now()
            """, ticket, target)
            assert approvals == 2

            # Exercise the persisted approval-consumption contract in PostgreSQL:
            # two distinct live operators are consumed exactly once, and replay
            # sees no eligible approvals.
            async with conn.transaction():
                eligible = await conn.fetchval("""
                    SELECT count(DISTINCT operator_user_id)
                    FROM public.lifelink_admin_mfa_recovery_approvals
                    WHERE ticket_reference = $1 AND target_user_id = $2
                      AND operator_user_id <> $2
                      AND consumed_at IS NULL AND expires_at > statement_timestamp()
                """, ticket, target)
                assert eligible == 2
                consumed_rows = await conn.fetch("""
                    UPDATE public.lifelink_admin_mfa_recovery_approvals
                    SET consumed_at = statement_timestamp()
                    WHERE ticket_reference = $1 AND target_user_id = $2
                      AND operator_user_id <> $2
                      AND consumed_at IS NULL AND expires_at > statement_timestamp()
                    RETURNING operator_user_id
                """, ticket, target)
                assert len({row["operator_user_id"] for row in consumed_rows}) == 2
            replay_eligible = await conn.fetchval("""
                SELECT count(DISTINCT operator_user_id)
                FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2
                  AND consumed_at IS NULL AND expires_at > statement_timestamp()
            """, ticket, target)
            assert replay_eligible == 0

            expired_receipt_ticket = "INC-LOCAL-EXPIRED-RECEIPT"
            await conn.execute("""
                INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                    (ticket_reference, target_user_id, operator_user_id, approved_at, expires_at)
                VALUES ($1, $2, $3, now() - interval '2 days', now() - interval '1 day'),
                       ($1, $2, $4, now() - interval '2 days', now() - interval '1 day')
            """, expired_receipt_ticket, target, operator_a, operator_b)
            expired_eligible = await conn.fetchval("""
                SELECT count(DISTINCT operator_user_id)
                FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2
                  AND consumed_at IS NULL AND expires_at > statement_timestamp()
            """, expired_receipt_ticket, target)
            assert expired_eligible == 0
            expired_consumed = await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2 AND consumed_at IS NOT NULL
            """, expired_receipt_ticket, target)
            assert expired_consumed == 0

            # Expired, unconsumed approvals may be renewed; active approvals
            # remain idempotent and consumed approvals must never be reopened.
            expired_ticket = "INC-LOCAL-EXPIRED"
            await conn.execute("""
                INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                    (ticket_reference, target_user_id, operator_user_id, approved_at, expires_at)
                VALUES ($1, $2, $3, now() - interval '2 days', now() - interval '1 day')
            """, expired_ticket, target, operator_a)
            await conn.execute("""
                INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                    (ticket_reference, target_user_id, operator_user_id, approved_at, expires_at)
                VALUES ($1, $2, $3, now(), now() + interval '1 day')
                ON CONFLICT (ticket_reference, target_user_id, operator_user_id) DO UPDATE
                SET approved_at = statement_timestamp(),
                    expires_at = statement_timestamp() + interval '24 hours'
                WHERE public.lifelink_admin_mfa_recovery_approvals.consumed_at IS NULL
                  AND public.lifelink_admin_mfa_recovery_approvals.expires_at <= statement_timestamp()
            """, expired_ticket, target, operator_a)
            renewed_expiry = await conn.fetchval("""
                SELECT expires_at FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2 AND operator_user_id = $3
            """, expired_ticket, target, operator_a)
            assert renewed_expiry > await conn.fetchval("SELECT now()")

            consumed_ticket = "INC-LOCAL-CONSUMED"
            await conn.execute("""
                INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                    (ticket_reference, target_user_id, operator_user_id, approved_at, expires_at, consumed_at)
                VALUES ($1, $2, $3, now() - interval '2 days',
                        now() - interval '1 day', now())
            """, consumed_ticket, target, operator_b)
            consumed_before = await conn.fetchrow("""
                SELECT approved_at, expires_at, consumed_at
                FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2 AND operator_user_id = $3
            """, consumed_ticket, target, operator_b)
            await conn.execute("""
                INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                    (ticket_reference, target_user_id, operator_user_id, expires_at)
                VALUES ($1, $2, $3, now() + interval '1 day')
                ON CONFLICT (ticket_reference, target_user_id, operator_user_id) DO UPDATE
                SET approved_at = statement_timestamp(),
                    expires_at = statement_timestamp() + interval '24 hours'
                WHERE public.lifelink_admin_mfa_recovery_approvals.consumed_at IS NULL
                  AND public.lifelink_admin_mfa_recovery_approvals.expires_at <= statement_timestamp()
            """, consumed_ticket, target, operator_b)
            still_consumed = await conn.fetchval("""
                SELECT consumed_at IS NOT NULL
                FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2 AND operator_user_id = $3
            """, consumed_ticket, target, operator_b)
            assert still_consumed is True
            consumed_after = await conn.fetchrow("""
                SELECT approved_at, expires_at, consumed_at
                FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2 AND operator_user_id = $3
            """, consumed_ticket, target, operator_b)
            assert dict(consumed_after) == dict(consumed_before)

            with pytest.raises(asyncpg.CheckViolationError):
                await conn.execute("""
                    INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                        (ticket_reference, target_user_id, operator_user_id, expires_at)
                    VALUES ($1, $2, $2, now() + interval '1 day')
                """, "INC-LOCAL-SELF", target)

            with pytest.raises(asyncpg.UniqueViolationError):
                await conn.execute("""
                    INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                        (ticket_reference, target_user_id, operator_user_id, expires_at)
                    VALUES ($1, $2, $3, now() + interval '1 day')
                """, ticket, target, operator_a)
            await conn.execute("RESET ROLE")
        finally:
            await conn.close()

    asyncio.run(scenario())


def test_three_role_migration_refuses_assigned_legacy_role(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            legacy_user, operator = uuid.uuid4(), uuid.uuid4()
            await conn.executemany(
                "INSERT INTO auth.users (id, email) VALUES ($1, $2)",
                [(legacy_user, "legacy@example.test"), (operator, "operator@example.test")],
            )
            await conn.execute("""
                INSERT INTO public.lifelink_user_roles (user_id, role_id, assigned_by)
                SELECT $1, id, $2 FROM public.lifelink_roles
                WHERE role_key = 'security_admin'
            """, legacy_user, operator)

            migration = (ROOT / "sql" / "024_three_product_roles.sql").read_text(
                encoding="utf-8"
            )
            with pytest.raises(asyncpg.PostgresError, match="legacy role assignments require reviewed mapping"):
                await conn.execute(migration)
            # asyncpg leaves an explicit BEGIN block aborted after the expected
            # migration exception; roll it back before inspecting preserved data.
            await conn.execute("ROLLBACK")

            # Transaction rollback must preserve the legacy assignment and role.
            assert await conn.fetchval(
                "SELECT count(*) FROM public.lifelink_user_roles WHERE user_id = $1",
                legacy_user,
            ) == 1
            assert await conn.fetchval(
                "SELECT count(*) FROM public.lifelink_roles WHERE role_key = 'security_admin'"
            ) == 1
        finally:
            await conn.close()

    asyncio.run(scenario())


def test_admin_mfa_recovery_receipt_consumes_persisted_approvals_once(pg_url, monkeypatch):
    async def scenario():
        from fastapi import HTTPException

        from app import admin_api
        from app.security import Principal

        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            for filename in (
                "021_role_policy_integrity_findings.sql",
                "022_security_scanner_health.sql",
                "023_rbac_assigned_by_index.sql",
                "024_three_product_roles.sql",
                "025_admin_web_push_delivery.sql",
                "026_audit_event_contract.sql",
                "027_admin_mfa_two_operator_recovery.sql",
                "028_admin_mfa_recovery_permission.sql",
            ):
                await apply(conn, filename)

            target, operator_a, operator_b, expired_target = (uuid.uuid4() for _ in range(4))
            await conn.executemany(
                "INSERT INTO auth.users (id, email) VALUES ($1, $2)",
                [
                    (target, "target@example.test"),
                    (operator_a, "operator-a@example.test"),
                    (operator_b, "operator-b@example.test"),
                    (expired_target, "expired-target@example.test"),
                ],
            )
            await conn.execute("""
                CREATE TABLE auth.mfa_factors (
                    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                    user_id UUID NOT NULL,
                    factor_type TEXT NOT NULL,
                    status TEXT NOT NULL
                )
            """)
            await conn.executemany(
                "INSERT INTO auth.mfa_factors (user_id, factor_type, status) VALUES ($1, 'totp', 'verified')",
                [(target,), (target,), (expired_target,), (expired_target,)],
            )
            await conn.execute("""
                INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                    (ticket_reference, target_user_id, operator_user_id, expires_at)
                VALUES ('INC-PERSISTED-001', $1, $2, now() + interval '1 day'),
                       ('INC-PERSISTED-001', $1, $3, now() + interval '1 day')
            """, target, operator_a, operator_b)
            await conn.execute("""
                INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                    (ticket_reference, target_user_id, operator_user_id, approved_at, expires_at)
                VALUES ('INC-PERSISTED-EXPIRED', $1, $2, now() - interval '2 days', now() - interval '1 day'),
                       ('INC-PERSISTED-EXPIRED', $1, $3, now() - interval '2 days', now() - interval '1 day')
            """, expired_target, operator_a, operator_b)
        finally:
            await conn.close()

        async def skip_audit(*_args, **_kwargs):
            return None

        monkeypatch.setattr(admin_api, "_write_audit", skip_audit)
        engine = create_async_engine(pg_url.replace("postgresql://", "postgresql+asyncpg://", 1))
        factory = async_sessionmaker(engine, expire_on_commit=False)
        try:
            principal = Principal(
                subject=str(target),
                email_verified=True,
                session_id="target-session",
                assurance_level="aal2",
            )
            payload = admin_api.AdminMfaAuditEvent(
                event_type="recovery_reenrollment_verified",
                verified_factor_count=2,
                ticket_reference="INC-PERSISTED-001",
            )
            async with factory() as session:
                result = await admin_api.admin_mfa_event(
                    payload=payload,
                    request=SimpleNamespace(url=SimpleNamespace(path="/v1/admin/mfa/events")),
                    session=session,
                    principal=principal,
                    x_correlation_id="persisted-recovery-test",
                )
                assert result == {"recorded": True}

            # Verify the handler committed consumption, not merely that its
            # request-scoped transaction can read its own uncommitted writes.
            async with factory() as session:
                consumed = await session.execute(text("""
                    SELECT count(*) FROM public.lifelink_admin_mfa_recovery_approvals
                    WHERE ticket_reference = 'INC-PERSISTED-001'
                      AND target_user_id = CAST(:target AS uuid)
                      AND consumed_at IS NOT NULL
                """), {"target": str(target)})
                assert consumed.scalar_one() == 2

            async with factory() as session:
                with pytest.raises(HTTPException) as replay:
                    await admin_api.admin_mfa_event(
                        payload=payload,
                        request=SimpleNamespace(url=SimpleNamespace(path="/v1/admin/mfa/events")),
                        session=session,
                        principal=principal,
                        x_correlation_id="persisted-recovery-replay",
                    )
                assert replay.value.status_code == 409

            async with factory() as session:
                expired_principal = Principal(
                    subject=str(expired_target),
                    email_verified=True,
                    session_id="expired-target-session",
                    assurance_level="aal2",
                )
                expired_payload = admin_api.AdminMfaAuditEvent(
                    event_type="recovery_reenrollment_verified",
                    verified_factor_count=2,
                    ticket_reference="INC-PERSISTED-EXPIRED",
                )
                with pytest.raises(HTTPException) as expired:
                    await admin_api.admin_mfa_event(
                        payload=expired_payload,
                        request=SimpleNamespace(url=SimpleNamespace(path="/v1/admin/mfa/events")),
                        session=session,
                        principal=expired_principal,
                        x_correlation_id="persisted-recovery-expired",
                    )
                assert expired.value.status_code == 409
                unchanged = await session.execute(text("""
                    SELECT count(*) FROM public.lifelink_admin_mfa_recovery_approvals
                    WHERE ticket_reference = 'INC-PERSISTED-EXPIRED'
                      AND target_user_id = CAST(:target AS uuid)
                      AND consumed_at IS NULL
                """), {"target": str(expired_target)})
                assert unchanged.scalar_one() == 2

            partial_ticket = "INC-PERSISTED-PARTIAL"
            async with factory() as session:
                await session.execute(text("""
                    INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                        (ticket_reference, target_user_id, operator_user_id, approved_at, expires_at)
                    VALUES (:ticket, CAST(:target AS uuid), CAST(:operator_a AS uuid),
                            statement_timestamp(), statement_timestamp() + interval '1 day'),
                           (:ticket, CAST(:target AS uuid), CAST(:operator_b AS uuid),
                            statement_timestamp() - interval '2 days',
                            statement_timestamp() - interval '1 day')
                """), {
                    "ticket": partial_ticket,
                    "target": str(expired_target),
                    "operator_a": str(operator_a),
                    "operator_b": str(operator_b),
                })
                await session.commit()

            async with factory() as session:
                partial_payload = admin_api.AdminMfaAuditEvent(
                    event_type="recovery_reenrollment_verified",
                    verified_factor_count=2,
                    ticket_reference=partial_ticket,
                )
                with pytest.raises(HTTPException) as partial:
                    await admin_api.admin_mfa_event(
                        payload=partial_payload,
                        request=SimpleNamespace(url=SimpleNamespace(path="/v1/admin/mfa/events")),
                        session=session,
                        principal=expired_principal,
                        x_correlation_id="persisted-recovery-partial",
                    )
                assert partial.value.status_code == 409

            async with factory() as session:
                partial_state = await session.execute(text("""
                    SELECT count(*) FROM public.lifelink_admin_mfa_recovery_approvals
                    WHERE ticket_reference = :ticket AND consumed_at IS NULL
                """), {"ticket": partial_ticket})
                assert partial_state.scalar_one() == 2

            # Race an approval expiry after the handler's eligibility count but
            # before its guarded consumption UPDATE. The handler must roll back
            # rather than consume only the approval that remained active.
            race_ticket = "INC-PERSISTED-EXPIRY-RACE"
            async with factory() as session:
                await session.execute(text("""
                    INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                        (ticket_reference, target_user_id, operator_user_id, approved_at, expires_at)
                    VALUES (:ticket, CAST(:target AS uuid), CAST(:operator_a AS uuid),
                            statement_timestamp(), statement_timestamp() + interval '1 day'),
                           (:ticket, CAST(:target AS uuid), CAST(:operator_b AS uuid),
                            statement_timestamp(), statement_timestamp() + interval '1 day')
                """), {
                    "ticket": race_ticket,
                    "target": str(target),
                    "operator_a": str(operator_a),
                    "operator_b": str(operator_b),
                })
                await session.commit()

            async with factory() as session:
                original_scalar = session.scalar

                async def expire_one_after_eligibility(statement, params=None):
                    result = await original_scalar(statement, params)
                    if "SELECT count(DISTINCT operator_user_id)" in str(statement):
                        async with engine.begin() as concurrent_connection:
                            await concurrent_connection.execute(text("""
                                UPDATE public.lifelink_admin_mfa_recovery_approvals
                                SET approved_at = statement_timestamp() - interval '1 day',
                                    expires_at = statement_timestamp() - interval '1 second'
                                WHERE ticket_reference = :ticket
                                  AND target_user_id = CAST(:target AS uuid)
                                  AND operator_user_id = CAST(:operator AS uuid)
                                  AND consumed_at IS NULL
                            """), {
                                "ticket": race_ticket,
                                "target": str(target),
                                "operator": str(operator_b),
                            })
                    return result

                session.scalar = expire_one_after_eligibility
                race_payload = admin_api.AdminMfaAuditEvent(
                    event_type="recovery_reenrollment_verified",
                    verified_factor_count=2,
                    ticket_reference=race_ticket,
                )
                with pytest.raises(HTTPException) as race:
                    await admin_api.admin_mfa_event(
                        payload=race_payload,
                        request=SimpleNamespace(url=SimpleNamespace(path="/v1/admin/mfa/events")),
                        session=session,
                        principal=principal,
                        x_correlation_id="persisted-recovery-expiry-race",
                    )
                assert race.value.status_code == 409

            async with factory() as session:
                race_state = await session.execute(text("""
                    SELECT count(*) FILTER (WHERE consumed_at IS NULL) AS unconsumed,
                           count(*) FILTER (WHERE expires_at <= statement_timestamp()) AS expired
                    FROM public.lifelink_admin_mfa_recovery_approvals
                    WHERE ticket_reference = :ticket
                """), {"ticket": race_ticket})
                state = race_state.mappings().one()
                assert state["unconsumed"] == 2
                assert state["expired"] == 1
        finally:
            await engine.dispose()

    asyncio.run(scenario())



def test_three_role_migration_reconciles_production_shaped_empty_assignment_catalog(pg_url):
    """Rehearse migration 024 against the observed seven-role/19-map catalog shape."""
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            before = await conn.fetchrow("""
                SELECT
                    (SELECT count(*) FROM public.lifelink_roles) AS roles,
                    (SELECT count(*) FROM public.lifelink_permissions) AS permissions,
                    (SELECT count(*) FROM public.lifelink_role_permissions) AS mappings,
                    (SELECT count(*) FROM public.lifelink_user_roles) AS assignments
            """)
            assert tuple(before) == (7, 19, 19, 0)

            await apply(conn, "024_three_product_roles.sql")

            roles = await conn.fetch(
                "SELECT role_key FROM public.lifelink_roles ORDER BY role_key"
            )
            assert [row["role_key"] for row in roles] == ["admin", "donor", "requester"]
            after = await conn.fetchrow("""
                SELECT
                    (SELECT count(*) FROM public.lifelink_roles) AS roles,
                    (SELECT count(*) FROM public.lifelink_permissions) AS permissions,
                    (SELECT count(*) FROM public.lifelink_role_permissions) AS mappings,
                    (SELECT count(*) FROM public.lifelink_user_roles) AS assignments
            """)
            assert tuple(after) == (3, 19, 13, 0)

            admin_permissions = await conn.fetch("""
                SELECT p.permission_key
                FROM public.lifelink_role_permissions rp
                JOIN public.lifelink_roles r ON r.id = rp.role_id
                JOIN public.lifelink_permissions p ON p.id = rp.permission_id
                WHERE r.role_key = 'admin'
                ORDER BY p.permission_key
            """)
            assert {row["permission_key"] for row in admin_permissions} == {
                "audit.read",
                "dashboard.read",
                "operations.read",
                "reports.read",
                "requests.read",
                "roles.read",
                "security.alerts.manage",
                "security.alerts.read",
                "security.sessions.read",
                "security.sessions.revoke",
                "users.read",
                "users.suspend",
                "users.update",
            }
            assert await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_role_permissions rp
                JOIN public.lifelink_roles r ON r.id = rp.role_id
                WHERE r.role_key IN ('requester', 'donor')
            """) == 0
            assert await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_permissions
                WHERE permission_key IN (
                    'communications.metadata.read', 'permissions.manage',
                    'requests.update', 'roles.assign', 'settings.read', 'settings.update'
                )
            """) == 6
        finally:
            await conn.close()

    asyncio.run(scenario())



def test_mixed_production_schema_reconciliation_rehearsal(pg_url):
    """Rehearse forward repair from the hosted mixed-schema marker state.

    The fixture models migration 021 already present, migrations 022/023/025/027/028
    absent, migration 024's seven-role catalog with no assignments, and migration
    026's eleven envelope columns plus unique log-id index but missing its remaining
    indexes, constraints, and normalization trigger. It is synthetic and isolated.
    """
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn, seed_legacy_audit=True)

            # Match the hosted catalog: 021 is already present and must not be
            # replayed as part of the repair sequence.
            await apply(conn, "021_role_policy_integrity_findings.sql")

            # Reproduce the partial 026 footprint observed in Supabase.
            await conn.execute("""
                ALTER TABLE public.audit_events
                    ADD COLUMN IF NOT EXISTS log_id UUID,
                    ADD COLUMN IF NOT EXISTS actions VARCHAR(16),
                    ADD COLUMN IF NOT EXISTS description TEXT,
                    ADD COLUMN IF NOT EXISTS session_id VARCHAR(128),
                    ADD COLUMN IF NOT EXISTS ip_address VARCHAR(64),
                    ADD COLUMN IF NOT EXISTS "timestamp" TIMESTAMPTZ,
                    ADD COLUMN IF NOT EXISTS device_used VARCHAR(255),
                    ADD COLUMN IF NOT EXISTS outcome VARCHAR(16),
                    ADD COLUMN IF NOT EXISTS target_type VARCHAR(64),
                    ADD COLUMN IF NOT EXISTS target_id VARCHAR(128),
                    ADD COLUMN IF NOT EXISTS correlation_id VARCHAR(80)
            """)
            await conn.execute("""
                UPDATE public.audit_events
                SET log_id = gen_random_uuid()
                WHERE log_id IS NULL
            """)
            # Migration 017 already created the unique log-id index; it is
            # intentionally part of the pre-existing partial 026 footprint.

            # Assert the partial state before forward repair so this test cannot
            # silently become another clean-install migration test.
            assert await conn.fetchval("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'audit_events'
                  AND column_name IN (
                    'log_id', 'actions', 'description', 'session_id', 'ip_address',
                    'timestamp', 'device_used', 'outcome', 'target_type',
                    'target_id', 'correlation_id'
                  )
            """) == 11
            assert await conn.fetchval("""
                SELECT count(*) FROM pg_indexes
                WHERE schemaname = 'public'
                  AND indexname IN (
                    'ix_audit_events_actions_timestamp',
                    'ix_audit_events_session_id',
                    'ix_audit_events_correlation_id'
                  )
            """) == 0
            assert await conn.fetchval("""
                SELECT count(*) FROM pg_indexes
                WHERE schemaname = 'public'
                  AND indexname = 'ux_audit_events_log_id'
            """) == 1
            assert await conn.fetchval("""
                SELECT count(*) FROM pg_trigger t
                JOIN pg_class c ON c.oid = t.tgrelid
                WHERE c.oid = 'public.audit_events'::regclass
                  AND t.tgname = 'trg_lifelink_normalize_audit_event'
                  AND NOT t.tgisinternal
            """) == 0
            assert await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_roles
            """) == 7
            assert await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_user_roles
            """) == 0

            # Apply only the missing/partial migrations. 021 is intentionally
            # excluded because its catalog objects already exist.
            for filename in (
                "022_security_scanner_health.sql",
                "023_rbac_assigned_by_index.sql",
                "024_three_product_roles.sql",
                "025_admin_web_push_delivery.sql",
                "026_audit_event_contract.sql",
                "027_admin_mfa_two_operator_recovery.sql",
                "028_admin_mfa_recovery_permission.sql",
            ):
                await apply(conn, filename)

            # Scanner telemetry, RBAC, and Web Push objects are repaired.
            assert await conn.fetchval("""
                SELECT count(*) FROM information_schema.tables
                WHERE table_schema = 'public'
                  AND table_name IN (
                    'lifelink_security_scanner_runs',
                    'lifelink_admin_push_subscriptions',
                    'lifelink_admin_notification_deliveries',
                    'lifelink_admin_mfa_recovery_approvals'
                  )
            """) == 4
            assert await conn.fetchval("""
                SELECT count(*) FROM pg_indexes
                WHERE schemaname = 'public'
                  AND indexname IN (
                    'ix_lifelink_security_scanner_runs_status',
                    'ix_lifelink_user_roles_assigned_by',
                    'ix_audit_events_actions_timestamp',
                    'ix_audit_events_session_id',
                    'ix_audit_events_correlation_id',
                    'ix_lifelink_recovery_active_approvals'
                  )
            """) == 6
            assert await conn.fetchval("""
                SELECT count(*) FROM pg_trigger t
                JOIN pg_class c ON c.oid = t.tgrelid
                WHERE NOT t.tgisinternal
                  AND t.tgname IN (
                    'trg_lifelink_alert_admin_push',
                    'trg_lifelink_role_finding_admin_push',
                    'trg_lifelink_normalize_audit_event'
                  )
            """) == 3

            # The partially present audit envelope is normalized, constrained,
            # and retains legacy metadata during backfill.
            legacy = await conn.fetchrow("""
                SELECT actions, session_id, correlation_id, description,
                       "timestamp", outcome, device_used
                FROM public.audit_events
                WHERE id = 'legacy-created'
            """)
            assert legacy["actions"] == "ADD"
            assert legacy["session_id"] == "legacy-session"
            assert legacy["correlation_id"] == "legacy-correlation"
            assert legacy["description"]
            assert legacy["timestamp"] is not None
            assert legacy["outcome"] == "success"
            assert legacy["device_used"] == "unknown"
            assert await conn.fetchval("""
                SELECT count(*) FROM pg_constraint
                WHERE conrelid = 'public.audit_events'::regclass
                  AND conname IN ('ck_audit_events_actions', 'ck_audit_events_outcome')
            """) == 2

            # Migration 024 must produce only the approved three roles and
            # preserve the full permission registry while narrowing mappings.
            assert await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_roles
            """) == 3
            # Migration 028 adds one dedicated recovery permission and maps it
            # to admin after migration 024's 19-permission/13-mapping baseline.
            assert await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_permissions
            """) == 20
            assert await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_role_permissions
            """) == 14
            assert await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_user_roles
            """) == 0
            assert await conn.fetchval("""
                SELECT count(*) FROM public.lifelink_role_permissions rp
                JOIN public.lifelink_roles r ON r.id = rp.role_id
                JOIN public.lifelink_permissions p ON p.id = rp.permission_id
                WHERE r.role_key = 'admin'
                  AND p.permission_key = 'security.mfa.recovery.approve'
            """) == 1

            # All security-owned tables remain RLS protected and inaccessible
            # to client roles after the forward repair.
            for table in (
                "lifelink_role_security_findings",
                "lifelink_security_scanner_runs",
                "lifelink_admin_push_subscriptions",
                "lifelink_admin_notification_deliveries",
                "lifelink_admin_mfa_recovery_approvals",
                "audit_events",
            ):
                assert await conn.fetchval("""
                    SELECT relrowsecurity FROM pg_class
                    WHERE oid = format('public.%s', $1::text)::regclass
                """, table) is True
                assert await conn.fetchval(
                    "SELECT has_table_privilege('anon', $1, 'SELECT')",
                    f"public.{table}",
                ) is False
                assert await conn.fetchval(
                    "SELECT has_table_privilege('authenticated', $1, 'SELECT')",
                    f"public.{table}",
                ) is False
        finally:
            await conn.close()

    asyncio.run(scenario())

def test_schema_fingerprint_captures_migrated_catalog_read_only(pg_url):
    from scripts.security_schema_fingerprint import inspect

    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            migrations = (
                "021_role_policy_integrity_findings.sql",
                "022_security_scanner_health.sql",
                "023_rbac_assigned_by_index.sql",
                "024_three_product_roles.sql",
                "025_admin_web_push_delivery.sql",
                "026_audit_event_contract.sql",
                "027_admin_mfa_two_operator_recovery.sql",
                "028_admin_mfa_recovery_permission.sql",
                "029_security_subject_blocks.sql",
                "030_security_alerts_and_sessions_rls.sql",
                "031_ids_ips_audit_correlation_indexes.sql",
                "032_admin_push_worker_heartbeats.sql",
                "033_push_delivery_outcomes.sql",
            )
            for filename in migrations:
                await apply(conn, filename)
        finally:
            await conn.close()

        report = await inspect(pg_url)
        catalog = report["snapshot"]["catalog"]
        assert report["safety"]["read_only"] is True
        assert report["safety"]["writes_performed"] is False
        assert len(report["fingerprint"]) == 64
        assert any(
            row["table_name"] == "lifelink_admin_mfa_recovery_approvals"
            and row["rls_enabled"]
            for row in catalog["tables"]
        )
        assert any(
            row["table_name"] == "lifelink_admin_push_worker_heartbeats"
            and row["rls_enabled"]
            for row in catalog["tables"]
        )
        assert any(
            row["table_name"] == "lifelink_push_delivery_outcomes"
            and row["rls_enabled"]
            for row in catalog["tables"]
        )
        assert not any(
            row["sequence_name"] == "lifelink_push_delivery_outcomes_delivery_id_seq"
            and row["grantee"] in {"PUBLIC", "anon", "authenticated"}
            for row in catalog["sequence_grants"]
        )
        assert any(
            row["sequence_name"] == "lifelink_push_delivery_outcomes_delivery_id_seq"
            and row["grantee"] == "service_role"
            and row["privilege_type"] == "USAGE"
            for row in catalog["sequence_grants"]
        )
        assert any(
            row["trigger_name"] == "trg_lifelink_alert_admin_push"
            for row in catalog["triggers"]
        )
        assert any(
            row["function_name"] == "lifelink_enqueue_admin_push_delivery"
            for row in catalog["functions"]
        )
        # The migration fixture intentionally has RLS enabled without client
        # policies on backend-only tables; an empty policy inventory is valid.
        assert isinstance(catalog["policies"], list)
        assert catalog["schema_grants"]
        assert all("definition_hash" in row for row in catalog["functions"])
        assert all("definition" not in row for row in catalog["functions"])

    asyncio.run(scenario())


def test_mfa_recovery_receipt_consumes_two_persisted_approvals_once_and_preserves_expired_rows(pg_url):
    """Exercise the receipt transaction against PostgreSQL, not a mocked count."""
    target_id = "00000000-0000-0000-0000-000000000101"
    operator_one = "00000000-0000-0000-0000-000000000102"
    operator_two = "00000000-0000-0000-0000-000000000103"

    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            for filename in (
                "021_role_policy_integrity_findings.sql",
                "022_security_scanner_health.sql",
                "023_rbac_assigned_by_index.sql",
                "024_three_product_roles.sql",
                "025_admin_web_push_delivery.sql",
                "026_audit_event_contract.sql",
                "027_admin_mfa_two_operator_recovery.sql",
                "028_admin_mfa_recovery_permission.sql",
            ):
                await apply(conn, filename)

            await conn.executemany(
                "INSERT INTO auth.users (id, email) VALUES ($1::uuid, $2)",
                [
                    (target_id, "target@example.invalid"),
                    (operator_one, "operator-one@example.invalid"),
                    (operator_two, "operator-two@example.invalid"),
                ],
            )

            # Two distinct, persisted approvals for the same target and ticket.
            await conn.executemany(
                """
                INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                    (ticket_reference, target_user_id, operator_user_id, approved_at, expires_at)
                VALUES ($1, $2::uuid, $3::uuid, statement_timestamp(),
                        statement_timestamp() + interval '24 hours')
                """,
                [
                    ("SEC-RECEIPT-101", target_id, operator_one),
                    ("SEC-RECEIPT-101", target_id, operator_two),
                ],
            )

            # Match the endpoint's transaction boundary: serialize by ticket/target,
            # verify two live approvals, then atomically consume and inspect RETURNING.
            async with conn.transaction():
                await conn.execute(
                    "SELECT pg_advisory_xact_lock(hashtextextended($1, 0))",
                    f"SEC-RECEIPT-101:{target_id}",
                )
                count = await conn.fetchval(
                    """
                    SELECT count(DISTINCT operator_user_id)
                    FROM public.lifelink_admin_mfa_recovery_approvals
                    WHERE ticket_reference = $1 AND target_user_id = $2::uuid
                      AND operator_user_id <> $2::uuid
                      AND consumed_at IS NULL AND expires_at > statement_timestamp()
                    """,
                    "SEC-RECEIPT-101",
                    target_id,
                )
                assert count == 2
                consumed = await conn.fetch(
                    """
                    UPDATE public.lifelink_admin_mfa_recovery_approvals
                    SET consumed_at = statement_timestamp()
                    WHERE ticket_reference = $1 AND target_user_id = $2::uuid
                      AND operator_user_id <> $2::uuid
                      AND consumed_at IS NULL AND expires_at > statement_timestamp()
                    RETURNING operator_user_id
                    """,
                    "SEC-RECEIPT-101",
                    target_id,
                )
                assert {str(row["operator_user_id"]) for row in consumed} == {
                    operator_one,
                    operator_two,
                }

            assert await conn.fetchval(
                """
                SELECT count(*) FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2::uuid
                  AND consumed_at IS NOT NULL
                """,
                "SEC-RECEIPT-101",
                target_id,
            ) == 2

            # A replay sees no unconsumed approvals and cannot consume them again.
            async with conn.transaction():
                replay_count = await conn.fetchval(
                    """
                    SELECT count(DISTINCT operator_user_id)
                    FROM public.lifelink_admin_mfa_recovery_approvals
                    WHERE ticket_reference = $1 AND target_user_id = $2::uuid
                      AND operator_user_id <> $2::uuid
                      AND consumed_at IS NULL AND expires_at > statement_timestamp()
                    """,
                    "SEC-RECEIPT-101",
                    target_id,
                )
                assert replay_count == 0
                replayed = await conn.fetch(
                    """
                    UPDATE public.lifelink_admin_mfa_recovery_approvals
                    SET consumed_at = statement_timestamp()
                    WHERE ticket_reference = $1 AND target_user_id = $2::uuid
                      AND consumed_at IS NULL AND expires_at > statement_timestamp()
                    RETURNING operator_user_id
                    """,
                    "SEC-RECEIPT-101",
                    target_id,
                )
                assert replayed == []

            # Expired approvals fail closed and remain unchanged for auditability.
            await conn.executemany(
                """
                INSERT INTO public.lifelink_admin_mfa_recovery_approvals
                    (ticket_reference, target_user_id, operator_user_id, approved_at, expires_at)
                VALUES ($1, $2::uuid, $3::uuid,
                        statement_timestamp() - interval '2 hours',
                        statement_timestamp() - interval '1 hour')
                """,
                [
                    ("SEC-EXPIRED-101", target_id, operator_one),
                    ("SEC-EXPIRED-101", target_id, operator_two),
                ],
            )
            before = await conn.fetch(
                """
                SELECT operator_user_id, approved_at, expires_at, consumed_at
                FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2::uuid
                ORDER BY operator_user_id
                """,
                "SEC-EXPIRED-101",
                target_id,
            )
            async with conn.transaction():
                expired_count = await conn.fetchval(
                    """
                    SELECT count(DISTINCT operator_user_id)
                    FROM public.lifelink_admin_mfa_recovery_approvals
                    WHERE ticket_reference = $1 AND target_user_id = $2::uuid
                      AND operator_user_id <> $2::uuid
                      AND consumed_at IS NULL AND expires_at > statement_timestamp()
                    """,
                    "SEC-EXPIRED-101",
                    target_id,
                )
                assert expired_count == 0
                expired_receipt = await conn.fetch(
                    """
                    UPDATE public.lifelink_admin_mfa_recovery_approvals
                    SET consumed_at = statement_timestamp()
                    WHERE ticket_reference = $1 AND target_user_id = $2::uuid
                      AND consumed_at IS NULL AND expires_at > statement_timestamp()
                    RETURNING operator_user_id
                    """,
                    "SEC-EXPIRED-101",
                    target_id,
                )
                assert expired_receipt == []
            after = await conn.fetch(
                """
                SELECT operator_user_id, approved_at, expires_at, consumed_at
                FROM public.lifelink_admin_mfa_recovery_approvals
                WHERE ticket_reference = $1 AND target_user_id = $2::uuid
                ORDER BY operator_user_id
                """,
                "SEC-EXPIRED-101",
                target_id,
            )
            assert [tuple(row) for row in after] == [tuple(row) for row in before]
        finally:
            await conn.close()

    asyncio.run(scenario())


def test_034_upgrades_existing_varchar_subject_block_ids_to_uuid(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await conn.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public")
            await conn.execute("""
                CREATE TABLE public.lifelink_security_subject_blocks (
                    id uuid PRIMARY KEY,
                    user_id varchar(128) NOT NULL
                )
            """)
            expected_user_id = uuid.uuid4()
            await conn.execute(
                "INSERT INTO public.lifelink_security_subject_blocks (id, user_id) VALUES ($1, $2)",
                uuid.uuid4(),
                str(expected_user_id),
            )

            await apply(conn, "034_security_subject_block_uuid_identity.sql")

            actual_type = await conn.fetchval("""
                SELECT data_type FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'lifelink_security_subject_blocks'
                  AND column_name = 'user_id'
            """)
            actual_user_id = await conn.fetchval(
                "SELECT user_id FROM public.lifelink_security_subject_blocks"
            )
            assert actual_type == "uuid"
            assert actual_user_id == expected_user_id
        finally:
            await conn.close()

    asyncio.run(scenario())


def test_034_rejects_non_uuid_subject_block_ids_without_rewriting_rows(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await conn.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public")
            await conn.execute("""
                CREATE TABLE public.lifelink_security_subject_blocks (
                    id uuid PRIMARY KEY,
                    user_id varchar(128) NOT NULL
                )
            """)
            await conn.execute(
                "INSERT INTO public.lifelink_security_subject_blocks (id, user_id) VALUES ($1, $2)",
                uuid.uuid4(),
                "legacy-non-uuid-user",
            )

            with pytest.raises(asyncpg.exceptions.RaiseError, match="non-UUID user identifiers"):
                await apply(conn, "034_security_subject_block_uuid_identity.sql")
            await conn.execute("ROLLBACK")

            actual_type = await conn.fetchval("""
                SELECT data_type FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'lifelink_security_subject_blocks'
                  AND column_name = 'user_id'
            """)
            preserved_user_id = await conn.fetchval(
                "SELECT user_id FROM public.lifelink_security_subject_blocks"
            )
            assert actual_type == "character varying"
            assert preserved_user_id == "legacy-non-uuid-user"
        finally:
            await conn.close()

    asyncio.run(scenario())




def test_035_widens_rate_limit_window_and_adds_cleanup_index(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await conn.execute("DROP TABLE IF EXISTS public.rate_limit_counters")
            await conn.execute("""
                CREATE TABLE public.rate_limit_counters (
                    bucket_key varchar(256) NOT NULL,
                    window_start integer NOT NULL,
                    hits integer NOT NULL DEFAULT 0,
                    PRIMARY KEY (bucket_key, window_start)
                )
            """)
            await conn.execute("""
                INSERT INTO public.rate_limit_counters (bucket_key, window_start, hits)
                VALUES ('synthetic:login', 1796647200, 7)
            """)

            await apply(conn, "035_rate_limit_counter_bigint_index.sql")
            # Replaying the migration is safe once the type and index are correct.
            await apply(conn, "035_rate_limit_counter_bigint_index.sql")

            actual_type = await conn.fetchval("""
                SELECT data_type FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'rate_limit_counters'
                  AND column_name = 'window_start'
            """)
            preserved = await conn.fetchrow("""
                SELECT bucket_key, window_start, hits
                FROM public.rate_limit_counters
                WHERE bucket_key = 'synthetic:login'
            """)
            index = await conn.fetchrow("""
                SELECT i.indisvalid, i.indisready, pg_get_indexdef(i.indexrelid) AS definition
                FROM pg_index i
                JOIN pg_class idx ON idx.oid = i.indexrelid
                WHERE idx.relname = 'ix_rate_limit_counters_window_start'
            """)
            assert actual_type == "bigint"
            assert tuple(preserved) == ("synthetic:login", 1796647200, 7)
            assert index["indisvalid"] is True
            assert index["indisready"] is True
            assert "USING btree (window_start)" in index["definition"]
        finally:
            await conn.close()

    asyncio.run(scenario())


def test_035_rejects_unexpected_window_type_without_rewriting_data(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await conn.execute("DROP TABLE IF EXISTS public.rate_limit_counters")
            await conn.execute("""
                CREATE TABLE public.rate_limit_counters (
                    bucket_key varchar(256) NOT NULL,
                    window_start text NOT NULL,
                    hits integer NOT NULL DEFAULT 0,
                    PRIMARY KEY (bucket_key, window_start)
                )
            """)
            await conn.execute("""
                INSERT INTO public.rate_limit_counters (bucket_key, window_start, hits)
                VALUES ('synthetic:login', 'legacy-window', 3)
            """)

            with pytest.raises(asyncpg.exceptions.RaiseError, match="Unexpected rate_limit_counters"):
                await apply(conn, "035_rate_limit_counter_bigint_index.sql")
            await conn.execute("ROLLBACK")

            actual_type = await conn.fetchval("""
                SELECT data_type FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'rate_limit_counters'
                  AND column_name = 'window_start'
            """)
            preserved = await conn.fetchrow("""
                SELECT window_start, hits FROM public.rate_limit_counters
                WHERE bucket_key = 'synthetic:login'
            """)
            assert actual_type == "text"
            assert tuple(preserved) == ("legacy-window", 3)
            assert await conn.fetchval("""
                SELECT count(*) FROM pg_indexes
                WHERE schemaname = 'public'
                  AND indexname = 'ix_rate_limit_counters_window_start'
            """) == 0
        finally:
            await conn.close()

    asyncio.run(scenario())


def test_036_backfills_latest_explicit_admin_decision_and_is_idempotent(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            # Apply the real profile/contact migration against its minimal
            # declared prerequisites, then add the capability columns installed
            # by the application's schema bootstrap and the real audit contract.
            await conn.execute("""
                CREATE TABLE public.emergency_requests (id varchar(128) PRIMARY KEY)
            """)
            await conn.execute("""
                CREATE TABLE public.donors (id varchar(128) PRIMARY KEY)
            """)
            await apply(conn, "003_roles_profiles_contacts.sql")
            await conn.execute("""
                ALTER TABLE public.lifelink_profiles
                    ADD COLUMN can_request boolean NOT NULL DEFAULT true,
                    ADD COLUMN can_donate boolean NOT NULL DEFAULT false,
                    ADD COLUMN fcm_token varchar(4096)
            """)
            await apply(conn, "026_audit_event_contract.sql")
            await conn.executemany("""
                INSERT INTO public.lifelink_profiles
                    (user_id, email, role, can_request, can_donate)
                VALUES ($1, $2, 'requester', $3, $4)
            """, [
                # Simulate a donor who re-enabled themselves after an older
                # administrator decision; the persisted restriction must still win.
                ("legacy-restricted", "restricted@example.invalid", True, True),
                ("legacy-enabled", "enabled@example.invalid", False, True),
                ("no-admin-history", "new@example.invalid", True, False),
            ])
            await conn.executemany("""
                INSERT INTO public.audit_events
                    (id, actor_id, action, target_type, target_id, metadata, "timestamp")
                VALUES ($1, 'synthetic-admin', 'admin.user.update', 'user', $2, $3::jsonb, $4)
            """, [
                ("audit-r1", "legacy-restricted",
                 '{"after":{"can_donate":false}}', datetime.fromisoformat("2026-01-01T00:00:00+00:00")),
                ("audit-r2", "legacy-restricted",
                 '{"after":{"can_donate":true}}', datetime.fromisoformat("2026-01-02T00:00:00+00:00")),
                ("audit-r3", "legacy-restricted",
                 '{"after":{"can_donate":false}}', datetime.fromisoformat("2026-01-03T00:00:00+00:00")),
                ("audit-e1", "legacy-enabled",
                 '{"after":{"can_donate":false}}', datetime.fromisoformat("2026-01-01T00:00:00+00:00")),
                ("audit-e2", "legacy-enabled",
                 '{"after":{"can_donate":true}}', datetime.fromisoformat("2026-01-02T00:00:00+00:00")),
                ("audit-ignore", "no-admin-history",
                 '{"after":{"can_donate":false}}', datetime.fromisoformat("2026-01-04T00:00:00+00:00")),
            ])
            # A non-admin event must not be interpreted as an administrator restriction.
            await conn.execute("""
                UPDATE public.audit_events
                SET action = 'profile.updated'
                WHERE id = 'audit-ignore'
            """)
            # An explicit admin decision without a target cannot safely be
            # assigned to an account. The migration must stop until reconciled.
            await conn.execute("""
                INSERT INTO public.audit_events
                    (id, actor_id, action, target_type, target_id, metadata, "timestamp")
                VALUES (
                    'audit-unmapped', 'synthetic-admin', 'admin.user.update',
                    'user', NULL, '{"after":{"can_donate":false}}', $1
                )
            """, datetime.fromisoformat("2026-01-05T00:00:00+00:00"))
            with pytest.raises(asyncpg.exceptions.RaiseError, match="cannot safely map"):
                await apply(conn, "036_admin_donor_access_restriction.sql")
            await conn.execute("ROLLBACK")
            await conn.execute("""
                DELETE FROM public.audit_events WHERE id = 'audit-unmapped'
            """)

            await apply(conn, "036_admin_donor_access_restriction.sql")
            rows = await conn.fetch("""
                SELECT user_id, can_request, can_donate, donor_access_restricted
                FROM public.lifelink_profiles
                ORDER BY user_id
            """)
            assert [tuple(row) for row in rows] == [
                ("legacy-enabled", False, True, False),
                ("legacy-restricted", True, True, True),
                ("no-admin-history", True, False, False),
            ]

            # A replay must not reconstruct over a newer persisted administrator decision.
            await conn.execute("""
                UPDATE public.lifelink_profiles
                SET donor_access_restricted = false
                WHERE user_id = 'legacy-restricted'
            """)
            await apply(conn, "036_admin_donor_access_restriction.sql")
            assert await conn.fetchval("""
                SELECT donor_access_restricted
                FROM public.lifelink_profiles
                WHERE user_id = 'legacy-restricted'
            """) is False

            definition = await conn.fetchrow("""
                SELECT data_type, is_nullable, column_default
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'lifelink_profiles'
                  AND column_name = 'donor_access_restricted'
            """)
            assert definition["data_type"] == "boolean"
            assert definition["is_nullable"] == "NO"
            assert definition["column_default"] is not None
            assert definition["column_default"].lower().startswith("false")
        finally:
            await conn.close()

    asyncio.run(scenario())


def test_036_rejects_incompatible_preexisting_restriction_column(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            await conn.execute("""
                CREATE TABLE public.emergency_requests (id varchar(128) PRIMARY KEY)
            """)
            await conn.execute("""
                CREATE TABLE public.donors (id varchar(128) PRIMARY KEY)
            """)
            await apply(conn, "003_roles_profiles_contacts.sql")
            await conn.execute("""
                ALTER TABLE public.lifelink_profiles
                    ADD COLUMN can_request boolean NOT NULL DEFAULT true,
                    ADD COLUMN can_donate boolean NOT NULL DEFAULT false,
                    ADD COLUMN donor_access_restricted varchar(8) NOT NULL DEFAULT 'false'
            """)
            await apply(conn, "026_audit_event_contract.sql")
            with pytest.raises(asyncpg.exceptions.RaiseError, match="must be BOOLEAN NOT NULL DEFAULT FALSE"):
                await apply(conn, "036_admin_donor_access_restriction.sql")
            await conn.execute("ROLLBACK")
            actual_type = await conn.fetchval("""
                SELECT data_type FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'lifelink_profiles'
                  AND column_name = 'donor_access_restricted'
            """)
            assert actual_type == "character varying"
        finally:
            await conn.close()

    asyncio.run(scenario())


def test_036_fails_closed_when_profile_table_is_missing(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await conn.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public")
            with pytest.raises(asyncpg.exceptions.RaiseError, match="lifelink_profiles must exist"):
                await apply(conn, "036_admin_donor_access_restriction.sql")
            await conn.execute("ROLLBACK")
            assert await conn.fetchval("SELECT to_regclass('public.lifelink_profiles')") is None
        finally:
            await conn.close()

    asyncio.run(scenario())


def test_notification_inbox_migrations_are_private_and_allow_multiple_recipients(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            for filename in (
                "038_user_notifications.sql",
                "039_user_notifications_recipient_key.sql",
                "040_user_notifications_service_role_grants.sql",
            ):
                await apply(conn, filename)

            assert await conn.fetchval(
                "SELECT relrowsecurity FROM pg_class "
                "WHERE oid = 'public.lifelink_user_notifications'::regclass"
            ) is True
            assert await conn.fetchval(
                "SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                "WHERE conrelid = 'public.lifelink_user_notifications'::regclass "
                "AND contype = 'p'"
            ) == "PRIMARY KEY (recipient_user_id, id)"

            await conn.execute(
                "INSERT INTO public.lifelink_user_notifications "
                "(id, recipient_user_id, event_type, event_key) "
                "VALUES ($1, $2, $3, $4), ($1, $5, $3, $4)",
                "message:shared-event",
                "recipient-a",
                "message",
                "shared-event",
                "recipient-b",
            )
            assert await conn.fetchval(
                "SELECT count(*) FROM public.lifelink_user_notifications "
                "WHERE id = 'message:shared-event'"
            ) == 2

            grants = await conn.fetch(
                "SELECT grantee, privilege_type FROM information_schema.role_table_grants "
                "WHERE table_schema = 'public' AND table_name = 'lifelink_user_notifications'"
            )
            grant_set = {(row["grantee"], row["privilege_type"]) for row in grants}
            assert not any(grantee in {"anon", "authenticated"} for grantee, _ in grant_set)
            assert {
                (grantee, privilege)
                for grantee, privilege in grant_set
                if grantee == "service_role"
            } == {
                ("service_role", "SELECT"),
                ("service_role", "INSERT"),
                ("service_role", "UPDATE"),
            }
            assert await conn.fetchval(
                "SELECT count(*) FROM pg_policies "
                "WHERE schemaname = 'public' AND tablename = 'lifelink_user_notifications'"
            ) == 0
        finally:
            await conn.close()

    asyncio.run(scenario())

def test_042_043_conversation_state_tables_are_private_and_replayable(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            await conn.execute(
                "CREATE TABLE public.conversations (id VARCHAR(128) PRIMARY KEY)"
            )
            # Ensure the migrations explicitly revoke inherited client grants and
            # grant the backend role rather than relying on fixture defaults.
            await conn.execute(
                "ALTER DEFAULT PRIVILEGES IN SCHEMA public "
                "REVOKE ALL ON TABLES FROM service_role"
            )
            await conn.execute(
                "ALTER DEFAULT PRIVILEGES IN SCHEMA public "
                "GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO anon, authenticated"
            )

            for filename in (
                "042_conversation_read_states.sql",
                "043_conversation_typing_states.sql",
                "042_conversation_read_states.sql",
                "043_conversation_typing_states.sql",
            ):
                await apply(conn, filename)

            for table in ("conversation_read_states", "conversation_typing_states"):
                assert await conn.fetchval(
                    "SELECT relrowsecurity FROM pg_class "
                    "WHERE oid = $1::regclass",
                    f"public.{table}",
                ) is True
                assert await conn.fetchval(
                    "SELECT count(*) FROM pg_policies "
                    "WHERE schemaname = 'public' AND tablename = $1",
                    table,
                ) == 0
                for role in ("anon", "authenticated"):
                    for privilege in ("SELECT", "INSERT", "UPDATE", "DELETE"):
                        assert await conn.fetchval(
                            "SELECT has_table_privilege($1, $2, $3)",
                            role,
                            f"public.{table}",
                            privilege,
                        ) is False

            expected_backend_grants = {
                "conversation_read_states": {"SELECT", "INSERT", "UPDATE"},
                "conversation_typing_states": {"SELECT", "INSERT", "UPDATE", "DELETE"},
            }
            for table, expected in expected_backend_grants.items():
                grants = await conn.fetch(
                    "SELECT privilege_type FROM information_schema.role_table_grants "
                    "WHERE table_schema = 'public' AND table_name = $1 "
                    "AND grantee = 'service_role'",
                    table,
                )
                assert {row["privilege_type"] for row in grants} == expected

            assert await conn.fetchval(
                "SELECT count(*) FROM pg_constraint "
                "WHERE conrelid = 'public.conversation_read_states'::regclass "
                "AND conname = 'uq_conversation_read_states_conversation_user'"
            ) == 1
            assert await conn.fetchval(
                "SELECT count(*) FROM pg_constraint "
                "WHERE conrelid = 'public.conversation_typing_states'::regclass "
                "AND conname = 'uq_conversation_typing_states_conversation_user'"
            ) == 1
            assert await conn.fetchval(
                "SELECT count(*) FROM pg_indexes WHERE schemaname = 'public' "
                "AND indexname IN ("
                "'ix_conversation_read_states_user_conversation', "
                "'ix_conversation_typing_states_expires_at')"
            ) == 2

            await conn.execute(
                "INSERT INTO public.conversations (id) VALUES ('conversation-cascade')"
            )
            await conn.execute(
                "INSERT INTO public.conversation_read_states "
                "(id, conversation_id, user_id, last_read_message_id, last_read_at) "
                "VALUES ('read-cursor', 'conversation-cascade', 'participant-a', 'message-a', now())"
            )
            await conn.execute(
                "INSERT INTO public.conversation_typing_states "
                "(id, conversation_id, user_id, expires_at) "
                "VALUES ('typing-lease', 'conversation-cascade', 'participant-a', now() + interval '5 seconds')"
            )
            await conn.execute(
                "DELETE FROM public.conversations WHERE id = 'conversation-cascade'"
            )
            assert await conn.fetchval(
                "SELECT count(*) FROM public.conversation_read_states "
                "WHERE conversation_id = 'conversation-cascade'"
            ) == 0
            assert await conn.fetchval(
                "SELECT count(*) FROM public.conversation_typing_states "
                "WHERE conversation_id = 'conversation-cascade'"
            ) == 0
        finally:
            await conn.close()

    asyncio.run(scenario())



def test_044_private_conversation_attachments_migration_is_replayable_and_scoped(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            await conn.execute("""
                CREATE TABLE public.conversations (
                    id varchar(128) PRIMARY KEY,
                    requester_id varchar(128) NOT NULL,
                    donor_id varchar(128) NOT NULL
                )
            """)
            await conn.execute("""
                CREATE TABLE public.donors (
                    id varchar(128) PRIMARY KEY,
                    user_id varchar(128)
                )
            """)
            await conn.execute("""
                CREATE TABLE public.messages (
                    id varchar(128) PRIMARY KEY,
                    conversation_id varchar(128) NOT NULL,
                    sender_id varchar(128) NOT NULL,
                    body text NOT NULL,
                    created_at timestamptz NOT NULL DEFAULT now()
                )
            """)
            await conn.execute("CREATE SCHEMA storage")
            await conn.execute("""
                CREATE TABLE storage.buckets (
                    id text PRIMARY KEY,
                    name text NOT NULL,
                    public boolean NOT NULL DEFAULT false,
                    file_size_limit bigint,
                    allowed_mime_types text[]
                )
            """)
            await conn.execute("""
                CREATE TABLE storage.objects (
                    id uuid PRIMARY KEY,
                    bucket_id text NOT NULL,
                    name text NOT NULL,
                    metadata jsonb NOT NULL DEFAULT '{}'::jsonb,
                    UNIQUE(bucket_id, name)
                )
            """)
            # Model Supabase's existing Storage RLS state; migration 044 must preserve it.
            await conn.execute("ALTER TABLE storage.objects ENABLE ROW LEVEL SECURITY")
            await conn.execute("""
                CREATE FUNCTION auth.uid() RETURNS uuid
                LANGUAGE sql STABLE AS $$
                    SELECT NULLIF(current_setting('request.jwt.claim.sub', true), '')::uuid
                $$
            """)
            await conn.execute("""
                CREATE FUNCTION storage.foldername(text) RETURNS text[]
                LANGUAGE sql IMMUTABLE AS $$
                    SELECT (string_to_array($1, '/'))[1:array_length(string_to_array($1, '/'), 1) - 1]
                $$
            """)

            migration = "044_conversation_attachments.sql"
            await apply(conn, migration)
            await apply(conn, migration)

            assert await conn.fetchval("""
                SELECT relrowsecurity FROM pg_class
                WHERE oid = 'public.conversation_attachments'::regclass
            """) is True
            assert await conn.fetchval("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'messages'
                  AND column_name = 'attachment_id'
            """) == 1
            # Storage bucket lifecycle and signed URL issuance live in the
            # authenticated Edge Function. This metadata migration must not
            # mutate Supabase-managed Storage tables or install object policies.
            assert await conn.fetchval("""
                SELECT count(*) FROM pg_policies
                WHERE schemaname = 'storage' AND tablename = 'objects'
                  AND policyname LIKE 'lifelink_chat_attachments_%'
            """) == 0
            assert await conn.fetchval("""
                SELECT relrowsecurity FROM pg_class
                WHERE oid = 'storage.objects'::regclass
            """) is True
            assert await conn.fetchval("""
                SELECT count(*) FROM storage.buckets WHERE id = 'lifelink-chat-attachments'
            """) == 0
            assert await conn.fetchval("""
                SELECT has_table_privilege('service_role', 'public.conversation_attachments', 'INSERT')
            """) is True
            assert await conn.fetchval("""
                SELECT has_table_privilege('authenticated', 'public.conversation_attachments', 'SELECT')
            """) is False
        finally:
            await conn.close()

    asyncio.run(scenario())

def test_046_private_message_broadcast_is_id_only_and_participant_scoped(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            await conn.execute("DROP SCHEMA IF EXISTS realtime CASCADE")
            await conn.execute("DROP SCHEMA IF EXISTS lifelink_private CASCADE")
            await conn.execute("""
                CREATE TABLE public.conversations (
                    id varchar(128) PRIMARY KEY,
                    requester_id varchar(128) NOT NULL,
                    donor_id varchar(128) NOT NULL
                )
            """)
            await conn.execute("""
                CREATE TABLE public.donors (
                    id varchar(128) PRIMARY KEY,
                    user_id varchar(128)
                )
            """)
            await conn.execute("""
                CREATE TABLE public.messages (
                    id varchar(128) PRIMARY KEY,
                    conversation_id varchar(128) NOT NULL REFERENCES public.conversations(id),
                    sender_id varchar(128) NOT NULL,
                    body text NOT NULL,
                    created_at timestamptz NOT NULL DEFAULT now()
                )
            """)
            await conn.execute("CREATE SCHEMA realtime")
            await conn.execute("GRANT USAGE ON SCHEMA public, realtime TO anon, authenticated")
            await conn.execute("""
                CREATE TABLE realtime.messages (
                    topic text NOT NULL,
                    extension text NOT NULL,
                    payload jsonb,
                    event text,
                    private boolean,
                    updated_at timestamp NOT NULL DEFAULT now(),
                    inserted_at timestamp NOT NULL DEFAULT now(),
                    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
                    binary_payload bytea,
                    skip_broadcast boolean NOT NULL DEFAULT false,
                    expires_at timestamp
                )
            """)
            await conn.execute("ALTER TABLE realtime.messages ENABLE ROW LEVEL SECURITY")
            await conn.execute("GRANT SELECT, INSERT, UPDATE ON realtime.messages TO anon, authenticated")
            await conn.execute("""
                CREATE FUNCTION realtime.topic() RETURNS text
                LANGUAGE sql STABLE AS $$
                    SELECT NULLIF(current_setting('realtime.topic', true), '')
                $$
            """)
            await conn.execute("""
                CREATE FUNCTION realtime.send(jsonb, text, text, boolean) RETURNS void
                LANGUAGE plpgsql SECURITY DEFINER
                SET search_path = pg_catalog, public, realtime
                AS $$
                BEGIN
                    INSERT INTO realtime.messages (topic, extension, payload, event, private)
                    VALUES ($3, 'broadcast', $1, $2, $4);
                END;
                $$
            """)
            await conn.execute("""
                CREATE FUNCTION auth.uid() RETURNS uuid
                LANGUAGE sql STABLE AS $$
                    SELECT NULLIF(current_setting('request.jwt.claim.sub', true), '')::uuid
                $$
            """)
            await conn.execute("GRANT USAGE ON SCHEMA auth TO authenticated")
            await conn.execute("GRANT EXECUTE ON FUNCTION auth.uid() TO authenticated")
            await conn.execute("ALTER TABLE public.conversations ENABLE ROW LEVEL SECURITY")
            await conn.execute("ALTER TABLE public.donors ENABLE ROW LEVEL SECURITY")
            await conn.execute("GRANT SELECT ON public.conversations, public.donors TO authenticated")
            await conn.execute("""
                CREATE FUNCTION public.lifelink_can_access_conversation(target_conversation_id text)
                RETURNS boolean
                LANGUAGE plpgsql STABLE SECURITY DEFINER
                SET search_path = pg_catalog, public, auth
                AS $lifelink$
                BEGIN
                    RETURN EXISTS (
                        SELECT 1
                        FROM public.conversations AS conversation
                        WHERE conversation.id = target_conversation_id
                          AND (
                              conversation.requester_id = auth.uid()::text
                              OR EXISTS (
                                  SELECT 1 FROM public.donors AS donor
                                  WHERE donor.id = conversation.donor_id
                                    AND COALESCE(donor.user_id, donor.id) = auth.uid()::text
                              )
                          )
                    );
                END;
                $lifelink$
            """)
            await conn.execute(
                "GRANT EXECUTE ON FUNCTION public.lifelink_can_access_conversation(text) TO authenticated"
            )

            requester_a = "11111111-1111-4111-8111-111111111111"
            donor_user_a = "22222222-2222-4222-8222-222222222222"
            requester_b = "33333333-3333-4333-8333-333333333333"
            await conn.executemany(
                "INSERT INTO public.donors (id, user_id) VALUES ($1, $2)",
                [("donor-a", donor_user_a), ("donor-b", "44444444-4444-4444-8444-444444444444")],
            )
            await conn.executemany(
                "INSERT INTO public.conversations (id, requester_id, donor_id) VALUES ($1, $2, $3)",
                [
                    ("conversation-a", requester_a, "donor-a"),
                    ("conversation-b", requester_b, "donor-b"),
                ],
            )

            migration = "046_private_conversation_message_broadcast.sql"
            await apply(conn, migration)
            await apply(conn, migration)
            authorization_migration = "047_private_conversation_authorization_helper.sql"
            await apply(conn, authorization_migration)
            await apply(conn, authorization_migration)

            await conn.executemany(
                """
                INSERT INTO public.messages (id, conversation_id, sender_id, body)
                VALUES ($1, $2, $3, $4)
                """,
                [
                    ("message-a", "conversation-a", requester_a, "private body A"),
                    ("message-b", "conversation-b", requester_b, "private body B"),
                ],
            )

            assert await conn.fetchval("""
                SELECT count(*) FROM realtime.messages
                WHERE extension = 'broadcast' AND private IS TRUE
                  AND event = 'message_created'
            """) == 2
            assert await conn.fetchval("""
                SELECT payload = jsonb_build_object(
                    'conversation_id', 'conversation-a',
                    'message_id', 'message-a'
                )
                FROM realtime.messages
                WHERE topic = 'conversation:conversation-a'
            """) is True
            assert await conn.fetchval("""
                SELECT count(*) FROM realtime.messages
                WHERE payload ?| ARRAY['body', 'attachment_id', 'storage_path', 'file_name']
            """) == 0
            assert await conn.fetchval("""
                SELECT relrowsecurity FROM pg_class
                WHERE oid = 'realtime.messages'::regclass
            """) is True
            assert await conn.fetchval("""
                SELECT has_schema_privilege('authenticated', 'lifelink_private', 'USAGE')
            """) is True
            assert await conn.fetchval("""
                SELECT has_schema_privilege('anon', 'lifelink_private', 'USAGE')
            """) is False
            assert await conn.fetchval("""
                SELECT has_function_privilege(
                    'authenticated',
                    'lifelink_private.can_access_conversation(text)',
                    'EXECUTE'
                )
            """) is True
            assert await conn.fetchval("""
                SELECT has_function_privilege(
                    'anon',
                    'lifelink_private.can_access_conversation(text)',
                    'EXECUTE'
                )
            """) is False
            assert await conn.fetchval("""
                SELECT to_regprocedure('public.lifelink_can_access_conversation(text)') IS NULL
            """) is True
            assert await conn.fetchval("""
                SELECT has_function_privilege(
                    'authenticated',
                    'lifelink_private.broadcast_conversation_message_created()',
                    'EXECUTE'
                )
            """) is False
            assert await conn.fetchval("""
                SELECT has_function_privilege(
                    'anon',
                    'lifelink_private.broadcast_conversation_message_created()',
                    'EXECUTE'
                )
            """) is False
            assert await conn.fetchval("""
                SELECT has_function_privilege(
                    'anon',
                    'lifelink_private.broadcast_conversation_message_created()',
                    'EXECUTE'
                )
            """) is False

            await conn.execute("SET ROLE authenticated")
            await conn.execute("SELECT set_config('request.jwt.claim.sub', $1, false)", requester_a)
            await conn.execute(
                "SELECT set_config('realtime.topic', 'conversation:conversation-a', false)"
            )
            assert await conn.fetchval("SELECT count(*) FROM realtime.messages") == 1

            # Donors are matched through donors.user_id, not the legacy donor row ID.
            await conn.execute("SELECT set_config('request.jwt.claim.sub', $1, false)", donor_user_a)
            assert await conn.fetchval("SELECT count(*) FROM realtime.messages") == 1

            # A participant in another conversation cannot receive this topic.
            await conn.execute("SELECT set_config('request.jwt.claim.sub', $1, false)", requester_b)
            assert await conn.fetchval("SELECT count(*) FROM realtime.messages") == 0

            # The same user cannot switch the topic to another participant's thread.
            await conn.execute("SELECT set_config('request.jwt.claim.sub', $1, false)", requester_a)
            await conn.execute(
                "SELECT set_config('realtime.topic', 'conversation:conversation-b', false)"
            )
            assert await conn.fetchval("SELECT count(*) FROM realtime.messages") == 0

            # Clients may subscribe/read under RLS, but cannot forge trigger-owned messages.
            with pytest.raises(asyncpg.exceptions.InsufficientPrivilegeError):
                await conn.execute("""
                    INSERT INTO realtime.messages (topic, extension, event, private, payload)
                    VALUES (
                        'conversation:conversation-a',
                        'broadcast',
                        'message_created',
                        true,
                        '{"conversation_id":"conversation-a","message_id":"forged"}'::jsonb
                    )
                """)
            await conn.execute("RESET ROLE")

            # Anonymous sessions receive no private conversation events.
            await conn.execute("SET ROLE anon")
            await conn.execute(
                "SELECT set_config('realtime.topic', 'conversation:conversation-a', false)"
            )
            assert await conn.fetchval("SELECT count(*) FROM realtime.messages") == 0
            await conn.execute("RESET ROLE")
        finally:
            await conn.close()

    asyncio.run(scenario())


def test_049_auth_rls_initplan_policies_preserve_row_ownership(pg_url):
    async def scenario():
        conn = await connect(pg_url)
        try:
            await reset_database(conn)
            await conn.execute("""
                CREATE OR REPLACE FUNCTION auth.uid()
                RETURNS uuid LANGUAGE sql STABLE
                AS $$ SELECT NULLIF(current_setting('request.jwt.claim.sub', true), '')::uuid $$
            """)
            await conn.execute("""
                CREATE TABLE public.lifelink_profiles (user_id text NOT NULL);
                CREATE TABLE public.emergency_requests (requester_id text NOT NULL);
                CREATE TABLE public.donors (id text NOT NULL, user_id text NOT NULL);
                CREATE TABLE public.donor_contact_requests (requester_id text NOT NULL, donor_id text NOT NULL);
                ALTER TABLE public.lifelink_profiles ENABLE ROW LEVEL SECURITY;
                ALTER TABLE public.emergency_requests ENABLE ROW LEVEL SECURITY;
                ALTER TABLE public.donors ENABLE ROW LEVEL SECURITY;
                ALTER TABLE public.donor_contact_requests ENABLE ROW LEVEL SECURITY;
                CREATE POLICY "Users can create their own LifeLink profile" ON public.lifelink_profiles FOR INSERT TO authenticated WITH CHECK (user_id::text = auth.uid()::text);
                CREATE POLICY "Users can read their own LifeLink profile" ON public.lifelink_profiles FOR SELECT TO authenticated USING (user_id::text = auth.uid()::text);
                CREATE POLICY "Users can update their own LifeLink profile" ON public.lifelink_profiles FOR UPDATE TO authenticated USING (user_id::text = auth.uid()::text) WITH CHECK (user_id::text = auth.uid()::text);
                CREATE POLICY "Requesters can create their own emergency requests" ON public.emergency_requests FOR INSERT TO authenticated WITH CHECK (requester_id::text = auth.uid()::text);
                CREATE POLICY "Requesters can delete their own emergency requests" ON public.emergency_requests FOR DELETE TO authenticated USING (requester_id::text = auth.uid()::text);
                CREATE POLICY "Requesters can read their own emergency requests" ON public.emergency_requests FOR SELECT TO authenticated USING (requester_id::text = auth.uid()::text);
                CREATE POLICY "Requesters can update their own emergency requests" ON public.emergency_requests FOR UPDATE TO authenticated USING (requester_id::text = auth.uid()::text) WITH CHECK (requester_id::text = auth.uid()::text);
                CREATE POLICY "Donors can create their own donor profile" ON public.donors FOR INSERT TO authenticated WITH CHECK (user_id::text = auth.uid()::text);
                CREATE POLICY "Donors can delete their own donor profile" ON public.donors FOR DELETE TO authenticated USING (user_id::text = auth.uid()::text);
                CREATE POLICY "Donors can read their own donor profile" ON public.donors FOR SELECT TO authenticated USING (user_id::text = auth.uid()::text);
                CREATE POLICY "Donors can update their own donor profile" ON public.donors FOR UPDATE TO authenticated USING (user_id::text = auth.uid()::text) WITH CHECK (user_id::text = auth.uid()::text);
                CREATE POLICY "Users can read their own contact requests" ON public.donor_contact_requests FOR SELECT TO authenticated USING (
                    requester_id::text = auth.uid()::text OR EXISTS (
                        SELECT 1 FROM public.donors d
                        WHERE d.id::text = donor_contact_requests.donor_id::text
                          AND d.user_id::text = auth.uid()::text
                    )
                );
                GRANT USAGE ON SCHEMA public TO authenticated;
                GRANT SELECT, INSERT, UPDATE, DELETE ON public.lifelink_profiles, public.emergency_requests, public.donors, public.donor_contact_requests TO authenticated;
                INSERT INTO public.lifelink_profiles VALUES ('10000000-0000-0000-0000-000000000001'), ('20000000-0000-0000-0000-000000000002');
                INSERT INTO public.emergency_requests VALUES ('10000000-0000-0000-0000-000000000001'), ('20000000-0000-0000-0000-000000000002');
                INSERT INTO public.donors VALUES ('donor-a', '10000000-0000-0000-0000-000000000001'), ('donor-b', '20000000-0000-0000-0000-000000000002');
                INSERT INTO public.donor_contact_requests VALUES
                    ('10000000-0000-0000-0000-000000000001', 'donor-b'),
                    ('20000000-0000-0000-0000-000000000002', 'donor-a'),
                    ('20000000-0000-0000-0000-000000000002', 'donor-b');
            """)
            await apply(conn, "049_rls_auth_initplan_optimization.sql")
            await apply(conn, "049_rls_auth_initplan_optimization.sql")
            await conn.execute("SET ROLE authenticated")
            await conn.execute("SELECT set_config('request.jwt.claim.sub', $1, false)", "10000000-0000-0000-0000-000000000001")
            assert await conn.fetchval("SELECT count(*) FROM public.lifelink_profiles") == 1
            assert await conn.fetchval("SELECT count(*) FROM public.emergency_requests") == 1
            assert await conn.fetchval("SELECT count(*) FROM public.donors") == 1
            assert await conn.fetchval("SELECT count(*) FROM public.donor_contact_requests") == 2
            with pytest.raises(asyncpg.InsufficientPrivilegeError):
                await conn.execute("""
                    UPDATE public.lifelink_profiles
                    SET user_id = '20000000-0000-0000-0000-000000000002'
                    WHERE user_id = '10000000-0000-0000-0000-000000000001'
                """)
        finally:
            await conn.close()
    asyncio.run(scenario())
