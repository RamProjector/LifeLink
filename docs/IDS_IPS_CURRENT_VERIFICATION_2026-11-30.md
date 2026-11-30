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

The disposable PostgreSQL fixture applies the existing prerequisite schema (005 and 017–020), then migrations 021–031, including the IDS/IPS correlation indexes and their validity/readiness guards. It checks idempotent replay, role/permission outcomes, audit backfill, RLS and client-role denial, trusted service-role grants, notification enqueue triggers, and two-operator MFA recovery constraints/consumption.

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

## Follow-up verification — 2026-11-30 19:17 +08:00

This follow-up was performed against branch head `cc10c85d11f73d461e43b2ae3818a674df1d618b`. It was read-only against Supabase and Render.

### Exact-head CI state

All 11 GitHub Actions checks attached to this commit completed successfully:

- Backend tests and backend lint
- Dockerfile validation
- Android build, Android quality analysis, and isolated fake-backend UI APK
- Disposable PostgreSQL security migration rehearsal
- Python CodeQL analysis
- Gitleaks secret scanning

The combined CodeQL check concluded `success`. CodeRabbit concluded `skipped`; it is not an independent review and must not be counted as one. A successful disposable migration rehearsal does not authorize production schema changes.

### Current hosted database observations

- The LifeLink Supabase project remains `ACTIVE_HEALTHY` on PostgreSQL 17.6.
- The migration ledger still contains only migration 007 and migration 020.
- The catalog still contains `lifelink_role_security_findings`, `lifelink_roles`, `lifelink_role_permissions`, and `lifelink_user_roles`; the scanner-health, push-subscription, notification-delivery, and MFA-recovery tables are absent.
- The role registry still contains seven legacy keys: `auditor`, `donor`, `operations_admin`, `requester`, `security_admin`, `super_admin`, and `user_admin`.
- `lifelink_user_roles` still contains zero assignment rows.
- The only grants returned for the existing role-findings table in the inspected table-grant view were for `postgres` and `service_role`; no client-role grant was returned.
- A direct SQL query through the Supabase management connector reported `current_user = postgres`. This is the connector's SQL execution identity and **does not identify the Render API runtime role**.

No production SQL writes, migrations, grants, role assignments, Auth setting changes, or data changes were made.

### Render deployment boundary

The Render LifeLink API service and Admin Console still auto-deploy from `main`. The most recent API deployment event observed was the successful deployment of `3205ed4eb9eba307eeb94ab7aa8d420d83376e0a` on 2026-11-27. PR #227 remains open, non-draft, unmerged, and mergeable at the inspected head. Merging or pushing to `main` can trigger production deployment.

### Release disposition

The remaining release gates are unchanged: a verified hosted backup and restore rehearsal; production-shaped schema reconciliation; actual Render runtime-role verification; non-production RBAC, scanner, push-provider, MFA and AAL2 acceptance; manual browser and Android acceptance; and fresh independent review. Keep enforcement in observe mode. Do not merge or deploy until those gates and explicit production authorization are satisfied.


## IPS containment source update — 2026-11-30

The PR branch now includes migration 029 and the application-level restriction workflow. The Admin Console can temporarily restrict an account for 5 minutes to 30 days and restore access early. The authenticated API enforces the restriction across requester, donor, and Admin routes, records blocked attempts, and exposes restriction status in the user directory. Repeated protected Admin authorization denials also trigger a ten-minute cooldown.

This is not deployed evidence. Migration 029 has not been applied to the hosted database, no user has been restricted, and no production Auth identity or credential was changed. The current production migration/catalog reconciliation and release authorization gates remain in force.

## Additional branch implementation — push-token revocation and denial coverage

Subsequent commits on `security/ids-ips-consolidated-completion` extend the source implementation beyond the exact-head snapshot above. These additions are **not yet CI-verified or deployed**:

- Authenticated `DELETE /v1/push-token` clears the current account's FCM registration and writes an audit event in the same database transaction.
- Android sign-out cancels queued registration work and attempts push-token revocation with the captured session credential before remote Supabase session closure. Local credentials are still cleared immediately; revocation failure is surfaced to the caller.
- API denial middleware now records 401/403 responses across `/v1/` routes. Valid authenticated principals are attributed by the authenticated activity audit path; missing or unverifiable credentials receive a system-attributed denial event with safe route, method, status, error class, and correlation metadata only. Repeated unauthenticated 401 responses now feed alert rule IDS-11 after 20 attempts from one observed network peer in ten minutes. The alert stores a one-way peer fingerprint, route template, method, and count; it is alert-only and deliberately does not block shared IP addresses.
- Ordinary 400/404 responses are not reclassified as intrusion denials. The middleware does not store authorization headers, tokens, request bodies, or caller-supplied identity claims.

These are repository changes only. No tests were run for this follow-up, no hosted database writes or migrations were performed, and no deployment or production authorization changes were made. The release gates above remain in force.

## RBAC scanner failure detection — IDS-12

The managed RBAC discrepancy scanner now raises a deduplicated high-severity IDS-12 alert after three consecutive persisted scan failures. The alert records only the scanner key, consecutive-failure count, threshold, and sanitized error code; it does not persist exception text, database connection details, or secrets. A later successful scan resets the scanner health counter, while the existing alert remains in the queue for an administrator to investigate and resolve. This is source implementation only: the branch has not been deployed and no hosted schema or runtime configuration was changed.


## IDS/IPS timeline and Web Push readiness continuation — 2026-11-30

- The unified incident timeline now includes every `IDS-*` security alert, not only IDS-09, alongside temporary restriction creation/restoration/expiry and blocked-access audit events. The Admin Console labels and empty/loading/error states now identify the view as an IDS/IPS timeline.
- The protected Web Push delivery-health endpoint now reports a boolean provider-configuration readiness state and a fixed sanitized configuration error code. The Admin Console shows this separately from active administrator subscriptions, queued/sending/sent/failed counts, and unknown provider outcomes. It never returns private keys, encryption keys, filesystem paths, or raw exception details.
- These are source changes only. No new tests were run, no migrations or secret configuration were applied, and no provider receipt or deployment is claimed.


## IDS-10 alert privacy hardening — 2026-11-30

The distributed Admin-denial detector now deduplicates alerts by a one-way SHA-256-derived network-peer fingerprint and no longer copies the raw peer address into alert evidence or the alert key. The raw address remains only in the restricted audit envelope used for the server-side detection query. IDS-10 remains alert-only; shared IPs are never automatically blocked. This is source implementation only and has not been tested or deployed in this continuation.

## Allowlisted administrator assignment drift — source implementation

The RBAC scanner now reconciles every configured server-side administrator allowlist entry against both `auth.users` and the active role registry:

- A configured identity with no matching Auth account raises a deduplicated RBAC-01 finding (`admin_allowlist_account_missing`).
- An existing configured identity without a non-expired `admin` role assignment raises a deduplicated RBAC-01 finding (`admin_role_assignment_missing`).
- Once the account and active assignment are restored, the scanner resolves only these two exact finding reasons for that identity. Other RBAC-01 findings remain open for investigation.
- Configuration values are compared as text; malformed or stale allowlist entries are not cast to UUID and cannot abort the scan.

This is source implementation on PR #227 only. It does not provision accounts or role assignments, change the production allowlist, enable enforcement, or establish production readiness. No tests or production writes were performed for this change.

## RBAC finding lifecycle reconciliation — source implementation

The periodic scanner now closes stale account-level findings instead of leaving corrected conditions open indefinitely:

- RBAC-01 resolves the matching user/role finding when applicability is restored, and resolves non-allowlist findings when the corresponding active assignment expires or is removed. The two allowlist provisioning findings remain open until the account/assignment is corrected or the configured identity is otherwise reconciled.
- RBAC-02 resolves the matching permission finding when the approved mapping is restored, and resolves findings whose corresponding active assignment no longer exists.
- RBAC-03 resolves a role finding when its approved permission mapping is restored, and resolves an unapproved-role finding only after that extra role definition is removed.
- Resolution is limited by rule, affected user/role, finding evidence, and active status; unrelated findings are not bulk-closed.

These are source changes on PR #227. No database migration, production assignment, deployment, or test execution was performed for this work.

## Audit pagination and Admin Console alignment — source implementation

- `GET /v1/admin/audit` now returns filtered `total` and `has_more` values in addition to `limit`/`offset`.
- `GET /v1/admin/errors` returns the same pagination metadata for its error/denial filter.
- The caller-scoped `GET /v1/audit/me` endpoint also returns filtered totals and `has_more` without allowing actor selection.
- `GET /v1/admin/security/alerts` returns filtered totals and `has_more`; the Security alerts page now uses those values for accurate next-page state and total display. Its rule filter includes RBAC-01 and RBAC-02 as well as IDS-03 through IDS-12; RBAC-03 remains in the separate role-policy integrity view, which now supports status filters, filtered totals, pagination, and audited investigation/closure actions.
- The Audit activity and Application errors pages use `has_more` to enable/disable Next and display the filtered result total.
- The alert table now labels the affected subject as “Identity / peer”, accommodating network-fingerprint pseudo-identities used by distributed/unauthenticated IDS rules.
- The audit coverage review was reconciled with source: exact-location disclosure, message sends, and saved-message changes have content-free audit events; the exact-location event commits before coordinates are returned and is deduplicated per active share.

No tests were run for these source changes, consistent with the current implementation-first instruction. No production migration, data write, deployment, or merge was performed.

## RBAC scanner audit-volume control — source implementation

RBAC-01 and RBAC-02 now compare the proposed evidence with the active deduplicated alert before writing a corresponding audit event. Repeated unchanged scans continue to refresh the alert's last-seen timestamp without generating a new audit row; a first detection or changed evidence still produces an audit event. This preserves incident visibility while preventing the periodic scanner from creating an unbounded stream of identical audit records.

## Web Push authorization reconciliation — source implementation

The delivery worker now requires both server-side allowlist membership and an active, non-expired `admin` role assignment before claiming or sending a notification. It revokes subscriptions and terminates unsent deliveries when either condition is no longer true. This closes the gap where a still-allowlisted identity could otherwise continue receiving push notifications after its admin role assignment was removed or expired.

## RBAC scanner bounded keyset batches — source implementation

The account-role discrepancy scan now reads active user/role pairs in deterministic keyset pages of 500, ordered by user ID and role key. It advances from the last row in each page rather than loading the entire assignment registry into one result set or relying on offset pagination. The role-policy registry scan remains a bounded three-role registry check. This reduces peak result memory and keeps scanner work predictable as assignments grow; it does not replace the separate database statement timeout or deployment lifecycle verification.

## Unified incident timeline and RBAC-03 lifecycle — source implementation

- The unified incident timeline now includes IDS-03 through IDS-12, RBAC-01/RBAC-02 account alerts, RBAC-03 role-policy findings, restriction creation/restoration/expiry, and blocked-access attempts.
- RBAC-03 findings now support audited acknowledge, investigate, resolve, and false-positive transitions. Closing requires a reason; actor, timestamp, prior status, new status, and reason are appended to the finding response history.
- The role-policy findings view supports all lifecycle status filters, filtered totals, and 50-row pagination. Closed findings do not display active investigation controls.
- The incident timeline pagination controls now reset correctly when a filter returns an empty page.

These are source changes on PR #227. They have not been tested or deployed in this continuation.

## Direct database access hardening — migration 030

The source migrations previously enabled RLS on the role registry, role findings, scanner health, Web Push storage, MFA recovery approvals, subject restrictions, and audit events, but the original session-registry and security-alert migrations did not enable RLS or explicitly revoke PostgREST roles. Added migration 030 to enable RLS and revoke PUBLIC/anon/authenticated access on both sensitive tables, and to explicitly revoke those client-role grants from the existing RBAC role/permission registry tables as defense in depth. The authenticated startup schema verifier now requires RLS on all security-control tables, including audit, role registry, findings, sessions, alerts, scanner health, push delivery, MFA recovery, and restrictions. It also fails startup if anon or authenticated inherits any SELECT/INSERT/UPDATE/DELETE/TRUNCATE/REFERENCES/TRIGGER privilege on those protected tables, or if the connected backend role is neither a BYPASSRLS/superuser role nor an owner (or inherited owner) of each protected table.

Migration 030 is source-only and has not been applied to Supabase. Reconcile it against the live catalog and grants before any production migration; do not assume the Render runtime database role bypasses RLS or has the required owner privileges.

## Follow-up source corrections — 2026-12-01

A source review found and corrected two IDS correlation gaps on PR #227:

- System-attributed API denial audit events now retain the trusted ASGI socket peer and coarse device class in the restricted audit envelope. This makes the ip_address predicate used by IDS-11 correlate with the event it just recorded; previously the audit writer was called without the request context, leaving the peer field null and preventing the threshold query from matching.
- IDS-10's distributed Admin-denial query now includes the security.admin_access.* action family emitted by IDS-03. The previous prefix set covered Admin permission, session, MFA, and revoked-session events but omitted this underscore-separated action family.

These are source corrections only. No tests or CI were run, no production database or deployment changes were made, and the branch remains subject to the existing release gates.

## IDS denial-query performance migration — 2026-12-01

Source review found that the IDS rolling-window queries filter audit events by trusted peer address or by actor/action and timestamp, while migration 026 did not provide matching composite indexes. Added migration 031 with two partial indexes:

- `ix_audit_events_denied_peer_time` on peer address and event time, including actor/action, for IDS-10 and IDS-11.
- `ix_audit_events_denied_actor_action_time` on actor, action, and event time for per-identity denial detection.

The read-only security migration preflight now classifies migration 031 and checks both index markers. This is a source-only migration addition. It has not been applied to the hosted database, and no tests, CI, production writes, or deployments were performed in this continuation.

## Audit investigation filters — 2026-12-01

The Admin Console audit activity view now supports exact filtering by observed application session ID and server-observed network peer IP, in addition to action, actor, correlation ID, and log ID. The PostgreSQL-backed audit endpoint applies the same filters to both the page query and filtered total, so pagination counts remain consistent with the displayed result set. Filter metadata records only that the query was filtered and its page bounds; it does not duplicate the supplied session or IP values into the audit metadata.

The new filters are restricted to the existing `audit.read` administrator permission and do not create a new route or broaden access to ordinary requester/donor clients. The IP field represents the server-observed peer address, not a verified end-user address behind an unconfigured proxy chain. This is a source implementation update only; no tests, CI, production database changes, or deployment were performed.

## Incident timeline session correlation — 2026-12-01

The unified IDS/IPS incident timeline now returns the session ID for alert and blocked-access events where the source event has one, and supports exact server-side filtering by observed session ID. Restriction lifecycle and role-policy events that do not originate from a user session remain explicitly unassociated rather than receiving a fabricated session. The Admin Console displays the session alongside the event correlation ID and exposes a session filter. Existing account and correlation filters remain available.

This is a source-only administrator investigation improvement. It does not change detection thresholds, authorization, or production data. No tests, CI, hosted database changes, or deployment were performed.
