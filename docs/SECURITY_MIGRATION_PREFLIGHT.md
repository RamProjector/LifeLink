# Read-only security migration preflight

The security migration preflight inspects the live PostgreSQL catalog for the
expected objects from migrations 021–034 and 042–043 and checks the legacy RBAC assignment
count relevant to migration 024.

Run it from `lifelink_fastapi/` using a trusted database connection:

```sh
LIFELINK_DATABASE_URL='postgresql+asyncpg://…' python scripts/security_migration_preflight.py
```

`LIFELINK_DATABASE_URL` takes precedence over `DATABASE_URL`. A plain
`postgresql://` URL is also accepted and normalized to the asyncpg driver,
including password percent-encoding and `sslmode=require` conversion. The command never prints the connection URL. On connection failures, its JSON
error report retains only the exception class and a sanitized SQLSTATE or OS error
number when available; raw driver messages, DSNs, hostnames, and query details are
withheld. Use a read-only database role where possible; the command additionally starts a PostgreSQL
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
indexes, triggers, functions, constraints, RLS flags, selected client table and
sequence grants, the backend `service_role` grants required by the push telemetry and conversation
read-state and typing-lease tables, migration-scoped client-grant revocation for 030/032/033/042, UUID type normalization for 034, role counts,
and permission mapping. The RBAC preview also verifies that the inspecting
database role can read each RBAC table and is not filtered by its RLS policies;
otherwise the preflight fails rather than reporting misleading zero counts. It does not compare complete SQL
definitions, trigger bodies, policies, every grant, row-level data semantics,
or all application tables. A `PRESENT` result is not permission to apply migrations or enable RBAC
enforcement.

Migration 024 changes role and permission data. Even with zero legacy role
assignments, its effect must be reviewed against the intended administrator
permissions and a sanitized production-shaped clone. Do not run migrations
021–034 or 042–043 as an unreviewed batch against the hosted project.

The command must be executed only through an approved secure environment. Do
not paste credentials, DSNs, raw catalog dumps, or personal data into chat or
commit them to the repository. A verified backup and restore rehearsal,
per-migration reconciliation, runtime DB identity verification, non-production
functional acceptance, independent review, and explicit rollout approval
remain required.


## Definition-level catalog fingerprint

The marker preflight is complemented by a read-only catalog fingerprint. Run
both tools against the same approved connection:

```sh
LIFELINK_DATABASE_URL='postgresql+asyncpg://…' \
  python scripts/security_schema_fingerprint.py > /secure/lifelink-catalog.json
```

The fingerprint records table and column metadata, RLS/forced-RLS flags,
index and constraint definition hashes, policy expression hashes, trigger
definition hashes and enabled states, function definition hashes and security
attributes, table/sequence/routine grants, and installed extensions. It also
records the connected database identity and PostgreSQL version. Raw function
bodies, column defaults, connection strings, and application row payloads are
not emitted. The command uses a PostgreSQL read-only transaction and performs
no DDL or DML.

The top-level SHA-256 fingerprint includes connection identity and is useful
for confirming whether a captured catalog snapshot changed. When comparing a
production snapshot with a sanitized clone, compare the `snapshot.catalog`
sections rather than the top-level fingerprint because database names and
connection roles may intentionally differ. Preserve both reports in the
approved secure evidence store; do not commit live catalog output.

This is a definition-level inventory, not an automatic proof that the catalog
matches every migration. Review changed hashes and privilege rows against the
migration SQL and the intended least-privilege model. It does not read row
payloads, validate application behavior, or replace a backup/restore rehearsal.

## RBAC registry and assignment preview

The preflight also emits an `rbac_catalog` section so migration review can
inspect the complete current role/permission mapping without exposing user
identifiers:

- `roles`: role keys, display names, and their sorted permission keys.
- `permission_keys`: the complete sorted permission registry.
- `assignment_counts`: aggregate assignment counts grouped by role key.
- `user_identifiers_returned`: always `false`; no user IDs or profile data
  are selected by these preview queries.

These values are read in the same PostgreSQL `READ ONLY` transaction as the
migration marker checks. They are a snapshot for reconciliation, not a
provisioning mechanism or an authorization decision. Review the exact role
and permission mapping against the intended three-role policy before any
normalization. In particular, a zero legacy-assignment count does not itself
authorize migration 024 or prove that the resulting administrator
permissions are correct. Keep enforcement in observe mode until administrator
identities and effective permissions have been independently provisioned and
validated through the approved non-production process.

The preview intentionally reports aggregate counts rather than account-level
assignments. If an assignment requires investigation, use a separately
approved, access-controlled administrative review; do not expand this
preflight to print user identifiers or commit live catalog output.

## Backup creation and restore verification

**Do not use `scripts/backup_postgres.py` to back up a Supabase-managed
production database.** That helper uses raw `pg_dump` and is intended for
ordinary PostgreSQL instances. Supabase documents its CLI wrapper because it
applies platform-specific filtering to exclude internal schemas and reserved
roles; raw `pg_dump` can include Supabase internals and cause restore errors.

For the hosted Supabase project, use the Supabase CLI in an approved secure
environment with Docker available and the project linked/authenticated. Keep
all output on approved encrypted storage with restricted access; never put
production exports in the repository, CI artifacts, chat, or an unencrypted
workspace.

Export the hosted database in three platform-filtered files:

```sh
supabase link --project-ref "$SUPABASE_PROJECT_REF"
supabase db dump --linked -f /secure/encrypted-volume/lifelink/roles.sql --role-only
supabase db dump --linked -f /secure/encrypted-volume/lifelink/schema.sql
supabase db dump --linked -f /secure/encrypted-volume/lifelink/data.sql --use-copy --data-only -x "storage.buckets_vectors" -x "storage.vector_indexes"
```

The CLI requires Docker because it runs the PostgreSQL dump tooling in a
Supabase Postgres container. Use the linked-project flow so database passwords
and connection strings are not embedded in committed scripts or command
history. Protect the directory and exported files (directory mode 0700, files
mode 0600), and create SHA-256 checksums and a manifest alongside the exports.

A database dump includes database schema and rows, including Auth database
records, but it does **not** include the binary objects stored through the
Supabase Storage API. Back up Storage objects separately if any exist. Auth
provider settings, API/JWT secrets, Edge Functions, SMTP configuration, and
other project-level settings also need separate inventory and protected
backup; do not assume the SQL exports cover them.

Before production migration approval, restore the roles, schema, and data
exports into an isolated production-shaped non-production Supabase project.
Verify the restore completes without SQL errors, compare schema fingerprints,
check approved row-count/data-integrity controls (including Auth identities
and audit events), and record restore duration and outcome. Never test a
restore over the live production project.

The repository's `tests/test_backup_postgres_integration.py` creates a
synthetic ordinary PostgreSQL source, dumps it, restores it into a separate
empty database, and compares probe rows and ACLs. This validates the generic
helper only. It is not evidence that a Supabase production backup exists or
that Supabase platform-specific schemas, Auth settings, or Storage objects
have been backed up or restored.


Migration 029 adds the backend-only `lifelink_security_subject_blocks` ledger for temporary application-level account restrictions. The marker preflight checks the table, active-user unique index, expiry index, and RLS flag. The SQL migration explicitly grants the trusted `service_role` SELECT/INSERT/UPDATE while leaving client roles without direct access. Review the definition-level fingerprint's grant rows as part of the normal privilege review. The control blocks authenticated LifeLink API access only; it does not disable the Supabase Auth identity or revoke refresh tokens.

## Migration 031 — IDS/IPS audit correlation indexes

Migration 031 adds two partial indexes for the rolling-window denial queries:

- `ix_audit_events_denied_peer_time` supports IDS-10/IDS-11 peer-based correlation and includes only denied events with a known trusted peer address.
- `ix_audit_events_denied_actor_action_time` supports per-actor/action rolling-window queries used by the Admin denial and restricted-account detectors.

The read-only preflight now classifies migration 031 independently and reports either index as missing until the exact catalog object is present. The migration does not alter audit data, permissions, RLS, or detection thresholds. It must still be reviewed and applied through the normal schema-reconciliation process; adding it to the preflight does not mean it has been applied to production.

### Migration 031 catalog validity

The 031 preflight does not treat an index name alone as proof of readiness. It separately checks PostgreSQL's `pg_index.indisvalid` and `pg_index.indisready` flags for both IDS indexes. Migration 031 also rejects an existing same-name index unless its table, B-tree access method, uniqueness, ordered key columns, ASC/DESC and NULLS FIRST/LAST flags, INCLUDE columns, and normalized partial predicate match the expected definition. This prevents `CREATE INDEX IF NOT EXISTS` from silently accepting a same-name index with an incorrect sort order. The isolated PostgreSQL migration fixture covers both an incorrect index definition and an incorrect sort direction.

## Migration 030 — sensitive IDS/IPS state access closure

Migration 030 is now included explicitly in the preflight. It requires RLS on `lifelink_user_sessions` and `lifelink_security_alerts`, and verifies that neither `anon` nor `authenticated` has any direct table privilege on the six server-managed RBAC/session/alert tables covered by the migration. A surviving client grant makes migration 030 report `PARTIAL`, even when the RLS flags are enabled.

The isolated PostgreSQL rehearsal source now applies migration 030 and includes all six tables in its RLS and client-role privilege assertions. This corrects a gap where the preflight and focused migration fixture previously skipped migration 030 despite the migration file being present.


## Migration 032 — Admin Web Push worker liveness

Migration 032 creates the backend-only `lifelink_admin_push_worker_heartbeats`
table. The preflight checks the table, heartbeat index, RLS flag, absence of
direct `PUBLIC`/`anon`/`authenticated` table privileges, and the expected
`service_role` SELECT/INSERT/UPDATE grants. The table stores per-process
liveness metadata and sanitized error codes; it is not a cross-instance
consensus signal. Stale worker rows remain useful for diagnosis but must not be
interpreted as healthy.

## Migration 033 — privacy-safe push delivery outcomes

Migration 033 creates `lifelink_push_delivery_outcomes` for durable,
per-recipient FCM delivery state. The preflight checks its table, recent and
retry indexes, RLS, removal of direct client table and identity-sequence
privileges, and the expected backend `service_role` table and sequence grants.
The table is intentionally limited to event identifiers, recipient user IDs,
delivery state, bounded provider status/error codes, and attempt timestamps.
Registration tokens, notification bodies, and raw provider response bodies
must not be stored there.

## Migration 034 — restriction subject UUID normalization

Migration 034 changes
`lifelink_security_subject_blocks.user_id` from varchar to PostgreSQL UUID,
matching the Auth identity type used by the API. The migration rejects
unexpected legacy identifiers before changing the column and preserves valid
UUID values through the type conversion. The preflight checks the resulting
catalog column type; it does not inspect or disclose restriction rows.

Do not apply migration 034 until migration 029's table has been reconciled and
all existing `user_id` values have been confirmed to be valid UUIDs. A
preflight marker is not a substitute for reviewing the migration's data
precondition or rehearsing it against a sanitized production-shaped clone.


## Migration 044 — private conversation image attachments

Migration 044 creates `conversation_attachments`, links one attachment to at most one message, and provisions the private `lifelink-chat-attachments` bucket with a 10 MB JPEG/PNG/WebP allowlist. The preflight checks all metadata columns, indexes and constraints, RLS, zero direct client grants, explicit backend `service_role` grants, the private bucket configuration, and all participant/uploader Storage policies including restrictive guards against broader pre-existing policies. The API registers only objects whose authenticated Storage download passes byte-size, SHA-256, decoder, MIME, and pixel-dimension verification. The Android client uses the signed-in user's JWT and the publishable key; no service-role key is present in the APK.

Migration 044 is a source change only. Do not infer that it has been applied to the hosted Supabase project. Reconcile the live schema/migration ledger, rehearse on a restored staging copy, and obtain explicit approval before production DDL.
