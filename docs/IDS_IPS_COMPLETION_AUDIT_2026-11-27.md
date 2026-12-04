# LifeLink IDS/IPS completion audit

**Review date:** 2026-11-27  
**Base:** `main` at the time of review  
**Purpose:** Compare the existing LifeLink implementation with the project IDS/IPS criteria and define the smallest safe completion sequence.  
**Scope:** FastAPI PostgreSQL backend, SQL migrations, RBAC/security documentation, and read-only Supabase schema/data inspection. Android Retrofit feature-to-endpoint groups were inventoried; this is not a complete screen-by-screen UI action trace or manual workflow validation.  
**Safety:** No production data, grants, policies, Auth settings, migrations, or deployments were changed.

## Executive finding

LifeLink already has a substantial IDS/IPS foundation. This is a completion and integration effort, not a greenfield implementation.

Existing components include:

- Audit-event storage with the required IDS/IPS fields.
- A shared audit writer and authenticated personal audit-history endpoint.
- An application session registry, Supabase-session validation, and administrator session-revocation controls.
- Security-alert storage, deduplication, severity/status lifecycle, and admin read/update endpoints.
- Three narrow active admin intrusion rules: IDS-03, IDS-04, and IDS-05.
- A role/permission registry, least-privilege seed mappings, role-applicability checks, assignment-scoped RBAC-01/RBAC-02 checks, and role-scoped RBAC-03 policy integrity findings.
- Admin UI/API surfaces for viewing alerts, sessions, audit records, users, and role assignments.

The largest remaining gaps are rollout and evidence: live administrator-role assignments are still absent; production runtime scanner/MFA verification is outstanding; Web Push is implemented in source but its production migration, provider configuration, and real browser receipt are unverified; mobile FCM now has durable per-recipient outcomes for contact-request, donor-response, exact-location-share, conversation-message, and contact-share notifications, while email delivery remains unimplemented; audit coverage and Android/web screen-to-route tracing still need evidence; and manual end-to-end acceptance has not been completed.

## Criteria-to-implementation matrix

| Criteria | Existing implementation | Status | Required completion |
|---|---|---|---|
| IDS/IPS linked to the same application database | FastAPI uses the LifeLink PostgreSQL/Supabase database; IDS/IPS tables are in that database | Foundation present | Verify Android actions reach the same backend/database and document the end-to-end path |
| Identify all users | Admin user inventory starts from `auth.users`, includes accounts without profiles, total-count pagination, account state, email verification, anonymous-account state, legacy capabilities, active RBAC roles, and mapped administrative permission keys | Implemented in branch | Controlled multi-account non-production verification remains a release gate |
| Identify roles and permissions per user | Seven role definitions, 19 permissions, 19 role-permission mappings; role-read and user-role APIs exist | Partial | Reconcile legacy profile capabilities/admin allowlists with the new RBAC registry; provision assignments through a controlled process |
| Record user sessions | `lifelink_user_sessions`, authenticated-session validation, session inventory/revocation | Partial | Clearly label this as observed application sessions; reconcile Auth session lifecycle and test all clients |
| Record ADD/EDIT/DELETE operations | Audit schema and action normalization exist; numerous sensitive writes have atomic audit events | Partial | Finish remaining mutation coverage, confirm classification and actor attribution, and test all client-triggered mutations |
| Provide IDS/IPS flowchart | Flowchart below matches the current source event path, including request-time IDS, periodic RBAC scanning, alert lifecycle, and optional Web Push | Implemented in documentation | Keep synchronized with source changes and verify in deployed non-production |
| Seven required log fields | `session_id`, `log_id`, `actions`, `description`, `ip_address`, `timestamp`, `device_used` exist in the audit envelope | Implemented in schema | Validate populated/non-null behavior where applicable, safe device/IP attribution, and display/export |
| Every applicable action logged | Authenticated API middleware plus explicit transaction-bound events for sensitive operations | Partial | Route-by-route and client-to-route verification; close legacy/uncovered operations |
| Individual logs per user | `GET /v1/audit/me` filters by verified token subject | Implemented in API | Verify UI access and cross-account isolation with multiple real test users |
| Detect inappropriate role/permission assignments | Write-time applicability validation, periodic RBAC-02 assignment checks, and RBAC-03 role-level policy checks for all seven registered roles; four administrative matrices plus explicit zero-admin-grant policies for requester, donor, and super_admin | Partial | Reconcile legacy role sources and live assignments; verify alert notification delivery |
| Warn and notify administrator | Alert lifecycle, encrypted per-admin Web Push subscriptions, transactional outbox, bounded retry/backoff, invalid-endpoint revocation, removed-admin revocation, delivery telemetry, and configuration-readiness signal | Source implemented; provider acceptance unverified | Configure secrets in non-production and record an actual browser receipt; foreground polling remains supplementary |

## Existing repository implementation

### Database migrations

The repository includes:

- `005_audit_events.sql`
- `017_ids_ips_audit_foundation.sql`
- `018_user_session_registry.sql`
- `019_security_alerts.sql`
- `020_rbac_role_permission_registry.sql`
- `021_role_policy_integrity_findings.sql`

Migration 020 creates:

- `lifelink_roles`
- `lifelink_permissions`
- `lifelink_user_roles`
- `lifelink_role_permissions`

It seeds seven role definitions and 19 permission definitions. The initial migration deliberately does not grant elevated roles to accounts.

### Audit and user activity

- `GET /v1/audit/me` derives the actor from the verified Supabase token; a caller cannot request another user's history by supplying an actor ID.
- Admin audit endpoints expose audit records without providing API routes to edit/delete them.
- The audit schema includes the seven criteria fields and legacy-compatible fields.
- The existing audit coverage review records transaction-bound audit work for profile updates, emergency-request creation, contact lifecycle, donor profile operations, donor presence, exact-location disclosure, messages, saved messages, map visibility, contact sharing, and moderation.
- The same review identifies remaining legacy and lower-priority candidates, including legacy donor presence/availability and push-token registration. These must be reconciled against current source before marking complete.
- Exact-location reads are treated as sensitive disclosure events; coordinates are excluded from audit metadata.
- General API-boundary logging is a fallback, not a substitute for atomic audit writes on critical mutations.

Reference: `docs/SECURITY_AUDIT_COVERAGE_REVIEW_2026-11-22.md`.

### Sessions

- Supabase JWTs are verified by the backend.
- `get_active_postgres_principal` checks the supplied session ID against `auth.sessions` and registers the observed session in `lifelink_user_sessions`.
- Protected application API requests check session validity and the application registry.
- Administrators can inspect and revoke observed application sessions.
- Session revocation is an application-side control. Do not describe it as revoking Supabase refresh tokens unless a separate Auth revocation operation is implemented and tested.
- A session only appears in the application registry after it has been observed by the API; it is not automatically a complete inventory of all Auth sessions.

### Intrusion detection and alert lifecycle

Confirmed request-time intrusion rules:

- IDS-03: repeated unauthorized administrator access; threshold is five attempts within ten minutes.
- IDS-04: missing administrator session context; threshold is three attempts.
- IDS-05: reuse of a revoked administrator session; threshold is one attempt.
- IDS-06: administrator access without AAL2; threshold is three attempts.
- IDS-07: administrator access without two server-verified TOTP factors; threshold is three attempts.
- IDS-08: denied per-route RBAC permission; threshold is three attempts.
- IDS-11: repeated unauthenticated API denials from one observed network peer; threshold is 20 HTTP 401 responses within ten minutes. The detector stores a one-way peer fingerprint and raises an alert only; it never blocks by IP because shared NAT addresses are common.
- IDS-12: repeated RBAC discrepancy scanner failures; threshold is three consecutive failed scans. The alert stores only the scanner key, failure count, threshold, and sanitized error code; it does not expose exception text or connection details.

These rules block the current request at the corresponding authorization boundary and create deduplicated security alerts when their configured thresholds are met. IDS-11 is a separate alert-only network pattern detector and does not automatically block traffic. They are narrow admin-focused detectors, not a claim of general anomaly detection across all application traffic.

The security-alert API is read-only; detection is performed by an independent periodic RBAC scan started from the FastAPI lifespan (default 300 seconds, configurable with a 60-second minimum). A PostgreSQL transaction-scoped advisory lock prevents overlapping scans across API instances; each scan transaction has a 15-second statement timeout. The continuation implementation now persists scanner success/failure metadata and exposes it through a protected Admin Console endpoint. Execution in a deployed instance remains unverified; host sleep/restarts can interrupt the in-process task.

The alert table supports open, acknowledged, investigating, resolved, and false-positive states. The API can update alert state and deduplicate active incidents.

**Delivery boundary:** the web Admin Console offers two opt-in notification paths: foreground authenticated-console polling and background Web Push. Migration 025 defines encrypted per-device subscription storage, a transactional per-subscription outbox, generic privacy-safe payloads, bounded retries/backoff, stale-claim recovery, invalid-endpoint revocation, removed-admin subscription revocation, and delivery-health telemetry. The API exposes a sanitized VAPID/encryption configuration-readiness signal without exposing key material. These are source implementations only: migration 025 is absent from the inspected production schema, VAPID/encryption secrets are not verified in Render, and no real browser provider receipt has been observed. A queued row or provider acceptance is not proof that an administrator saw a notification.

### RBAC and authorization

The RBAC registry has seven roles and 19 permissions. The connected Supabase project currently contains 19 role-permission mappings.

The read-only live database inspection returned:

| Registry | Live rows |
|---|---:|
| Roles | 7 |
| Permissions | 19 |
| Role-permission mappings | 19 |
| User-role assignments | 0 |
| Security alerts | 0 |
| Observed sessions | 23 |

The zero user-role assignment count is significant: the registry currently has no assigned users, even though the legacy server-side administrator allowlist and existing profile capabilities continue to govern application access.

Operational admin routes now declare permission-specific guards while retaining the existing allowlist, active-session, AAL2, and two-verified-TOTP identity gate. `LIFELINK_RBAC_ENFORCEMENT_MODE` defaults to `observe`, preserving access while the live registry has zero user-role assignments; `enforce` checks the exact active permission grant and denies missing grants. Role assignment remains separately protected by the RBAC-manager allowlist and applicability checks. The permission registry is not yet the universal effective authorization source until real administrator assignments are provisioned and enforcement is explicitly enabled.

## Highest-priority updates

### P0 — Make authorization enforceable

1. Define one server-side permission dependency that reads effective, non-expired RBAC assignments and role-permission mappings.
2. Map every admin endpoint to a permission key:
   - dashboard: `dashboard.read`
   - user listing: `users.read`
   - user capability changes: `users.update`
   - alert reads: `security.alerts.read`
   - alert lifecycle updates: `security.alerts.manage`
   - session listing: `security.sessions.read`
   - session revocation: `security.sessions.revoke`
   - audit/error reads: `audit.read` (or a separately defined permission if error-log access must be narrower)
   - role registry/user-role reads: `roles.read`
   - role assignment: `roles.assign` plus the existing manager safeguard
3. Preserve a secure bootstrap path so the first trusted security/RBAC administrators can be provisioned out of band. Never infer elevated access from public signup or client-editable profile metadata.
4. Fail closed when the registry is unavailable or a permission is absent.
5. Add tests proving each role can perform only its intended endpoints and that expired assignments confer no access.

### P0 — Complete role reconciliation and discrepancy detection

1. Define how the legacy admin allowlist and profile capability fields map to the RBAC registry.
2. Provision initial assignments through an explicitly approved, audited, out-of-band process.
3. Detect missing, expired, unexpected, and conflicting assignments.
4. The periodic FastAPI-lifespan scanner checks active user-role assignments and the exact approved three-role registry. The requester and donor roles have no administrative permission grants; the single admin role has the exact reviewed least-privilege permission matrix. Unapproved legacy role definitions are findings even when no users are assigned to them. Requester/donor application authorization remains governed by existing capability, ownership, consent, and participant checks; Admin access additionally retains the server-managed allowlist, active session, AAL2, and two verified TOTP requirements. RBAC-03 works even when no users are assigned and stores findings in a dedicated role-target table. Persisted scanner-health visibility is implemented in migration 022, startup schema setup, a protected Admin API endpoint, and the web Security alerts panel. Deployed runtime operation and full lifespan start/stop behavior remain to be verified.
5. Keep invalid assignments blocked at write time and detected if introduced through an out-of-band path.

### P0 — Prove administrator notifications

1. Identify the existing notification provider and supported channels already configured for LifeLink.
2. Define which severities/events require immediate notification.
3. Add delivery state, retry/backoff, deduplication, and failure visibility.
4. Add an unread security-alert indicator in the admin console.
5. Test an induced RBAC discrepancy from detection through actual delivery and acknowledgement.

Do not introduce a paid provider or new external service without approval.

### P1 — Finish audit coverage

1. Reconcile all current FastAPI routes with the existing audit coverage document.
2. Trace Android UI actions to API routes so that the criteria's "every action" requirement is interpreted as every applicable security-relevant action, not indiscriminate logging of every screen render.
3. Close remaining high-impact gaps, including legacy donor mutation routes. Push-token registration is audited without recording the token; authenticated push-token revocation is now implemented and audited, and Android sign-out cancels queued registration work before attempting remote revocation.
4. Decide whether donor response, location reads, and other sensitive read operations require explicit access events.
5. Keep critical mutation and audit insertion in one database transaction.
6. Do not log tokens, message content, contact values, blood type, precise GPS coordinates, or raw request payloads.
7. Add tests for action normalization, event attribution, metadata privacy, idempotency, and rollback.

### P1 — Session and device/IP quality

1. **Implemented (2026-11-28):** audit/session `device_used` now stores a coarse OS/device class (Android, iOS, Windows, macOS, Linux, or Unknown) rather than the raw user-agent string or browser/model version. The label is descriptive telemetry only and is not used for authentication.
2. Define trusted-proxy configuration before using forwarded IP headers. The current server peer address can be the proxy address.
3. Define retention and cleanup for audit/session data.
4. Verify sign-out, refresh, expired Auth session, administrator revocation, and cross-client behavior.
5. Make clear that observed sessions are not necessarily every Supabase Auth session.

### P2 — Admin console and academic evidence

1. **Implemented in the branch:** show every Auth account (including accounts without a profile), account status (`active`, `banned`, `deleted`, or `unknown`), email-verification state, anonymous-account state, legacy capabilities, active RBAC roles, and effective mapped permissions in the paginated Admin Console user inventory. Status is derived from the Auth row's JSON representation to tolerate Supabase Auth schema versions that omit optional columns; it is read-only and does not mutate account status. Assignment expiry remains available through the per-user roles endpoint. The backend regression test verifies field mapping and safe SQL construction; controlled multi-account non-production verification remains a release gate.
2. Show each user's own audit history and session history under access controls.
3. Show alert severity, rule, correlation, occurrence count, first/last seen, status, and notification delivery state.
4. **Implemented in this audit:** add the IDS/IPS processing flowchart and seven-role administrative permission matrix; keep these synchronized with actual code.
5. Prepare a criteria-based manual test record with screenshots/log IDs and expected/actual outcomes.

## Route and operation inventory to finish

The PostgreSQL API route inventory includes:

- Account/profile: profile read/update and push-token registration.
- Emergency requests: create, contact, contact listing/status, report/block, manual broadcast, history/detail, cancel, fulfill.
- Donor profile: create/update/read, presence, availability, delete.
- Donor operations: legacy donor read/update/presence/availability, inbox, response, map, visibility.
- Location sharing: grant, revoke, exact-location read.
- Conversations: list, message list/send, saved-message list/add/remove, contact-share list/create, report/block.
- Admin: dashboard, user listing/update, alert list/update, session list/revoke, audit/errors, roles, user-role read/assignment.
- Personal audit: own activity history.

For each mutating or sensitive-read route, the next implementation pass must record: Android/web entry point, HTTP route, authenticated actor source, authorization rule, audit event, required seven fields, transaction boundary, detection rule, prevention response, and notification behavior.

## Live-database inspection notes

Read-only SQL inspection on 2026-11-27 confirmed the seven public IDS/RBAC tables exist and reported the row counts above. The inspected tables had RLS enabled. Client roles do not receive direct access to these backend-only registries; the API uses its backend database identity. The complete Admin Console user inventory now additionally queries `auth.users`; the actual Render database connection role's read access to that Auth table must be verified before deployment, without granting client roles access.

This inspection did not read user-identifying audit evidence, modify records, change grants, or apply migrations.

## Acceptance gate

Do not declare IDS/IPS complete until all of the following are demonstrated:

- Every required criterion has a mapped implementation and a passing evidence item.
- Every admin endpoint enforces its mapped permission server-side.
- RBAC assignments are reconciled with the existing LifeLink identity/capability model.
- RBAC discrepancy detection runs independently of a dashboard read.
- An actual administrator notification is delivered and its outcome recorded.
- All required audit fields are populated with trustworthy, privacy-safe values.
- Each user's audit history is isolated from other users.
- High-impact operations and their audit events commit or roll back together.
- Session revocation and expiry are enforced on protected application routes.
- Android and web workflows have been traced and manually validated.
- The flowchart, role/permission matrix, and criteria test evidence are complete.

No production migration, permission grant, role assignment, deployment, or merge is authorized by this audit.

## Android client-to-backend trace

The Android Retrofit interface at `LifeLinkAndroid/app/src/main/java/com/lifelink/app/data/remote/LifeLinkApi.kt` calls the same PostgreSQL API for the following groups:

| Android feature/API group | Backend route families | Audit/security follow-up |
|---|---|---|
| Admin (web-only) | `/v1/admin/me`, dashboard, users, user update, audit, errors, alerts, sessions, roles, scanner health | Android no longer exposes administrator screens or admin API contracts; enforce permissions on every server route regardless of client |
| Account | profile read/update, push-token registration | Profile and push-token registration now have explicit audit paths; push-token add/update records actor/session/correlation only and never the token. No token-removal route was found. |
| Requester | emergency request create/detail/history/cancel/fulfill, contact selected donors, contact status/report/block, manual broadcast | Retain atomic request/contact events; confirm all failed/denied operations are safely observable |
| Donor | donor profile create/read/update, presence, availability, delete, map, visibility, inbox, response | Reconcile legacy donor routes with newer donor-profile routes; ensure response and legacy availability/presence are audited |
| Location sharing | activate/revoke share, matched donor exact-location read, open conversation | Preserve atomic grant/revoke and exact-location disclosure audit; never include coordinates |
| Messaging | conversation list/messages, send, saved-message add/remove, contact-share list/create, report/block | Preserve content-free message/bookmark/contact-share audit and moderation audit; never store message bodies, attachments, or disclosed contact values |

This is an interface-level trace, not proof that every UI action has been manually exercised. The remaining client verification must map each screen/view-model action to the Retrofit method and confirm the authenticated user ID, expected server authorization, audit event, and user-visible result. The app's push-token registration endpoint is present in the interface; no corresponding alert-delivery linkage was found in the security-alert implementation search.

## 2026-11-27 implementation-readiness follow-up

### Authorization route inventory and safe transition

A second source inspection of `lifelink_fastapi/app/admin_api.py`, `app/security.py`, migration 020, and `tests/test_admin_api.py` confirms:

- The admin router's existing handlers consistently depend on `require_admin`; the permission registry is not yet used as a per-route authorization dependency.
- `require_admin` verifies the subject against the private `LIFELINK_ADMIN_USER_IDS` allowlist, requires verified-email policy, requires session context, and rejects sessions marked revoked in the application session registry.
- Role assignment is separately gated by `LIFELINK_RBAC_MANAGER_USER_IDS`; this must remain a distinct privilege from ordinary administrator access.
- The current tests cover allowlist denial, session requirements/revocation, role-manager separation, role applicability, and selected admin HTTP boundaries. They do not yet prove per-permission access for every admin route.
- The live registry's zero assignment count means a strict registry-only rollout would deny all current admins until a controlled assignment process is completed.

The route-to-permission mapping in the P0 list above is the intended first-pass policy. The implementation should use a dependency factory or equivalent centralized policy function, not scattered inline role checks. For a backward-compatible transition:

1. Keep `require_admin` as the authentication and legacy bootstrap gate.
2. For an allowlisted administrator with no RBAC assignment rows, retain legacy access temporarily and emit a measurable legacy-fallback audit event (without recording secrets).
3. If any RBAC assignment exists for that subject, require an active assignment and the exact permission for the route. An expired or incomplete assignment must not silently fall back to the broad allowlist.
4. If RBAC tables cannot be queried, deny permission-sensitive operations with a controlled 503/authorization failure; do not silently grant legacy access during a database failure.
5. Preserve the separate RBAC-manager allowlist for role assignment and permission-policy administration. Do not let `super_admin` self-assign or bootstrap itself.
6. Before removing legacy fallback, reconcile every currently allowlisted admin with an approved, audited RBAC assignment and verify at least two independently controlled managers.

This fallback is a migration bridge, not the target security posture. It must have an explicit removal condition and should be time-bounded operationally.

### Important permission-seed discrepancy to resolve before activation

Migration 020 seeds 19 permission definitions but its visible role-permission seed statements only populate mappings for `operations_admin`, `user_admin`, `security_admin`, and `auditor`. It does not seed mappings for `super_admin`, and it does not map `roles.assign` to a role. The live database count of 19 mappings is consistent with the four least-privilege role groups, not proof that every permission has an intended grant.

The seven-role policy review is now implemented in the branch: requester, donor, and super_admin have explicit zero grants from the administrative permission namespace; four administrative roles retain exact least-privilege matrices. Before enforcement, provision approved user-role assignments out of band and validate the matrices in non-production. Do not infer wildcard super-admin grants.

### Independent detector deployment finding

The checked-in `lifelink_fastapi/render.yaml` declares one Docker web service and no separate Render cron/background worker. The RBAC scanner is launched as an independent asyncio task from the FastAPI lifespan, not from an admin page read, and uses a PostgreSQL advisory lock plus a 15-second statement timeout. Persisted last-run/success/failure health is now available to the Admin Console. This remains an in-process task: it can stop during host sleep, restart, or instance shutdown, and it does not provide a separate always-on worker guarantee. Explicit query batching and deployed runtime verification remain outstanding. Do not add a paid service or assume a separate scheduler exists.

### Notification provider finding

The same Render configuration declares `FIREBASE_SERVICE_ACCOUNT_JSON` as a private environment variable. This is evidence that a Firebase credential is expected by the service, not proof that IDS/IPS alerts are connected to FCM or that a notification has been delivered. Trace the existing push-token storage, Firebase sender, recipient eligibility, and retry/error handling before extending it. Any alert notification implementation must target only authorized administrators, avoid exposing sensitive evidence in notification payloads, deduplicate by alert/event, and record delivery outcomes without logging credentials or device tokens.

### Implementation gate for the next code change

Do not make a permission-enforcement code change until the permission matrix and rollout semantics above are represented in tests. The minimum focused test set must cover:

- Each route permission's allow and deny cases.
- An allowlisted admin with no assignment (temporary legacy bridge).
- An assigned admin missing the required permission (deny; no fallback).
- Expired-only assignments (deny).
- Multiple roles whose effective permissions are the union of active role mappings.
- Unknown role keys or unexpected permission mappings.
- RBAC registry query failure (deny; no broad fallback).
- RBAC-manager allowlist separation and prevention of self-assignment.
- Regression coverage for existing admin authentication, session revocation, user management, audit, alert, and session routes.

The source review and this readiness update are documentation-only. No code behavior, live database state, Render configuration, production grants, or deployment was changed.

## IDS/IPS flowchart required by the criteria

The flow below distinguishes existing collection/detection paths from the incomplete independent-monitoring and notification stages. Dashed stages are required work, not claims of deployed behavior.

```mermaid
flowchart TD
    A[LifeLink Android / Admin Web] --> B[FastAPI authentication]
    B --> C{Authenticated and session valid?}
    C -->|No| D[Reject request]
    D --> E[Audit denied attempt where applicable]
    C -->|Yes| F[Server-side authorization]
    F --> G{Authorized for action?}
    G -->|No| H[Reject and record denial]
    G -->|Yes| I[Execute permitted operation]
    I --> J[Write audit event]
    J --> K[(LifeLink PostgreSQL / Supabase)]
    E --> K
    H --> K
    K --> L[IDS rules and RBAC discrepancy checks]
    L --> M[(Security alert lifecycle)]
    M --> N[Admin Console alert queue]
    M -. required: verified delivery .-> O[Administrator notification channel]
    P[FastAPI lifespan periodic scanner] --> L
    O -. delivery result / retry state required .-> M
```

**Flowchart interpretation (historical section):** Authentication, application-session checks, the server-side admin allowlist, audit persistence, alert storage/lifecycle, and the periodic FastAPI-lifespan scanner exist in the reviewed branch. Operational Admin API routes now declare permission-specific guards, but `LIFELINK_RBAC_ENFORCEMENT_MODE` defaults to `observe`; exact role-permission enforcement is staged and must not be enabled while live user-role assignments remain empty. Persisted scanner-health reporting is implemented in code but not yet verified in the deployed runtime. The later continuation adds opt-in foreground polling and a background Web Push subscription/outbox/provider path; these are source implementations only and remain unverified against the production schema and a real browser receipt. FCM/email delivery remains incomplete.

### Independent scan implementation constraints confirmed by source inspection

The scanner has since been adapted for background use: `_scan_rbac_discrepancies` accepts an optional request context, and requestless findings are attributed to the dedicated non-human actor `system:rbac-scanner`. The periodic task is started by the FastAPI lifespan and uses the same backend database; it does not impersonate an administrator or fabricate an HTTP session.

The existing FastAPI lifespan already runs periodic maintenance tasks, and render.yaml declares one web service rather than a separate worker. Current implementation status against the independent-monitoring constraints:

1. **Implemented:** automated findings use `system:rbac-scanner`; requestless events have no fabricated administrator session or request correlation.
2. **Implemented:** a PostgreSQL transaction-scoped advisory lock prevents concurrent scans across API instances.
3. **Partially implemented:** the scan preserves the active-assignment expiry filter and applies a 15-second transaction-local statement timeout. It does not yet use explicit pagination/batching; add that if registry growth makes a full scan too expensive.
4. **Implemented:** active alerts are upserted, and occurrence counts increase only when finding evidence changes.
5. **Implemented in the continuation branch:** scan duration, finding count, last start/finish/success/failure, consecutive failures, and a sanitized error code are persisted in `lifelink_security_scanner_runs` and exposed through the protected scanner-health endpoint and Admin Console panel. Live deployment/runtime verification remains outstanding.
6. **Implemented with bounded retry cadence:** transient failures are logged, a sanitized failure state is persisted in a fresh transaction, and the scanner retries on the next configured interval. The UI marks an old last-success result as stale. Host-level uptime and restart behavior still need deployment verification.
7. **Implemented:** alert-list GET requests are read-only and never trigger RBAC scans; the lifespan task owns periodic detection.

Focused tests cover system actor attribution, requestless scanning, evidence-sensitive occurrence updates, an empty registry result, advisory-lock contention (including rollback when another instance owns the lock), successful scan commit, and clean cancellation at the interval boundary. The test exercises the scanner loop directly; it does not yet prove the complete FastAPI lifespan starts/stops all maintenance tasks under a real ASGI server, nor does it verify durable health reporting or retry behavior after a database failure. CI success is evidence for the checked-in test suite, not proof of a deployed runtime scan.
## Seven-role administrative permission policy closure (2026-11-28)

A source and criteria review found that the scanner's prior wording treated requester, donor, and super_admin as unconfigured. That left a blind spot: an administrative permission could be attached to one of those roles without RBAC-03 treating it as a discrepancy.

The implementation now records an explicit policy for all seven registered roles:

| Role | Administrative permission policy | Application authorization boundary |
|---|---|---|
| requester | No grants from the administrative permission namespace | Existing requester capability, ownership, and request lifecycle checks |
| donor | No grants from the administrative permission namespace | Existing donor capability/profile, ownership, and participant checks |
| operations_admin | Exact least-privilege operations matrix | Web Admin API permission guards |
| user_admin | Exact least-privilege user-management matrix | Web Admin API permission guards |
| security_admin | Exact least-privilege security/audit matrix | Web Admin API permission guards |
| auditor | Exact read-only audit/report matrix | Web Admin API permission guards |
| super_admin | No ordinary permission-map grants | Operational routes require both the ordinary admin allowlist and separate RBAC-manager allowlist; role assignment retains its own manager gate |

This does not invent application permissions for requester/donor, does not grant super_admin wildcard access, and does not change live role assignments. RBAC-02 now detects unexpected administrative permission mappings on any of the three zero-grant roles when a user holds that role. RBAC-03 detects the same drift at the role-definition level even with zero user assignments. Tests cover exact empty policies and unexpected-grant detection.

## IDS/IPS processing flow

The diagram below reflects the current code path. It distinguishes request-time controls from the periodic RBAC detector and makes the notification boundary explicit.

```mermaid
flowchart TD
    A[Android requester/donor or Web Admin request] --> B[FastAPI API boundary]
    B --> C[Verify Supabase JWT and active Auth session]
    C --> D[Register/check application session]
    D --> E{Admin route?}
    E -- Yes --> F[Admin allowlist, AAL2, verified TOTP factors]
    F --> G[RBAC observe/enforce permission guard]
    E -- No --> H[Application capability, ownership, participant checks]
    G --> I[Execute authorized handler]
    H --> I
    I --> J[Transaction-bound audit event for critical writes]
    I --> K[Privacy-safe API activity audit fallback]
    C --> L[Denied/invalid access observation]
    L --> M[IDS rules and security alert upsert]
    N[FastAPI lifespan RBAC scanner] --> O[Advisory lock and bounded DB scan]
    O --> P[RBAC-01 assignment applicability]
    O --> Q[RBAC-02 per-assignment permission drift]
    O --> R[RBAC-03 seven-role policy integrity]
    P --> S[Deduplicated security findings/alerts]
    Q --> S
    R --> T[Role-scoped security findings]
    S --> U[Protected Admin Console alert queue]
    T --> U
    U --> V[Opt-in foreground browser notification]
    U --> W[Administrator reviews, acknowledges, investigates, resolves]
    V -. not background delivery .-> W
```

**Current limitations at the time of this section:** scanner execution is in-process with the FastAPI lifespan. The later continuation implements a durable Web Push outbox and per-subscription delivery telemetry in source; production migration/configuration and a real browser receipt remain unverified. FCM/email delivery, request-to-screen manual tracing, and deployed runtime verification remain open.

## 2026-11-27 independent RBAC scanner implementation update

The branch now contains an initial independent scanner implementation (not yet production-validated):

- The FastAPI lifespan starts an RBAC discrepancy scan task alongside the existing maintenance tasks.
- The task runs immediately, then waits for a configurable interval (LIFELINK_RBAC_SCAN_SECONDS, default 300 seconds, minimum 60 seconds).
- A PostgreSQL transaction-scoped advisory lock prevents concurrent scans across multiple API instances.
- Automated findings use the explicit non-human actor system:rbac-scanner, with no fabricated administrator session or HTTP request context.
- The scan query has a 15-second transaction-local statement timeout. Failures are logged and retried on the next interval; cancellation propagates for clean shutdown.
- The existing alert upsert now increments occurrences only when the finding evidence changes, rather than on every unchanged polling pass.
- Focused tests were added for requestless scan execution, system actor attribution, and evidence-sensitive occurrence updates.

**Validation update (2026-11-27):** earlier PR-head workflow runs passed backend tests (including PostgreSQL integration tests), Ruff, mypy, Docker/admin-site validation, Android quality gate, secret scanning, and both CodeQL language analyses. Those runs verify only the earlier checked-in code. The current continuation branch adds RBAC guards, scanner health persistence, a web Admin Console health panel, and removes Android admin support; it still requires fresh CI on its final head. Runtime scanner execution and production deployment remain unverified.

The scan uses the existing web-service lifespan, not a new paid worker or external scheduler. It reads the existing RBAC registry only and makes no role assignments or policy changes.

### Detector scope and remaining limits

The scanner now has two distinct RBAC checks:

- **RBAC-02 (assignment-scoped):** checks active user-role assignments for role applicability and, for the four roles with explicitly seeded mappings, missing expected grants and unexpected extra grants. This preserves per-user attribution for assignment findings.
- **RBAC-03 (role-scoped):** reads the role registry directly and compares the permission mappings for `operations_admin`, `user_admin`, `security_admin`, and `auditor` against the exact approved matrix, even when no users are assigned to those roles. It stores findings in `lifelink_role_security_findings`, keyed by `(rule_id, role_key)`, never in the user-scoped alert `user_id` field. Evidence-sensitive occurrence updates prevent unchanged scans from inflating counts, and active findings are resolved when the mapping is restored.

The role-policy coverage gap described in this earlier implementation note was closed in the 2026-11-28 addendum above. RBAC-02 and RBAC-03 now explicitly expect zero administrative grants for `requester`, `donor`, and `super_admin`; unexpected mappings are findings. Requester/donor product permissions remain governed by the existing application capability and ownership model. The role-scoped endpoint `GET /v1/admin/security/role-integrity` and the Admin Console Security alerts page expose RBAC-03 findings.

Migration 021 defines the role-finding table, partial unique index, status index, and RLS setting. The FastAPI startup schema routine now creates the same structure idempotently, matching the existing backend-managed schema pattern. No production database write, migration application, or deployment was performed. The admin web check verifies the new page integration; backend tests cover role drift, policy restoration, unconfigured roles, and non-admin denial.

RBAC-01 and RBAC-02 now write account-level audit events only on first detection or when the active finding evidence changes; unchanged periodic scans refresh last-seen state without producing duplicate audit rows. RBAC-03 records role-policy findings in the role-scoped table and does not emit a per-poll audit event.

Scanner health persistence and route-level permission guards are implemented in this branch. The safe default remains `observe` because there are zero live user-role assignments. A later continuation implements encrypted administrator Web Push subscriptions, an outbox, bounded delivery retries, and telemetry in source; these still require migration 025 reconciliation, non-production VAPID/encryption configuration, and a real browser receipt. FCM/email delivery remains unimplemented.

### FCM administrator-notification design gate

Further source tracing confirms that `fcm.send_push` returns a delivered-device count, but `send_push_safely` discards that count and returns no outcome. Failures are logged without persisting per-recipient delivery state. Existing recipient helpers target donor/requester/conversation participants, not the server-managed administrator allowlist. The Admin API does have a private `LIFELINK_ADMIN_USER_IDS` allowlist, but that allowlist is not itself an FCM recipient resolver and does not establish that every listed account has a current registered device token.

Do not simply call `send_push_safely` from the RBAC scanner. A safe implementation needs (1) a server-side recipient resolver that intersects the current admin allowlist with valid registered device tokens, (2) a stable alert/event deduplication key, (3) a persisted delivery-attempt/outcome record with bounded retry semantics, (4) payloads containing only a generic alert notification and opaque alert identifier (never user identity, IP address, session IDs, or evidence), and (5) tests for no recipients, invalid tokens, partial FCM failures, repeated scans, and recipient allowlist changes. The current schema has no dedicated notification-delivery ledger, and the current safe wrapper hides the send count, so this remains a separate schema-and-API design task rather than an unverified call-site addition.

## Scanner policy coverage boundary (2026-11-27)

Migration 020 seeds permission mappings only for the four administrative roles with non-empty matrices. The 2026-11-28 implementation addendum defines explicit empty administrative-permission matrices for `requester`, `donor`, and `super_admin`; RBAC-02 and RBAC-03 now detect unexpected grants to those roles as well.

Migration 021 creates a separate role-targeted findings table with an active uniqueness key of `(rule_id, role_key)`. Role identifiers are never placed in the user-scoped `lifelink_security_alerts.user_id` field. The live read-only snapshot found zero user-role assignments; RBAC-03 is designed to detect role-mapping drift despite that empty assignment table.

CI validation on implementation head `dcb3fbec7828fee37741d5cde65f221078d14ee9` passed backend tests including PostgreSQL end-to-end tests, Ruff, mypy, the RLS inventory check, Admin Console integrity/CSP validation, Docker build, Android quality gate (lint, Detekt, Spotless, unit tests, debug build), Gitleaks, and Python plus Java/Kotlin CodeQL. This is repository CI evidence, not deployed runtime or manual device acceptance; no production migration or deployment was performed.


## Role-level RBAC detector update (2026-11-27)

The scanner now checks all seven explicit role policies independently of user assignments. Migration `021_role_policy_integrity_findings.sql` creates a dedicated role-scoped finding table, avoiding synthetic role IDs in `lifelink_security_alerts.user_id`. Rule RBAC-03 deduplicates active findings by `(rule_id, role_key)`, changes occurrence count only when evidence changes, and resolves active findings when the mapping returns to policy. `GET /v1/admin/security/role-integrity` exposes these findings to existing allowlisted administrators.

No policy is inferred for requester, donor, or super_admin. This detector is only as comprehensive as the explicitly reviewed policy matrix. Migration 021 has been committed to the PR, and the API startup schema routine now provisions the same table/index/RLS structure idempotently for normal deployments. No production writes or deployment occurred.


## Continuation implementation and data-cleanup addendum (2026-11-27)

The following changes were made after the initial source/live-schema audit above:

1. **Granular authorization:** operational admin routes now declare route-specific permission dependencies. The existing allowlist, active-session, AAL2, and two verified TOTP checks remain mandatory. The default `LIFELINK_RBAC_ENFORCEMENT_MODE=observe` preserves current access; `enforce` checks active non-expired role assignments and exact permission keys. No real admin assignments were created, so enforcement must not be switched on yet.
2. **Scanner health:** added `lifelink_security_scanner_runs`, migration `022_security_scanner_health.sql`, idempotent startup creation, persisted success/failure metadata, protected `GET /v1/admin/security/scanner`, and a web Security alerts panel.
3. **Android admin removal:** removed native Admin Console and MFA gate screens, admin Retrofit endpoints/DTOs, admin-only TOTP repository functions, and related Android tests. The Admin Console is web-only; Android remains requester/donor.
4. **Example-data cleanup:** read-only inspection identified 8 `DEMO:` security alerts, 40 audit events with explicit demo/example/fixture metadata, and 5 synthetic session rows with fixture-era device labels/timestamps. Those 53 rows were deleted from the connected LifeLink database. Verification confirmed 0 remaining matching demo alerts, 0 matching audit events, and 0 matching synthetic device sessions. The remaining tables contained 371 audit events, 23 observed sessions, 0 security alerts, 7 role definitions, 19 permissions, 19 role-permission mappings, and 0 user-role assignments at verification time. No user profiles, donors, emergency requests, matches, conversations, messages, role definitions, permissions, or role-permission mappings were deleted.
5. **Remaining blockers:** no administrator out-of-band notification channel is implemented or verified; no RBAC administrator assignments have been provisioned; production Render runtime MFA database-role access and deployment status remain unverified; and the final branch still needs CI and code review.

The data cleanup was explicitly limited to records bearing clear synthetic markers. It did not truncate tables or remove ordinary audit/session history.


### Browser notification continuation

The web Admin Console now has an opt-in browser notification control. A protected cursor-based endpoint returns only new event identifiers, rule IDs, severity, timestamp, and source; the browser notification text is generic and contains no evidence or personal data. Polling occurs every 60 seconds only while the authenticated console is open and stops on sign-out or 401/403. This improves active-console notification, but it is not background push/email and does not notify administrators after the console closes.


## Complete Auth user inventory and effective RBAC visibility (2026-11-28)

The Admin API user directory now queries from `auth.users` rather than `lifelink_profiles`, so accounts without a LifeLink profile are not silently omitted. The response includes the profile-presence flag, legacy requester/donor capability values, current non-expired RBAC role keys, and the union of mapped administrative permission keys from those active roles, and a total count for pagination. Accounts without a profile are visible but their requester/donor capability controls are disabled in the Admin Console; the UI does not pretend a profile mutation can succeed for a missing profile. The user table displays role and mapped administrative grant data in a collapsible detail section. Super-admin's dual-allowlist privileged path is described separately rather than misrepresented as a set of mapped grants.

The backend test verifies the Auth-rooted query, active-assignment expiry filter, role/permission joins, pagination total, and missing-profile-safe response. The web static check verifies the new table integration. Account-state labels and a live multi-account acceptance run remain outstanding; no account, role, or permission data was changed.


## Per-user audit history in Admin Console (2026-11-28)

The protected Admin API audit endpoint now accepts an exact `actor_id` filter in addition to exact action and correlation ID. The web Audit activity page exposes a User ID field and applies it server-side, allowing authorized auditors/administrators to inspect one user's event history without fetching the entire log and filtering only in the browser. The personal `GET /v1/audit/me` endpoint remains separately scoped to the verified caller and does not accept a caller-selected actor ID. A backend regression test asserts the SQL actor filter and bound parameter; the Admin Console static check requires the per-user filter wiring.


## Superseding three-role authorization decision — 2026-11-28

The product role requirement is exactly **Requester, Blood Donor, and Admin**. The earlier RBAC registry design in migration 020 introduced administrator subroles and super_admin, which are not approved product roles. The PR branch now adds migration 024 to normalize the registry to requester, donor, and admin, moves the reviewed administrative permission set under the single admin role, and refuses to remove legacy role definitions while any assignments remain. The API permission guard and RBAC-03 policy have been updated to the three-role model.

Migration 024 has **not** been applied to production. The prior read-only snapshot reported zero role assignments, but that must be rechecked immediately before any migration. If assignments exist, migration 024 intentionally aborts; do not force it or delete assignment records. Keep RBAC in observe mode until non-production migration, assignment, and route verification pass.


## 2026-11-30 continuation — IPS containment implementation

The branch now includes a temporary application-level access restriction control, separate from Supabase Auth account banning:

- Migration 029 creates a backend-only restriction ledger with an expiry, reason, creator, and early-revocation history. Client roles have no direct grants; the trusted backend service role receives only SELECT/INSERT/UPDATE.
- The authenticated FastAPI principal boundary checks for an active restriction before route execution, denying requester, donor, and Admin API access while the restriction is active. Blocked requests are recorded as denied audit events.
- The Admin API exposes a permission-gated temporary restriction and early restoration operation. Durations are bounded to 5 minutes through 30 days, a reason is required, and administrators cannot restrict their own account.
- The Admin user directory displays the restriction state and expiry and exposes restrict/restore controls.
- Repeated IDS-03, IDS-06, IDS-07, and IDS-08 denials trigger a ten-minute shared-database cooldown on the protected Admin surface; this does not suspend the underlying Auth identity or ordinary requester/donor access.

The new control is source-implemented only. Migration 029 must be reconciled and applied through an approved migration process before deployment. No production migration, account restriction, grant change, or deployment was performed.


IDS-12 is an operational-availability detector for the managed RBAC scanner. A later successful scan resets the consecutive-failure health counter, but does not silently resolve an already-open alert; an administrator must review and close it with a reason.


## IDS/IPS event-processing flowchart

The following flowchart reflects the current source architecture. The dotted notification path is implemented in source but remains operationally unverified until migration 025, provider secrets, worker execution, and a real browser receipt are confirmed in non-production.

```mermaid
flowchart TD
    A[Android requester/donor or Admin Web request] --> B[FastAPI authentication and Supabase session validation]
    B --> C{Authenticated principal?}
    C -- No --> D[401/403 denial audit]
    C -- Yes --> E[Application restriction check]
    E --> F{Active restriction?}
    F -- Yes --> G[Denied access audit and IPS response]
    F -- No --> H[Route authorization: role, ownership, Admin AAL2 and permission]
    H --> I{Allowed?}
    I -- No --> J[Authorization denial audit and request-time IDS]
    I -- Yes --> K[Execute route and atomic audit for sensitive mutations]
    D --> L[Detection and correlation]
    G --> L
    J --> L
    K --> L
    L --> M[RBAC discrepancy scanner and IDS threshold evaluation]
    M --> N[Deduplicated security alert or role-policy finding]
    N --> O[Admin Console: filter, investigate, acknowledge, resolve]
    N -. optional background notification .-> P[Transactional Web Push outbox]
    P --> Q[Allowlisted recipient and encrypted subscription]
    Q --> R[Bounded provider delivery, retry, revocation and telemetry]
    R --> S[Browser service worker notification]
    S --> O
```

## Current continuation update — scanner and Web Push authorization

The later source continuation closes the scale and recipient-authorization gaps noted in earlier historical sections:

- Active account-role discrepancy scans now use deterministic keyset batches of 500 user/role pairs rather than loading the entire assignment registry at once.
- The separate approved role-policy scan remains bounded to the expected three-role registry.
- Web Push delivery requires both current server allowlist membership and a live, non-expired admin role assignment. The worker revokes subscriptions and terminates pending deliveries when either authorization condition is lost.
- The delivery-health API returns a fixed generic provider-configuration error code rather than exception-derived information.

Earlier paragraphs that say batching or active-role delivery checks were outstanding describe the historical state at the time they were written; this continuation records the current source state. Production migration, provider configuration, deployed worker execution, and real browser receipt remain operational release gates.


## 2026-12-01 continuation — policy visibility and Admin alert awareness

The branch now includes an audited, Admin-authorized `GET /v1/admin/security/rules` endpoint. It reports effective IDS-03–IDS-12 thresholds, rolling windows, severities, readable response modes, and applicable Admin cooldown durations. The endpoint reads only bounded server-side configuration; it never returns raw environment values and cannot be edited from the browser.

The Admin Security Center now renders a read-only Detection policy table alongside the incident timeline, alert queue, scanner health, and Web Push delivery telemetry. The Security alerts navigation item displays the open-alert count and refreshes every 60 seconds during a verified administrator session.

Alert-badge lifecycle handling now stops and clears polling while entering MFA management, on sign-out, and on cancelled MFA; it restarts when the verified administrator returns to the console. The User sessions page now explicitly identifies its data as sessions observed by the LifeLink API rather than a complete Supabase Auth session inventory.

The IDS-03/IDS-04 severity values in the policy endpoint were aligned with the detector definitions. IDS-10 and IDS-11 remain alert-only because shared network peers are not safe automatic blocking identities.

**Status:** source implementation committed on PR #227. No tests or CI were run during this continuation, as requested. No production environment values, migrations, grants, role assignments, deployment, or merge were changed. Exact-head validation, independent review, and operational acceptance remain separate release gates.


## 2026-12-01 continuation — triage, low-noise polling, and revocation recovery

Further source updates on PR #227:

- The alert API and Security Center now support server-side severity filters in addition to status, rule, and correlation ID. Filter changes reset pagination and the selected severity is retained in the audited filter metadata.
- The open-alert sidebar badge now uses a dedicated permission-gated count endpoint. This count-only polling route intentionally avoids generating an audit event every 60 seconds; opening and investigating alert records remains audited.
- IDS-10 now counts all relevant Admin denial event families: allowlist failures, missing session context, MFA/AAL2/TOTP failures, per-route permission denials, and revoked-session reuse. It remains alert-only and does not block shared network peers.
- Failed browser push revocation retains only account-scope and endpoint hashes, persisted per account, with an eight-second timeout and retry before a replacement subscription is enabled. Local unsubscribe and sign-out do not wait for remote cleanup.
- Android draft persistence now retains facility name, area, and verification metadata even when the facility ID is absent.

**Status:** committed source changes only. No tests or CI were run during this continuation. Production schema/configuration, real provider receipts, scanner runtime observation, manual acceptance, and independent review remain release gates.


## FCM provider outcome foundation — 2026-12-01

The shared FCM sender now exposes a privacy-safe per-device result through `send_push_detailed` while preserving the existing integer-count `send_push` contract for current callers. Outcomes are classified as sent, invalid token, transient provider/network failure, or permanent provider rejection. Results include only the owner ID, bounded HTTP status, and fixed error code; registration tokens and raw provider response bodies are never returned or logged. Firebase project IDs are validated before constructing the provider URL.

Only the explicit FCM `UNREGISTERED` response is classified as an invalid registration token. `INVALID_ARGUMENT` is treated as a permanent payload/provider rejection because it can indicate malformed message data rather than a stale token; it must not trigger deletion of a valid device registration.

This is a provider-layer improvement for the existing mobile/user FCM channel; it is separate from administrator security-alert delivery. Administrator alert delivery already has a durable Web Push outbox in migration `025_admin_web_push_delivery.sql`: database triggers enqueue one delivery per active subscription for newly inserted user-scoped security alerts and role-policy findings; uniqueness prevents duplicate event/subscription rows; the worker requires current server allowlist membership plus an active, non-expired `admin` role; it encrypts subscription material at rest, retries bounded failures with backoff, revokes gone endpoints, and exposes delivery state in the Admin Console. The Web Push path is source-implemented, but production migration state, provider secrets, actual worker operation, and real browser receipt remain unverified release gates. The FCM sender returns privacy-safe per-device outcomes through the non-fatal wrapper. The donor contact-notification caller clears a stored token only when FCM explicitly reports `UNREGISTERED`, and the SQL update matches both owner ID and the exact token sent so a concurrently refreshed token is preserved. Transient provider failures and `INVALID_ARGUMENT` payload errors never clear registrations. Regression tests cover cleanup decisions and the token-rotation race; they remain unexecuted.


## 2026-12-01 continuation — durable multi-instance Web Push worker health

Migration `032_admin_push_worker_heartbeats.sql` adds a backend-only, RLS-protected heartbeat registry keyed by a per-process UUID. The Admin Web Push worker now persists running, healthy, and degraded transitions, last successful sweep, bounded delivery count, consecutive failures, and a fixed sanitized error code. The delivery-health endpoint returns a shared summary and up to 20 process records, distinguishing active from stale instances. Process records are retained for seven days in the API response; no subscription endpoint, recipient token, notification body, or provider response is stored in heartbeat telemetry.

The production schema preflight now requires the heartbeat table and its RLS setting. Migration 032 is additive and has not been applied to production. Until it is applied, authenticated production startup will correctly fail the schema preflight rather than silently claiming durable worker monitoring. Exact-head tests, migration execution in non-production, multi-instance runtime observation, provider delivery, and real browser receipt remain outstanding release evidence.

## 2026-12-01 continuation — durable mobile FCM delivery outcomes

Migration `033_push_delivery_outcomes.sql` adds a backend-only, RLS-protected ledger keyed by notification event and recipient account. The existing contact-request notification path now persists each per-device FCM outcome, HTTP status, fixed error code, attempt count, and timestamps. Repeated sends for the same event and recipient update one row and increment its attempt count.

The ledger deliberately excludes registration tokens, notification bodies, provider response bodies, and raw credentials. Only the backend service role may access the table; anonymous and authenticated client roles receive no privileges. Schema preflight now requires both the table and its RLS setting. Unexpected sender exceptions are converted into a sanitized transient-failure outcome per recipient, so the attempt remains observable in the ledger. Persistence failures are rolled back and logged generically without failing the already-completed contact-request API operation. Exact invalid-token cleanup remains restricted to explicit FCM `UNREGISTERED` responses and exact-token compare-and-clear.

**Status:** source implementation and regression tests committed on PR #227. Migration 033 has not been applied to any environment. The ledger currently covers the contact-request FCM event path; other mobile notification event types require an explicit event contract before being added. Tests and CI remain unexecuted.
## 2026-12-01 source correction — mobile FCM ledger scope and Android preview privacy

The earlier durable mobile FCM delivery outcomes paragraph above is a historical snapshot and is superseded by this correction. The current branch routes all five implemented Android notification event types through the shared send/cleanup/persist helper: requester contact selection, donor response, exact-location sharing, conversation message, and explicit contact sharing. Each event uses a stable event key; keys longer than the database contract are SHA-256 hashed before persistence. The database CHECK constraint and application allowlist match those five event types.

The Android FCM sender uses data-only messages, not an FCM notification payload. This is important because a notification payload can be auto-displayed by Android before application ownership checks run. Android verifies the target account against the current signed-in session before recording or displaying the event. Private event types (message, contact share, location share, donor response, and contact status) are rendered with generic lock-screen-safe copy in both the system notification and local Updates row. Unknown event types also fail closed to generic copy; only the explicitly reviewed request-status type may display its concise server copy. The fallback local event ID uses SHA-256 over event metadata and provider send time, excluding notification title/body.

Regression tests were added for all five ledger event types, shared helper ordering, oversized event-key hashing, cleanup rollback behavior, private-preview redaction, unknown-event fail-closed behavior, and deterministic fallback IDs. They have not been run as part of this source continuation. This source state does not prove device receipt/display, provider delivery, production migration 033 application, or end-to-end notification routing.

**Release boundary:** migration 033 remains subject to production schema reconciliation and approved non-production rehearsal. Actual Android/browser acceptance, exact-head CI, independent review, backup/restore evidence, and explicit rollout authorization remain separate gates. No production migration, deployment, or merge was performed.
### Existing-device notification-preview cleanup

The Android Room database is now version 11. Migration 10→11 redacts previously stored private Updates rows for MESSAGE, CONTACT_SHARE, LOCATION_SHARE, DONOR_RESPONSE, and CONTACT_STATUS. It preserves owner IDs, event IDs, read state, timestamps, request IDs, and action keys, and leaves other event types unchanged. This addresses existing local data as well as new incoming notification writes. The migration test covers both legacy private and non-private rows; it has been added but not executed. Device upgrade acceptance remains open.
### Push display/session-switch race hardening

Android now performs local Updates persistence and system notification display inside the same account-scoped write coordinator. The callback rechecks the current signed-in owner before persistence and again immediately before system display. This narrows the race where a push passed its initial owner check, then an account switch occurred before the asynchronous local write completed. The existing account-coordinator serialization keeps the operation ordered with account cleanup. This source guard has not been device-tested in this continuation.

## Android notification privacy correction — 2026-12-01

Android notification previews now use locally allowlisted generic copy for all supported event types, including request-status events. The client no longer trusts server-supplied title/body text for lock-screen display or the local Updates feed. Unknown event types remain generic until explicitly reviewed. Regression coverage includes private payload redaction for request-status events. This is source-level behavior; physical-device lock-screen and notification-permission acceptance remain release gates.

### Historical Android request-status preview redaction — 2026-12-01

The Android Room database is now version 12. Migration 11→12 replaces all historical update titles and bodies with locally allowlisted generic copy, because legacy previews may contain private message, contact, facility, patient, or location details. It preserves update identity, account ownership, timestamps, read state, and request navigation metadata. The migration regression fixture verifies both generic and sensitive event types and checks those preserved fields. Automated test execution and on-device upgrade acceptance remain outstanding.

### Sign-out notification cleanup — 2026-12-01

The Android account-removal cleanup now cancels that account's tagged system notifications in addition to cancelling account-tagged WorkManager jobs and clearing owner-scoped Room rows. Notification tags use a stable SHA-256 account-scope digest rather than the raw Auth user ID, so replacement cleanup remains account-specific without exposing the account identifier through Android notification metadata. Incoming FCM messages remain gated by the current session owner before persistence or display. This is source-level hardening; notification dismissal and account-switch behavior still require physical-device acceptance.

### Android Updates repository privacy boundary — 2026-12-01

The local Updates repository now independently enforces fixed, locally allowlisted titles and generic body text for every event type, rather than relying only on the FCM notification handler to sanitize content. This prevents future repository callers from persisting arbitrary server-provided notification previews into the account-scoped feed. The repository regression tests verify hostile preview text is discarded, read state and navigation metadata are retained, and observations remain scoped to the repository owner. Test execution and physical-device acceptance remain outstanding.


### Android notification migration and helper integrity follow-up — 2026-12-01

Removed duplicate Room migration registrations so each migration is registered exactly once. Restored the tested notification-copy and fallback-event-ID helpers and routed the FCM handler through them, ensuring the tests exercise the same privacy rules as production handling. The historical-update migration now redacts all existing update rows, including legacy system/account entries, rather than limiting redaction to a subset of event types. Exact-head Android CI and migration execution are still required.
