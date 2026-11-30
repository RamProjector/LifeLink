# Read-only security migration preflight

The security migration preflight inspects the live PostgreSQL catalog for the
expected objects from migrations 021–028 and checks the legacy RBAC assignment
count relevant to migration 024.

Run it from `lifelink_fastapi/` using a trusted database connection:

```sh
DATABASE_URL='postgresql+asyncpg://…' python scripts/security_migration_preflight.py
```

A plain `postgresql://` URL is also accepted and normalized to the asyncpg
driver. The command never prints the connection URL. Use a read-only database
role where possible; the command additionally starts a PostgreSQL
`READ ONLY` transaction. It performs catalog and count queries only. It does
not write rows, create objects, update the migration ledger, or apply SQL.

## Interpreting the report

- `PRESENT`: all catalog markers in this preflight's checklist were observed.
- `PARTIAL`: some expected markers exist and some are missing.
- `MISSING`: none of the checklist markers for that migration were observed.
- `BLOCKED_LEGACY_ASSIGNMENTS`: migration 024's legacy-role assignment guard
  would reject the current RBAC data.

The report intentionally does not infer migration history from a migration
ledger. A schema object may predate a ledger entry, and a ledger entry does not
prove that every expected object still exists.

## Limits and release safety

This is a **catalog-marker preflight**, not a migration executor, schema
equivalence proof, backup, or restore test. It checks selected tables, columns,
indexes, triggers, functions, constraints, RLS flags, role counts, and
permission mapping. It does not compare complete SQL definitions, trigger
bodies, policies, every grant, row-level data semantics, or all application
tables. A `PRESENT` result is not permission to apply migrations or enable RBAC
enforcement.

Migration 024 changes role and permission data. Even with zero legacy role
assignments, its effect must be reviewed against the intended administrator
permissions and a sanitized production-shaped clone. Do not run migrations
021–028 as an unreviewed batch against the hosted project.

The command must be executed only through an approved secure environment. Do
not paste credentials, DSNs, raw catalog dumps, or personal data into chat or
commit them to the repository. A verified backup and restore rehearsal,
per-migration reconciliation, runtime DB identity verification, non-production
functional acceptance, independent review, and explicit rollout approval
remain required.
