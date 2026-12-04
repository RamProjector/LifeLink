# LifeLink IDS/IPS Research and Implementation Plan

**Plan status:** Active; implementation and release verification are in progress, not complete.  
**Project:** LifeLink — `RamProjector/LifeLink`  
**Implementation PR:** [#227](https://github.com/RamProjector/LifeLink/pull/227)  
**Implementation branch:** `security/ids-ips-consolidated-completion`  
**Related evidence:** [IDS/IPS completion audit](IDS_IPS_COMPLETION_AUDIT_2026-11-27.md), [release-gate verification](IDS_IPS_RELEASE_GATE_2026-11-28.md), [RBAC implementation](RBAC_IMPLEMENTATION.md), [Admin Console security model](ADMIN_CONSOLE.md).

This document is the canonical execution plan. The completion audit contains the detailed source inventory and historical findings; the release-gate document records time-stamped live observations. A source change, passing CI job, or database inspection must not be described as a deployed or manually accepted feature.

## 1. Product boundary

LifeLink has exactly three product roles:

- **Requester** — creates and manages their own blood requests and sees privacy-safe eligible donor matches.
- **Blood Donor** — manages their donor profile and availability and responds to eligible requests.
- **Admin** — uses the web-only Admin Console for user administration, security monitoring, audit, and reporting.

Do not add admin subroles or TACResQ/emergency-dispatch roles. Android supports requester and donor workflows only; Admin operations remain web-only. The API and database are the authorization boundary. Client role labels, local storage, editable profile metadata, and caller-supplied IDs never grant access.

## 2. Research basis and design principles

The plan consolidates the repository's IDS/IPS completion audit and uses these security principles:

- OWASP API Security Top 10 (2023): object-level and function-level authorization, property-level authorization, authentication, resource consumption, and security misconfiguration.
- Supabase PostgreSQL Row Level Security and least-privilege grants: RLS and SQL privileges are separate controls; backend-only tables must not be directly readable by `anon` or `authenticated`.
- NIST Cybersecurity Framework 2.0: Govern, Identify, Protect, Detect, Respond, and Recover.
- Android architecture and lifecycle guidance: authenticated state must be account-scoped, server-authorized, recoverable after process recreation, and observable in tests.
- Data minimization: never log passwords, bearer/refresh tokens, OTPs, message bodies, contact values, blood type, precise GPS coordinates, or raw request payloads.

References:
- https://owasp.org/API-Security/editions/2023/en/0x11-t10/
- https://supabase.com/docs/guides/database/postgres/row-level-security
- https://www.nist.gov/cyberframework
- https://developer.android.com/topic/architecture

## 3. Security objectives

1. **Identify:** reliably identify authenticated users, the three product roles, effective permissions, and observed application sessions.
2. **Protect:** enforce server-side identity, session, ownership, role applicability, and permission checks; deny privilege escalation and cross-account access.
3. **Record:** capture security-relevant ADD, EDIT, DELETE, authentication, authorization, session, and sensitive-disclosure events with stable correlation.
4. **Detect:** identify repeated unauthorized access, invalid/revoked session reuse, missing assurance, role/permission drift, and other reviewed suspicious activity.
5. **Respond:** persist deduplicated alerts, support acknowledge/investigate/resolve/false-positive lifecycle, and deliver actionable notifications through a verified channel.
6. **Recover:** preserve auditable history, support safe account/session recovery, and verify backups, migrations, and rollback implications before release.

## 4. Reference architecture and event flow

1. Android requester/donor clients and the Admin Web Console call the same authenticated FastAPI service.
2. FastAPI validates the Supabase JWT and the current session. Admin routes additionally require the server-managed Admin allowlist, verified identity, AAL2, and the required verified TOTP factors.
3. Route-specific authorization checks ownership, participation, role applicability, and—when enforcement is enabled—the exact active Admin permission.
4. Critical mutations write their audit event in the same database transaction as the mutation.
5. IDS rules and the independent RBAC discrepancy scanner evaluate relevant audit/session/role state and persist deduplicated security alerts or role-policy findings.
6. The Admin Console reads alerts, audit history, session inventory, role integrity, and scanner health through protected endpoints.
7. An administrator notification provider must persist per-recipient delivery attempts, retry outcomes, and final status. The Admin Console exposes provider configuration readiness separately from delivery receipts and failure telemetry. An alert row or foreground browser toast alone is not proof of delivery.

The Mermaid flowchart in the completion audit is the detailed visual reference. Dashed notification stages represent required behavior until actual provider delivery is verified.

## 5. Required audit contract

The security audit envelope must retain the required fields:

- `session_id`
- `log_id`
- `action` / normalized `actions`
- `description`
- `ip_address`
- `timestamp`
- `device_used`

New writes use coarse device/OS labels rather than raw User-Agent strings. Historical rows may retain their original `device_used` values and are not silently represented as scrubbed. IP attribution must respect the trusted-proxy boundary; do not trust arbitrary forwarded headers. Audit records are append-only from application routes. Sensitive metadata is redacted and critical mutation/audit writes remain atomic.

## 6. Detection and prevention scope

The reviewed implementation includes narrow IDS rules for unauthorized Admin access, missing Admin session context, revoked-session reuse, AAL2 deficiencies, insufficient verified TOTP factors, denied per-route RBAC permissions, and repeated attempts to access an account under an active IPS restriction (IDS-09), repeated unauthenticated API denials (IDS-11), and repeated RBAC scanner failures (IDS-12). IDS-10 remains alert-only for distributed denied Admin access attempts; IDS-11 is alert-only for shared-network-safe detection; IDS-12 reports scanner operational failure. RBAC scanning separately checks active assignment applicability and the exact reviewed role-permission policy.

The three-role registry must contain only `requester`, `donor`, and `admin`. Requester and donor receive no administrative permission grants. Admin permissions are granular and route-specific. Legacy administrator subroles must not be treated as additional product roles.

Prevention must be server-side and fail closed when required identity, session, policy registry, or permission data is unavailable. The staged `LIFELINK_RBAC_ENFORCEMENT_MODE=observe` setting is not full permission enforcement: it preserves the allowlist/session/MFA gates but does not deny an Admin route solely because its exact permission mapping is absent. Do not switch to `enforce` until migration, approved role provisioning, and route acceptance have passed in non-production.

## 7. Work packages and acceptance criteria

| Work package | Required result | Evidence required | Current disposition |
|---|---|---|---|
| A. Three-role authorization | Exactly requester, donor, admin; no client-side privilege escalation; exact route permissions | Migration tests, API route matrix, expired-assignment tests, non-production enforcement rehearsal | Code implemented; production migration and assignments not deployed |
| B. Sessions and MFA | Session registration/revocation, AAL2 and two verified TOTP factors for Admin, safe recovery | Auth/session integration tests and two-operator recovery rehearsal | Code exists; live recovery rehearsal outstanding |
| C. Audit coverage | Seven-field envelope; atomic, privacy-safe events for all applicable mutations and sensitive operations | Route-to-client inventory, coverage tests, multi-user isolation | Reviewed current and retained legacy donor mutation routes now have field-only/atomic audit coverage, including legacy donor profile create/update with rollback tests; remaining live client trace and deployment verification are outstanding |
| D. IDS/IPS detection | Reviewed IDS rules and periodic RBAC discrepancy detection; no overlapping scans | Rule tests, concurrency tests, real ASGI lifespan start/stop and retry tests | Code and CI coverage present; deployed runtime not verified |
| E. Scanner health | Persisted run start/finish/success/failure, duration, finding count, consecutive failures, sanitized error | Database integration tests and deployed non-production observation | Code/migration present; migration 022 not deployed |
| F. Admin monitoring | Search/filter/paginate audit, errors, alerts, sessions, users, role integrity; filtered total/has_more pagination; accurate scanner freshness and Web Push delivery state | Admin API tests, CSP/static checks, browser acceptance | Source includes server-side audit/error totals and has_more pagination plus identity/peer-aware alert presentation; manual browser acceptance and deployed scanner observation remain outstanding |
| G. Notifications | Admin recipient resolution, generic privacy-safe payload, encrypted per-device Web Push subscriptions, transactional outbox, deduplication, bounded retry/backoff, invalid-subscription and removed-admin revocation, delivery health | Migration 025 integration, VAPID provider configuration, induced alert, actual browser receipt, retry and no-recipient tests | Source and exact-head CI passed, including worker retry/revocation regression tests; migration 025 is absent from production, no non-production branch exists, secrets are not verified, and no real browser receipt is evidenced |
| H. Android integration | Requester/donor actions use the same backend; Admin screens and Admin API removed from Android | Retrofit-to-route trace, Android tests/build, physical-device acceptance | Admin removal and CI checks present; full manual acceptance outstanding |
| I. Operational readiness | Runtime DB identity, least privilege, migration history, backups, rollback, deployment evidence | Read-only host/config inspection and non-production rehearsal | Render runtime identity and backup/recovery evidence outstanding |
| J. Requester lifecycle recovery | Edit an owned pending request only before donor contact/response; repost only cancelled/expired requests with a new request ID and server-generated idempotency key; preserve terminal history and one-active-request concurrency | PostgreSQL API tests for owner/unrelated-user, post-contact conflict, fresh identity/key, active-request conflict; Android API/UI flows and device acceptance | Source and exact-head CI passed, including backend/PostgreSQL tests and Android quality/UI APK workflows; emulator/physical-device acceptance remains outstanding |

## 8. Current verified environment baseline

The latest read-only check of the connected Supabase project found:

- Project `nphbhlxnujmylhubzmne`: `ACTIVE_HEALTHY`, PostgreSQL 17.6.1.166.
- Migration history records only `007_donor_map_chat_contact_sharing` and `020_rbac_role_permission_registry`, but the actual schema is ahead of that ledger in places.
- Live catalog checks found `lifelink_user_sessions` (018), `lifelink_security_alerts` (019), and `lifelink_role_security_findings` with its RLS/indexes (021), although those versions are not recorded in the ledger. Reconcile before replaying or repairing migration history.
- `lifelink_user_roles.assigned_by` exists, but the 023 index `ix_lifelink_user_roles_assigned_by` is absent. The 022 scanner-health table is absent.
- The registry has seven role definitions, 19 permission definitions, 19 role-permission mappings, and zero user-role assignments; 024's exact-three-role normalization has not been applied.
- Inspected audit/RBAC/session/security tables have no direct SELECT grant for `anon` or `authenticated`; `service_role` has SELECT.
- Supabase Advisor reports 18 RLS-enabled/no-policy tables and leaked-password protection disabled. The no-policy tables must remain backend-only with client-role grants rechecked; the Auth setting requires a separate approved configuration decision.
- The SQL inspection connection uses `postgres`; this does not establish the Render API runtime role.

These are point-in-time observations, not permission to mutate production. See release-gate section 17 for the full schema/ledger reconciliation, Render deployment configuration, and CI SHA evidence.

## 9. Safe implementation and release sequence

1. Inspect the latest PR head, base diff, review comments, migration order, and exact workflow results before each new change.
2. Fix verified source defects and add regression tests; do not suppress or weaken tests.
3. Run backend/PostgreSQL integration, lint/type checks, Android quality/build/UI checks, Admin Console/CSP checks, RLS/grant checks, Gitleaks, and CodeQL on the exact resulting commit.
4. Obtain independent review and resolve all valid findings. Resolved inline threads do not automatically clear a historical `CHANGES_REQUESTED` review.
5. Select/confirm the intended Render workspace before reading Render resources. Identify the actual API runtime DB role through a safe non-secret method; verify least-privilege access to required Auth tables and application tables.
6. Use an approved non-production Supabase environment for migrations 021–024, assignment provisioning, route enforcement, scanner lifecycle, and MFA recovery rehearsals. Do not create a billable branch without cost approval.
7. Verify the notification provider is configured and the Admin recipient has a supported registered endpoint. Do not invent credentials, add a paid provider, or claim delivery from an attempted send.
8. Perform manual browser and Android acceptance with controlled test accounts; record expected/actual results without exposing personal data.
9. Only after all gates pass, obtain explicit production rollout approval. Production deployment is separate from code commit and CI validation.

## 10. Production safety constraints

- Never apply migrations 021–024 to the production project as a substitute for non-production rehearsal.
- Never delete legacy assignments to force migration 024 through; stop and prepare a reviewed mapping if assignments exist.
- Never grant broad Auth-schema privileges or use a superuser as a guessed runtime identity.
- Never switch RBAC to enforce while intended Admin assignments are absent or unverified.
- Never expose service-role keys, database passwords, Firebase service-account JSON, OTP secrets, recovery codes, or session tokens.
- Never fabricate notification receipts, test results, deployment state, or reviewer approval.
- Do not merge PR #227 while required checks are pending/failing or independent review remains in a blocking state.
- Do not trigger production deployment, database migration, Auth setting changes, role assignment, or grant changes without the relevant explicit approval.

## 11. Completion definition

The IDS/IPS work is complete only when every work package has evidence at the correct level: source implemented, automated tests passed, non-production integration verified, live runtime verified, and manual browser/device acceptance completed where applicable. The final report must identify the exact commit SHA, exact CI results, deployed migration versions, effective runtime role, role-assignment state, scanner run evidence, notification delivery receipts, recovery rehearsal, and independent review outcome. Anything lacking evidence remains explicitly **not verified** or **blocked**.

## 12. Implementation continuation — 2026-11-29

The current PR branch now contains the following additional source changes:

- `PATCH /v1/emergency-requests/{request_id}` updates only an authenticated owner's active pending request. It rejects terminal/expired states and rejects edits after any donor contact or notified/considering/confirmed/declined match. Old match rows are retained; uncontacted ranked rows are reused where the same donor remains eligible, avoiding duplicate request/donor unique keys. The mutation and field-name-only audit event commit together.
- `POST /v1/emergency-requests/{request_id}/repost` accepts only a cancelled/expired source request, takes the requester-scoped advisory lock, expires overdue active requests, refuses a second active request, creates a new request ID, and generates a new idempotency key server-side. The old request remains terminal history.
- Migration `025_admin_web_push_delivery.sql` adds encrypted subscription storage and a per-subscription delivery outbox, backend-only RLS/grant restrictions, and transactional insert triggers for security alerts and role-policy findings.
- The Admin Console now registers a service worker and Web Push subscription, while the API encrypts subscription material using AES-256-GCM. The worker sends generic payloads only, persists attempts and retry deadlines, recovers stale claims, revokes expired endpoints, and exposes delivery-health telemetry to the Admin Console.

These are source-level implementation claims only. PostgreSQL integration tests and push worker tests have been run on earlier branch heads; the latest review-driven fixes require a fresh exact-head CI pass before they can be treated as validated. Migration 025 is not applied to Supabase, VAPID/encryption secrets have not been configured in Render, and no real browser receipt or device acceptance has been observed. Android API/ViewModel/UI wiring for edit/repost is implemented; emulator/physical-device acceptance remains outstanding. Keep the overall plan active and the production release blocked.


## 12. Continuation hardening — 2026-11-29

A follow-up source review of the Admin Web Push worker found two issues and added regression coverage:

- Delivery selection now uses PostgreSQL's `LIMIT ... FOR UPDATE SKIP LOCKED` clause order, preserving bounded concurrent claiming.
- The worker receives the current server-managed Admin allowlist. It refuses delivery when the allowlist is empty, filters claims to currently allowlisted users, revokes subscriptions belonging to removed administrators, and marks their outstanding deliveries failed with `admin_access_revoked` rather than leaving queued work indefinitely.

The implementation is in `lifelink_fastapi/app/admin_push.py` and `lifelink_fastapi/app/main_postgres.py`; `test_admin_api.py` adds a worker authorization/claim-query regression. These changes are committed on the existing PR branch. Automated validation must be read from workflow runs attached to the exact resulting commit; a source-level test addition is not itself a passing test. No production migration, secret configuration, deployment, or push receipt is implied.


## 13. Exact-head source verification and live production boundary — 2026-11-29

The latest source head validated by all five GitHub Actions workflows was `17e61befbaeee2dc0d5d0a49b97b7997740089d4` on the existing PR #227 branch. The cloud-package workflow reports **399 backend/PostgreSQL tests passed**, one warning, and **63.95% coverage**; backend lint, Dockerfile validation, Android quality gate, Android fake-backend UI APK, Android APK build, CodeQL, and security scan all passed. The current PR branch is clean and has 47 resolved inline threads; this is not independent reviewer approval.

A fresh read-only Supabase inspection reconfirmed that the connected LifeLink production project has only migration ledger entries 007 and 020, seven legacy role definitions, 19 permissions, 19 role-permission mappings, and zero user-role assignments. Migration 025's Web Push tables are absent, and no preview branches exist. The schema/ledger discrepancy remains unresolved. No production database mutation, migration, grant, role assignment, Auth change, merge, or deployment was performed.

The source implementation is automated-test complete for the currently covered code paths. Non-production migration/RBAC rehearsal, actual Render runtime-role verification, Web Push provider configuration and browser receipt, MFA recovery rehearsal, deployed scanner observation, and manual requester/donor/admin browser and Android acceptance remain release gates. Keep RBAC in `observe`; do not create a billable Supabase branch without cost approval.


## 14. Superseding source/CI snapshot — 2026-11-29

The current implementation branch head is `48681287cc598ccda6871899de25c86f6466e330`. All five GitHub Actions workflows for that exact head passed: backend/PostgreSQL **401 tests**, backend lint, Android quality gate, Docker validation, Android fake-backend UI APK, Android debug APK build, Python and Java/Kotlin CodeQL, and Gitleaks. The backend suite reported one warning and 63.95% coverage. Exact workflow runs: Validate cloud package [46245110749](https://github.com/RamProjector/LifeLink/actions/runs/46245110749), Android UI [46245110753](https://github.com/RamProjector/LifeLink/actions/runs/46245110753), CodeQL [46245110743](https://github.com/RamProjector/LifeLink/actions/runs/46245110743), Android APK [46245110792](https://github.com/RamProjector/LifeLink/actions/runs/46245110792), and Gitleaks [46245110813](https://github.com/RamProjector/LifeLink/actions/runs/46245110813).

This supersedes earlier statements that the current Android/backend CI was still running or that 399 tests represented the latest head. It does not change the external release gates: production migration ledger/schema reconciliation, non-production migrations 021–026 rehearsal, approved admin role provisioning and RBAC enforcement rehearsal, actual Render runtime DB identity/least-privilege verification, Web Push secret configuration and browser receipt, MFA recovery rehearsal, deployed scanner observation, and manual requester/donor/admin browser and Android acceptance are still not verified. Keep `LIFELINK_RBAC_ENFORCEMENT_MODE=observe`; do not deploy or merge without independent review and explicit production authorization. PR #227 remains open and unmerged.


## 15. Exact-head validation refresh and remaining operational work — 2026-11-30

The implementation source validated in this continuation is commit `cc7ce431ee37cfcb418de83ac05e3365abecbc6a` on PR #227. All six GitHub Actions workflow groups associated with that exact source commit passed:

- Backend/PostgreSQL suite: **444 passed, 1 skipped, 1 warning**, **64.64% coverage**.
- Backend lint, Dockerfile validation, and cloud-package Android validation passed.
- Android debug APK and isolated fake-backend UI APK builds passed.
- Python and Java/Kotlin CodeQL passed.
- Gitleaks passed.
- Isolated PostgreSQL security migration/preflight rehearsal: **32 passed**.

Exact workflow runs are recorded in [the November 30 release-gate refresh](IDS_IPS_RELEASE_GATE_2026-11-28.md#30-exact-head-validation-and-review-state-refresh--2026-11-30). The PR description was also updated to match the repository template and explicitly state migration rollback, versionCode, cleartext, and manual-acceptance limitations.

These results establish automated source validation only. They do not prove that the current hosted Supabase schema is reconciled, that migrations 021–028 are safe to apply, or that production has a verified backup/restore path. The last documented production catalog snapshot remains the November 29 read-only inspection; it showed a mixed migration/schema state and zero user-role assignments. No fresh production mutation or schema change was made during this continuation.

The following work remains incomplete and must be completed in the correct environment before release:

1. Obtain a verified full production backup through an approved secure channel and restore it into a separate isolated database; validate schema, constraints, indexes, policies, grants, and representative data.
2. Reconcile each migration 021–029 against the actual hosted catalog and migration ledger. Rehearse the exact, approved migration sequence against a sanitized production-shape non-production database; do not blindly replay the migrations.
3. Identify the actual Render API database login role through a secret-safe runtime diagnostic and verify only the required application/Auth privileges. Do not infer it from the SQL inspection connection.
4. Provision approved administrator identities and exact `admin` permission assignments in non-production; exercise the complete route matrix with RBAC enforcement enabled there. Keep production in `observe`.
5. Configure Web Push VAPID and encryption secrets in non-production, verify worker authorization/claim/retry/revocation behavior, and record a real browser provider receipt. A queued or provider-accepted event is not proof of user-visible receipt.
6. Complete two-operator MFA recovery rehearsal with authorized test identities and verify AAL2, verified factors, distinct operators, receipt consumption, replay rejection, and recovery/lockout handling.
7. Observe scanner lifecycle on a deployed non-production runtime and complete authenticated AAL2 Admin browser acceptance, plus requester/donor Android emulator and physical-device acceptance.
8. Obtain independent review approval and explicit production rollout authorization. Keep PR #227 open and unmerged until all required gates are satisfied.

Do not create a billable Supabase branch without cost approval. No production migration, grant, role assignment, Auth setting change, deployment, or merge is authorized by passing CI.


## 16. IDS/IPS implementation continuation — temporary access containment

The Admin Console now has a server-enforced temporary account restriction workflow:

- Admins with the existing `users.suspend` permission can apply a 5-minute to 30-day application-level restriction with a required reason.
- The restriction is checked at the shared authenticated FastAPI principal boundary, so it covers requester, donor, and Admin API routes across all application instances.
- Blocked requests are denied before route handlers execute and append a privacy-minimized `security.account.blocked_access` audit event.
- Authorized administrators can revoke an active restriction. Restrictions expire automatically and can be restored early; history is retained rather than hard-deleted.
- The control does not mutate Supabase Auth credentials, ban fields, or refresh tokens. It is an application API containment control, not a claim that the user is signed out of Supabase.
- The Admin user directory displays normal/restricted application access and the active restriction expiry, with restrict/restore controls.
- Repeated Admin authorization denials also trigger a shared-database ten-minute cooldown on the protected Admin surface for IDS-03, IDS-06, IDS-07, and IDS-08. The cooldown does not suspend the underlying account or block ordinary requester/donor routes.

Migration `029_security_subject_blocks.sql` creates the backend-only RLS-protected block ledger. It must be reconciled with the target catalog and applied through the approved migration process before this source version is deployed. It has not been applied to production. Do not merge/deploy the feature until the migration is approved and the existing schema/ledger reconciliation is complete.


### IPS containment source update — 2026-11-30

The current branch adds temporary application-level account containment in migration 029, with backend enforcement at the authenticated FastAPI principal boundary, a protected Admin restrict/restore API, and Admin user-directory controls. Repeated Admin authorization denials also receive a shared ten-minute Admin-surface cooldown. These are source changes only; migration 029 is not deployed and no account was restricted in production.


### IDS-09 — repeated attempts against a restricted account

After the authenticated API has validated and registered a Supabase session, an active temporary application access restriction denies the request and records `security.account.blocked_access`. Five or more such denied attempts by the same account within ten minutes create or update a deduplicated high-severity IDS-09 alert. The alert evidence includes the restriction identifier, count, and window; it does not copy the restriction reason or request payload. IDS-09 is an alerting signal in addition to the existing IPS block, not a second Auth ban. It uses the existing security alert lifecycle and Admin alert queue.


### IPS incident timeline — 2026-11-30

The Admin API now exposes `GET /v1/admin/security/incidents` for a unified, read-only incident timeline. It combines restriction creation, early restoration, natural expiry, denied access attempts, and IDS-09 alert records. Administrators with `security.alerts.read` can page through the timeline and narrow it by account UUID or correlation ID. Restriction reasons and operator attribution remain visible only through this Admin-authorized endpoint; the API does not expose the underlying block ledger to client roles.

The endpoint records its own read in the audit stream and does not mutate restriction, alert, or Auth state. This is source implementation only: the existing migration 029 rollout/reconciliation gate still applies, and this feature has not been deployed or tested in this continuation.

### Incident-history retention and operator navigation — 2026-11-30

When an administrator applies a new restriction to an account whose previous restriction has naturally expired, the API now closes the old ledger row with the explicit system actor `system:expiry` before inserting the new row. This preserves each restriction's original reason, operator, and time window instead of overwriting an expired row through the partial unique index. The incident timeline distinguishes system expiry from an administrator's early restoration.

The timeline now uses limit-plus-one pagination to report whether another page actually exists. The Admin Console exposes account UUID filtering and previous/next navigation in addition to the existing correlation filter. These changes do not alter the restriction's application-level scope or Supabase Auth state.

### IDS-10 — distributed Admin access attempts

The Admin authorization boundary now checks denied Admin-surface audit events for a concentration of distinct account identities behind one observed peer IP. Eight or more distinct identities denied within ten minutes create/update a medium-severity IDS-10 alert. The detector uses the ASGI peer address, not client-supplied forwarding headers. This is deliberately alert-only: shared NAT and reverse-proxy addresses can represent legitimate users, so IDS-10 never automatically blocks an IP or account. The alert is deduplicated by a one-way network-peer fingerprint and records the distinct identity count, time window, and explicit no-IP-block response; the raw peer address is not copied into alert evidence.

### Operator severity escalation

Active alerts can be escalated to high or critical severity by an authorized administrator with `security.alerts.manage`. A non-empty rationale (at least 10 characters) is required. The API appends each escalation to the alert evidence response history with actor, timestamp, prior severity, and new severity, and records a dedicated audit event. Escalation is upward-only and does not close or suppress the alert. The Admin Console exposes these controls in the alert queue. This is implementation source; it has not been deployed.

Alert acknowledgement, investigation, resolution, and false-positive classification are appended to the alert evidence `response_history` with the prior/new status, acting administrator, timestamp, and supplied rationale. Closing an alert as resolved or false positive requires a reason of at least 10 characters in both the Admin Console and API. The reason is also retained in the audit event metadata. Status transitions apply only to active alerts.

The Security Alerts queue supports server-side filtering by detection rule (`IDS-03`, `IDS-06`–`IDS-12`), investigation status, and correlation ID. Changing a filter resets pagination so the displayed records and page position stay aligned.


## 17. IDS/IPS detection coverage continuation — 2026-11-30

The branch adds two further source-level detectors: IDS-11 creates an alert after 20 unauthenticated HTTP 401 denials from one observed network peer within ten minutes, using a one-way peer fingerprint and no automatic IP block; IDS-12 creates a high-severity operational alert after three consecutive RBAC discrepancy scanner failures, with sanitized evidence only. The Admin Console rule filter now exposes IDS-11 and IDS-12. The unified incident timeline now includes all `IDS-*` alerts rather than only IDS-09, alongside restriction creation/restoration/expiry and blocked-access events. These updates are not deployed or validated by a new exact-head test run.


The notification work package now includes a protected, sanitized Web Push configuration-readiness signal in addition to per-delivery status telemetry. It confirms that the configured VAPID keypair and encryption key are structurally available to the API; it does not prove that the worker is running, a provider accepted a message, or a browser displayed it. Those acceptance gates remain open until a controlled non-production receipt is observed.


### IDS-10 privacy hardening — 2026-11-30

IDS-10 now uses the same 32-character SHA-256-derived peer fingerprint strategy as IDS-11 for alert deduplication. The raw observed peer address remains available only through the existing restricted audit envelope used for the detection query; it is no longer duplicated in the security-alert evidence or alert key. The detector remains alert-only and never blocks a shared network address.


## 18. Configurable IDS thresholds and response windows — 2026-12-01

Detection thresholds and rolling windows for IDS-03 through IDS-11 now read bounded server-side environment settings; IDS-12 exposes a configurable consecutive-failure threshold. Repeated IDS-03/06/07/08 denials also use a bounded configurable Admin-only cooldown. Invalid settings fall back to reviewed defaults, and out-of-range values are clamped. See [IDS/IPS rule configuration](IDS_IPS_RULE_CONFIGURATION.md) for the complete variable/default matrix and bounds. IDS-10 and IDS-11 remain alert-only because a shared peer IP is not a safe automatic blocking identity. No client-side control can change these settings. The web Admin Console also shows the current open-alert count beside Security alerts through a permission-gated count-only endpoint that avoids one audit row per polling interval, and refreshes it every 60 seconds only while an authenticated administrator session is active; it clears the badge and polling loop on sign-out or cancelled MFA flow. The Security Center also exposes an audited, read-only `GET /v1/admin/security/rules` view of the effective threshold, window, severity, response mode, and applicable cooldown for IDS-03–IDS-12; raw environment values are never returned and policy cannot be changed from the browser.

This is source implementation and operator documentation only. No environment values were changed, no tests were run in this continuation, and no production configuration, database, migration, or deployment was changed.

### Push worker runtime liveness — 2026-12-01

The Admin Console delivery-health response builds a sanitized shared worker-health summary from durable database heartbeat rows, keyed by individual process-instance IDs, alongside provider configuration and durable queue counts. Migration `032_admin_push_worker_heartbeats.sql` persists each process instance's identity, startup time, heartbeat freshness, sweep success/failure counters, and fixed error codes in the backend-only database registry. The process identity is local to each running instance; the heartbeat record and API summary are database-shared across instances and survive a process restart until the old heartbeat becomes stale. When any active instance is degraded, the summary reports that state and uses that degraded instance's failure diagnostics; per-instance details remain available separately. This is operational liveness telemetry—not proof of provider acceptance, browser display, or user receipt. Provider configuration readiness and worker liveness remain independent signals. Production deployment and provider receipt are not claimed.

## 19. Mobile push delivery observability continuation — 2026-12-01

The Android FCM notification paths now share source-level per-recipient delivery telemetry across contact requests, donor responses, exact-location sharing, conversation messages, and contact sharing:

- Migration `033_push_delivery_outcomes.sql` adds a backend-only RLS-protected ledger keyed by event type, event key, and recipient account. Both the database constraint and application allowlist restrict writes to the five reviewed event types. Repeated attempts update the same event/recipient row and increment its attempt counter.
- The ledger stores only a bounded delivery state, HTTP status, fixed error code, attempt count, and timestamps. It never stores registration tokens, notification content, raw provider response bodies, or credentials.
- The sender's safe wrapper returns privacy-safe per-device outcomes. Unexpected sender exceptions become sanitized transient-failure outcomes so attempts are not silently lost.
- Every covered event clears a registration only for explicit Firebase `UNREGISTERED`, using owner ID plus the exact token sent as a compare-and-clear guard. Cleanup failures roll back and are logged without failing the already completed application action; the outcome ledger write is attempted independently. `INVALID_ARGUMENT`, transient failures, and permanent payload/provider rejections do not clear tokens.
- The Admin Security Center delivery-health API exposes aggregate counts by outcome, total attempts across retained event rows, the number of event-recipient records with an attempt in the last 24 hours, and latest attempt time. It does not disclose recipient IDs or device tokens.
- Schema preflight requires the new ledger table and RLS state. Migration 033 has not been applied to any environment; production migration and runtime provider acceptance remain release gates.

This telemetry covers the five notification event types listed above. It does not claim coverage for every possible mobile event, email delivery, Android display/receipt, or user-visible notification. Event keys longer than the database contract are reduced to a stable SHA-256 digest before persistence. The Admin Web Push channel remains separate and is still the administrator security-alert delivery path.

A compatibility guard normalizes an absent outcome list from legacy/test sender adapters to an empty list, keeping notification delivery best-effort. Regression tests were added for privacy-safe ledger writes, database failure rollback, all five supported event types, shared send/cleanup/persist sequencing, oversized event-key hashing, invalid-token cleanup, token-rotation races, and wrapper exception outcomes. These tests have not been executed on the current branch head.
