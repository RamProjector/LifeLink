# LifeLink IDS/IPS release-gate verification

**Verification date:** 2026-11-28  
**Repository:** `RamProjector/LifeLink`  
**Implementation PR:** [#227 — Complete staged IDS/IPS authorization and scanner health](https://github.com/RamProjector/LifeLink/pull/227)  
**Implementation branch:** `security/ids-ips-consolidated-completion`  
**Verified implementation head:** `9c807646d7117cf146d020af93a5b8c74c9bfc38`

This document records a release-gate review. One additive production-data action was performed to restore the 20 audit examples the user had explicitly requested on 2026-11-23; that correction is documented below. No production deployment, migration application, privilege grant, RBAC assignment, Auth configuration change, or PR merge was performed.

## 1. Current-head CI evidence

All five workflow runs associated with implementation head `9c807646d7117cf146d020af93a5b8c74c9bfc38` completed successfully:

| Workflow | Run | Result |
|---|---:|---|
| Security scan / Gitleaks | [46092444584](https://github.com/RamProjector/LifeLink/actions/runs/46092444584) | Passed |
| Android UI test APK (fake backend) | [46092444628](https://github.com/RamProjector/LifeLink/actions/runs/46092444628) | Passed |
| CodeQL (Python and Java/Kotlin) | [46092444597](https://github.com/RamProjector/LifeLink/actions/runs/46092444597) | Passed |
| Build Android APKs | [46092444588](https://github.com/RamProjector/LifeLink/actions/runs/46092444588) | Passed |
| Validate cloud package | [46092444621](https://github.com/RamProjector/LifeLink/actions/runs/46092444621) | Passed |

The backend/PostgreSQL suite completed with **342 passed tests**, one upstream Starlette/AnyIO deprecation warning, and **64.98% total coverage**. Ruff and mypy passed. The cloud-package workflow also passed the Android quality gate, RLS-decision validation, Admin Console static integrity checks, and Docker build.

The debug APK and isolated fake-backend UI APK artifacts were present and unexpired at verification time:
- [Debug APK and Android validation artifacts — run #1679](https://github.com/RamProjector/LifeLink/actions/runs/46092444588)
- [Fake-backend UI APK — run #999](https://github.com/RamProjector/LifeLink/actions/runs/46092444628)

CI artifact creation is not equivalent to physical-device acceptance testing or manual browser review.

## 2. Live Supabase observations

The connected LifeLink database was inspected using read-only queries on 2026-11-28. One separately authorized additive insert restored the 20 requested audit examples; no other database writes were made during this verification.

| Item | Observed value |
|---|---:|
| Registered RBAC roles | 7 |
| Permission definitions | 19 |
| Role-permission mappings | 19 |
| User-role assignment rows | 0 |
| Security alerts | 0 |
| Session registry rows | 25 |
| Active session rows | 25 |
| Audit event rows | 393 |
| Restored user-requested demo audit rows | 20 |

The seven-role registry currently maps administrative permissions as follows: `operations_admin` 5, `user_admin` 5, `security_admin` 6, and `auditor` 3. `requester`, `donor`, and `super_admin` each have zero ordinary mapped administrative permissions. RBAC-03 in the implementation branch now checks the exact seven-role registry and flags unapproved extra role definitions even when no users are assigned.

The RBAC registry is populated, but no user has an active registry assignment. Keep `LIFELINK_RBAC_ENFORCEMENT_MODE=observe` until an explicitly approved, audited bootstrap process provisions and verifies the intended administrators in a non-production environment. Do not infer administrator access from public signup or client-editable profile metadata.

### Audit sample-data correction

A cleanup executed on 2026-11-27 removed 8 clearly labelled `DEMO:` security alerts, 40 audit events with demo/example/fixture metadata, and 5 synthetic session rows. **That audit cleanup unintentionally included the 20 audit examples the user had explicitly requested on 2026-11-23.** The exact original row payloads were not available in the retrieved history, so the examples were recreated rather than recovered byte-for-byte.

On 2026-11-28, exactly 20 equivalent fictional audit examples were inserted into `public.audit_events` under batch `LIFELINK-AUDIT-RESTORE-2026-11-28`:
- 4 authentication, 5 user-management, 3 request/responder, 2 GPS/chat, 2 security, and 4 administrator-operation examples.
- All rows have `metadata.is_demo=true`, unique IDs and log IDs, fictional actor/target/session identifiers, reserved documentation IP addresses, coarse device labels, and sample timestamps spanning the preceding four days.
- Read-only verification confirmed 20 rows, 20 distinct IDs, 20 distinct log IDs, 20 distinct correlation IDs, all 20 marked as demo, and all 20 IPs in reserved example ranges.
- Total audit-event count after restoration is 393.

The 8 sample security alerts and 5 synthetic session rows were not restored because the explicit user request was for 20 audit-log examples, not those additional datasets. Do not repeat the prior broad demo/example cleanup against the restored batch. No operational audit rows, user accounts, requests, donor records, or RBAC rows were changed during restoration.

The role-scoped findings table exists. The new `lifelink_security_scanner_runs` health table did not exist in the live database at the time of this check. The implementation branch contains migration `022_security_scanner_health.sql` and an idempotent startup schema path. Scanner health must be verified after an approved deployment; it must not be described as already live.

The migration ledger returned only:

- `20260929040902` — `007_donor_map_chat_contact_sharing`
- `20261125234130` — `020_rbac_role_permission_registry`

Do not blindly replay older migrations or manually rewrite the migration ledger. Reconcile schema history only through a reviewed, non-destructive baseline procedure.

### Auth-schema privilege boundary

The read-only grant inventory showed that `postgres` can SELECT `auth.users`, `auth.sessions`, and `auth.mfa_factors`. It showed no corresponding grants to `service_role`, `anon`, or `authenticated`.

The Render service metadata does not expose the database connection identity. The available Supabase connection snapshot did not identify a Render API connection. Consequently, this review does not prove which database role the running API actually uses. Before enabling the complete Auth-user inventory in production, verify the actual Render runtime connection role using a controlled, read-only runtime check. Grant only the minimum required SELECT privileges to the trusted server-side role if evidence shows they are missing. Never grant these Auth-table privileges to client roles.

### Supabase advisor observations

The security advisor returned:

- 18 informational findings for RLS-enabled tables without client policies. A separate effective-privilege query found zero tables among those 18 where either `anon` or `authenticated` has SELECT, INSERT, UPDATE, or DELETE access. Preserve the FastAPI-only data-access boundary; do not add broad client policies merely to silence the informational advisor.
- One warning: Supabase Auth leaked-password protection is disabled. The connected Supabase organization is on the Free plan; official Supabase documentation places leaked-password protection on Pro and above. Do not upgrade or add a paid service for this warning. Consider the free password-length and character-requirement controls after checking current Auth settings.
- The performance advisor reports one unindexed foreign key on `lifelink_user_roles.assigned_by`, 12 RLS auth-function init-plan notices, and 38 unused-index notices. The implementation branch adds migration `023_rbac_assigned_by_index.sql`, a guarded startup index path, and regression checks for the assignment-actor index. This index has not been applied to the live database. The 12 policy notices affect tables with no effective client-role privileges; the policies were not rewritten. No unused indexes were dropped because advisor counters alone do not establish a safe removal candidate.

## 3. Live Render deployment boundary

The LifeLink API and Admin Console services both track `main` and have automatic deployment enabled.

At verification time, the live API deployment referenced main commit `3205ed4eb9eba307eeb94ab7aa8d420d83376e0a`. Implementation head `9c807646d7117cf146d020af93a5b8c74c9bfc38` remains on the open PR branch and is not live.

Merging PR #227 would trigger automatic production deployment. No deployment, manual trigger, production migration, database grant, Auth setting change, or role assignment was performed or authorized by this verification.

## 4. Administrator notification boundary

LifeLink already has Firebase Cloud Messaging integration for Android requester/donor notifications. The backend reads its server-side credential from the Render environment variable `FIREBASE_SERVICE_ACCOUNT_JSON`; this review did not inspect or expose its value and did not establish that the secret is currently configured and valid.

The Admin Console provides opt-in foreground authenticated-console polling and a background Web Push path in the current PR source. Migration 025 defines encrypted per-admin browser subscriptions, an alert/role-finding trigger that creates one transactional outbox row per active subscription, privacy-safe generic payloads, bounded retries/backoff, stale-claim recovery, invalid-endpoint revocation, removed-admin revocation, and delivery telemetry. The delivery worker is part of the FastAPI lifespan and stops with the service. The worker now requires both server allowlist membership and an active, non-expired `admin` role assignment; loss of either condition revokes the subscription and terminates unsent deliveries.

The following remain unverified or incomplete:

- Migration 025 has not been reconciled/applied to production; the inspected production schema did not contain its subscription/outbox tables.
- Render VAPID public/private keypair, VAPID subject, and subscription-encryption key configuration have not been verified in a controlled non-production environment.
- A real browser provider receipt and an induced-alert-to-browser-receipt/acknowledgement rehearsal have not been evidenced.
- FCM/email delivery is not implemented as an administrator channel. The existing Android FCM path must not be treated as an administrator feature in Android; administrative operations remain web-only.

Do not claim that a stored security-alert row, queued outbox row, or provider acceptance proves that an administrator saw or acknowledged a notification. Do not introduce a paid provider or a new external service without approval.

## 5. Review and acceptance gates

The PR had no submitted independent review and no inline review threads at verification time. CodeRabbit explicitly skipped automatic review because the repository has fewer than ten stars. Its comment is not an independent code review.

Before declaring IDS/IPS complete or merging the PR, complete these gates:

1. Verify the actual Render database runtime role's minimum Auth-schema read access without exposing secrets or granting client access.
2. Provision the intended administrator/RBAC-manager assignments through an approved, audited, out-of-band process in non-production.
3. Verify exact permission enforcement, expiry, missing-grant denial, registry-unavailable behavior, and the separate RBAC-manager safeguard with valid-JWT integration tests.
4. Verify scanner startup, periodic execution, failure recovery, shutdown, and persisted health on a deployed non-production instance. Render free-service sleep/restarts can interrupt the in-process scan loop; stale health is surfaced rather than treated as continuous coverage.
5. Decide and implement an approved administrator background-notification channel with durable delivery outcomes, or explicitly accept foreground-only notification as a documented product limitation.
6. Complete route-by-route audit coverage and manual Android/web acceptance, including cross-account isolation and mutation/audit transaction rollback.
7. Obtain an independent review and rerun all required checks on the final PR head.
8. Obtain explicit production deployment and merge approval because the Render services automatically deploy from `main`.

## 6. Explicit safety state

The only production write during this verification was the additive restoration of the 20 user-requested demo audit examples described above. No deployment, migration application, privilege grant, RBAC assignment, Auth configuration change, or destructive cleanup was performed during this verification. RBAC enforcement remains in observe mode; no administrator assignments were created; and PR #227 remains draft, open, and unmerged.


## 7. Additional Render/runtime correlation check — 2026-11-28

A further read-only check was made after the final CI run:

- Render workspace service inventory confirms the LifeLink API service is `srv-dalugdbl550s73chtsfg`, rooted at `lifelink_fastapi/`, running `uvicorn app.main_postgres:app`, on the Free plan in Singapore, with one instance, and automatic deployment from `main`.
- The LifeLink API's latest live Render deployment remains `3205ed4eb9eba307eeb94ab7aa8d420d83376e0a` (PR #226). The Admin Console static site also auto-deploys from `main`. PR #227 is not deployed.
- The recent Render application log sample contained routine `GET /health` 200 responses and a normal process shutdown. A filtered search for `permission denied`, `auth.users`, `lifelink_security_scanner_runs`, `RBAC discrepancy scan`, and `database connection` returned no matching records in the queried window. This is not proof that those code paths were exercised; the candidate PR is not deployed.
- A read-only `pg_stat_activity` snapshot on the connected Supabase project showed only internal Supabase/PostgREST/pgbouncer/exporter/cron connections. It did not identify a Render API connection, a Render-specific application name, or a Render client address. No role can therefore be attributed to the running API from this snapshot.
- The Render service metadata endpoint does not return environment-variable names or values, and this review did not read or expose secrets. Do not use a guessed `DATABASE_URL` or a guessed connection role to test Auth-schema privileges.

**Conclusion:** The Render runtime database identity remains unverified. This is an evidence limitation, not evidence of a permission failure or success. The next valid test must execute a read-only identity query from the actual API runtime (for example, a tightly scoped, authenticated internal diagnostic that returns only `current_user` and `session_user`, never a DSN, password, host, or token), then verify the minimum required Auth-schema reads for that exact role. Do not add a public unauthenticated endpoint or expose connection details. Prefer a staging deployment and remove the diagnostic after the check.

The PR was changed from draft to ready-for-review after all five workflows passed. A fresh `/review` request was posted. No independent review result had been received at the time this note was written. This does not authorize merge or production deployment.


## 8. Supabase Auth MFA recovery semantics — documentation verification

Supabase Auth documentation was rechecked on 2026-11-28 against the current JavaScript MFA API, application MFA guide, and TOTP guide:

- Supabase's current JavaScript MFA reference says application MFA supports TOTP and phone as second factors, does not support recovery codes through that API, and permits up to 10 enrolled factors. A second verified TOTP authenticator is therefore the supported application-level backup path used by this implementation.
- Do not confuse recovery codes for a person's Supabase Dashboard account with recovery for users in the LifeLink Supabase Auth project. The Dashboard's account-security recovery-code feature is not evidence that LifeLink end users can use those codes for project Auth MFA.
- Supabase's TOTP guide documents the AAL1-to-AAL2 enrollment/challenge/verify flow. Only a successfully verified factor becomes active. The application must enforce the resulting assurance level server-side; displaying an MFA screen alone is not enforcement.
- Supabase's application MFA guide states that factor unenrollment requires an AAL2 session and that an existing AAL2 JWT may need an explicit session refresh to reflect the downgrade to AAL1 immediately. Factor replacement must therefore retain at least one other verified factor and verify the replacement before removing the old factor; do not allow a self-service path that removes the final factor without a separately approved recovery procedure.
- The current project design's requirement for two verified TOTP factors is a stricter LifeLink administrator policy than merely enrolling one factor. It is a deliberate backup-authenticator control, not a claim that Supabase supplies app recovery codes.

Current references checked:
- Supabase JavaScript Auth MFA reference: https://supabase.com/docs/reference/javascript/auth-mfa
- Supabase application MFA guide (updated 2026-11-18): https://supabase.com/docs/guides/auth/auth-mfa
- Supabase TOTP guide: https://supabase.com/docs/guides/auth/auth-mfa/totp

No Supabase Auth settings, MFA factors, user accounts, or production configuration were changed during this documentation review.

## 9. Superseding verification snapshot — 2026-11-28 11:30 UTC

This section supersedes any earlier head, workflow, PR-state, or review-status statements above where they differ.

- Current PR #227 state: **open, ready for review, unmerged, mergeable**. Base: `main`. Head branch: `security/ids-ips-consolidated-completion`.
- Current verified head: `5da45a77797eb34e1df7563d75b84ec45757c472`. The branch has 140 commits, 27 changed files, and the PR metadata reports no merge conflict.
- All five PR-triggered workflows associated with this exact head completed successfully:
  - Security scan / Gitleaks: run [#2165](https://github.com/RamProjector/LifeLink/actions/runs/46102887185) — success.
  - Android UI test APK (fake backend): run [#1004](https://github.com/RamProjector/LifeLink/actions/runs/46102887199) — success.
  - Validate cloud package: run [#4432](https://github.com/RamProjector/LifeLink/actions/runs/46102887200) — success. The Android quality gate, Admin Console/SVG validation, Docker build, backend lint, and backend/PostgreSQL test jobs all completed successfully.
  - Build Android APKs: run [#1684](https://github.com/RamProjector/LifeLink/actions/runs/46102887191) — success. Debug APK artifact SHA-256: `9c6b4ae787a63b84da55ce450e58f7bec28f860aadcf0781c01270d78abf22c9`.
  - CodeQL: run [#2063](https://github.com/RamProjector/LifeLink/actions/runs/46102887212) — success.
- The PR's current validation record reports 343 backend tests passed, Ruff and mypy passed, Gitleaks passed, Python and Java/Kotlin CodeQL passed, and Android lint/Detekt/Spotless/unit tests/debug build passed. The single upstream Starlette/AnyIO deprecation warning is non-failing.
- The latest GitHub review queries returned **zero submitted PR reviews and zero inline review threads**. The latest CodeRabbit command response says the review was triggered; it is not a completed review or an approval. Do not claim independent review is complete.
- The two Android APK artifacts remain available through 2026-12-12. The APK build run above contains the downloadable artifacts; artifact hashes are recorded in the PR description.
- Current live-production boundaries remain unchanged: the candidate PR is not deployed; Render services auto-deploy from `main`; the actual Render API database role is still unverified; the scanner-health migration is not live; user-role assignment count remains zero; RBAC stays in `observe`; no MFA non-production rehearsal or manual browser/device acceptance has been evidenced in this refresh.
- No production migration, database grant, Auth configuration change, role assignment, deployment, or merge was performed by this verification.

**Disposition:** implementation CI is green on the current head, but the release is not complete. Keep PR #227 open. Required external gates remain runtime DB-role verification, non-production MFA and RBAC enforcement/recovery rehearsals, scanner lifecycle verification after a non-production deployment, notification-channel decision, manual web/Android acceptance, independent review, and explicit production deployment/merge approval.

## 10. CodeRabbit finding remediation and final code-head validation — 2026-11-28

This section supersedes earlier review and CI statements where they differ.

### Remediated review findings

The 12 CodeRabbit inline findings from the 2026-11-28 review were individually checked against the current code, fixed, and their GitHub review threads resolved:

1. Initial browser-notification cursor now comes from PostgreSQL `clock_timestamp()` when the client omits a cursor; browser time is not used.
2. The browser notification polling interval is installed before the initial awaited poll, and generation checks prevent stale responses from reviving polling or changing status after sign-out.
3. The audit-coverage document now explicitly says coarse device labels apply to new writes; historical audit rows may still contain raw User-Agent values and are returned unchanged.
4. RBAC assignment expiry is checked with `statement_timestamp()`, not transaction-start `now()`.
5. The user-directory disclosure policy now explicitly states that `users.read` includes active RBAC role keys and mapped permission summaries; full role-registry and assignment-detail endpoints remain under `roles.read`.
6. Audit filter metadata uses `is not None` semantics so an explicitly supplied empty filter is recorded as a filter.
7. Scanner success timestamps use `clock_timestamp()` for actual completion time.
8. Scanner failure timestamps also use `clock_timestamp()`; a failure update preserves the previously recorded scan start time instead of overwriting it with failure time.
9. iOS User-Agent classification now requires an iPhone/iPad/iPod marker or standalone `ios` token; client names such as `axios` remain Unknown device.
10. Migrations 021 and 022 revoke from `anon` and `authenticated` only when those roles exist, while always revoking from `PUBLIC`.
11. The scanner-health no-row test removes `LIFELINK_RBAC_SCAN_SECONDS` from its environment so it tests the default deterministically.
12. The RBAC assigned-by index startup helper is now tested with fake connections for both the absent-table and present-table cases.

Additional regression coverage verifies FastAPI lifespan starts all four background workers, cancels them on shutdown, and does not start them when schema setup fails. A notification-feed test verifies the initial cursor uses the PostgreSQL clock.

All 12 inline review threads are resolved. A fresh CodeRabbit review was requested on the final code head; no new review result has yet been received. The previous CodeRabbit review record remains `CHANGES_REQUESTED` until a fresh review/approval updates it; thread resolution alone is not an approval.

### Final implementation-code head and CI

**Implementation-code head:** `83be962b978fd9e2eb3bb1978d52c07347b7d010`.

All five required workflows passed on this exact code head:

| Workflow | Run | Result |
|---|---:|---|
| Security scan / Gitleaks | [#2186](https://github.com/RamProjector/LifeLink/actions/runs/46105226900) | Passed |
| Android UI test APK (fake backend) | [#1025](https://github.com/RamProjector/LifeLink/actions/runs/46105226892) | Passed |
| Validate cloud package | [#4453](https://github.com/RamProjector/LifeLink/actions/runs/46105226909) | Passed |
| Build Android APKs | [#1705](https://github.com/RamProjector/LifeLink/actions/runs/46105226866) | Passed |
| CodeQL (Python and Java/Kotlin) | [#2084](https://github.com/RamProjector/LifeLink/actions/runs/46105226893) | Passed |

Backend/PostgreSQL validation: **349 passed**, one upstream Starlette/AnyIO deprecation warning, **65.08% coverage**. Ruff, mypy, Admin Console/inline-SVG validation, Docker build, RLS decision check, Android lint/Detekt/Spotless/unit tests/debug build, Gitleaks, and both CodeQL language analyses passed.

Artifacts from this code head (available until 2026-12-12):
- [Debug APK and Android validation reports — run #1705](https://github.com/RamProjector/LifeLink/actions/runs/46105226866)
  - APK archive SHA-256: `8565c97f65ed82f5fcea0b9313f4dd7083bb0cb0b2443457e55b816967946e27`
  - Validation archive SHA-256: `d39f04370891b7d65535dcc12f5fcb2eb884f6be00e18cffa6dc4830cff4c6f1`
- [Fake-backend UI APK — run #1025](https://github.com/RamProjector/LifeLink/actions/runs/46105226892)
  - Artifact SHA-256: `718909fd853c79295d24c05254ac00842c1ccce432a9ff5bc950a07ee0eac34f`

The PR remains open, ready for review, mergeable, and unmerged. The code head is 176 commits ahead of `main`, with 27 changed files. No production deployment, migration application, privilege grant, RBAC assignment, Auth configuration change, or merge was performed.

### Release boundary remains unchanged

The successful code-head CI does not close the non-production/production gates: actual Render runtime database-role identity; non-production MFA and two-operator recovery rehearsal; approved administrator assignments and enforcement verification; deployed scanner lifecycle/health verification; administrator background-notification channel decision and durable delivery receipts; manual web/Android acceptance; independent review; and explicit deployment/merge approval. Keep RBAC in `observe` and do not merge or deploy until those gates are completed.


## 11. Standards-based security research and current PR verification — 2026-11-28

This section is a superseding research and repository-state snapshot. It does not authorize production rollout.

### Standards reviewed

1. **OWASP Application Security Verification Standard (ASVS) 5.0.0 — stable, published 2025-05-30.** Use ASVS as the application-security verification framework. In particular, its V16 Security Logging and Error Handling objective distinguishes security-event records from ordinary error/performance logs and requires useful, protected security telemetry without unnecessary sensitive personal data. Apply this to authentication decisions, authorization denials, policy bypass attempts, alert handling, audit integrity, and safe error responses. Do not treat the presence of an audit table as proof of complete coverage.
   - https://asvs.owasp.org/
   - https://github.com/OWASP/ASVS/blob/master/5.0/en/0x25-V16-Security-Logging-and-Error-Handling.md

2. **OWASP API Security Top 10 (2023).** The most directly applicable risks are API1 Broken Object Level Authorization, API2 Broken Authentication, API3 Broken Object Property Level Authorization, API4 Unrestricted Resource Consumption, API5 Broken Function Level Authorization, API8 Security Misconfiguration, and API9 Improper Inventory Management. Verification must test cross-account object access, sensitive-field disclosure/mass assignment, role-specific route access, pagination and scan bounds, production-safe defaults, and inventory completeness—not merely HTTP status codes.
   - https://api-security.owasp.org/editions/2023/en/0x11-t10/
   - https://devguide.owasp.org/en/07-training-education/07-api-top-ten/

3. **NIST SP 800-61 Rev. 3 — final, published 2025-04-03.** Rev. 3 supersedes Rev. 2 and integrates incident response into CSF 2.0 cybersecurity risk management. LifeLink's alert triage, evidence preservation, escalation, recovery, and post-incident review should be treated as an operational lifecycle, not just an alert-generation feature.
   - https://csrc.nist.gov/pubs/sp/800/61/r3/final

4. **NIST SP 800-92 Rev. 1 — Initial Public Draft only.** NIST's Log Management publications page still lists Rev. 1 as Draft. It can inform planning, but must not be cited as a final standard or used to claim formal compliance. The final 2006 SP 800-92 remains the final publication in that series listed by NIST.
   - https://csrc.nist.gov/pubs/sp/800/92/r1/ipd
   - https://csrc.nist.gov/Projects/log-management/publications

### Evidence mapping to this implementation

| Research requirement | LifeLink implementation/evidence | Remaining verification |
|---|---|---|
| Authentication and function-level authorization | Server-side verified identity, active-session/AAL2 checks, admin allowlist, endpoint-specific permission dependencies, separate RBAC-manager allowlist, staged `observe`/ `enforce` behavior | Non-production valid-JWT integration rehearsal for exact grants, expiry, missing grants, registry failure, and super-admin dual-allowlist exception |
| Object and property-level authorization | Per-user audit filters, user inventory rooted in `auth.users`, profile-less accounts represented, restricted role/permission disclosure | Route-by-route cross-account and field-disclosure acceptance; confirm every ID-bearing handler checks ownership/scope |
| Resource consumption and scanner safety | Bounded scanner interval, advisory lock, bounded statement timeout, pagination limits, persisted scanner health | Load/abuse testing and deployed non-production scanner start/success/failure/recovery/shutdown verification |
| Security logging and privacy | Structured audit events, correlation IDs, coarse device labels for new writes, transaction-aware audit behavior | Complete route-to-audit matrix and manual rollback/idempotency tests; historical raw User-Agent records remain historical data and are not claimed to have been rewritten |
| Alerting and incident response | Protected alert feed, foreground polling, encrypted Web Push subscriptions, transactional per-subscription outbox, bounded retry/revocation, and delivery telemetry are implemented in PR source | Reconcile/apply migration 025 only after approved rehearsal; verify VAPID/encryption configuration and real browser receipt; test end-to-end alert triage, acknowledgement, escalation, and recovery |
| Platform and inventory security | Gitleaks, CodeQL, RLS decision checks, Android quality checks, CSP/static Admin Console validation | Independent review and manual browser/physical-device acceptance remain required |

### Current PR and review state — live GitHub verification

- PR #227 is **open, ready for review, mergeable, and unmerged**, targeting `main`.
- Current PR head: `04cd30c0d9e15876af44cd96062a89f7d9b78fb3`; 177 commits and 27 changed files.
- The 12 CodeRabbit inline review threads are all marked resolved and outdated at the current head. Resolution means the inline findings were addressed; it does not constitute reviewer approval.
- The submitted CodeRabbit review remains `CHANGES_REQUESTED`. Follow-up review requests were rate-limited and no fresh approval has been recorded. An independent human review remains outstanding.
- All five PR-triggered workflows associated with the current documentation-only head completed successfully:
  - Security scan / Gitleaks: [run #2188](https://github.com/RamProjector/LifeLink/actions/runs/46105648759).
  - Android UI test APK (fake backend): [run #1027](https://github.com/RamProjector/LifeLink/actions/runs/46105648746).
  - Build Android APKs: [run #1707](https://github.com/RamProjector/LifeLink/actions/runs/46105648653).
  - Validate cloud package: [run #4455](https://github.com/RamProjector/LifeLink/actions/runs/46105648707).
  - CodeQL: [run #2086](https://github.com/RamProjector/LifeLink/actions/runs/46105648718).
- The latest documentation-only commit does not change application code. The immediately preceding implementation-code head remains `83be962b978fd9e2eb3bb1978d52c07347b7d010`, with 349 backend/PostgreSQL tests passing, 65.08% coverage, and the validation recorded in section 10.

### Release disposition

This research refresh closes a documentation/research traceability gap only. It does not close the operational release gates. Keep RBAC in `observe`; do not merge or deploy until the actual Render runtime database role is verified, non-production MFA and two-operator recovery rehearsals pass, administrator assignments and enforcement are approved and tested, scanner lifecycle is verified on a deployed non-production service, the administrator notification delivery decision is made, manual web/Android acceptance is recorded, independent review is complete, and explicit merge/deployment approval is obtained.

No production database migration, privilege grant, RBAC assignment, Auth configuration change, deployment, or merge was performed as part of this research refresh.


## 12. Auth account-state visibility in the Admin Console — implementation update

The paginated `GET /v1/admin/users` inventory now includes read-only Auth account-state fields derived from `auth.users`:

- `account_state`: `unknown` if the Auth JSON row does not expose both `deleted_at` and `banned_until`; otherwise `deleted` when `deleted_at` is populated, `banned` when `banned_until` is later than PostgreSQL `statement_timestamp()`, and `active` only when both fields are available and neither condition applies.
- `email_confirmed`: `true`/`false` when `email_confirmed_at` is available, otherwise `null` (rendered as unknown).
- `is_anonymous`: `true`/`false` when the Auth anonymous-account field is available, otherwise `null` (rendered as unknown).
- The Admin Console displays the status, email verification, and anonymous-account marker beside the profile and RBAC data.

The query uses `to_jsonb(auth.users)` extraction for optional Auth fields rather than hard references to optional columns. This avoids a hard parse-time dependency on those columns in Supabase Auth schema versions where optional fields may differ. The status is descriptive inventory only: the console does not suspend, ban, delete, restore, or otherwise mutate Auth identities. Unknown/missing response values render as `unknown` in the UI; they are not silently labeled active.

Regression coverage was added to the existing admin user-inventory test for response mapping and SQL field extraction. The Admin Console's single inline script remains hash-authorized in the Content Security Policy; its CSP hash was recalculated after the UI change. The Admin Console docs and IDS/IPS completion audit were updated in the same PR.

**Acceptance boundary:** automated coverage verifies the constructed query and response mapping, not the actual Auth account states in a live Supabase instance. Controlled non-production test accounts in active, banned, deleted, email-unverified, and anonymous states must be used to confirm the live Auth schema values and rendered output before treating this criterion as operationally verified. No Auth state was changed and no production data was queried or modified as part of this implementation.

## 13. Live runtime-role correlation and query-time RBAC refresh — 2026-11-28

This section records a new read-only verification pass against the connected LifeLink Supabase project and Render services. It supersedes earlier assumptions where newer observations differ. It does not authorize deployment, migration, grants, role assignment, or RBAC enforcement.

### Render deployment boundary

- The Render API service `srv-dalugdbl550s73chtsfg` is configured to deploy from `main`, with auto-deploy enabled. The Admin Console static site also deploys from `main`.
- The latest API deployment is live on `3205ed4eb9eba307eeb94ab7aa8d420d83376e0a` (PR #226 merge), not this PR branch.
- The current PR #227 branch is therefore not deployed. No deploy was triggered.

### Supabase live schema and data snapshot

Read-only checks against project `nphbhlxnujmylhubzmne` confirmed:

- Project status: `ACTIVE_HEALTHY`; PostgreSQL `17.6.1.166`.
- Supabase migration history currently lists only `007_donor_map_chat_contact_sharing` and `020_rbac_role_permission_registry`. PR migrations 021, 022, and 023 have not been applied to the live project.
- `lifelink_roles`: 7 rows; `lifelink_permissions`: 19 rows; `lifelink_role_permissions`: 19 rows.
- `lifelink_user_roles`: 0 assignments; `lifelink_security_alerts`: 0 rows; `lifelink_user_sessions`: 25 rows; `audit_events`: 393 rows.
- `lifelink_security_scanner_runs` is absent from the live schema, as expected before migration 022 is deployed.
- The live `auth.users` schema includes `email_confirmed_at`, `banned_until`, `deleted_at`, and `is_anonymous`, which are the optional account-state fields read by the PR's inventory query.

### Auth-schema privilege boundary

A read-only `has_table_privilege` matrix confirmed:

| Database role | auth.users SELECT | auth.sessions SELECT | auth.mfa_factors SELECT |
|---|---:|---:|---:|
| postgres | yes | yes | yes |
| service_role | no | no | no |
| authenticated | no | no | no |
| anon | no | no | no |

This proves the `postgres` role has the required grants, but it does **not** prove that the Render API uses `postgres`. No grants were changed.

### Runtime connection correlation result

- A point-in-time `pg_stat_activity` query showed only `authenticator` / PostgREST, `pgbouncer`, and `postgres` sessions associated with `mgmt-api` and `pg_net`; no identifiable Render API connection was present in that snapshot.
- Supavisor logs in the available window showed the pool user as `postgres` and the pooler application name as `Supavisor`. These fields did not identify a Render service or its runtime DB role.
- PostgreSQL log aggregation showed `postgres` sessions with `Supavisor` and `mgmt-api` application names; no distinct Render API application name was identified.
- Render service metadata exposes the service configuration and deploy SHA but not the environment-variable values or the effective DB username. No secrets were requested, retrieved, or copied.

**Finding:** The actual Render API database role remains unverified. Do not infer that it is `postgres` from Supavisor logs or from the privileges held by `postgres`. The release gate remains open until the effective runtime role is established using a safe, non-secret method and its least-privilege grants are checked.

### Additional branch hardening

The current PR branch now changes all active-role inventory, role-detail, role-replacement, and RBAC discrepancy-scanner reads in `lifelink_fastapi/app/admin_api.py` from transaction-start `now()` to statement-start `statement_timestamp()`. This keeps displayed and evaluated active role assignments aligned with the authorization guard's expiry semantics when the request transaction has already been open during authentication/MFA checks. The inventory assertion was updated and a focused scanner regression test verifies the scanner query uses statement time.

CI for the resulting commit must pass before this code change is treated as validated. This is additive to the existing query-time expiry guard and does not alter role assignments or enforcement mode.

### Security Advisor interpretation

The latest Supabase security advisor still reports 18 RLS-enabled/no-policy tables and leaked-password protection disabled. The no-policy tables remain backend-only by design; a separate grant inspection must continue to confirm no client-role access before rollout. Leaked-password protection remains a plan-level limitation on the connected Free organization and is not addressed by a schema change or an unapproved paid-plan upgrade.

### Release disposition

Keep `LIFELINK_RBAC_ENFORCEMENT_MODE=observe`. Do not apply migrations 021–023, grant Auth-schema privileges, provision role assignments, enable enforce mode, or deploy PR #227 until the Render runtime role is positively identified, non-production MFA and two-operator recovery rehearsals pass, scanner health is verified after deployment to non-production, browser/Android acceptance is recorded, independent review is complete, and production rollout is explicitly approved.


## Superseding three-role authorization decision — 2026-11-28

The product role requirement is exactly **Requester, Blood Donor, and Admin**. The earlier RBAC registry design in migration 020 introduced administrator subroles and super_admin, which are not approved product roles. The PR branch now adds migration 024 to normalize the registry to requester, donor, and admin, moves the reviewed administrative permission set under the single admin role, and refuses to remove legacy role definitions while any assignments remain. The API permission guard and RBAC-03 policy have been updated to the three-role model.

Migration 024 has **not** been applied to production. The prior read-only snapshot reported zero role assignments, but that must be rechecked immediately before any migration. If assignments exist, migration 024 intentionally aborts; do not force it or delete assignment records. Keep RBAC in observe mode until non-production migration, assignment, and route verification pass.


## Fresh read-only Supabase role and migration verification — 2026-11-28

The connected LifeLink project was rechecked read-only after migration 024 was added to the branch:

- Project status: ACTIVE_HEALTHY.
- Live role registry still contains the seven historical definitions from migration 020: requester, donor, super_admin, security_admin, operations_admin, user_admin, and auditor.
- All seven role definitions currently have **zero user-role assignments**.
- Requester, donor, and super_admin currently have zero administrative permission mappings.
- The four historical administrative role definitions collectively map to exactly 13 distinct permission keys. This set matches the reviewed permission union now assigned to the single admin role by branch migration 024.
- The migration ledger reports 007_donor_map_chat_contact_sharing and 020_rbac_role_permission_registry. Migrations 021–024 are not recorded as applied in the live migration ledger.
- Migration 024 has **not** been applied. No production role definitions, role assignments, permission mappings, grants, or user records were changed by this verification.

The current zero-assignment result means migration 024's legacy-assignment guard is expected to pass if the database remains unchanged, but it must be rechecked immediately before any deployment. The migration is still not authorized for production application by this read-only verification. Keep RBAC in observe mode.


## 14. Superseding scanner-run guard, RBAC observe-mode disclosure, and exact-head validation — 2026-11-28

This section supersedes earlier head, CI, role-registry, and review-state snapshots where they differ. It does not authorize production rollout.

### Additional scanner lifecycle hardening

The successful RBAC scanner completion update now uses the same run-identity guard as the failure update. It writes success only while the persisted health row remains `status = 'running'` and `last_started_at` matches that scan's own start timestamp. This prevents a late/stale completion from overwriting a newer run's status if the advisory-lock transaction boundary is ever changed or interrupted. A regression assertion checks the success update's state and run-identity predicate.

The failure path retains its existing matching-run guard, sanitized `scan_failed` code, completion timestamps, and consecutive-failure increment. No scanner health table was created in production; migration 022 remains unapplied.

### Observe-mode authorization disclosure

`SECURITY.md` now explicitly documents the staged authorization boundary: `observe` preserves the allowlist, verified session, AAL2, and two-verified-TOTP gates but does not use the permission map as an access-denial gate. Thus, an allowlisted administrator may pass operational route checks in observe mode without an exact permission-map row. In `enforce`, only an active assignment to the single `admin` role with the exact route permission satisfies the RBAC check; legacy `super_admin` does not. The RBAC-manager allowlist is separate and protects role assignment, not ordinary operational route access.

### Fresh read-only Supabase snapshot

The connected LifeLink project `nphbhlxnujmylhubzmne` was queried read-only on 2026-11-28:

- Project state: `ACTIVE_HEALTHY`; PostgreSQL 17.6.1.166.
- Role definitions: 7 (the historical requester, donor, super_admin, security_admin, operations_admin, user_admin, and auditor keys).
- User-role assignments: 0.
- Permission definitions: 19; role-permission mappings: 19.
- Requester and donor have zero administrative permission mappings.
- The four historical administrative role mappings collectively contain the 13 distinct permissions intended for the single Admin role.
- The Supabase migration history lists `007_donor_map_chat_contact_sharing` and `020_rbac_role_permission_registry`; branch migrations 021–024 remain unapplied.
- The SQL inspection connection reported `current_user = postgres` and `session_user = postgres`. This identifies only the Supabase inspection connection and is not evidence of the Render API's runtime role.

No production rows, schema, grants, role definitions, role assignments, Auth settings, or deployments were changed.

### Exact-head CI

**Validated implementation head:** `9ea3770699c4ec26ab8454462f2c5bdd7ee7213d`.

All five required PR-triggered workflows passed on this exact head:

| Workflow | Run | Result |
|---|---:|---|
| Validate cloud package (backend, lint, Docker, Admin Console/CSP, Android quality gate) | [#46128334291](https://github.com/RamProjector/LifeLink/actions/runs/46128334291) | Passed |
| Android UI test APK (fake backend) | [#46128334236](https://github.com/RamProjector/LifeLink/actions/runs/46128334236) | Passed |
| Build Android APKs | [#46128334247](https://github.com/RamProjector/LifeLink/actions/runs/46128334247) | Passed |
| CodeQL (Python and Java/Kotlin) | [#46128334266](https://github.com/RamProjector/LifeLink/actions/runs/46128334266) | Passed |
| Security scan / Gitleaks | [#46128334293](https://github.com/RamProjector/LifeLink/actions/runs/46128334293) | Passed |

Backend/PostgreSQL suite: **354 passed**, one upstream Starlette/AnyIO deprecation warning, approximately **65% coverage**. Ruff, mypy, Android lint/Detekt/Spotless/unit tests/debug build, Admin website and CSP validation, Docker build, RLS decision validation, Gitleaks, and both CodeQL language analyses passed.

Artifacts generated from this exact head (available until 2026-12-12):
- Android APK archive: [artifact #15257156017](https://github.com/RamProjector/LifeLink/actions/runs/46128334247), SHA-256 `fa4463ecaaf51148c666aef5218f5ef82e27fbaaeee1137c881cfe61d888180f`.
- Android validation report: [artifact #15257116131](https://github.com/RamProjector/LifeLink/actions/runs/46128334247), SHA-256 `0f5f3d840dffeb36efeaa4e372dd4e0269853478f644d1c8bc170f528b9adaa0`.
- Fake-backend UI APK: [artifact #15256886684](https://github.com/RamProjector/LifeLink/actions/runs/46128334236), SHA-256 `2b9087df787d8b6c9c2bbd75f3f4ecdb5fc28b19d3ac38d1faf512c94abe0cfe`.

These are CI artifacts, not signed production releases or physical-device acceptance evidence.

### PR and release disposition

PR #227 remains open and unmerged. The exact head is on `security/ids-ips-consolidated-completion`, targeting `main`. All 15 inline review threads are resolved; the previously submitted CodeRabbit review remains `CHANGES_REQUESTED`, and a fresh review has not yet cleared that state. Do not merge solely because inline threads are resolved or CI is green.

The actual Render API database role remains unverified. Migration 024 is not applied. Keep RBAC in `observe`. Non-production migration/assignment/enforcement tests, MFA backup/recovery rehearsals, deployed scanner lifecycle verification, manual browser/Android acceptance, independent review, and explicit production deployment/merge approval remain release gates.

No production migration, grant, role assignment, Auth configuration change, deployment, or merge was performed in this verification.


## 15. Requester-scoped one-active-request enforcement and final code validation — 2026-11-28

This section supersedes earlier implementation-head and CI statements where they differ. It does not authorize production rollout.

### Requester lifecycle finding and implementation

The source audit found that the create endpoint previously serialized only identical idempotency keys. Two concurrent requests from the same requester using different keys could therefore create two active blood requests, contrary to the product rule.

The PostgreSQL API now:
- Retains the existing idempotency-key transaction lock for retries of the same intent.
- Acquires a second transaction-scoped advisory lock keyed by the authenticated request owner's ID, serializing distinct request intents for the same requester across API workers.
- Expires overdue active requests and closes their open matches/contacts while holding that lock.
- Rejects another non-expired active request with HTTP 409 and the `active_request_exists` code.
- Holds the requester lock until the new request and its creation audit event commit.

The lock is scoped to the validated `payload.requester_id`, so local development mode does not collapse different test users into one shared lock. No schema migration was required; this is an application-level transaction guard. Direct database inserts outside the API would not use this guard, so all supported request creation paths must continue to use this endpoint.

Regression coverage:
- `test_requester_cannot_create_two_active_requests_concurrently`: two concurrent create requests with distinct idempotency keys; asserts one 201, one 409, and exactly one active row.
- `test_overdue_active_request_is_expired_before_replacement`: verifies a due request is transitioned and its history retained before a replacement is accepted.
- Existing sweeper, donor opt-out, and privacy-flow tests were updated to use separate requesters or close the prior request when they intentionally need multiple request examples.

The broader requester lifecycle audit remains open for edit-pending-request and repost-inactive-request behavior; this implementation does not claim those features are complete.

### Exact code-head CI

**Validated code head:** `055bc65a1adcf357ac70072c66b57366a84a374c`.

All five required PR-triggered workflows passed on this exact code head:

| Workflow | Run | Result |
|---|---:|---|
| Validate cloud package (backend, lint, Docker, Admin Console/CSP, Android quality) | [#46129993364](https://github.com/RamProjector/LifeLink/actions/runs/46129993364) | Passed |
| Android UI test APK (fake backend) | [#46129993381](https://github.com/RamProjector/LifeLink/actions/runs/46129993381) | Passed |
| Build Android APKs | [#46129993371](https://github.com/RamProjector/LifeLink/actions/runs/46129993371) | Passed |
| CodeQL (Python and Java/Kotlin) | [#46129993367](https://github.com/RamProjector/LifeLink/actions/runs/46129993367) | Passed |
| Security scan / Gitleaks | [#46129993417](https://github.com/RamProjector/LifeLink/actions/runs/46129993417) | Passed |

Backend/PostgreSQL suite: **356 passed**, one upstream Starlette/AnyIO deprecation warning, approximately **65% coverage**. Ruff, mypy, Android lint/Detekt/Spotless/unit tests/debug build, Admin website/CSP validation, Docker build, RLS decision validation, Gitleaks, and both CodeQL language analyses passed.

Artifacts from this exact code head (available until 2026-12-12):
- Android APK archive: [artifact #15257407437](https://github.com/RamProjector/LifeLink/actions/runs/46129993371), SHA-256 `7a989f2ac72dc584c4355268b12f3f8d405c808ad84118699cb77a4f197f96a8`.
- Android validation report: [artifact #15256944974](https://github.com/RamProjector/LifeLink/actions/runs/46129993371), SHA-256 `85e808466fa9d90822710fdd8275ff008cf4ea1934faf7edb4b9510645c15761`.
- Fake-backend UI APK: [artifact #15256733938](https://github.com/RamProjector/LifeLink/actions/runs/46129993381), SHA-256 `fa08835a8f67c9add339b161052ee59665b704958a2228102720f9e3a06d5836`.

These are CI artifacts, not signed production releases or physical-device acceptance evidence.

### Current release disposition

Historical snapshot: PR #227 remained open and unmerged, and the CodeRabbit review state was `CHANGES_REQUESTED`. This snapshot is superseded by section 21, which records the current 20 resolved inline threads, latest exact-head CI, and fresh-review request. The Render API database role remains unverified. The last read-only Supabase snapshot showed migrations 021–024 unapplied and zero user-role assignments; no production database changes have been made since that inspection. Keep RBAC in `observe`.

At that historical snapshot, the named code head had passed CI, but release gates remained. Requester pending-edit and cancelled/expired repost were not yet implemented at that point; both have since been implemented on the PR branch and are covered by the current regression suite recorded in section 21. Non-production migration/RBAC rehearsal, MFA recovery rehearsal, deployed scanner and push verification, manual browser/Android acceptance, independent review, and explicit production approval remain separate release gates.

No production migration, database grant, role assignment, Auth configuration change, deployment, or merge was performed in this verification. Subsequent commits include application-source changes—not only documentation—covering requester lifecycle, Web Push, audit coverage, and Android quality fixes. CI results for any earlier SHA do not validate later source; section 21 records the latest exact-head validation.


## 16. Superseding live read-only database snapshot and review-boundary reconciliation — 2026-11-28

This section records a fresh read-only check of the connected LifeLink Supabase project and a source review of the current PR branch. It supersedes older live counts and migration snapshots where they differ. No production writes, DDL, grants, role changes, Auth changes, or deployment were performed.

### Supabase live state (read-only)

- Project `nphbhlxnujmylhubzmne` is `ACTIVE_HEALTHY`, PostgreSQL `17.6.1.166`, region `ap-southeast-1`.
- The migration ledger currently lists only `007_donor_map_chat_contact_sharing` and `020_rbac_role_permission_registry`. Branch migrations 021–024 remain unapplied.
- Current counts: 7 historical role definitions, 19 permission definitions, 19 role-permission mappings, 0 user-role assignments, 0 security alerts, 26 session-registry rows, and 394 audit-event rows.
- `lifelink_security_scanner_runs` does not exist in the live schema because migration 022 has not been applied.
- A privilege check for the RBAC, audit, session, and security-alert tables returned no SELECT privilege for `anon` or `authenticated`; `service_role` has SELECT. The 18 Supabase Advisor `rls_enabled_no_policy` findings therefore remain an intentional backend-only policy pattern for the inspected tables, but the grants must be rechecked after every schema change.
- Supabase Advisor continues to report leaked-password protection disabled. This is an Auth configuration/plan setting, not something to silently alter through a database migration.
- The SQL inspection connection reports `current_user = postgres` and `session_user = postgres`. This describes the inspection connection only and does not establish the Render API's effective runtime database role.

### Source review reconciliation

The current branch source was checked against previously reported review findings:

- Browser notification polling starts with a null cursor; the first API request omits `after`, and `/security/notifications` obtains its cursor from PostgreSQL `clock_timestamp()`. The browser no longer seeds the cursor from `Date.now()`.
- The notification interval is installed before awaiting the initial poll, with generation checks retained to prevent stale polls from mutating a stopped session.
- Scanner health exposes database-calculated `running_age_seconds` and `success_age_seconds`; the Admin Console uses these ages rather than comparing database timestamps to the browser clock.
- Scanner failure persistence is guarded by `status = 'running'` and the same `last_started_at` returned by PostgreSQL for that run, so a late failure cannot overwrite a newer run.
- New-database setup examples use the complete ordered `sql/*.sql` migration glob; existing-database instructions remain separate.
- The `users.read` directory response intentionally includes only the effective role-key and permission summary; full role registry and per-user assignment detail remain under `roles.read`. The approved distinction is now explicitly documented in `docs/RBAC_IMPLEMENTATION.md`.

### Release disposition

Keep `LIFELINK_RBAC_ENFORCEMENT_MODE=observe`. Do not apply migrations 021–024, change grants, provision roles, alter Auth configuration, or deploy until the actual Render API runtime database role is identified and least-privilege access is verified; a non-production migration/assignment/enforcement rehearsal is completed; MFA backup and two-operator recovery are rehearsed; scanner health and notification delivery are observed after non-production deployment; and manual requester, donor, and admin acceptance plus independent review pass.

The current Supabase project is the production project. No non-production Supabase branch was created because branch creation may incur cost and requires explicit cost/workspace approval. No production migration or deployment is authorized by this verification.


## 17. Superseding deployment, live-schema reconciliation, and latest validation snapshot — 2026-11-28

This section supersedes earlier statements that treated every migration from 021 through 024 as absent. The current production schema was checked again read-only; the migration ledger and actual schema do not fully agree. No DDL, grants, role assignments, Auth changes, deployment, or production data mutation was performed.

### Exact Render deployment configuration

- API service `LifeLink-API` (`srv-dalugdbl550s73chtsfg`) deploys `RamProjector/LifeLink` branch `main`, root directory `lifelink_fastapi/`, on the Free plan in Singapore. Health-check path is `/health`. PR previews are disabled.
- Admin Console static site (`srv-dbf3uaa9lscs738nfsu0`) also deploys branch `main`; PR previews are disabled.
- Latest live API and Admin Console deployments are both commit `3205ed4eb9eba307eeb94ab7aa8d420d83376e0a` (PR #226 merge). PR #227's feature branch is not deployed and has no Render preview.
- The workspace contains no Render-managed PostgreSQL instance. The API database is the connected Supabase project. Render configuration inspection did not expose environment-variable values; secrets were not read or changed.

### Supabase migration-ledger versus actual schema

The Supabase migration ledger reports only `007_donor_map_chat_contact_sharing` and `020_rbac_role_permission_registry`. Read-only catalog inspection found:

- `lifelink_user_sessions` exists (the schema object from migration 018), although 018 is absent from the migration ledger.
- `lifelink_security_alerts` exists (the schema object from migration 019), although 019 is absent from the migration ledger.
- `lifelink_role_security_findings` exists with RLS enabled and the expected active-finding/status indexes (migration 021's schema objects), although 021 is absent from the migration ledger.
- `lifelink_user_roles.assigned_by` exists, but index `ix_lifelink_user_roles_assigned_by` from migration 023 is absent. Migration 023 is therefore not fully reflected in the live schema.
- `lifelink_security_scanner_runs` is absent; migration 022 is not reflected in the live schema.
- The role registry still has seven role definitions and zero user-role assignments; migration 024's exact-three-role normalization has not been applied.
- The ledger/schema discrepancy means migrations 018, 019, and 021 must be reconciled against the migration files and recorded history before any automated migration replay. Do not blindly replay or mark versions applied based only on table existence.

### Live runtime and log evidence

- The direct Supabase SQL inspection connection reports `current_user = postgres`; that is the inspection connection, not proof of the Render API's runtime role.
- Supavisor logs contain connections under user `postgres`, but their private peer address and timing do not uniquely attribute those sessions to the Render API. The actual API runtime database identity remains **not verified**.
- Render app logs show no warning/error entries in the inspected 24-hour window. The configured `/health` path is a liveness check; it does not prove scanner health or full database readiness.
- Historical logs show `GET /v1/admin/security/alerts` failed on 2026-11-25 23:10 UTC because `lifelink_user_roles` did not yet exist; migration 020 was recorded at 23:41 UTC that day. Logs on 2026-11-26 08:14 and 09:22 UTC show an ambiguous PostgreSQL bind-parameter error on the same route. Current source explicitly casts nullable filters, and the PostgreSQL end-to-end correlation-filter test exercises a null status with a non-null correlation ID. No recent live request was observed to independently confirm the historical error is resolved in the deployed build.

### Exact source/CI evidence

- Commit `673eb138e75dbf400d78bd57b785ffb3e93cccb8` is the latest fully completed workflow snapshot containing the database-clock scanner-start implementation. Its workflows completed successfully: [Security scan](https://github.com/RamProjector/LifeLink/actions/runs/46146106038), [Android UI test APK](https://github.com/RamProjector/LifeLink/actions/runs/46146106072), [Android APK build](https://github.com/RamProjector/LifeLink/actions/runs/46146106007), [cloud package validation](https://github.com/RamProjector/LifeLink/actions/runs/46146106089), and [CodeQL](https://github.com/RamProjector/LifeLink/actions/runs/46146106049).
- Later commits corrected the local PostgreSQL README bootstrap and strengthened the scanner test to assert the exact timestamp returned by the database clock. On current head `080250f31e416cb18f46efa9f159407b0cd79325`, backend tests, backend lint, Dockerfile validation, secret scanning, and Python analysis passed; Android quality, APK validation, fake-backend UI APK, and Java/Kotlin analysis were still in progress at this snapshot. CodeRabbit's status was neutral/skipped, not an approval.
- The local PostgreSQL README now creates a clearly labelled local-only minimal `auth.users` compatibility stub before the complete migration glob; it must never be run against hosted Supabase.

### Corrected release disposition

Keep `LIFELINK_RBAC_ENFORCEMENT_MODE=observe`. Before release, reconcile the migration ledger with existing schema objects; verify/apply 022 and 023 only in a rehearsed non-production environment; rehearse 024 against a snapshot of the current seven-role/zero-assignment registry; verify the Render runtime database identity and least privilege; verify the notification delivery provider and durable receipts; and complete MFA recovery, scanner runtime, browser/Android acceptance, and independent review. The current Render services have no PR preview, and no non-production Supabase branch exists. No production change is authorized by this snapshot.


## 18. Final pre-validation snapshot — 2026-11-28

Historical snapshot only: the source and CI statements in this paragraph refer to the earlier `080250f31e416cb18f46efa9f159407b0cd79325` validation cycle. Later commits changed application code; use section 21 for the latest source SHA and CI evidence.

On commit `13c5f501d142374e5a897983021ca4304e4a1bbc`, the backend suite passed **356 tests** with **65.07% coverage**; Ruff and Mypy passed; Dockerfile validation, Gitleaks, Python CodeQL, and the fake-backend Android UI APK passed. The Android quality job, debug APK validation, and Java/Kotlin CodeQL were cancelled when the next documentation-only commit was pushed. They are not counted as passing on that snapshot. The full Android and Java/Kotlin checks had passed on earlier implementation commit `673eb138e75dbf400d78bd57b785ffb3e93cccb8`, whose workflow runs are linked in section 17, but a final-head run is still required.

At that historical snapshot, PR #227 was open and mergeable. The current review-thread and bot-review state is recorded in section 21. No merge or production deployment was performed.

This section is the final documentation change before the next full validation cycle; do not push additional commits until the new head's Android, backend, Docker, security, and CodeQL checks have completed.


## 19. Continuation audit — 2026-11-29

This addendum supersedes earlier statements in sections 15–18 about the latest PR head and validation state. It is a repository-source and GitHub workflow audit; it does not change the live Supabase or Render environment.

### Exact refs and CI

- This was a historical snapshot at PR head `cf63af2e36abf26a1cf37cdd2c9c9f3635fbacab`; its divergence figures are superseded by section 21.
- `main` was at `5e50a80fd6220cec456437c4e9095d901901fc10` in this snapshot.
- Five PR-triggered workflows associated with PR head `cf63af2e36abf26a1cf37cdd2c9c9f3635fbacab` completed successfully: Security scan (run 46147889754), Android UI test APK (46147889748), CodeQL (46147889751), Validate cloud package (46147889744), and Build Android APKs (46147889757). The commit-status endpoint returned no separate status entries; workflow-run conclusions are the evidence for these five successes.
- These results validate the PR head as it existed at that SHA. They do not validate a merge of the newer `main` commit, nor do they constitute manual browser or physical-device acceptance.

### Review-finding recheck

- Both PostgreSQL setup examples now use `sql/*`; the local-only setup creates a minimal `auth.users` compatibility table before migrations. Hosted Supabase must not receive that local bootstrap.
- Scanner start time is generated by PostgreSQL with `clock_timestamp()`, returned by `RETURNING last_started_at`, and used for both success and failure guards. The scanner lifecycle test asserts the exact returned timestamp.
- The PostgreSQL three-role migration test runs migration 024 twice against the populated database and verifies the exact three-role registry and permission grants; a separate test confirms that legacy assigned roles cause the migration to abort without deleting the assignment.
- Earlier validation statements in this document that name `080250f31e416cb18f46efa9f159407b0cd79325` or `055bc65a1adcf357ac70072c66b57366a84a374c` are historical snapshots, not the current PR head. Use the exact SHA and workflow evidence above for the latest PR-head CI state.

### Android and release boundary

At this historical snapshot, Android source reconciliation was still outstanding. Section 21 records the later synchronization with `main` and confirms that Admin operations remain web-only while requester/donor Android workflows are retained. No production deployment, migration, grant, role assignment, or Auth setting change was performed.

PR #227 remains unmerged. Keep `LIFELINK_RBAC_ENFORCEMENT_MODE=observe`; production release remains blocked on migration-ledger reconciliation, non-production migration and RBAC rehearsal, actual Render runtime-role verification, MFA recovery rehearsal, deployed scanner/notification validation, manual acceptance, independent review, and explicit production approval.

## 20. Continuation implementation and verification — 2026-11-29

### Exact repository state

- PR #227 remains open and unmerged. Requester lifecycle, Android integration, and Web Push source changes are in the branch; Android base synchronization was completed by merge commit `0f6471e88847cf2af49d679b8d51519bcee7353c`, and the current documentation/evidence snapshot is `166e9026721d30aa634ebaaf63fab2c26bb2a734`. Query the current PR head before CI or merge decisions.
- `main` remains at `5e50a80fd6220cec456437c4e9095d901901fc10`. The PR branch now has `main` as its merge base (`behind_by=0`) and the GitHub API reports `mergeable=true`, `mergeable_state=clean`. The relevant Android quality changes from that commit (AuthSessionStore, Detekt JVM target 17, Gradle Java 17 property, donor GPS test formatting, and the decomposed ActiveRequestScreen) were ported into the PR branch, with the requester edit UI integrated into the refactored screen. `.idea` metadata was preserved from `main`; the JDK 27 Gradle daemon configuration was intentionally omitted to avoid forcing a non-standard daemon JDK in CI.
- The exact latest-head CI state must be read from PR #227 before release. Earlier workflow runs in this continuation validated intermediate snapshots and were superseded by subsequent source hardening (including audit-backed repost retry mapping, current-admin delivery scoping, and revoked-subscription recovery). Do not report those intermediate results as validation of a later SHA.

### Requester lifecycle implementation

- Added owner-only `GET /v1/emergency-requests/{request_id}/editable` with the same pending/no-contact/no-response gate as edit.
- Added `PATCH /v1/emergency-requests/{request_id}`. The route locks the request row, checks the authenticated owner and active pending state, rejects any donor contact or notified/considering/confirmed/declined match, updates only editable fields, recalculates eligible matches, retains old match history, and writes a field-name-only audit event in the same transaction.
- Added `POST /v1/emergency-requests/{request_id}/repost`. Only cancelled/expired source requests are accepted. A source-linked audit event is committed atomically with the new request; retries resolve that audit mapping and return the same new request. The new request receives a random server-generated idempotency key, avoiding predictable-key preemption. A requester-scoped advisory lock, overdue-request expiry, and one-active-request check remain enforced. The original request remains terminal history.
- Android source now includes the verified `main` quality refactor plus Retrofit contracts, repository mapping, ViewModel actions, a pending-request edit dialog, a cancelled/expired history repost action, and ViewModel regression tests. Location, response deadline, contact method, and consent settings are preserved during the current edit UI; users can change blood type, units, urgency, and note.

### Administrator background notification implementation

- Added migration `025_admin_web_push_delivery.sql`: encrypted subscription records, per-subscription delivery outbox, RLS/backend-only access, and transactional triggers for inserted security alerts and RBAC findings.
- Added migration `027_admin_mfa_two_operator_recovery.sql`: a backend-only RLS-protected ledger for distinct, expiring operator approvals required before an administrator MFA recovery receipt can be accepted.
- Added AES-256-GCM subscription encryption, authenticated Admin Console subscription/inventory/revocation endpoints, an audited subscription inventory read, and a bounded asynchronous worker. The worker re-reads the current server-managed Admin allowlist before claiming deliveries, fails closed when no Admins are configured, revokes subscriptions and queued attempts for removed Admins, uses a 15-second default sweep and provider timeout, suppresses redirects, retries up to five times with bounded backoff, recovers stale claims, and revokes 404/410 endpoints.
- Added a same-origin service worker that displays generic notifications only, preloads its VAPID key/registration before the permission gesture, detects server-revoked local subscriptions, and supports safe re-registration; the Admin Console exposes active-device and per-delivery health telemetry. The Web Push library is pinned to `pywebpush==2.5.0`.
- The static Admin Web check now verifies the service-worker script, push endpoints, same-origin worker CSP, and the updated inline-script CSP hash. The RLS checker explicitly inventories both new tables as backend-only.

### Outstanding release gates

- **CI:** pending. Run backend/PostgreSQL, Admin static/CSP, RLS, Python lint/type/security, Android Detekt/Spotless/Lint/unit tests/APK build, CodeQL and secret scanning against the exact latest PR head.
- **Database:** migration 025 is source-only and not applied. Reconcile the existing live migration ledger/catalog mismatch before any deployment; rehearse migrations 021–025 in non-production.
- **Push runtime:** `LIFELINK_WEB_PUSH_ENCRYPTION_KEY`, VAPID public key, private-key PEM secret-file path, and VAPID subject are not configured or verified in Render. No real browser receipt is evidenced. Provider acceptance must not be represented as a human-read receipt.
- **Android (historical snapshot note):** no emulator/device acceptance had been performed for edit/repost at this snapshot. The later branch incorporated the `main` Android quality commit `5e50a80fd6220cec456437c4e9095d901901fc10`; this reconciliation must not be repeated.
- **Production:** no migration, privilege grant, role assignment, Auth setting change, merge, or Render deployment was performed. Keep RBAC enforcement in observe mode and production release blocked pending explicit approval.



## 20. Continuation implementation and hardening — 2026-11-29

### Requester lifecycle and Admin Web Push

The current PR source contains requester-only pending-request edit and cancelled/expired repost endpoints, Android requester repository/ViewModel/UI wiring, a fresh server-generated repost ID/idempotency key, and PostgreSQL regression coverage for ownership, donor-contact blocking, terminal state, retry identity, and active-request conflict behavior. The Admin Console contains opt-in service-worker Web Push registration, subscription revocation, and delivery-health display. The API encrypts subscription material, and migration 025 adds transactional outbox triggers for security alerts and role-policy findings.

A subsequent review identified and fixed two delivery-worker issues on the existing PR branch:

- PostgreSQL claim SQL now places `LIMIT` before `FOR UPDATE ... SKIP LOCKED`.
- Delivery is restricted to users who remain on the server-managed Admin allowlist and hold an active, non-expired `admin` role assignment. An empty allowlist fails closed; subscriptions for users removed from the allowlist or whose admin role is removed/expired are revoked, and their outstanding deliveries are terminated before another provider send.

Regression coverage was added to `lifelink_fastapi/tests/test_admin_api.py` for empty-allowlist fail-closed behavior, active-allowlist SQL filtering, stale-subscription revocation, and claim-query clause ordering.

### Validation boundary

These are source changes and committed regression tests, not a production release. Check GitHub Actions on the exact latest PR head before treating the tests as passing. Migration 025 is not applied to Supabase; the VAPID public/private key, encryption key, and monitored subject are not confirmed configured in Render; no real browser push receipt has been captured. The requester UI has not received physical-device acceptance. PR #227 remains open and unmerged; do not merge or deploy without the required approvals.


## 21. Current implementation and exact-head validation — 2026-11-29

### Repository state

- PR #227 was open and unmerged on `security/ids-ips-consolidated-completion` at this historical snapshot, source head `db05332674ccdf874f7f464299d084a15393ecd6`, base `main` at `5e50a80fd6220cec456437c4e9095d901901fc10`. The current branch head is tracked in the continuation update below.
- The branch is 498 commits ahead and 0 behind; merge base is the current `main` SHA and GitHub reports `mergeable=true`. The PR body has been rewritten to describe the actual three-role, web-only Admin product boundary and release limitations.
- All 20 historical inline review threads have been resolved after verifying the corresponding source or documentation fixes. A fresh CodeRabbit review was requested against this head; the previously submitted CodeRabbit review state remains `CHANGES_REQUESTED` until a new review is returned. Do not represent resolved threads as independent approval.

### Implemented source changes

- **Requester lifecycle:** owner-only pending-request edit is blocked after donor contact/response; cancelled/expired repost creates a fresh server-generated request ID and idempotency key, preserves terminal history, and uses locking/one-active-request constraints. Android Retrofit, repository, ViewModel, edit dialog, history repost action, and regression tests are present.
- **Admin Web Push:** same-origin service worker, opt-in browser subscription, AES-GCM encrypted subscription material, transactional alert/RBAC outbox triggers, bounded worker/retry/backoff, stale-claim recovery, current-Admin allowlist revalidation, revoked-admin/subscription cleanup, provider status telemetry, and generic privacy-safe payloads are present. The worker validates the configured PEM secret file and passes its file path to `pywebpush`, which loads the PEM through its supported file interface. Provider acceptance is not a human-read receipt.
- **Audit coverage:** retained legacy donor profile create/update now records field-name-only audit metadata atomically with the donor/capability mutation; rollback tests verify that an audit insert failure rolls back the profile write. Legacy donor presence and availability mutation routes are also explicitly covered. Historical User-Agent values are not rewritten; new writes use coarse device labels.
- **Android:** the PR branch is synchronized with the user's Android quality refactor on `main`. Admin screens/API/auth code remain removed from Android; Admin operations remain web-only. Requester and Blood Donor workflows are preserved. The Android repository contracts are split and imported correctly, Gson parse exceptions use Gson types, HTTP status values use named constants, and Spotless formatting is clean.
- **Admin static UI:** obsolete foreground-polling timer/cursor state was removed now that background Web Push is the notification path; the inline-script CSP hash was refreshed and validated.

### Exact-head CI evidence

All five GitHub Actions workflows completed successfully for `db05332674ccdf874f7f464299d084a15393ecd6`:

- Validate cloud package: run [46238096860](https://github.com/RamProjector/LifeLink/actions/runs/46238096860) — backend/PostgreSQL suite **392 passed**, 1 warning, **63.57% coverage**; backend lint/type checks; RLS inventory; Docker build/Admin static-CSP validation; Android lint, Detekt, Spotless, unit tests, and debug assemble all passed.
- Android fake-backend UI test APK: run [46238096861](https://github.com/RamProjector/LifeLink/actions/runs/46238096861) — success.
- Android debug APK: run [46238096843](https://github.com/RamProjector/LifeLink/actions/runs/46238096843) — initial attempt hit Maven Central HTTP 429 while downloading a Robolectric artifact; the failed job was retried and completed successfully, including APK artifact upload.
- CodeQL: run [46238096895](https://github.com/RamProjector/LifeLink/actions/runs/46238096895) — Python and Java/Kotlin analyses succeeded.
- Security scan/Gitleaks: run [46238097194](https://github.com/RamProjector/LifeLink/actions/runs/46238097194) — success.

The exact-head validation is now green. This is automated source/CI evidence, not a production deployment or manual browser/device acceptance.

### Remaining release gates (not code-completion claims)

- **Supabase:** the last read-only snapshot (2026-11-28) reported only migrations 007 and 020 in the ledger, existing schema objects ahead of that ledger, seven legacy role definitions, and zero user-role assignments. This continuation performed no production DDL, migration, grant, role assignment, or Auth setting change. Migrations 021–027 remain source-only and must be reconciled/rehearsed in a non-production database before rollout; do not replay against production blindly.
- **RBAC:** keep `LIFELINK_RBAC_ENFORCEMENT_MODE=observe` until the migration history, admin assignment provisioning, exact route permission matrix, and non-production enforcement rehearsal are complete.
- **Render/Web Push:** the VAPID public key, private-key secret file path, encryption key, subject, actual API runtime database identity, and background worker behavior have not been verified in the deployed Render environment. No actual browser push receipt is evidenced.
- **Recovery and acceptance:** MFA backup/recovery rehearsal, live scanner lifecycle verification, browser acceptance, Android emulator/physical-device acceptance, and donor/requester multi-account live acceptance remain outstanding.
- **Review and rollout:** all 20 inline threads are resolved, but a fresh independent CodeRabbit review/approval is still pending. PR #227 must remain unmerged until that review, non-production rehearsals, manual acceptance, and explicit production merge/deployment approval are complete. No merge or deployment was performed.


## 22. 2026-11-29 review-driven continuation

Current source branch: `security/ids-ips-consolidated-completion`  
Current source head at the time of this note: `d39c52929fc6c34469c470254351049e8daa00ad`  
Existing pull request: #227 (no additional PR created)

The continuation addresses review findings across the PostgreSQL API, audit contract, Web Push delivery, Admin Console browser lifecycle, and Android requester lifecycle:

- Web Push now checks optional-feature configuration before accessing outbox tables, passes the configured PEM file path to `pywebpush`, recovers stale claims at the retry ceiling, rechecks subscription ownership under row locks immediately before each send, and terminates queued deliveries when an endpoint returns 410.
- Admin Console subscription registration sends only the accepted endpoint/key fields; stale inventory responses are ignored after sign-out/MFA cancellation; revocation is best-effort and no longer blocks sign-out; notification clicks navigate to the actual Alerts view.
- Audit classification keeps read-only saved-message views out of ADD events and request audit records reuse the middleware correlation ID.
- Request edit/repost handling returns validation conflicts for deadlines that expire during lock waits. Stored edit payloads use a response model that permits reading expired deadlines, while the route rechecks edit eligibility before returning.
- Android preserves location facility labels without a recognized facility ID, binds edit drafts to their original request, routes writes through account-owned coordination, resets request-specific contact state after repost, and restarts polling for the new active request.

Verification status: the security scan passed for the source head immediately preceding this note; the latest exact-head backend, Android, and CodeQL runs are in progress or awaiting a final run after the latest formatting/test corrections. Do not treat this note as a release approval. Production migration reconciliation, Render secret configuration, live browser push receipt, and emulator/physical-device acceptance remain outstanding.


## 23. Current continuation verification and live-environment boundary — 2026-11-29

This section supersedes the current-head, CI, and review-status statements in sections 19–22. Earlier sections remain historical records; their exact SHA values and workflow outcomes must not be treated as evidence for this current source head.

### Exact repository and CI state

- Repository: `RamProjector/LifeLink`
- Branch: `security/ids-ips-consolidated-completion`
- Existing PR: [#227](https://github.com/RamProjector/LifeLink/pull/227), still open and unmerged.
- Exact PR head: `17e61befbaeee2dc0d5d0a49b97b7997740089d4`
- Base: `main` at `5e50a80fd6220cec456437c4e9095d901901fc10`.
- GitHub reports `mergeable=true`, `mergeable_state=clean`; all 47 inline review threads are resolved. Resolved threads are not independent reviewer approval.
- All five workflows attached to the exact head completed successfully:
  - Validate cloud package — [run 46243267513](https://github.com/RamProjector/LifeLink/actions/runs/46243267513); backend/PostgreSQL tests **399 passed**, one warning, **63.95% coverage**; backend lint, Dockerfile, and Android quality job passed.
  - Android UI test APK (fake backend) — [run 46243267462](https://github.com/RamProjector/LifeLink/actions/runs/46243267462) — passed.
  - Build Android APKs — [run 46243267458](https://github.com/RamProjector/LifeLink/actions/runs/46243267458) — passed.
  - CodeQL — [run 46243267426](https://github.com/RamProjector/LifeLink/actions/runs/46243267426) — passed.
  - Security scan — [run 46243267440](https://github.com/RamProjector/LifeLink/actions/runs/46243267440) — passed.

### Fresh read-only Supabase inspection

The connected LifeLink project `nphbhlxnujmylhubzmne` is the production project. Read-only inspection on 2026-11-29 reconfirmed:

- Migration ledger contains only `007_donor_map_chat_contact_sharing` and `020_rbac_role_permission_registry`.
- Seven role definitions, 19 permission definitions, 19 role-permission mappings, and zero user-role assignments remain.
- The two Web Push outbox/subscription tables from migration 025 are absent.
- No Supabase preview branches exist for this project.
- The existing schema and migration ledger remain inconsistent; the presence of individual legacy tables is not proof that their migrations were recorded or safely replayable.

No migration, DDL, grant, role assignment, Auth setting, or production data change was performed. A non-production Supabase branch was not created because branch creation may incur cost and requires explicit cost/workspace approval. Do not run migrations 021–027 against this production project to force the ledger into alignment.

### Source completion versus production acceptance

The current source implements the requester pending-edit/repost flows, Admin Web Push outbox and delivery worker, audit normalization/correlation fixes, and Android requester integration. The exact-head automated checks above passed. Remaining release gates are still environmental/manual:

- Create or designate an approved non-production Supabase environment and reconcile/rehearse migrations 021–027 against a database snapshot, including the existing legacy role registry.
- Identify the deployed Render API's effective database role and verify least-privilege grants without exposing secrets.
- Configure and verify the Web Push VAPID PEM file, encryption key, subject, and worker in non-production; capture a real browser provider-delivery receipt.
- Rehearse MFA recovery and administrator continuity with authorized test accounts.
- Verify scanner health and requester/donor/admin workflows in deployed non-production, then complete browser and Android emulator/physical-device acceptance.
- Obtain fresh independent review/approval and explicit production rollout authorization.

Keep `LIFELINK_RBAC_ENFORCEMENT_MODE=observe`. PR #227 remains unmerged. No production deployment or merge is authorized by this verification.


## 24. Superseding exact-head CI and review snapshot — 2026-11-29

This section supersedes prior current-head and CI claims in sections 19–23. Older SHA values and workflow results remain historical only.

- Verified branch head: `48681287cc598ccda6871899de25c86f6466e330`.
- PR #227 remains open, unmerged, and GitHub currently reports `mergeable=true`, `mergeable_state=clean`.
- All five workflows attached to this exact head completed successfully:
  - Validate cloud package — run [46245110749](https://github.com/RamProjector/LifeLink/actions/runs/46245110749): backend/PostgreSQL **401 passed**, one warning, **63.95% coverage**; backend lint, Android quality job, and Dockerfile validation passed.
  - Android fake-backend UI test APK — run [46245110753](https://github.com/RamProjector/LifeLink/actions/runs/46245110753): success.
  - CodeQL — run [46245110743](https://github.com/RamProjector/LifeLink/actions/runs/46245110743): Python and Java/Kotlin success.
  - Android APK build — run [46245110792](https://github.com/RamProjector/LifeLink/actions/runs/46245110792): debug APK validation/build success.
  - Security scan/Gitleaks — run [46245110813](https://github.com/RamProjector/LifeLink/actions/runs/46245110813): success.
- The latest PR review query still contains historical CodeRabbit `CHANGES_REQUESTED` submissions, including the 27-comment review. Current source inspection confirms several findings have since been addressed (including availability no-op audit suppression, request-scoped correlation reuse, Android edit-target binding/contact-state reset/poll restart, and Web Push revocation cleanup). A new independent approval is not present. Resolved review threads, where confirmed, do not erase the historical review state or substitute for an approval.
- No production migration, schema reconciliation, grant, RBAC assignment, Auth setting change, deployment, merge, or live notification receipt was performed by this CI refresh.

### Remaining release blockers

The connected production Supabase migration ledger still records only 007 and 020 while schema objects from later migrations exist; migrations 021–027 must not be blindly replayed. Seven legacy role definitions and zero user-role assignments remain; keep RBAC enforcement in `observe`. The deployed Render API database identity and least-privilege grants remain unverified. Migration 025, Web Push VAPID/encryption configuration, and real browser provider receipt remain unverified. MFA recovery rehearsal, deployed scanner lifecycle observation, and manual requester/donor/admin browser plus Android emulator/physical-device acceptance remain outstanding. Obtain fresh independent review and explicit rollout authorization before merge/deployment.

**Disposition:** exact-head automated CI is green; source/CI completion is not production or manual-acceptance completion. Keep PR #227 open and unmerged.

## 25. Superseding exact-head CI snapshot — 2026-11-29

This section supersedes the prior current-head SHA and CI snapshot in section 24. Earlier revisions and workflow runs remain historical evidence only.

- Verified implementation branch head: `35bb22a1467b2c3b0c5be580254dd03864a965ad`.
- PR [#227](https://github.com/RamProjector/LifeLink/pull/227) remains open and unmerged, targeting `main`. GitHub reports `mergeable=true` and `mergeable_state=clean`; 66 files are included.
- All five GitHub Actions workflows attached to this exact head completed successfully:
  - Validate cloud package — [run 46252494825](https://github.com/RamProjector/LifeLink/actions/runs/46252494825): Android quality, Docker build, backend lint, and backend/PostgreSQL jobs all passed.
  - Android fake-backend UI test APK — [run 46252494810](https://github.com/RamProjector/LifeLink/actions/runs/46252494810): passed.
  - CodeQL — [run 46252494764](https://github.com/RamProjector/LifeLink/actions/runs/46252494764): Python and Java/Kotlin analyses passed.
  - Android APK build — [run 46252494754](https://github.com/RamProjector/LifeLink/actions/runs/46252494754): passed.
  - Security scan/Gitleaks — [run 46252494740](https://github.com/RamProjector/LifeLink/actions/runs/46252494740): passed.
- The five runs are completed with success conclusions, and all eight constituent jobs across the workflows completed successfully with no failed steps.
- The PR has 47 inline review threads; all 47 are resolved. The historical CodeRabbit review submission on an earlier commit remains `CHANGES_REQUESTED`; a resolved thread is not the same as a new independent approval. The current head has not been independently approved in the review list checked for this snapshot.
- This verification performed no production migration, schema reconciliation, privilege grant, RBAC assignment, Auth setting change, deployment, merge, or real provider-delivery test.

### Remaining release blockers

The production Supabase migration ledger/schema mismatch remains unresolved; do not blindly replay migrations 021–027. The registry still has legacy role definitions and zero user-role assignments, so RBAC enforcement must remain `observe`. Render's deployed API database identity and least-privilege grants remain unverified. Production migration 025, Web Push VAPID/encryption configuration, and a real browser provider receipt remain unverified. MFA recovery rehearsal, deployed scanner lifecycle observation, and manual requester/donor/Admin browser plus Android emulator/physical-device acceptance remain outstanding. Obtain a fresh independent review and explicit rollout authorization before merge or deployment.

**Disposition:** automated source validation is green on the exact current PR head, and all inline review threads are resolved. This does not establish production deployment, live integration, manual acceptance, or release approval. Keep PR #227 open and unmerged.


## 9. PostgreSQL migration rehearsal and exact-head CI — 2026-11-29

**Verified branch head:** `9d711ccbc9ba8699984fb6a21dbdeeb2163a1ab5`  
**PR:** [#227](https://github.com/RamProjector/LifeLink/pull/227) (open; not merged)

A disposable PostgreSQL integration fixture was added at `lifelink_fastapi/tests/test_security_migrations_postgres.py`. It starts an isolated PostgreSQL server through `pgserver`, creates synthetic Supabase-like roles and a minimal synthetic `auth.users` table, and never connects to the hosted Supabase project. It applies migrations 021–027 twice, then checks the three-role registry, legacy audit-envelope backfill, RLS and client-role denial, service-role grants, alert/finding push enqueue triggers, and two-operator MFA recovery approval constraints. A separate scenario confirms migration 024 refuses to remove an assigned legacy role and rolls back without losing that assignment.

The rehearsal exposed a real backfill defect in migration 026: migration 017 had already populated the new non-null `actions` column with `OTHER`, so a later `COALESCE` did not classify legacy action strings. Migration 026 now reclassifies NULL or placeholder `OTHER` values from the original action while preserving explicit classifications. The fixture also verifies this using legacy rows seeded before migration 017. A follow-up test-only correction explicitly casts a catalog-query parameter to text to avoid PostgreSQL's ambiguous-parameter error.

All five required workflow runs for the exact head above completed successfully:

| Workflow | Run | Result |
|---|---:|---|
| Validate cloud package (Android quality, backend, backend lint, Dockerfile) | [46256057793](https://github.com/RamProjector/LifeLink/actions/runs/46256057793) | Passed |
| Build Android APKs | [46256057784](https://github.com/RamProjector/LifeLink/actions/runs/46256057784) | Passed |
| Security scan | [46256057822](https://github.com/RamProjector/LifeLink/actions/runs/46256057822) | Passed |
| CodeQL | [46256057804](https://github.com/RamProjector/LifeLink/actions/runs/46256057804) | Passed |
| Android UI test APK (fake backend) | [46256057794](https://github.com/RamProjector/LifeLink/actions/runs/46256057794) | Passed |

The backend job reported **408 passed**, one upstream Starlette/AnyIO deprecation warning, and **64.38% coverage** (above the configured 60% threshold). Its PostgreSQL migration integration test ran as part of that suite. RLS-decision validation reported 27 tables, all explicitly documented as backend-only, with no unaccounted tables. The security scan and CodeQL completed successfully.

This is a successful clean-room migration rehearsal, not proof that the hosted production schema matches the migration assumptions. The fixture does not reproduce the full production data/schema drift, and it does not substitute for a verified pre-change backup, a production drift rehearsal, or an approved rollout.

### Current correction to older recovery-runbook text

The two-operator approval control is now application-enforced by migration 027 and the AAL2-protected backend recovery workflow. The recovery approval ledger requires two distinct operator identities, binds approvals to a target and incident-ticket reference, expires approvals, prevents self-approval and duplicate operator/ticket approvals, and consumes approvals transactionally when the recovery receipt is recorded. Older paragraphs in the original runbook describing this as documentation-only or saying the endpoint does not enforce two-person approval are superseded by the implementation and migration 027. External identity proof and independent incident-ticket verification remain out-of-band operational duties; the application does not claim to verify an external ticketing system.

### Remaining production/release gates

- Obtain and verify a full pre-migration logical database backup through a secure channel. No backup was created by this CI run.
- Reconcile the hosted schema and migration ledger before applying any migration; do not blindly replay 021–027 against the drifted project.
- Rehearse the exact migration plan against a sanitized production-shape clone, including the legacy role definitions and audit-event data shape.
- Verify the actual Render runtime database identity and least-privilege Auth-schema access without exposing connection secrets.
- Verify VAPID configuration, worker execution, provider receipts, and scanner health in non-production.
- Exercise the operator recovery process with authorized test identities and validate the external ticket/identity-proof controls.
- Complete manual browser, Android emulator/physical-device, and cross-account acceptance; obtain fresh independent review.
- Keep RBAC enforcement in `observe` until administrator assignments are provisioned and verified. No production migration, deployment, or merge is authorized by this CI result.

**Exact-head CI status is green. Production release status remains blocked.**


## 26. Superseding exact-head validation — 2026-11-29

This section supersedes earlier current-head and automated-validation claims. Earlier snapshots remain historical only.

- Repository: `RamProjector/LifeLink`
- Branch: `security/ids-ips-consolidated-completion`
- Exact head: `88fd433660fad5d93f2a751db24f39381404db69`
- PR [#227](https://github.com/RamProjector/LifeLink/pull/227) remains open and unmerged. GitHub reports `mergeable=true` and `mergeable_state=clean`; the PR currently contains 68 changed files and 647 commits ahead of the recorded `main` base.
- All 11 check runs attached to the exact head are completed. Ten succeeded; the CodeRabbit check is `skipped` (not a successful independent review):
  - Validate cloud package — [run 46261537614](https://github.com/RamProjector/LifeLink/actions/runs/46261537614): backend/PostgreSQL **411 passed**, **64.51% coverage**; Android quality, backend lint, and Dockerfile jobs passed.
  - Android APK build — [run 46261537546](https://github.com/RamProjector/LifeLink/actions/runs/46261537546): passed.
  - CodeQL — [run 46261537649](https://github.com/RamProjector/LifeLink/actions/runs/46261537649): Python and Java/Kotlin analyses passed.
  - Android fake-backend UI APK — [run 46261537576](https://github.com/RamProjector/LifeLink/actions/runs/46261537576): passed.
  - Gitleaks secret scanning — exact-head check run: passed.
  - CodeRabbit — exact-head check run: skipped; a fresh independent approval is not present. Historical `CHANGES_REQUESTED` reviews remain part of the PR review history.
- No production migration, schema reconciliation, privilege grant, RBAC assignment, Auth setting change, deployment, merge, or live push-delivery test was performed.

### Remaining release blockers

- Obtain and verify a full pre-migration production logical backup through a secure channel; no verified backup is currently evidenced.
- Reconcile the hosted Supabase schema with its migration ledger and rehearse the exact migration plan against an approved non-production production-shape clone. Do not blindly replay migrations 021–028 against production.
- Verify the deployed Render API database identity and least-privilege grants without exposing secrets.
- Verify Web Push VAPID/encryption configuration, worker execution, and real provider receipts in non-production.
- Rehearse MFA recovery with authorized test identities; verify scanner lifecycle and complete browser, Android emulator/physical-device, and cross-account acceptance.
- Obtain fresh independent review/approval. Resolved inline threads and green CI do not replace approval.
- Keep `LIFELINK_RBAC_ENFORCEMENT_MODE=observe` until role assignments and the enforcement rehearsal are complete.

**Disposition:** automated source validation is green on this exact head, and GitHub reports the PR mergeable/clean. Production release remains blocked. Keep PR #227 open and unmerged pending the gates above and explicit rollout authorization.


## 27. Superseding CI and production catalog reconciliation — 2026-11-29

This section supersedes earlier current-head CI snapshots and records a fresh read-only Supabase catalog inspection. No production writes were issued.

### Exact-head CI and review state

- Branch: `security/ids-ips-consolidated-completion`
- Exact head: `a379d95dc31818dc531307ad16a036c71a98b653`
- PR [#227](https://github.com/RamProjector/LifeLink/pull/227) is open, unmerged, and GitHub reports `mergeable=true`, `mergeable_state=clean`.
- All 11 exact-head check runs are completed: 10 successful and CodeRabbit skipped. Successful workflows/jobs include backend/PostgreSQL (411 passed, 64.51% coverage), backend lint, Dockerfile, Android quality/debug APK, fake-backend Android UI APK, Python CodeQL, Java/Kotlin CodeQL, and Gitleaks.
  - [Validate cloud package run 46264604216](https://github.com/RamProjector/LifeLink/actions/runs/46264604216)
  - [CodeQL run 46264604256](https://github.com/RamProjector/LifeLink/actions/runs/46264604256)
  - [Android APK run 46264604277](https://github.com/RamProjector/LifeLink/actions/runs/46264604277)
  - [Fake-backend UI APK run 46264604266](https://github.com/RamProjector/LifeLink/actions/runs/46264604266)
  - [Gitleaks run 46264604279](https://github.com/RamProjector/LifeLink/actions/runs/46264604279)
- GitHub currently reports 67/67 inline review threads resolved and zero active threads. This does not erase the historical `CHANGES_REQUESTED` review submissions. A fresh independent approval is still absent.

### Supabase production catalog snapshot (read-only)

Observed against project `nphbhlxnujmylhubzmne` on 2026-11-29 at approximately 13:11 UTC. Project status was `ACTIVE_HEALTHY`, PostgreSQL 17.6. The SQL inspection connection identified itself as `postgres`; this is the inspection connection, **not evidence of the Render API runtime identity**.

Migration ledger contains only:

- `20260929040902` — `007_donor_map_chat_contact_sharing`
- `20261125234130` — `020_rbac_role_permission_registry`

The catalog is not equivalent to a clean database at migration 020. Selected expected objects were mixed:

| Migration/object | Read-only observation |
|---|---|
| 021 `lifelink_role_security_findings` | Present |
| 022 `lifelink_security_scanner_runs` | Absent |
| 023 `ix_lifelink_user_roles_assigned_by` | Absent |
| 020/024 base registry `lifelink_roles`, `lifelink_permissions`, `lifelink_role_permissions` | Present |
| 025 `lifelink_admin_push_subscriptions` | Absent |
| 025 `lifelink_admin_notification_deliveries` | Absent |
| 027 `lifelink_admin_mfa_recovery_approvals` | Absent |
| 028 dedicated permission | Not yet verified independently; migration ledger does not record 028 |

Current legacy registry counts: 7 role definitions, 19 permission definitions, 19 role-permission mappings, and 0 user-role assignments. Other sampled counts: 394 audit events, 26 user-session rows, and 0 security-alert rows. These counts do not prove that a migration is safe to apply: migration 024 rewrites role definitions and permission mappings, while later migrations add tables, triggers, grants, and permissions. The seven current role keys are `auditor` (3 mapped permissions), `donor` (0), `operations_admin` (5), `requester` (0), `security_admin` (6), `super_admin` (0), and `user_admin` (5); each currently has zero assigned users. The migration-028 permission key `security.mfa.recovery.approve` is absent from the live permission registry.

Supabase advisors at the same observation time reported 18 RLS-enabled tables without policies (INFO; backend-only tables require explicit access-model review), leaked-password protection disabled (WARN), 1 unindexed foreign key, 12 auth RLS init-plan warnings, 37 unused-index notices, and no health lints. No advisor remediation was applied.

### Required next migration-preparation work

- Treat this as migration drift, not as a missing-ledger-only problem. Build a per-migration preflight from exact catalog definitions, constraints, indexes, triggers, grants, RLS state, functions, and seed rows. Do not replay 021–028 as a batch.
- In particular, reconcile migration 021's existing findings table, the absent 022 scanner table and 023 index, the 024 role normalization and its permission-map changes, the absent 025 push tables/triggers, the absent 027 recovery ledger, and the 028 permission mapping.
- Obtain a verified full logical backup and a secure restore test before any DDL. No backup artifact or restore rehearsal is evidenced here.
- Verify Render runtime DB identity separately; the inspection connection's `postgres` identity cannot establish application least privilege.

**Disposition:** exact-head CI is green and all inline threads are resolved, but the live schema is demonstrably mixed relative to the migration sequence. Production migration, merge, and deployment remain blocked pending backup, catalog reconciliation, non-production rehearsal, independent review, manual acceptance, and explicit authorization.


## 28. Render runtime and RBAC catalog reconciliation — 2026-11-29

This section records read-only inspection of the explicitly selected Render workspace and a follow-up read-only Supabase catalog check. No Render settings, environment variables, deployments, database objects, grants, assignments, or production data were changed.

### Render service state

- **LifeLink-API** is a Python web service in Singapore, configured from repository `RamProjector/LifeLink`, branch `main`, root directory `lifelink_fastapi/`, start command `uvicorn app.main_postgres:app --host 0.0.0.0 --port $PORT`, and health path `/health`.
- Its latest live deploy at inspection time was commit `3205ed4eb9eba307eeb94ab7aa8d420d83376e0a` (November 27, 2026), with a successful deploy event. Render reports the service as not suspended.
- **LifeLink-Admin-Console** is a static site from the same repository and `main`, publishing `admin-web` with build command `true`. Its latest live deploy was commit `5e50a80fd6220cec456437c4e9095d901901fc10` (November 29, 2026), and the build/deploy events succeeded.
- Both services have automatic deploy on commits to `main`. No deployment was triggered during this inspection. No Render-managed PostgreSQL instance exists in the selected workspace.
- The available Render read-only service APIs do not expose environment-variable names or values. Therefore the actual PostgreSQL login role used by LifeLink-API remains **unverified**. The Supabase SQL inspection role `postgres` is not evidence of the Render runtime identity.

### Historical RBAC route failure and current schema

- Render application logs contain a November 25, 2026 23:10:49 UTC failure on `GET /v1/admin/security/alerts`, in `admin_security_alerts`, with PostgreSQL `UndefinedTableError: relation "lifelink_user_roles" does not exist`.
- The hosted migration ledger records migration `20261125234130` (`020_rbac_role_permission_registry`) at 23:41:30 UTC on the same date. That migration creates `lifelink_user_roles`. The table is present in the current catalog. The timing is consistent with the route failure occurring before migration 020 was applied; it does not establish a current missing-table defect.
- A read-only request-log query for HTTP 5xx responses returned no matching records for November 22–29. Render logs also show successful `/health` checks on November 28. These observations do not replace an authenticated live acceptance test of the admin security-alert route.
- Current catalog counts for the RBAC registry are 7 role definitions, 19 role-permission mappings, and 0 user-role assignments.
- `lifelink_roles`, `lifelink_role_permissions`, and `lifelink_user_roles` currently have RLS enabled and no policies. This matches the repository's documented backend-only model, which requires access through FastAPI and denies direct client-role access.
- Current table grants list only `postgres` and `service_role`; `anon` and `authenticated` are not listed. The `service_role` grants include DELETE and TRUNCATE as well as read/write privileges. This is a broad trusted-backend grant, not proof that the Render process uses that role. Do not reduce or alter grants until the actual runtime identity and every required backend operation have been verified.

### Updated release-gate disposition

- The November 25 missing-table incident is historically explained by the migration 020 timeline and the table is present now. Keep the event in the incident evidence; do not recreate the table or replay migration 020.
- Render API runtime DB identity and least-privilege posture remain unverified. Confirm them through an approved, secret-safe runtime diagnostic or controlled non-production connection test; never expose database credentials in chat or logs.
- The admin security-alert endpoint still requires authenticated end-to-end acceptance. A healthy `/health` endpoint is insufficient.
- Production migrations 021–028, backup/restore rehearsal, RBAC assignment/enforcement, Web Push provider verification, MFA recovery rehearsal, manual browser/Android acceptance, and fresh independent review remain outstanding as stated above.

**Disposition:** Render service configuration and deployment state were inspected read-only. No production changes were made. Keep PR #227 open and unmerged pending the existing release gates and explicit rollout authorization.



## 29. Render API database-query incident follow-up — 2026-11-29

Read-only Render application-log inspection found a historical production failure mode for the administrator security-alert endpoint after the migration-020 missing-relation incident. The deployment timeline and source history now identify the corrective release.

### Observed failure and resolution

- On November 26, 2026 at approximately 08:14:34, 09:22:01, 09:23:12, and 09:50:11 UTC, Render logged failures for `GET /v1/admin/security/alerts`.
- The application emitted `Database failure on APIRoute(path='/v1/admin/security/alerts', name='admin_security_alerts', methods=['GET'])`.
- The database exception was `asyncpg.exceptions.AmbiguousParameterError: could not determine data type of parameter $1`, wrapped by SQLAlchemy as `ProgrammingError`.
- The traceback's `admin_api.py` line 439 corresponds to the nullable status-filter query in the pre-fix implementation.
- Render deployment history shows that commit `a9ef63b01f3699e8e3665b2260a91e01b12f03de` (PR #211, “fix(admin): repair security alert retrieval and polish Security Center”) began deploying at 10:15:22 UTC and became live at 10:16:43 UTC on November 26—after all four observed failures.
- The corrective commit explicitly casts the nullable `:status` parameter to varchar in both the null check and equality comparison. Its test `test_security_alert_query_explicitly_types_nullable_status_filter` covers both `None` and `"open"`.
- The currently live API deploy is newer still: commit `3205ed4eb9eba307eeb94ab7aa8d420d83376e0a`, deployed November 27. Its `admin_security_alerts` query explicitly casts both nullable `:status` and `:correlation_id` filters. The later PR #227 branch retains those explicit casts and adds a parameterized query-contract test for both filters.
- Therefore, the November 26 ambiguous-parameter incident is **historically resolved in deployed code**. It must not be described as a current confirmed defect or used to justify an unverified production patch.

### Remaining verification limits

- A read-only Render request-log filter for this route returned no matching request records in the queried November 25–29 window. This is not proof of endpoint health.
- A subsequent attempt to retrieve additional recent Render logs returned HTTP 503 from the log service (`log retrieval is currently unavailable`). Current authenticated endpoint behavior could not be independently confirmed in this inspection.
- The source/runtime line discrepancy is explained by deployment chronology: the historical trace is from the pre-fix code deployed before 10:16:43 UTC on November 26, not from the currently live November 27 source.
- Complete authenticated AAL2 acceptance for the current live endpoint remains required before release.

**Disposition:** The nullable status-filter production incident has an identified fix, regression test, and successful later deployment. Keep the current authenticated end-to-end acceptance gate open until it is executed in a controlled test session. No production endpoint was invoked with credentials, no production database was changed, and no Render configuration or deployment was changed during this investigation.


## 30. Exact-head validation and review-state refresh — 2026-11-30

This section supersedes older branch-head CI snapshots in this document. It records the current PR head and the exact workflow evidence inspected on November 30. It does not supersede or clear any production-readiness gate.

### Exact source and pull-request state

- PR [#227](https://github.com/RamProjector/LifeLink/pull/227) targets `main` from `security/ids-ips-consolidated-completion`.
- Exact PR head: `cc7ce431ee37cfcb418de83ac05e3365abecbc6a`.
- PR remains open and unmerged; GitHub reports `mergeable=true`. The PR contains 85 changed files.
- The latest review-thread inspection returned 67 historical inline threads, with **zero unresolved threads**. This is not independent approval: the recorded review submissions still include historical CodeRabbit `CHANGES_REQUESTED` states, and no independent human approval for this exact head was evidenced.
- The PR description was revised to the repository template, with concise summary, completed self-review checklist, explicit migration rollback implications, versionCode/cleartext explanations, and manual-evidence limitations.

### Exact-head automated validation

All six workflow runs associated with this exact SHA completed successfully:

| Workflow | Run | Result |
|---|---:|---|
| Validate cloud package | [46412554616](https://github.com/RamProjector/LifeLink/actions/runs/46412554616) | Passed: backend lint, backend, Dockerfile, Android jobs |
| Build Android APKs | [46412554561](https://github.com/RamProjector/LifeLink/actions/runs/46412554561) | Passed |
| Android UI test APK (fake backend) | [46412554565](https://github.com/RamProjector/LifeLink/actions/runs/46412554565) | Passed |
| CodeQL | [46412554570](https://github.com/RamProjector/LifeLink/actions/runs/46412554570) | Python and Java/Kotlin passed |
| Security scan | [46412555133](https://github.com/RamProjector/LifeLink/actions/runs/46412555133) | Gitleaks passed |
| Isolated PostgreSQL migration rehearsal | [46412554935](https://github.com/RamProjector/LifeLink/actions/runs/46412554935) | Passed |

The cloud-package backend suite reports **444 passed, 1 skipped, 1 warning**, with **64.64% total coverage**. The isolated PostgreSQL migration/preflight suite reports **32 passed**. The Android debug APK and fake-backend UI APK builds both completed successfully. The Android build emitted existing deprecation warnings; they did not fail the jobs.

### Production and acceptance gates — still open

- The last documented Supabase catalog inspection is dated November 29, 2026. It observed a mixed schema/migration-ledger state and zero user-role assignments. This is a historical read-only snapshot, not a fresh November 30 inspection and not permission to mutate production.
- No verified full production backup and restore rehearsal is evidenced. The backup utility's synthetic disposable-database test is not a production backup.
- The actual Render API database login role and its least-privilege access remain unverified. The SQL inspection role must not be assumed to be the application runtime role.
- Production migration reconciliation for 021–028, including migration 024's role-registry effects, remains open. Do not replay the sequence blindly.
- RBAC must remain in `observe` until approved administrator assignments and non-production enforcement tests are complete.
- Migration 025 Web Push tables, VAPID/private-key/encryption configuration, worker execution, and a real browser provider receipt remain unverified in a controlled non-production environment.
- Two-operator MFA recovery rehearsal with authorized identities, deployed scanner observation, authenticated AAL2 Admin acceptance, and manual requester/donor/admin browser and Android emulator/physical-device acceptance remain outstanding.
- Independent review/approval and explicit production rollout authorization remain outstanding.

**Disposition:** The exact-head automated source checks are green. Production readiness is not established. Keep PR #227 open and unmerged; do not deploy, apply production migrations, change Auth settings, alter grants/assignments, or trigger a production rollout without the required independent review, verified backup, non-production rehearsal, manual acceptance, and explicit authorization.

## Current source continuation — migration 030 RLS boundary

Migration 030 enables RLS on the existing session registry and IDS/IPS security-alert table, revokes direct table privileges from PUBLIC/anon/authenticated on those tables, and explicitly revokes client-role grants from the backend-only RBAC role/permission registry. The startup schema verifier now requires RLS on audit events, the role/permission registry, role findings, sessions, alerts, scanner health, Web Push subscription/outbox tables, MFA recovery approvals, and temporary security restrictions.

This is a new source migration only. The connected production migration ledger/catalog mismatch remains unresolved; do not apply migration 030 or replay earlier migrations against production until a sanitized schema/grant reconciliation and non-production rehearsal are approved. The effective Render database identity and its least-privilege grants remain unverified.


## 2026-12-01 source continuation — policy visibility and session-scope clarity

PR #227 now includes a protected, audited IDS policy-read endpoint and Admin Security Center table for the effective IDS-03–IDS-12 threshold, window, severity, response, and cooldown configuration. The API returns bounded effective values only; it does not disclose raw environment settings or permit client-side policy edits. The Admin Console also has an open-alert navigation count with session-aware polling, including stop/restart behavior around MFA management, and the User sessions page explicitly distinguishes API-observed sessions from the complete Supabase Auth session inventory.

The IDS-03/IDS-04 policy severity metadata was aligned with the detector definitions. IDS-10 and IDS-11 remain alert-only for shared-network safety.

**Source implementation snapshot referenced by this note:** `7bf511e00a4af38192643a4fe0db1058f41fb3f3`. This release-gate documentation update itself advances the branch; query GitHub for the current PR head before any release decision.

No tests or CI were run during this continuation. These changes are source-only and do not establish deployment, schema, runtime, provider, backup, manual acceptance, or independent-review readiness. PR #227 remains open and unmerged; do not apply production migrations, change production configuration, deploy, or merge without the existing release approvals.


## 31. 2026-12-01 continuation — source additions and current validation boundary

- Added exact session-ID and observed peer-IP filters to the Admin audit history. The API applies them to both the result page and filtered total, and keeps the filters behind `audit.read`.
- Added source session IDs to the unified incident timeline when the originating event has one, with an exact session filter. Events without a session origin remain unassociated.
- Ported the secure account-profile work from stale draft PR #203 into the consolidated branch: two-step email change, same-account callback binding, authenticated current-password revalidation, compare-and-replace of the encrypted Android session, account-scoped write coordination, and Profile UI controls. Phone OTP remains unavailable until an SMS provider is configured.
- Made migration 027's optional Supabase role revokes/grant conditional so the documented plain-PostgreSQL development migration loop does not fail when `anon`, `authenticated`, or `service_role` roles are absent. The grant is still applied when `service_role` exists.
- Updated the package inventory through migration 031 and documented account-profile behavior and provider boundaries.

### Validation boundary

The Android CodeQL build on the earlier head `f38d7e6d5468bf69e7505b19a99cc7508400a465` exposed callback-signature wiring errors introduced while porting the Profile controls. Those errors were corrected in the current source by keeping default callbacks on `LifeLinkShell` and passing required callbacks through `SettingsContent`. The later workflow on `44968fda42c4da0620eb20a8b32d3bfb9ec5447f` passed the Dockerfile/static Admin check and backend lint; its backend and Android jobs were cancelled before completion, and it predates the final callback-signature correction. The current exact head `0d54d7e1cc6495322bf5a9faa264d1eeb85ad7a0` has not yet received a complete exact-head CI run. No tests were manually executed.

The branch remains source-only. Do not claim production schema reconciliation, verified database backup/restore, Render database-role readiness, Web Push provider delivery, SMTP/SMS configuration, live MFA recovery, or browser/device acceptance. Keep PR #227 open and unmerged until exact-head CI, fresh independent review, non-production rehearsals, manual acceptance, backup/restore evidence, and explicit rollout authorization are complete.

## 32. Mobile FCM outcome coverage expansion — 2026-12-01

The durable FCM outcome ledger is now wired through one shared send/cleanup/persist helper for all five currently implemented Android notification event types: requester contact selection, donor response, exact-location sharing, conversation message, and explicit contact sharing. The helper records per-recipient outcomes, compare-and-clears only the exact registration token rejected with Firebase `UNREGISTERED`, and keeps provider/ledger failures from becoming notification content or leaking device credentials. Stable event keys are used for each event; keys exceeding the 160-character storage contract are reduced to SHA-256 digests before persistence.

The regression suite now includes coverage for the five-event allowlist, shared send/cleanup/persist ordering, oversized event-key hashing, and non-fatal rollback when invalid-token cleanup encounters a database failure, in addition to the existing privacy and failure cases. These tests were added but have **not** been executed in this continuation. No new exact-head CI result is claimed.

Migration 033 remains unapplied to production. This work does not add email delivery, notification retries, Android display/receipt confirmation, or coverage for future notification types. The Admin Security Center reports aggregate outcomes only. Existing production schema reconciliation, backup/restore, Render runtime-role verification, RBAC provisioning/enforcement rehearsal, Web Push receipt, MFA recovery, deployed scanner, manual browser/device acceptance, and independent approval gates remain open. PR #227 remains open and unmerged.
### Android FCM privacy and deduplication continuation — 2026-12-01

The Android FCM receiver now redacts message, contact-share, location-share, donor-response, and contact-status content before writing to the local Updates database or posting a system notification. Unknown event types fail closed to generic copy; only the reviewed request-status type retains server-provided copy. The backend sends data-only FCM messages so Android can verify the target account before display, rather than allowing OS auto-display to bypass that ownership check. Fallback local event IDs use SHA-256 over event metadata and provider send time, never private notification title/body text.

Regression tests cover exact safe copy for each private event, unknown-event fallback, public request-status behavior, and stable content-independent fallback IDs. These tests have been added but were not run in this continuation. They do not prove notification receipt/display on a device or provider delivery. Migration 033 and all existing production, backup, independent-review, and manual-acceptance gates remain open.
### Existing Android Updates privacy migration — 2026-12-01

Room database version 11 now includes migration 10→11. It rewrites already-persisted private notification preview titles and bodies for message, contact-share, location-share, donor-response, and contact-status events to generic copy, while preserving event identity, owner scope, read state, timestamps, request links, and action keys. This closes the legacy-device gap where users who upgraded the app could otherwise continue seeing sensitive notification copy stored by an earlier version. The migration regression test was added but has not been run; upgrade behavior still requires Android CI/device validation.