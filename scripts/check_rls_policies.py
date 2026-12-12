#!/usr/bin/env python3
"""Assert that every LifeLink table has an explicit RLS decision.

LifeLink's primary authorization boundary is the FastAPI service: the Android
client never talks to PostgreSQL directly, and the API enforces ownership and
participation on every request. Supabase Row Level Security is therefore
*defense in depth* — it protects the data if the anon/publishable key is ever
used to reach PostgREST directly.

This check makes that decision explicit and enforceable:

* Every table created in ``lifelink_fastapi/sql/*.sql`` must either
  - have ``ALTER TABLE ... ENABLE ROW LEVEL SECURITY`` **and** at least one
    ``CREATE POLICY``, or
  - be listed in ``BACKEND_ONLY_TABLES`` below with a written justification.

A new table that is neither protected nor explicitly acknowledged fails the
check, so the gap can never grow silently.

Run locally:  python scripts/check_rls_policies.py
Exit code 0 = every table has a decision; 1 = at least one table is unaccounted for.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
SQL_DIR = REPO_ROOT / "lifelink_fastapi" / "sql"

# Tables that are intentionally reachable only through the FastAPI service and
# are NOT exposed to PostgREST. They rely on the API's ownership checks and
# explicit database grants; RLS may be enabled without client policies as an
# additional defense. Keep this list small and justified.
BACKEND_ONLY_TABLES: dict[str, str] = {
    "facilities": "Reference data; read-only through the API, never queried by a client role.",
    "donors": "Donor rows are matched and filtered server-side; a client role must never read them directly.",
    "donor_profiles": "Opt-in donor profiles; the API resolves them from the verified JWT subject and never exposes them to a client role.",
    "emergency_requests": "Requester-owned; the API scopes every read/write by authenticated subject.",
    "request_matches": "Derived matching state; only the API's matching engine writes it.",
    "pending_submissions": "Transient draft state owned by the API.",
    "lifelink_profiles": "Account profile; the API resolves it from verified JWT claims.",
    "donor_contact_requests": "Contact lifecycle; the API enforces participant checks.",
    "audit_events": "Append-only audit log; write-only from the API, never client-readable.",
    "donor_location_shares": "Exact-location shares; the API re-verifies the (request, donor) match on every read.",
    "conversations": "Chat threads; the API enforces participant membership.",
    "messages": "Chat messages; the API enforces participant membership.",
    "saved_messages": "Private bookmarks; the API enforces both conversation participation and the saving user's identity.",
    "contact_shares": "Explicit contact disclosures; the API enforces participant membership.",
    "conversation_blocks": "Block state; the API enforces participant membership.",
    "rate_limit_counters": "Rate-limit counters; internal API state, never queried by a client role.",
    "lifelink_user_sessions": "Security session registry; accessed only by FastAPI using the backend database identity, never exposed to client roles.",
    "lifelink_security_alerts": "IDS/IPS incident records; accessed only by FastAPI using the backend database identity, never exposed to client roles.",
    "lifelink_roles": "RBAC role registry; RLS is enabled and all reads/writes are mediated by FastAPI using the backend database identity; no client role receives direct access.",
    "lifelink_permissions": "RBAC permission registry; RLS is enabled and all reads/writes are mediated by FastAPI using the backend database identity; no client role receives direct access.",
    "lifelink_user_roles": "RBAC user-role assignments; RLS is enabled and all reads/writes are mediated by FastAPI using the backend database identity; no client role receives direct access.",
    "lifelink_role_permissions": "RBAC role-permission mappings; RLS is enabled and all reads/writes are mediated by FastAPI using the backend database identity; no client role receives direct access.",
    "lifelink_role_security_findings": "RBAC-03 role policy findings; RLS is enabled and the table is accessible only through FastAPI using the backend database identity; no client role receives direct access.",
    "lifelink_security_scanner_runs": "IDS/IPS scanner health telemetry; RLS is enabled and status is exposed only through the authenticated Admin API; no client role receives direct table access.",
    "lifelink_admin_push_subscriptions": "Encrypted browser push endpoints and subscription keys; RLS is enabled and subscription lifecycle is mediated only by the authenticated Admin API.",
    "lifelink_admin_notification_deliveries": "Private administrator notification outbox and provider delivery state; RLS is enabled and worker/API access is backend-only.",
    "lifelink_admin_mfa_recovery_approvals": "Two-operator MFA recovery approvals; RLS is enabled with no client policies and only the authenticated backend database identity receives table privileges.",
    "lifelink_security_subject_blocks": "Temporary account restrictions and enforcement metadata; RLS is enabled and all reads/writes are mediated by the authenticated FastAPI backend, never client roles.",
    "lifelink_admin_push_worker_heartbeats": "Per-process administrator Web Push worker liveness; RLS is enabled and heartbeat writes and reads are restricted to the FastAPI backend identity.",
    "lifelink_push_delivery_outcomes": "Privacy-safe per-recipient FCM delivery outcomes; RLS is enabled and delivery status is written/read only by the FastAPI backend, never client roles.",
    "lifelink_user_notifications": "Private account-scoped notification inbox; RLS is enabled and all reads/writes are mediated by the authenticated FastAPI backend, never client roles.",
    "conversation_read_states": "Private participant read cursors; accessed only through the authenticated FastAPI backend, never client roles.",
    "conversation_typing_states": "Short-lived participant typing leases; accessed only through the authenticated FastAPI backend, never client roles.",
}

# SQL comments must be removed before matching: a commented-out
# `ALTER TABLE ... ENABLE ROW LEVEL SECURITY` or `CREATE POLICY` is not a real
# protection and must not satisfy the check.
_SQL_BLOCK_COMMENT_RE = re.compile(r"/\*.*?\*/", re.DOTALL)
_SQL_LINE_COMMENT_RE = re.compile(r"--[^\n]*")


def _strip_sql_comments(sql: str) -> str:
    """Remove SQL block and line comments so only executable text is matched."""
    without_blocks = _SQL_BLOCK_COMMENT_RE.sub(" ", sql)
    return _SQL_LINE_COMMENT_RE.sub("", without_blocks)


CREATE_TABLE_RE = re.compile(
    r"CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?(?:[a-zA-Z_][a-zA-Z0-9_]*\s*\.\s*)?([a-zA-Z_][a-zA-Z0-9_]*)",
    re.IGNORECASE,
)
ENABLE_RLS_RE = re.compile(
    r"ALTER\s+TABLE\s+(?:IF\s+EXISTS\s+)?(?:[a-zA-Z_][a-zA-Z0-9_]*\s*\.\s*)?([a-zA-Z_][a-zA-Z0-9_]*)\s+ENABLE\s+ROW\s+LEVEL\s+SECURITY",
    re.IGNORECASE,
)
CREATE_POLICY_RE = re.compile(
    r"CREATE\s+POLICY\s+[a-zA-Z0-9_]+\s+ON\s+(?:[a-zA-Z_][a-zA-Z0-9_]*\s*\.\s*)?([a-zA-Z_][a-zA-Z0-9_]*)",
    re.IGNORECASE,
)

# This checker intentionally supports one application schema. Qualified DDL
# must target public; rejecting any other schema prevents same-named tables in
# separate schemas from being silently merged into one name-only inventory.
QUALIFIED_TABLE_SCHEMA_RE = re.compile(
    r"(?:CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?|"
    r"ALTER\s+TABLE\s+(?:IF\s+EXISTS\s+)?|"
    r"CREATE\s+POLICY\s+[a-zA-Z0-9_]+\s+ON\s+)"
    r"([a-zA-Z_][a-zA-Z0-9_]*)\s*\.\s*([a-zA-Z_][a-zA-Z0-9_]*)",
    re.IGNORECASE,
)

# Supabase owns this relation; application migrations may attach an RLS policy
# to it, but must never create or replace the managed Realtime table.
ALLOWED_EXTERNAL_DDL = {("realtime", "messages")}
EXTERNAL_CREATE_TABLE_RE = re.compile(
    r"CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?"
    r"([a-zA-Z_][a-zA-Z0-9_]*)\\s*\\.\\s*([a-zA-Z_][a-zA-Z0-9_]*)",
    re.IGNORECASE,
)


def _read_sql() -> str:
    """Read every migration, with SQL comments stripped.

    Comments are removed so a commented-out RLS statement cannot be mistaken
    for an enforced one.
    """
    if not SQL_DIR.is_dir():
        raise SystemExit(f"SQL directory not found: {SQL_DIR}")
    raw = "\n".join(path.read_text(encoding="utf-8") for path in sorted(SQL_DIR.glob("*.sql")))
    return _strip_sql_comments(raw)


def main() -> int:
    """Check every table for an RLS policy or a documented exemption.

    Returns 0 when every table has an explicit decision, 1 otherwise.
    """
    sql = _read_sql()

    qualified_relations = {
        (schema.lower(), table.lower())
        for schema, table in QUALIFIED_TABLE_SCHEMA_RE.findall(sql)
    }
    unsupported_relations = sorted(
        f"{schema}.{table}"
        for schema, table in qualified_relations
        if schema != "public" and (schema, table) not in ALLOWED_EXTERNAL_DDL
    )
    if unsupported_relations:
        print(
            "FAIL: unsupported qualified DDL outside the public application schema: "
            + ", ".join(unsupported_relations)
        )
        return 1

    externally_created_tables = sorted({
        f"{schema.lower()}.{table.lower()}"
        for schema, table in EXTERNAL_CREATE_TABLE_RE.findall(sql)
        if schema.lower() != "public"
    })
    if externally_created_tables:
        print(
            "FAIL: migrations must not create tables in externally managed schemas: "
            + ", ".join(externally_created_tables)
        )
        return 1

    tables = {name.lower() for name in CREATE_TABLE_RE.findall(sql)}
    rls_enabled = {name.lower() for name in ENABLE_RLS_RE.findall(sql)}
    policies = {name.lower() for name in CREATE_POLICY_RE.findall(sql)}

    protected = {t for t in tables if t in rls_enabled and t in policies}
    acknowledged = {t for t in tables if t in BACKEND_ONLY_TABLES}
    unaccounted = sorted(tables - protected - acknowledged)

    print(f"Tables found: {len(tables)}")
    print(f"  RLS-enabled with a policy: {len(protected)}")
    print(f"  Documented backend-only:   {len(acknowledged)}")
    print(f"  Unaccounted for:           {len(unaccounted)}")

    if unaccounted:
        print("\nFAIL: the following tables have neither an RLS policy nor a documented exemption:")
        for table in unaccounted:
            print(f"  - {table}")
        print(
            "\nEither add `ALTER TABLE <t> ENABLE ROW LEVEL SECURITY;` plus a "
            "`CREATE POLICY ... ON <t>` in a new migration, or add the table to "
            "BACKEND_ONLY_TABLES in scripts/check_rls_policies.py with a justification."
        )
        return 1

    print("\nOK: every table has an explicit RLS decision.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
