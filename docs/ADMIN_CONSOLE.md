# LifeLink Admin Console

The administrator console is web-only and uses the existing FastAPI + Supabase backend. The Android app is limited to requester/donor workflows and does not expose administrator screens, MFA enrollment, or administrator API contracts. The console does not create administrator accounts and does not grant admin access during public signup.

## Security model

- **Provisioning:** configure LIFELINK_ADMIN_USER_IDS on the API host with comma-separated Supabase Auth user UUIDs. Keep this server-side setting private to trusted operators. Never use an email, public profile field, Android preference, request body, or user_metadata claim as proof of administrator status.
- **Authentication:** the web console signs in with Supabase Auth using the project's publishable/anon key and passes the access token to the API. The API verifies the token and then checks the configured UUID allowlist for every admin endpoint. Android has no administrator route or screen.
- **No service-role key:** never enter a Supabase service-role key in the browser or Android app. The UI only requires the public publishable/anon key.
- **User management:** the directory is rooted in `auth.users`, includes accounts without a LifeLink profile, and shows account status (`active`, `banned`, `deleted`, or `unknown`), email-verification state, anonymous-account state, legacy requester/donor capabilities, active RBAC roles, mapped administrative permission keys, and application-level access restrictions. Admins with the existing `users.suspend` permission can apply a reasoned 5-minute to 30-day temporary application access block or revoke it early. This does not ban the Supabase Auth identity, revoke its refresh tokens, or delete the account. The authenticated API checks the block before serving requester, donor, or Admin routes; expired blocks stop applying automatically and the history remains auditable. Capability controls are disabled for accounts without a profile. The interface cannot assign admin status or delete accounts.
- **Session registry:** verified JWT session IDs are tracked in `lifelink_user_sessions` when a signed-in user reaches a protected API route. Admins can inspect and revoke observed sessions. Application-side revocation is checked on subsequent protected API requests, including non-admin application routes. It does not claim to revoke Supabase refresh tokens.
- **Audit trail:** admin session verification, dashboard views, user-list reads, user capability changes, session inventory/revocation, audit-log reads, error-log reads, denied admin requests, and unhandled API/database errors are written to `audit_events`. The IDS/IPS audit envelope adds `session_id`, `log_id`, `actions`, `description`, `ip_address`, `timestamp`, and `device_used`, while retaining legacy columns for compatibility. Event details deliberately omit passwords, bearer tokens, request bodies, blood type, and precise locations.
- **IDS/IPS alerting and containment:** IDS-03 detects repeated unauthorized admin access (five or more attempts in ten minutes); IDS-04 detects missing admin session context; IDS-05 detects revoked-session reuse; IDS-06 detects admin access without AAL2; IDS-07 detects fewer than two server-verified TOTP factors; IDS-08 detects denied per-route RBAC permissions; and IDS-09 detects five or more attempts by the same restricted account to access the application within ten minutes; IDS-10 detects eight or more distinct denied Admin identities from one observed peer within ten minutes, using a one-way peer fingerprint and no IP blocking; IDS-11 detects 20 unauthenticated HTTP 401 responses from one observed network peer within ten minutes without blocking that shared IP; and IDS-12 detects three consecutive failures of the managed RBAC discrepancy scanner and raises a high-severity operational alert containing only a sanitized failure code and count. Repeated IDS-03/06/07/08 denials trigger a ten-minute shared-database cooldown on the protected Admin surface and return HTTP 429 with Retry-After; ordinary requester/donor APIs and the underlying Auth account are not suspended by this cooldown. Alerts are deduplicated and can be acknowledged, investigated, resolved, or marked false positive in the admin console.
- **Read-only audit interface:** there are no API endpoints for editing or deleting audit events. Database administrators must also restrict direct database mutation privileges on this table. The admin security-activity view displays the new audit context alongside the existing event metadata.

## Database migration

The API startup path applies idempotent, additive column/index changes for the existing audit table. The IDS/IPS foundation is also captured in `lifelink_fastapi/sql/017_ids_ips_audit_foundation.sql`. It backfills a stable `log_id` for existing events and retains the legacy `id`, `action`, and `created_at` columns. It does not delete existing audit events. Review the SQL and take the normal database backup before any separately managed production rollout.

The API uses the existing audit_events table. Ensure the application database identity can insert and select audit records, and restrict direct update/delete access as appropriate for your database roles and existing deployment. Do not make broad RLS or role changes without reviewing the current production policies.

## Provisioning an administrator

1. Sign in to Supabase Dashboard with an authorized project operator account.
2. Locate the intended account in Authentication → Users and copy its user UUID. Do not create a password or share one through source control.
3. Set LIFELINK_ADMIN_USER_IDS in the API host's private environment configuration to the approved UUID (multiple UUIDs may be comma-separated).
4. Restart/redeploy the API, then sign in using that account's existing verified credentials.
5. Verify GET /v1/admin/me returns is_admin: true. A normal account must receive HTTP 403; an unauthenticated request must receive HTTP 401.
6. Remove a UUID from the server-side allowlist to revoke administrator access. Existing sessions will be denied on their next admin API request.

No administrator UUID or credentials are configured by this change. Do not add the variable to a committed .env file.


## RBAC permission rollout and scanner health

Operational admin endpoints now declare route-specific permission dependencies. The backend setting `LIFELINK_RBAC_ENFORCEMENT_MODE` defaults to `observe`, preserving the existing allowlist + MFA gate while role assignments are provisioned. Switch to `enforce` only after every current administrator has an approved active role assignment and the role-to-route matrix passes non-production tests. Enforce mode denies missing or expired permission grants; invalid setting values fail closed.

The Security alerts page also shows the last persisted RBAC scanner status, last successful/failed timestamps, last successful finding count, consecutive failures, and a sanitized error code. The protected endpoint is `GET /v1/admin/security/scanner`. A stale or missing successful timestamp must not be presented as a healthy current scan.

Administrators may explicitly enable background browser notifications from the Security alerts page. The console registers a same-origin service worker and a standards-based Web Push subscription only after the Admin grants browser permission. Subscription endpoint/key material is encrypted by the API before storage; the database outbox is populated transactionally for new security alerts and RBAC findings. A bounded worker sends generic, privacy-safe payloads with retry/backoff, stale-claim recovery, and endpoint revocation. If cancellation leaves provider acceptance ambiguous, the delivery is terminally marked `delivery_outcome_unknown` rather than retried; the Admin Console reports this count separately so operators can investigate without risking duplicate pushes. The Admin Console shows queue/provider delivery state and a sanitized push-worker liveness snapshot: starting/healthy/degraded/stale, last heartbeat age, consecutive sweep failures, and the last sweep's delivery count. This heartbeat is process-local and resets on restart; it is not a durable history or a cross-instance consensus signal. Provider configuration readiness is reported separately from worker liveness. A `sent` state means accepted by the push provider, not read by a person; actual browser receipt must be verified separately. The older `GET /v1/admin/security/notifications` feed remains a foreground-only fallback and is not evidence of background delivery.

## Web console

Serve admin-web/index.html over HTTPS using the configured static host. The deployed console uses preconfigured public client settings and exposes only email/password fields. These public settings are not secrets; never include a service-role key. The API origin is fixed in the console, and access/refresh tokens remain in page memory and are cleared on sign-out. The console requests Supabase Auth sign-out; if the network request fails, local tokens are still cleared and the UI warns that server-side sign-out could not be confirmed. Configure LIFELINK_CORS_ORIGINS on the API host with only exact trusted web origins. The API rejects wildcard entries and does not enable credentialed CORS. Do not add broad origins.


## Admin MFA rollout status

The web-only admin TOTP flow and backend AAL2 authorization are part of the existing LifeLink security implementation. Consolidated IDS/IPS continuation work is tracked in PR #227. Android administrator screens, admin API contracts, and admin-only MFA repository methods are removed; Android remains requester/donor only. CI and non-production Supabase/MFA verification remain release gates. This is **not approval to deploy or enable production RBAC enforcement**.

### Current draft sign-in sequence

1. The web console signs in through Supabase Auth using the publishable key.
2. Before asking the account to enroll, it calls `GET /v1/admin/preflight`. This minimal response confirms the signed-in identity, verified-email policy, server-managed UUID allowlist, active session, and revocation state, writes an audit event, and returns only `{ authorized: true }`; it exposes no operational admin data.
3. The console lists the account's TOTP factors. An AAL1 session with a verified factor is challenged; an account without a verified factor is prompted to enroll a primary factor.
4. After the first factor is verified, the console requires a second factor and asks the operator to attest that it is stored separately (different device or separately protected authenticator vault).
5. The web console opens only when the current JWT reports AAL2 and at least two TOTP factors are verified. It calls `/v1/admin/me` only after completing this gate.

The backend requires AAL2 plus at least two server-confirmed verified TOTP factors for operational admin endpoints, including `/me`, dashboard, users, audit, sessions, errors, and roles. It queries Supabase's `auth.mfa_factors` for rows matching the signed-in user, `factor_type = 'totp'`, and `status = 'verified'`; a missing or inaccessible inventory fails closed. The narrowly scoped `/v1/admin/preflight` is the only AAL1 exception and returns only `{ authorized: true }` after signed-token, verified-email, UUID allowlist, active-session, and revocation checks. `POST /v1/admin/mfa/events` has a separate AAL2-only dependency so the first verified factor can be audited without granting operational access. Each lifecycle receipt now independently queries the same server-managed factor inventory and enforces the event-specific minimum (one for initial enrollment, two for backup/replacement/recovery, and three before a removal request); client-reported counts are retained only as comparison metadata. A read-only inspection of the connected LifeLink Supabase project confirmed the table, UUID `user_id`, `factor_type` and `status` enums, and SELECT access for the `postgres` role. The same check confirmed that `service_role`, `authenticated`, and `anon` do **not** have SELECT access to `auth.mfa_factors`. A follow-up privilege check found the same grant pattern for `auth.sessions`, which the existing active-session validator also queries directly. Therefore the Render API's database connection role must be verified to have the required least-privilege SELECT access to **both** Auth tables; do not assume Supabase's API `service_role` has direct SQL access. The Render connector exposes service metadata and logs but not the current environment-variable values or database username, so this runtime role remains unverified. Do not treat the implementation as production-deployed until CI, manual, and non-production verification pass. Factor enrollment, sign-in challenge, replacement, and removal are handled by the web console.

### Session and secret handling

- Access and refresh tokens remain in page memory; the web console does not persist them in localStorage or sessionStorage.
- The refresh token is rotated through Supabase Auth before protected API calls when the access token is near expiry.
- The TOTP setup secret is displayed only during enrollment and cleared from the page after verification or sign-out. Never log, copy into tickets, or commit the QR payload, secret, OTP, access token, or refresh token.
- Supabase documents that verifying a factor promotes the current session to AAL2 and signs out the user's other active sessions. Operators must be warned before completing enrollment.
- LifeLink does not currently enable Supabase's experimental recovery-code feature, which requires an Auth-server opt-in and separate validation. The supported backup path remains a second TOTP factor held separately from the primary factor. Losing every verified factor can permanently prevent sign-in unless the approved operator recovery procedure is completed.

### Operator-assisted recovery runbook (documented; not yet operationally tested)

Supabase's privileged Admin MFA API can list and delete a user's factors. `admin.mfa.deleteFactor({ userId, id })` requires a server-side secret/service-role key and downgrades the user's sessions to AAL1 when a verified factor is deleted. Never call this API from the browser or Android app.

1. Open an incident ticket and verify the requester through a pre-established independent channel. Confirm the exact Supabase Auth user UUID against the approved administrator inventory. An email/password reset or access to the account's email inbox alone is insufficient.
2. Require a second, separately authorized operator to approve the reset. Record the ticket, reason, approvers, executing operator, target UUID, and UTC timestamps before changing factors.
3. If the user still controls one verified factor, do **not** reset all factors. Have them sign in using that factor, add and verify a replacement, confirm that two verified factors remain, then remove only the lost factor through the normal AAL2-protected flow.
4. If every factor is lost, the two operators may use the Supabase Admin MFA API from an approved operator environment to inspect and remove only the verified target user's factors. Keep the service-role key in the approved secret manager/operator environment; never commit it, send it to the user, or place it in the app.
5. Supabase invalidates active sessions and the next sign-in is AAL1. The user can access only the identity-only `/v1/admin/preflight` endpoint; all operational admin endpoints remain denied. They must enroll and verify a primary factor, enroll and verify a separately stored backup factor, and obtain a fresh AAL2 session before `/v1/admin/me` or any operational endpoint succeeds.
6. Before the recovery receipt is recorded, each operator submits a separate approval through **Security alerts → Administrator MFA recovery approval**. The backend endpoint `POST /v1/admin/mfa/recovery-approvals` requires an allowlisted administrator with AAL2, binds the approval to the target Auth UUID and incident ticket, rejects self-approval, and records the operator identity server-side. A second, distinct operator must approve the same target and ticket. Approvals expire after 24 hours; duplicate approvals from one operator do not count twice.
7. Once two verified TOTP factors are present and two valid approvals exist, the target administrator records `recovery_reenrollment_verified` through the MFA lifecycle receipt. The backend verifies the factor inventory, locks the recovery operation, requires two distinct unconsumed approvals, and consumes both approvals in the same transaction as the receipt/audit event. Never record factor secrets, QR payloads, OTPs, access/refresh tokens, or the service-role key.

This workflow enforces the two-operator approval requirement in the application and database. It does not independently query the external ticketing system or prove that identity checks were performed; operators must complete those steps through the pre-established independent channel and reconcile them with the Supabase Auth audit trail. Exercise the workflow with authorized test identities in non-production before operational use.

### Assurance level versus backup-factor count

Supabase's `aal2` claim proves that the current session completed at least one second-factor verification; it does not prove that two separate TOTP factors are registered. The two-factor enrollment rule is a recovery/resilience policy in addition to AAL2. Operational backend authorization independently counts verified TOTP factors from `auth.mfa_factors`, and lifecycle receipts enforce their event-specific minimum against that same server-managed inventory. The client-reported count is retained only as comparison metadata and never substitutes for the server count. Both authorization and receipt checks fail closed when the inventory cannot be read.

### Backend enforcement compatibility requirement

The web console calls `GET /v1/admin/preflight` before factor discovery. The endpoint runs signed-JWT, verified-email, server-managed admin UUID allowlist, active-session, and revocation checks, records an audit event, and returns only `{"authorized": true}`—no operational data. The console requests the full `GET /v1/admin/me` response only after its AAL2 and two-factor gate.

The backend MFA boundary is now implemented in this branch. `/v1/admin/preflight` is the only AAL1 exception and returns identity eligibility only. `/v1/admin/mfa/events` requires allowlisted identity plus AAL2 so first-factor enrollment can be audited, but it exposes no operational data. All other admin endpoints require AAL2 and at least two server-confirmed verified TOTP factors from `auth.mfa_factors`. The test suite asserts that all registered admin routes use the correct dependency.

### Required before rollout

- The web Admin Console includes TOTP enrollment/challenge gates and requires two verified factors before showing the console; the web factor manager requires a verified replacement before removal and preserves at least two verified factors. Android contains no administrator console, administrator MFA gate, or admin-only TOTP repository.
- Backend AAL2 enforcement is implemented for every operational admin endpoint except identity-only preflight; the MFA audit-receipt route has a narrow AAL2-only enrollment dependency. All operational routes also require at least two server-confirmed verified TOTP factors from `auth.mfa_factors`. Route-specific RBAC permission dependencies are now declared, but enforcement remains staged in `observe` mode until approved assignments exist. Verify database permissions and direct API denial with one factor and with missing/expired RBAC grants in non-production.
- MFA lifecycle audit receipts cover verified enrollment, replacement, removal requests, recovery re-enrollment, and denied AAL1/unknown-assurance requests. Their verified factor count is queried from Supabase's server-managed inventory; the client-reported count is stored separately for discrepancy review. Receipts contain no secrets, OTPs, or tokens.
- The two-operator recovery runbook is documented but has not yet been exercised. Test it in a non-production Supabase project and verify the Supabase Auth audit record plus the LifeLink recovery receipt.
- Add/complete backend tests for AAL1/AAL2, malformed/missing/stale/downgraded claims, revoked sessions, and non-allowlisted accounts; run the full suite on the latest head.
- Test primary enrollment, backup enrollment on a separate device, sign-in challenge, incorrect/expired codes, refresh rotation, factor loss, and recovery against a non-production Supabase account through the web Admin Console. Android is not an administrator client.
- Complete manual browser verification. Automated syntax, unit, and transport tests do not replace real authenticator testing.


### MFA manual verification checklist (not yet executed)

Run this only against a dedicated non-production Supabase Auth project and a test administrator account. Do not use the production administrator account as the first test subject.

- [ ] A non-allowlisted account is rejected by `GET /v1/admin/preflight` before factor discovery or enrollment is shown.
- [ ] An allowlisted account with no verified factors is prompted to enroll a primary TOTP factor.
- [ ] An incorrect enrollment code does not mark the factor verified or open the admin console.
- [ ] Verifying the primary factor produces an AAL2 session and the UI requires a separately acknowledged backup factor on another device or separately protected vault.
- [ ] The console remains hidden until two verified TOTP factors are returned by Supabase and the current token reports AAL2.
- [ ] A returning account with factors but an AAL1 session sees the factor selector and challenge; a valid code upgrades the session before the console is shown.
- [ ] Invalid, expired, malformed, and rate-limited challenges produce safe feedback without exposing Supabase response bodies, secrets, OTPs, or tokens.
- [ ] Refresh-token rotation near expiry updates the in-memory token pair and protected API calls continue with the refreshed access token.
- [ ] With two verified factors, removal is unavailable; after adding and verifying a third factor, removing one of the three preserves two verified factors and forces a fresh sign-in because Supabase invalidates active sessions.
- [ ] Cancelling during enrollment, challenge, or verification does not allow a late response to reopen the console or restore a cancelled session.
- [ ] Sign-out clears the in-memory tokens and sends Supabase Auth sign-out for the current session.
- [ ] Missing JWT `aal` is treated as AAL1; malformed or unsupported values fail closed in the UI and backend.
- [ ] Verify Supabase's documented behavior that factor verification signs out other active sessions, and ensure the operator understands this before completing enrollment.

**Release blockers:** latest-head CI, manual web verification, non-production Supabase tests, and a witnessed two-operator recovery exercise must pass. The AAL2 backend gate and audit receipt endpoints are implemented in this draft branch but are not production-approved. Do not mark this checklist complete until each item has reproducible evidence.

Until these conditions pass review and rollout is explicitly approved, do not enable `LIFELINK_RBAC_ENFORCEMENT_MODE=enforce` or deploy the continuation changes. Keep the existing server-managed admin allowlist and MFA boundary intact.

## API endpoints

- GET /v1/admin/preflight — identity-only AAL1 eligibility check; returns no operational data.
- POST /v1/admin/mfa/events — AAL2-protected, bounded MFA lifecycle audit receipt; never accepts OTPs, secrets, or tokens.
- GET /v1/admin/me — verify admin authorization; requires AAL2.
- GET /v1/admin/dashboard — profile, donor and request counts.
- GET /v1/admin/users?limit=50&offset=0 — paginated profile list.
- PATCH /v1/admin/users/{user_id} — update requester/donor capability fields; records before/after values.
- GET /v1/admin/audit?limit=50&offset=0 — recent audit events with filtered `total` and `has_more` pagination metadata.
- GET /v1/admin/sessions?limit=50&offset=0 — observed administrator sessions.
- GET /v1/admin/security/alerts?limit=50&offset=0 — user/session-scoped security alert queue.
- GET /v1/admin/security/role-integrity?limit=50&offset=0&status=open — role-scoped RBAC-03 policy findings with status filtering and total-based pagination; displayed separately from user-scoped alert identities.
- PATCH /v1/admin/security/role-integrity/{finding_id} — acknowledge, investigate, resolve, or mark an RBAC-03 finding as false positive; closure requires a reason and appends actor/time/reason to response history.
- GET /v1/admin/security/scanner — persisted RBAC scanner health and last success/failure metadata.
- GET /v1/admin/security/notifications — cursor-based, non-sensitive event feed for opt-in browser notifications.
- PATCH /v1/admin/security/alerts/{alert_id} — acknowledge, investigate, resolve, or mark an alert as false positive.
- POST /v1/admin/sessions/{session_id}/revoke — revoke an observed session for subsequent admin API access.
- GET /v1/admin/errors?limit=50&offset=0 — recorded API errors and denied requests with filtered `total` and `has_more` pagination metadata.

All admin endpoints require a valid Supabase access token and an allowlisted user UUID. Admin authorization is not based on the role field returned by the normal profile endpoint.

## Verification checklist

- [ ] Apply migration in a test database first.
- [ ] Set an allowlisted test user UUID only in test/development server configuration.
- [ ] Confirm unauthenticated requests return 401 and ordinary users return 403.
- [ ] Confirm a profile's editable role/user metadata cannot grant admin access.
- [ ] Confirm dashboard, user-list, update, audit-read and error-read events are persisted.
- [ ] Verify user, audit, and error views can navigate through records beyond the first page without duplicating or skipping entries.
- [ ] Confirm a denied admin request and a simulated unhandled API error appear in the error view.
- [ ] Confirm no access tokens, passwords, exact locations, or request bodies are present in audit metadata.
- [ ] Configure exact-origin CORS and HTTPS before exposing the web console.


## IDS/IPS audit foundation status

The first IDS/IPS implementation slice adds the required seven-field audit envelope to the existing audit table and exposes those fields in the admin security-activity view.

- `session_id` is taken from the verified Supabase JWT claim when present.
- `log_id` is a generated UUID with a unique index.
- `actions` classifies CRUD changes as ADD, EDIT, or DELETE; non-CRUD activity is OTHER.
- `description` records the bounded event code, not a request body.
- `ip_address` uses the ASGI peer address. Forwarded IP headers are intentionally not trusted until Render's trusted-proxy behavior is verified.
- `timestamp` is generated server-side in UTC.
- `device_used` is a bounded User-Agent value; it is not a device fingerprint.

This is an audit foundation, not a complete IDS/IPS. Role/permission assignment, cross-platform operation coverage, session revocation enforcement, detection rules, alert workflows, and the full Security Center remain subsequent implementation work. Do not treat a missing session claim or unavailable peer IP as verified identity evidence.


The current session registry records application sessions observed by protected API routes. It is not yet a complete inventory of all requester/donor Android and web sessions. Extending session observation and revocation enforcement to every authenticated application endpoint is required before treating the registry as a whole-platform session manager.


The currently implemented narrow IDS rules include IDS-03 (repeated denied admin access), IDS-04 (missing session context), IDS-05 (revoked session reuse), and staged permission-denial monitoring. IDS-09/10/11/12 add restricted-account, distributed peer, unauthenticated API, and scanner-availability detection. RBAC-01 checks active user-role assignment applicability, allowlist membership, and whether every configured allowlisted administrator exists with an active, non-expired admin role assignment; stale allowlist entries and missing/expired assignments create deduplicated high-severity alerts. RBAC-01/02 account findings now resolve when the exact mismatch is corrected or the affected assignment expires/is removed; RBAC-03 resolves restored approved mappings and removed unapproved role definitions. RBAC-02 checks active user-role assignment applicability and reviewed permission matrices; RBAC-03 independently checks the exact approved requester/donor/admin registry and flags any unapproved legacy role definition. The periodic scanner persists success/failure health and exposes it to the web Security alerts page. Thresholds remain intentionally narrow and require tuning against real traffic before wider automated blocking is enabled.

## Admin Console navigation and table usability

The existing admin website remains the single LifeLink operations and IDS/IPS console. The navigation is organized as a persistent desktop sidebar with Workspace and Security Center sections; on narrower screens it becomes a horizontally scrollable navigation strip. Existing routes/pages and server-side authorization remain unchanged.

Data views now provide:
- A page-local search field for the currently loaded records and a record-count indicator.
- Audit rows prioritize the event, outcome, actor/target context, and timestamp; internal audit row IDs are not presented as user-facing event data.
- A status/outcome filter when the returned dataset includes those fields.
- Responsive table rows that become labeled record cards on small screens, rather than forcing horizontal scrolling across every column.
- Compact, consistent spacing, sticky table headers on desktop, zebra rows, and clearer status/action grouping.
- Collapsible evidence and metadata blocks so large JSON values do not dominate the table; values remain escaped before display.
- Existing server pagination and alert/session/user actions are preserved. Search and filters operate only on the current server page and do not imply a global search.

The navigation/table redesign does not change API contracts, authorization, IDS/IPS detection rules, or audit data. Verify desktop, tablet, and phone widths; keyboard navigation; empty/loading/error states; and existing alert acknowledge/investigate/resolve and session-revoke actions before production release.


## Safe error feedback

Admin web actions and data loading map authentication, authorization, missing-record, timeout, conflict, rate-limit, server, and network failures to stable user-facing messages. Raw API response details and backend exception text are not displayed in the browser. The correlation ID remains available in the request header for server-side diagnostics.


## Cross-surface interaction standards (carried forward from closed UI-polish work)

- Keep the active navigation destination explicit and keyboard accessible at desktop, tablet, and phone widths; each navigation button identifies its controlled page region, and each region is labelled by the active page title.
- Give every admin action a clear success, failure, or unavailable outcome; announce asynchronous feedback accessibly and keep it near the affected workflow.
- For recoverable failures, preserve the current page and local search/filter context where safe so administrators do not lose their place.
- Display stable, actionable error copy only. Keep raw backend details and correlation context out of the browser UI; retain correlation identifiers in request/server diagnostics.
- Verify loading, empty, error, and permission-denied states alongside normal tables. These criteria do not expand the PR's API or IDS/IPS detection scope.


## IDS/IPS completion status — 2026-11-27

The existing IDS/IPS implementation includes audit fields, personal audit history, observed-session registry, alert lifecycle, IDS-03 through IDS-12, RBAC-01/02/03, and an independent periodic scanner with persisted health. Operational Admin API routes declare route-specific RBAC permission guards while preserving the existing allowlist, active-session, AAL2, and two-verified-TOTP checks. Enforcement defaults to `observe`; `enforce` must not be enabled while the connected database has zero user-role assignments. The Security alerts page now supports opt-in background Web Push through a same-origin service worker, encrypted subscription storage, a transactional delivery outbox, bounded retries, endpoint revocation, and delivery telemetry. Provider acceptance is not proof of human receipt. The live migration and VAPID/encryption configuration remain unverified and must be rehearsed in non-production before rollout. The current live database has no user-role assignments, so do not remove or replace the existing bootstrap allowlist until approved administrator assignments and a safe provisioning path exist.

Session inventory is an observed-application-session registry, not a claim that every Supabase Auth session is automatically listed. Session revocation is an application-side denial control; do not describe it as revoking Supabase refresh tokens unless a separate Auth revocation operation is implemented and tested.

See `docs/IDS_IPS_COMPLETION_AUDIT_2026-11-27.md` for the criteria matrix, live schema observations, route inventory, and completion order.


## User inventory, role policy, and device telemetry (2026-11-28)

The Audit activity page supports server-side exact-action, actor/user-ID, correlation-ID, and exact log-ID filters; the audit, error, and Security alerts pages display filtered result totals and use `has_more` for next-page state. The Security alerts rule filter includes IDS-03 through IDS-12 plus RBAC-01/RBAC-02; RBAC-03 remains in the separate role-policy integrity view. The personal `GET /v1/audit/me` endpoint remains scoped to the verified caller, returns its own filtered total/has_more metadata, and does not accept a caller-selected actor ID.

The paginated Admin Console user inventory starts from Supabase `auth.users`, joins optional `lifelink_profiles`, and aggregates only active/non-expired `lifelink_user_roles` with their mapped permissions. It includes users without profiles, total count, legacy capability flags, active role keys, and effective permission keys. Missing-profile accounts remain visible but capability mutation buttons are unavailable until a profile exists.

The product role registry contains exactly requester, donor, and admin. Requester and donor have no administrative permission grants and continue using application capability, ownership, consent, and participant checks. All administrative functional areas are permissions under the single admin role. The independent scanner checks the exact three-role registry and detects unapproved extra role definitions.

Audit/session `device_used` stores a coarse platform label rather than the raw User-Agent string or browser/model version. Forwarded IP headers remain untrusted until the deployed proxy chain is verified.


## Product-role boundary (2026-11-28)

LifeLink has exactly three product roles: Requester, Blood Donor, and Admin. The Admin Console is web-only; the Android app is for Requester and Blood Donor. User-management, security, audit, and reporting areas are permissions under one Admin role, not separate administrator roles. See [the three-role authorization audit](THREE_ROLE_AUTHORIZATION_AUDIT_2026-11-28.md) and [RBAC implementation notes](RBAC_IMPLEMENTATION.md).


## Administrator MFA recovery — two-operator control

The recovery workflow is implemented as a backend-enforced, one-time approval process:

1. Each operator must have an active AAL2 session and at least two server-confirmed verified TOTP factors. An allowlisted administrator submits an approval for the recovering administrator's Auth user UUID and an incident ticket reference through **Security alerts → Administrator MFA recovery approval**.
2. The recovering administrator cannot approve their own recovery. The approval endpoint also requires the caller to pass the normal allowlist, session, and AAL2 checks.
3. A second, distinct allowlisted administrator with an active AAL2 session and at least two server-confirmed verified TOTP factors submits approval for the same target and ticket.
4. Approvals expire after 24 hours. Repeated submissions by the same operator are idempotent while an approval is active; an expired, unconsumed approval can be renewed, but a consumed approval can never be reopened.
5. After the target has re-enrolled and Supabase confirms at least two verified TOTP factors, the recovery receipt endpoint takes a transaction-scoped advisory lock, requires two distinct unconsumed approvals, and consumes them in the same transaction as the audit receipt.

The approval ledger is created by `lifelink_fastapi/sql/027_admin_mfa_two_operator_recovery.sql`; migration `028_admin_mfa_recovery_permission.sql` adds the dedicated `security.mfa.recovery.approve` permission required by the approval endpoint. RLS is enabled without client policies; direct access is revoked from `PUBLIC`, `anon`, and `authenticated`, and the backend database role is granted the required access. Authenticated API startup now fails closed if this table or its RLS setting is missing.

This control does not itself validate the external incident ticket or prove that the operators performed out-of-band identity checks. Those remain required operational steps and must be reconciled with the Supabase Auth audit trail. Migration 027 must be rehearsed in an approved non-production environment before deployment; it has not been applied to production.


## Temporary IPS account containment

Migration `029_security_subject_blocks.sql` adds the backend-only, RLS-protected `lifelink_security_subject_blocks` ledger. Migration `030_security_alerts_and_sessions_rls.sql` enables RLS and revokes PUBLIC/anon/authenticated access on `lifelink_user_sessions` and `lifelink_security_alerts`, and explicitly revokes client-role grants on the backend-only RBAC registry. Startup schema verification now requires RLS across the complete set of sensitive security-control tables and rejects any inherited table privileges for `anon` or `authenticated`. The table grants SELECT/INSERT/UPDATE only to the trusted backend service role; client roles receive no direct access. The Admin API exposes:

- `POST /v1/admin/users/{user_id}/suspension` — apply a temporary block with `duration_minutes` (5–43200) and a required reason.
- `DELETE /v1/admin/users/{user_id}/suspension` — revoke an active block.
- `GET /v1/admin/users` — includes `application_access_state` and `application_blocked_until`.

The authenticated principal dependency enforces the block across the shared API boundary and writes a denied audit event on blocked access. Administrators cannot block their own account. The control is distinct from Supabase Auth account suspension and must not be described as a credential or refresh-token revocation. Apply migration 029 only after the production schema/ledger has been reconciled and the migration has been approved; it has not been applied to production.


### IDS-09: repeated access attempts against an IPS-restricted account

The authenticated API records each blocked request as `security.account.blocked_access`. At five attempts by the same account within ten minutes, the API creates or updates a deduplicated high-severity IDS-09 alert in the existing Security alerts queue. Evidence is limited to the block identifier, attempt count, and detection window. This does not alter Supabase Auth credentials and does not replace the temporary application restriction.

### IPS incident timeline

The Security Alerts page includes a unified IDS/IPS incident timeline backed by `GET /v1/admin/security/incidents`. It presents IDS-03 through IDS-12 and RBAC-01/02 account alerts, RBAC-03 role-policy findings, restriction creation/restoration/expiry, and blocked access attempts in chronological order. Role-level findings display their role key rather than inventing an affected user identity. RBAC-03 findings have status filtering, total-based pagination, and audited acknowledge/investigate/resolve/false-positive actions; closure requires a reason and each transition is retained in response history. The API supports paging and optional account/correlation filters; the Admin Console displays 25 records per page and provides account UUID filtering, previous/next navigation, and the existing correlation filter. Event details are escaped before rendering. The endpoint is read-only apart from its own audit event and requires `security.alerts.read`.

This is application source only. Migration 029 and the existing schema reconciliation, non-production rehearsal, review, and deployment gates remain in force.

- **IDS-10:** Alert-only detection for eight or more distinct identities denied at the Admin boundary from one observed peer IP within ten minutes. No IP auto-blocking is performed because shared networks and NAT can create false positives.

### Security alert severity escalation

Administrators with `security.alerts.manage` can escalate an active alert through `POST /v1/admin/security/alerts/{alert_id}/escalate`. The request must include a target severity (`high` or `critical`) and a meaningful reason. Escalation is strictly upward, applies only to active alerts, and rejects closed alerts or alerts already at/above the requested severity. Each escalation appends actor, timestamp, prior severity, new severity, and reason to the alert evidence `response_history` array without replacing the original detection evidence. The action also writes a dedicated audit event. This endpoint is source code only until the existing PR is reviewed and deployed; no production changes were made.

The Admin Console alert queue exposes reasoned escalation controls for active alerts. Operators can raise an alert to high or critical severity and must provide a reason; the API retains that reason and the operator/time/severity transition in the alert response history. Closed alerts cannot be escalated.

Alert acknowledgement, investigation, resolution, and false-positive classification are appended to the alert evidence `response_history` with the prior/new status, acting administrator, timestamp, and supplied rationale. Closing an alert as resolved or false positive requires a reason of at least 10 characters in both the Admin Console and API. The reason is also retained in the audit event metadata. Status transitions apply only to active alerts.

The Security Alerts queue supports server-side filtering by detection rule (`IDS-03`–`IDS-12`), investigation status, severity, and correlation ID. Changing a filter resets pagination so the displayed records and page position stay aligned.


## IDS/IPS alert awareness and rule tuning

The User sessions page reports sessions observed by the LifeLink API session registry. It is not a complete Supabase Auth session inventory; revocation prevents subsequent protected API requests through this backend. The UI states this boundary explicitly so administrators do not mistake application telemetry for every Auth session.

The Security Center also includes a read-only Detection policy table backed by `GET /v1/admin/security/rules`. It shows the effective server-side threshold, rolling window (or consecutive-failure semantics), severity, response mode, and applicable Admin cooldown for IDS-03 through IDS-12. The endpoint is protected by `security.alerts.read` and writes an audit event; it never exposes raw environment values or permits browser-side policy changes.

The Security alerts navigation item displays the current count of open security alerts through the permission-gated, lightweight `GET /v1/admin/security/alerts/count` endpoint and refreshes that count every 60 seconds while an authenticated administrator session is active. The count-only polling read is intentionally not added to the audit log on every interval; opening and filtering the alert queue remains audited. The badge is cleared and its polling loop is stopped when the administrator signs out, enters MFA management, or cancels the MFA flow; polling restarts when the verified administrator returns to the console. This is an in-console awareness aid; it does not replace the opt-in Web Push delivery path or prove that a human has read an alert. Browser push teardown stores only an account-scoped SHA-256 account fingerprint and endpoint hash when server revocation cannot be confirmed. The client retries that revocation on the next authenticated console initialization and before enabling a replacement subscription; DELETE requests have an eight-second timeout, and local unsubscribe/sign-out do not wait for server cleanup.

Detection thresholds and rolling windows are configurable only through trusted FastAPI environment settings. See [IDS/IPS rule configuration](IDS_IPS_RULE_CONFIGURATION.md) and the matching defaults in `lifelink_fastapi/.env.example`. IDS-10 and IDS-11 remain alert-only; shared network peer addresses are not automatically blocked.


## Multi-instance Web Push worker health

The delivery-health endpoint now reads a durable heartbeat row per API process from `lifelink_admin_push_worker_heartbeats` (migration `032_admin_push_worker_heartbeats.sql`). Each process retains a generated worker UUID and reports running, healthy, or degraded state, last heartbeat/success, consecutive sweep failures, fixed error code, and last delivered count. The Admin Security Center receives a shared summary plus up to 20 recent worker instances; stale rows remain visible for up to seven days and are not counted as active. This replaces the earlier process-local-only health view when durable rows are available. A database outage can prevent a heartbeat write, in which case the last persisted heartbeat naturally ages to stale. Migration application and multi-instance runtime behavior remain release checks.

## Mobile FCM delivery telemetry

The Security Center's Background push delivery section also reports aggregate mobile FCM outcomes from `lifelink_push_delivery_outcomes` (migration `033_push_delivery_outcomes.sql`). It displays counts by outcome, total attempts across retained event rows, the number of event-recipient records with an attempt in the last 24 hours, and the most recent attempt time. The API returns aggregate values only; it does not disclose recipient account IDs, device tokens, notification contents, or provider response bodies. This is separate from the administrator Web Push outbox and worker telemetry.

The durable ledger covers contact-request, donor-response, exact-location-share, conversation-message, and contact-share notifications. Each event uses a stable event key and recipient identity; repeated attempts update the same recipient/event row. Delivery telemetry remains separate from email and from administrator Web Push. Migration 033 and real FCM provider delivery remain release gates; source implementation does not establish that the migration has been applied or that devices received notifications.
