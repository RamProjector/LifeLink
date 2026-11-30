# IDS/IPS verification snapshot — 2026-11-30

This snapshot supersedes earlier CI-head statements where they differ. It records source/CI verification only; it does not authorize production changes.

- Repository: `RamProjector/LifeLink`
- PR: [#227](https://github.com/RamProjector/LifeLink/pull/227)
- Branch: `security/ids-ips-consolidated-completion`
- Verified head: `9732f0dba314a15e1009a98e4b82dc7f08345081`
- PR state at last check: open, unmerged, mergeable.

## Exact-head CI

All six workflows associated with this exact commit completed successfully:

| Workflow | Run | Result |
|---|---:|---|
| Isolated PostgreSQL migration rehearsal | [46337738867](https://github.com/RamProjector/LifeLink/actions/runs/46337738867) | Passed |
| Security scan | [46337738838](https://github.com/RamProjector/LifeLink/actions/runs/46337738838) | Passed |
| Android UI test APK (fake backend) | [46337738851](https://github.com/RamProjector/LifeLink/actions/runs/46337738851) | Passed |
| Validate cloud package | [46337738789](https://github.com/RamProjector/LifeLink/actions/runs/46337738789) | Passed |
| Build Android APKs | [46337738845](https://github.com/RamProjector/LifeLink/actions/runs/46337738845) | Passed |
| CodeQL | [46337738875](https://github.com/RamProjector/LifeLink/actions/runs/46337738875) | Passed |

The migration rehearsal initially failed only because the repository-wide pytest coverage threshold was applied to a narrowly scoped migration module. The workflow now uses `--no-cov` for that focused invocation; its PostgreSQL assertions remain enabled. The corrected exact-head run passed.

## Migration rehearsal scope

The disposable PostgreSQL fixture applies the existing prerequisite schema (005 and 017–020), then migrations 021–028. It checks idempotent replay, role/permission outcomes, audit backfill, RLS and client-role denial, trusted service-role grants, notification enqueue triggers, and two-operator MFA recovery constraints/consumption.

This is a focused security-migration rehearsal, **not** a complete replay of every historical SQL file and **not** a production-shaped schema-drift rehearsal. The repository currently contains SQL files 001–014 (including two distinct 013 files) and 017–028; files 015 and 016 are absent. The historical chain and migration ledger therefore require an explicit reviewed baseline/reconciliation plan rather than assuming a contiguous numbered sequence.

## Implementation verified in source

- RBAC discrepancy scanner runs as a managed backend worker with advisory-lock coordination and persisted scanner health.
- Admin Web Push has encrypted subscription storage, durable queued delivery rows, bounded retries, endpoint revocation, and explicit unknown-outcome handling.
- Admin MFA recovery uses two distinct operator approvals, ticket binding/expiry, self-approval prevention, and transactional one-time consumption.
- Security alert queries retain explicit casts for nullable filters and correlation IDs.

CI verifies source-level and disposable-database behavior only. It does not establish live provider delivery, deployed scanner health, valid production secrets, actual Render DB identity, or authenticated AAL2 behavior against the hosted environment.

## Remaining release gates

1. Verify a full production logical backup and a restore rehearsal through a secure, approved process.
2. Reconcile the mixed Supabase catalog and migration ledger per migration; do not replay 021–028 as a batch.
3. Verify the actual Render API runtime database role without exposing connection details, then validate only the minimum Auth-schema reads it requires.
4. Rehearse RBAC assignments/enforcement, scanner lifecycle, Web Push VAPID configuration/provider receipts, and MFA recovery with authorized non-production identities.
5. Complete authenticated AAL2 endpoint acceptance, manual browser and Android device/emulator acceptance, and cross-account isolation checks.
6. Obtain fresh independent review/approval and explicit production rollout authorization.

Keep RBAC enforcement in observe mode. Do not apply production migrations, change grants or Auth settings, create role assignments, deploy, or merge solely on the strength of green CI. PR #227 remains open and unmerged pending the release gates above.
