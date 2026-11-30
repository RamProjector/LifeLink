# LifeLink production schema reconciliation — 2026-11-30

**Scope:** read-only inspection of the hosted LifeLink Supabase project. No SQL writes,
migrations, grants, role assignments, Auth changes, or deployments were performed.

## Database and migration history

- Project: `nphbhlxnujmylhubzmne` (LifeLink)
- Region: `ap-southeast-1`
- Status: `ACTIVE_HEALTHY`
- PostgreSQL: `17.6.1.166`
- Migration ledger currently reports only:
  - `20260929040902` — `007_donor_map_chat_contact_sharing`
  - `20261125234130` — `020_rbac_role_permission_registry`

The ledger is not a reliable representation of the full hosted schema. The catalog
contains objects from later migration work even though the ledger does not record
those migrations. Reconciliation must use object definitions and data effects, not
blindly replay the numbered files.

## Read-only catalog results

| Migration | Observed hosted state | Reconciliation |
|---|---|---|
| 021 | Findings table, RLS, and both expected indexes present | Object markers present; full definition comparison still required |
| 022 | Scanner-health table and status index absent | Missing |
| 023 | `assigned_by` index absent | Missing |
| 024 | Seven roles exist; only requester and donor are among the target three; zero role assignments | Partial; data guard currently has no legacy assignments, but role normalization is still a catalog/data change |
| 025 | Both Web Push tables and both enqueue triggers absent | Missing |
| 026 | All eleven expected audit envelope columns exist; unique log-id index exists; actions/timestamp, session, and correlation indexes plus normalization trigger are absent | Partial |
| 027 | Two-operator MFA recovery approval table and active-approval index absent | Missing |
| 028 | `security.mfa.recovery.approve` permission and admin mapping absent | Missing |

The audit table has RLS enabled. The role findings table has RLS enabled. No row
payloads, credentials, Auth secrets, or personal user data were read in this
reconciliation.

## RBAC data shape relevant to migration 024

Observed role definitions:

- `auditor`: `audit.read`, `dashboard.read`, `reports.read`
- `donor`: no mapped permissions
- `operations_admin`: `dashboard.read`, `operations.read`, `reports.read`, `requests.read`, `users.read`
- `requester`: no mapped permissions
- `security_admin`: `audit.read`, `dashboard.read`, `security.alerts.manage`,
  `security.alerts.read`, `security.sessions.read`, `security.sessions.revoke`
- `super_admin`: no mapped permissions
- `user_admin`: `dashboard.read`, `roles.read`, `users.read`, `users.suspend`,
  `users.update`

The permission registry contains 19 keys. All 13 permission keys used by migration
024's new `admin` mapping are present in the current registry. Six other keys
currently exist but are not in migration 024's approved admin set:
`communications.metadata.read`, `permissions.manage`, `requests.update`,
`roles.assign`, `settings.read`, and `settings.update`.

There are zero rows in `lifelink_user_roles`; therefore the migration 024 guard
will not reject the current role assignment data. However, migration 024 will
remove the five legacy administrator role definitions and their mappings, then
create the single `admin` role with the reviewed 13-permission set. This is an
intentional RBAC catalog normalization, not a no-op. It still requires a reviewed
data-effect rehearsal and independent confirmation that no application code
depends on those legacy role keys.

## Effective table privileges observed

For the existing `audit_events` and `lifelink_role_security_findings` tables:

- `anon` and `authenticated` have no SELECT, INSERT, UPDATE, or DELETE table
  privileges.
- `service_role` has SELECT, INSERT, UPDATE, and DELETE privileges.

The other security tables in the privilege query do not exist yet. The actual
Render API database login role remains unverified; this observation does not prove
that the deployed API uses `service_role`. Do not change grants until the actual
runtime identity and its required operations are verified. In particular, do not
assume that removing DELETE from `service_role` is safe without a complete backend
operation review.

## Rollout disposition

1. Do not replay migrations 021–028 as a batch.
2. Build a production-shaped clone or sanitized fixture from the current schema,
   including the seven-role registry, all 19 permissions and 19 mappings, audit
   event shape, and the observed mixed migration objects.
3. Rehearse 024 separately and verify its exact role and permission diff before
   rehearsing dependent migrations.
4. Rehearse the additive missing objects and partial 026 repair on the clone,
   checking RLS, effective grants, trigger behavior, and application queries.
5. Obtain a verified full logical backup and restore rehearsal before any hosted
   DDL.
6. Verify Render runtime DB identity, then complete scanner, Web Push, MFA recovery,
   and authenticated AAL2 acceptance in non-production.
7. Keep RBAC enforcement in observe mode and PR #227 unmerged until independent
   review and explicit production rollout approval.

**Result:** the hosted schema is confirmed mixed relative to migrations 021–028.
This document is evidence for planning a safe forward reconciliation; it is not an
instruction to apply the migrations to production.

## Follow-up migration proposal — 031 IDS/IPS query indexes

After this read-only snapshot, the PR branch added migration 031 with two partial indexes over the denied-event audit envelope. The indexes support IDS-10/IDS-11 peer-window correlation and per-actor/action detection queries. They are not included in the hosted catalog observations above and must be treated as **not yet applied** until a fresh catalog fingerprint confirms both exact index definitions and validity.

Migration 031 is additive and does not reconcile or repair the mixed state of migrations 021–030. It must not be used as a reason to replay the earlier migrations. Update the production-shaped rehearsal and review the index build impact before any hosted application.
