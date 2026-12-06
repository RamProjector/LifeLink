# Production Render API Startup Failure — 2026-12-07

## Verified failure

The Render API service `LifeLink-API` builds its Python environment and launches:

```bash
uvicorn app.main_postgres:app --host 0.0.0.0 --port $PORT
```

Uvicorn starts, then FastAPI startup calls `create_all_tables()` in `lifelink_fastapi/app/main_postgres.py`. That calls `verify_production_schema()` in `lifelink_fastapi/app/db.py`. The verifier raises a deliberate `RuntimeError` and the process exits with status 3.

Render consequently reports “No open ports detected.” This is a downstream symptom, not a port-binding or build-command defect.

The failed deployment inspected was `dep-dcaou1vi5cjc7387jggg` for commit `d4f5e3f22ccfc5b8506c8fe2ab7eecc8d260040f`. The startup exception listed the following missing schema requirements:

- Tables: `lifelink_admin_mfa_recovery_approvals`, `lifelink_admin_notification_deliveries`, `lifelink_admin_push_subscriptions`, `lifelink_admin_push_worker_heartbeats`, `lifelink_push_delivery_outcomes`, `lifelink_security_scanner_runs`, `lifelink_security_subject_blocks`.
- RLS enabled on each of those tables.
- Indexes: active security-subject-block lookup, audit action/correlation/denied-event/session indexes, notification due index, active push-subscription index, push-worker heartbeat index, push-delivery retry/recent indexes, recovery-approval index, scanner status index, subject-block expiry index, and user-role assigned-by index.
- Audit constraints: `ck_audit_events_actions` and `ck_audit_events_outcome`.
- Recovery constraints: `ck_lifelink_recovery_expiry`, `ck_lifelink_recovery_operator_not_target`, and `uq_lifelink_recovery_operator_ticket`.
- Triggers: `trg_lifelink_normalize_audit_event`, `trg_lifelink_role_finding_admin_push`, and `trg_lifelink_alert_admin_push`.
- `lifelink_security_subject_blocks.user_id` must exist and be UUID typed.

## Correct remediation

1. Keep the production schema verifier fail-closed. Do not remove missing-object checks, suppress the startup exception, or make authenticated endpoints start against a partially migrated security schema.
2. Before production DDL, create a custom-format logical backup and verify its archive with `pg_restore --list`. Perform a restore rehearsal to a separate database/project. Back up Supabase Storage objects separately if used. Do not put database credentials in this repository or chat.
3. Reconcile the live database catalog and `supabase_migrations.schema_migrations` ledger. The ledger previously showed only migrations `007_donor_map_chat_contact_sharing` and `020_rbac_role_permission_registry`, while some objects from later migrations were already present. Therefore, do not blindly replay the entire migration directory.
4. Review and rehearse migrations `021_role_policy_integrity_findings` through `034_security_subject_block_uuid_identity` against a restored staging copy. Confirm each migration's preconditions, idempotence, dependencies, grants, RLS policies, triggers, constraints, and data backfills.
5. Apply only the reconciled missing changes in dependency order, record the correct migration ledger entries, and rerun the production schema verifier against the resulting catalog.
6. Deploy the API and verify the Render instance remains running, `/health` succeeds, and authenticated admin sign-in plus MFA and privileged actions work end to end.

## Explicitly not a remediation

- Changing Render's port or start command: the current command correctly binds to `0.0.0.0:$PORT`.
- Disabling schema verification: this conceals incomplete security controls.
- Automatically executing production migrations during API startup: this couples deploys to privileged DDL and risks partial production changes.
- Treating a successful static admin-site deployment as proof that the API is healthy.

## Current deployment assessment

- Admin static site: previously confirmed live.
- API build: successful.
- API startup: failed because production schema requirements are missing.
- Last known-good API deployment: older deployment; the failed deployment did not establish a healthy replacement.
- Production migration: blocked until a restorable backup and restore rehearsal are verified.

This document records the observed failure and safe recovery sequence. It does not claim that production schema changes or an API repair have been applied.
