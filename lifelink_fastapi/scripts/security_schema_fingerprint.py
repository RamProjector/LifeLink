#!/usr/bin/env python3
"""Read-only PostgreSQL catalog fingerprint for LifeLink migration reconciliation.

The output contains object metadata and hashes of SQL definitions, never raw
function bodies, defaults, connection strings, or row payloads.
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import os
import sys
from typing import Any
from urllib.parse import parse_qsl, quote, unquote, urlencode, urlsplit, urlunsplit

from sqlalchemy import text
from sqlalchemy.ext.asyncio import create_async_engine

QUERIES = {
    "tables": text("""
        SELECT c.relname AS table_name, c.relkind AS relation_kind,
               c.relrowsecurity AS rls_enabled, c.relforcerowsecurity AS rls_forced
        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')
        ORDER BY c.relname
    """),
    "columns": text("""
        SELECT c.table_name, c.column_name, c.ordinal_position, c.data_type,
               c.udt_name, c.is_nullable, c.is_identity, c.identity_generation,
               c.is_generated,
               md5(COALESCE(c.column_default, '')) AS default_definition_hash
        FROM information_schema.columns c
        JOIN information_schema.tables t
          ON t.table_schema = c.table_schema AND t.table_name = c.table_name
        WHERE c.table_schema = 'public' AND t.table_type = 'BASE TABLE'
        ORDER BY c.table_name, c.ordinal_position
    """),
    "indexes": text("""
        SELECT tbl.relname AS table_name, idx.relname AS index_name,
               i.indisunique AS is_unique, i.indisprimary AS is_primary,
               i.indisvalid AS is_valid, i.indisready AS is_ready,
               md5(pg_get_indexdef(i.indexrelid)) AS definition_hash
        FROM pg_index i
        JOIN pg_class idx ON idx.oid = i.indexrelid
        JOIN pg_class tbl ON tbl.oid = i.indrelid
        JOIN pg_namespace n ON n.oid = tbl.relnamespace
        WHERE n.nspname = 'public'
        ORDER BY tbl.relname, idx.relname
    """),
    "constraints": text("""
        SELECT tbl.relname AS table_name, con.conname AS constraint_name,
               con.contype AS constraint_type, con.convalidated AS is_validated,
               md5(pg_get_constraintdef(con.oid, true)) AS definition_hash
        FROM pg_constraint con
        JOIN pg_class tbl ON tbl.oid = con.conrelid
        JOIN pg_namespace n ON n.oid = tbl.relnamespace
        WHERE n.nspname = 'public'
        ORDER BY tbl.relname, con.conname
    """),
    "policies": text("""
        SELECT schemaname AS schema_name, tablename AS table_name,
               policyname AS policy_name, permissive, roles::text AS roles, cmd,
               md5(COALESCE(qual, '')) AS using_expression_hash,
               md5(COALESCE(with_check, '')) AS check_expression_hash
        FROM pg_policies
        WHERE schemaname = 'public'
        ORDER BY tablename, policyname
    """),
    "triggers": text("""
        SELECT tbl.relname AS table_name, trg.tgname AS trigger_name,
               trg.tgenabled AS enabled_state,
               md5(pg_get_triggerdef(trg.oid, true)) AS definition_hash
        FROM pg_trigger trg
        JOIN pg_class tbl ON tbl.oid = trg.tgrelid
        JOIN pg_namespace n ON n.oid = tbl.relnamespace
        WHERE n.nspname = 'public' AND NOT trg.tgisinternal
        ORDER BY tbl.relname, trg.tgname
    """),
    "functions": text("""
        SELECT p.proname AS function_name,
               pg_get_function_identity_arguments(p.oid) AS identity_arguments,
               pg_get_function_result(p.oid) AS result_type,
               l.lanname AS language, p.prosecdef AS security_definer,
               p.provolatile AS volatility,
               md5(pg_get_functiondef(p.oid)) AS definition_hash
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        JOIN pg_language l ON l.oid = p.prolang
        WHERE n.nspname = 'public'
        ORDER BY p.proname, identity_arguments
    """),
    "table_grants": text("""
        SELECT CASE WHEN acl.grantee = 0 THEN 'PUBLIC' ELSE grantee.rolname END AS grantee,
               c.relname AS table_name, acl.privilege_type, acl.is_grantable
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        CROSS JOIN LATERAL aclexplode(COALESCE(c.relacl, acldefault('r', c.relowner))) acl
        LEFT JOIN pg_roles grantee ON grantee.oid = acl.grantee
        WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')
        ORDER BY grantee, c.relname, acl.privilege_type
    """),
    "sequence_grants": text("""
        SELECT CASE WHEN acl.grantee = 0 THEN 'PUBLIC' ELSE grantee.rolname END AS grantee,
               c.relname AS sequence_name,
               acl.privilege_type,
               acl.is_grantable
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        CROSS JOIN LATERAL aclexplode(
          COALESCE(c.relacl, acldefault('s', c.relowner))
        ) AS acl
        LEFT JOIN pg_roles grantee ON grantee.oid = acl.grantee
        WHERE n.nspname = 'public' AND c.relkind = 'S'
        ORDER BY grantee, c.relname, privilege_type
    """),
    "routine_grants": text("""
        SELECT CASE WHEN acl.grantee = 0 THEN 'PUBLIC' ELSE grantee.rolname END AS grantee,
               p.proname AS routine_name,
               pg_get_function_identity_arguments(p.oid) AS specific_name,
               acl.privilege_type, acl.is_grantable
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace
        CROSS JOIN LATERAL aclexplode(COALESCE(p.proacl, acldefault('f', p.proowner))) acl
        LEFT JOIN pg_roles grantee ON grantee.oid = acl.grantee
        WHERE n.nspname = 'public'
        ORDER BY grantee, p.proname, specific_name, acl.privilege_type
    """),
    "schema_grants": text("""
        SELECT CASE WHEN acl.grantee = 0 THEN 'PUBLIC' ELSE grantee.rolname END AS grantee,
               n.nspname AS schema_name,
               acl.privilege_type,
               acl.is_grantable
        FROM pg_namespace n
        CROSS JOIN LATERAL aclexplode(
          COALESCE(n.nspacl, acldefault('n', n.nspowner))
        ) AS acl
        LEFT JOIN pg_roles grantee ON grantee.oid = acl.grantee
        WHERE n.nspname = 'public'
        ORDER BY grantee, n.nspname, privilege_type
    """),
    "extensions": text("""
        SELECT e.extname AS extension_name, e.extversion AS extension_version,
               n.nspname AS schema_name
        FROM pg_extension e
        JOIN pg_namespace n ON n.oid = e.extnamespace
        ORDER BY e.extname
    """),
}


def _json_safe(value: Any) -> Any:
    """Normalize asyncpg catalog values such as PostgreSQL name arrays."""
    if isinstance(value, (bytes, bytearray, memoryview)):
        return bytes(value).decode("utf-8")
    if isinstance(value, dict):
        return {key: _json_safe(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_json_safe(item) for item in value]
    return value


def stable_fingerprint(snapshot: dict[str, Any]) -> str:
    """Hash a deterministic JSON representation of catalog metadata."""
    encoded = json.dumps(
        snapshot, sort_keys=True, separators=(",", ":"), ensure_ascii=True
    ).encode("utf-8")
    return hashlib.sha256(encoded).hexdigest()


def normalize_database_url(database_url: str) -> str:
    parts = urlsplit(database_url)
    if parts.scheme not in {"postgres", "postgresql", "postgresql+asyncpg"}:
        raise ValueError("DATABASE_URL must be a PostgreSQL URL")
    username = quote(unquote(parts.username or ""), safe="")
    password = quote(unquote(parts.password or ""), safe="") if parts.password is not None else None
    auth = username + (":" + password if password is not None else "") + "@" if parts.username else ""
    host = parts.hostname or ""
    if ":" in host and not host.startswith("["):
        host = f"[{host}]"
    netloc = auth + host + (f":{parts.port}" if parts.port else "")
    query = dict(parse_qsl(parts.query, keep_blank_values=True))
    sslmode = query.pop("sslmode", None)
    if sslmode is not None:
        query["ssl"] = sslmode
    return urlunsplit(("postgresql+asyncpg", netloc, parts.path, urlencode(query), parts.fragment))


async def inspect(database_url: str) -> dict[str, Any]:
    database_url = normalize_database_url(database_url)
    engine = create_async_engine(database_url, pool_pre_ping=True)
    try:
        async with engine.connect() as connection, connection.begin():
            await connection.exec_driver_sql("SET TRANSACTION READ ONLY")
            identity_result = await connection.execute(
                text("""
                    SELECT current_database() AS database_name,
                           current_user AS current_role,
                           session_user AS session_role,
                           current_setting('server_version') AS server_version
                """)
            )
            identity = dict(identity_result.mappings().one())
            catalog: dict[str, list[dict[str, Any]]] = {}
            for name, query in QUERIES.items():
                result = await connection.execute(query)
                catalog[name] = [
                    _json_safe(dict(row)) for row in result.mappings().all()
                ]
            snapshot = {"identity": identity, "catalog": catalog}
            return {
                "fingerprint": stable_fingerprint(snapshot),
                "snapshot": snapshot,
                "safety": {
                    "read_only": True,
                    "writes_performed": False,
                    "row_payloads_read": False,
                    "raw_function_bodies_returned": False,
                    "connection_string_returned": False,
                },
            }
    finally:
        await engine.dispose()


def main() -> int:
    database_url = os.getenv("LIFELINK_DATABASE_URL") or os.getenv("DATABASE_URL")
    if not database_url:
        print(
            "Set LIFELINK_DATABASE_URL or DATABASE_URL in the environment.",
            file=sys.stderr,
        )
        return 2
    try:
        report = asyncio.run(inspect(database_url))
    except Exception:
        # Exception strings from database drivers may include connection details.
        print(
            json.dumps(
                {"error": "inspection_failed", "message": "catalog inspection failed"}
            ),
            file=sys.stderr,
        )
        return 1
    print(json.dumps(report, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
