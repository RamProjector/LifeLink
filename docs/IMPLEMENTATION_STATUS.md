# LifeLink Implementation Status

## Android notification recovery update — 2026-12-13 (latest main)

This section supersedes the earlier FCM reliability audit below where the implementation status differs. Source was reviewed on `main` at `dbac4a94a453563e73673ec9e8bd4bbe51e27ef0`.

- Incoming FCM events are processed by uniquely keyed WorkManager jobs rather than an application-scope coroutine launched from the Firebase callback.
- The local Room inbox stores an explicit `notificationPosted` delivery marker separately from row existence. The worker inserts idempotently, checks the active account, posts the system notification, and marks delivery complete. A retry checks active notifications by an opaque account-and-event SHA-256 tag before reposting, covering the process-interruption window between `notify()` and marker persistence. PendingIntent data also includes the event identity so separate events cannot overwrite each other's navigation intent.
- Android notification permission denial leaves the alert pending. Pending recent alerts are replayed when the app resumes; the replay checks app notification permission, channel importance, account ownership, and foreground-chat suppression.
- FCM deleted-message recovery synchronizes the durable server inbox and then replays eligible recent alerts. Restoring an authenticated session also schedules inbox reconciliation, so missed pushes can be recovered from the durable inbox.
- The server-sync path preserves the local delivery marker on existing rows; recent newly discovered inbox rows remain eligible for replay, while historical rows outside the 24-hour alert window are not replayed.
- Event types retain their specific update categories for request status, account, contact, donor, location, and message events. Notification copy remains generic and does not expose private message/contact payload text. Account cleanup recognizes both the legacy account-only tag and the newer event-scoped tag prefix.
- Exact-head GitHub Actions for code commit `4ed5987dc916b82bab6fe4b77908200ded6625f8` completed with Android APK build, CodeQL, and security scan successful; cloud-package validation was cancelled and is not counted as a pass. The latest documentation-only commit `dbac4a94a453563e73673ec9e8bd4bbe51e27ef0` has a successful security scan. This is CI verification, not physical-device delivery verification.

### Remaining notification acceptance work

- The 50-row replay batch boundary, same-timestamp cursor ordering, account isolation, and already-handled-row pagination are covered by Room SQLite tests. Still add integration-level tests for inbox sync followed by replay, account switching during queued replay, duplicate delivery across process restart, and permission restoration. Current workers carry an owner ID, replay/posting is guarded by `runForActiveAccount`, and API token providers re-check the captured session identity. This is source-level protection, not a substitute for the remaining integration tests.
- Verify notification channel configuration on an actual Android device, including banner visibility, ringtone, vibration, Android 13+ permission, app-level settings, and Do Not Disturb behavior.
- A successful FCM provider response still does not prove that a physical device received or displayed the alert. Do not mark banner/ringtone delivery as device-verified until that test is performed.

No production Supabase migration, Render configuration change, or live user-data modification was made for this notification work.

**Status date:** 13 December 2026
**Repository:** `RamProjector/LifeLink`  
**Source of live-state confirmation:** exact-head GitHub Actions results and read-only Supabase/Render/Edge Function checks recorded in the dated sections below.

## Verified source, CI, and production state — 2026-12-12

This dated section supersedes older statements below where they conflict with the latest exact-head checks.

- Repository `main` was checked at `f05d16598cf12d871543a2f4d19fd3cc36811bed` (12 December 2026). The latest source commit adds a polite live-region announcement and heading semantics to the requester home request-status label.
- All four GitHub Actions workflows triggered by that exact `main` commit completed successfully: Security scan, CodeQL, Validate cloud package, and Build Android APKs. This confirms those workflows passed for the commit; it does not replace physical-device acceptance.
- The live Supabase migration ledger was re-read. It records 042 (conversation read states), 043 (typing states), 045 (FCM delivery retry schedule), and 044 (conversation attachments) as applied. The recorded order places 045 before 044; both are present in the ledger.
- Supabase Edge Function `lifelink-chat-attachments` is ACTIVE at version 3 with JWT verification enabled.
- The latest listed live Render API deployment remains commit `c3a82345bcee55d6e1b424ada88b745d6417a408` (deployment `dep-dcdv8c2dlg0s73bl93kg`). The newer `main` head has not been confirmed deployed to Render. Do not equate a successful GitHub workflow with a Render deployment.
- No authenticated physical-device verification of chat attachment transfer, FCM notification display, chat-channel sound playback, GPS/map behavior, or accessibility/performance has been performed in this check.

## Android FCM notification reliability audit — 2026-12-13

This source review was performed against `main` at commit `e62347711a5a174e8346c9c0c78948523eac7b65`. It is a code-path review, not a claim of successful device delivery or Android test execution.

### Confirmed architecture

- FastAPI persists account-scoped notification inbox rows before attempting high-priority FCM delivery. The Android message payload is data-only, so Android must execute the app's notification-posting code.
- The backend retries transient FCM provider failures through the migration-045 delivery ledger. Provider acceptance is not proof that the device received the message, posted a notification, or played a sound.
- Android maps the FCM event to privacy-safe copy, checks the recipient against the active Supabase session, inserts a local Room update using an atomic insert-if-absent operation, and posts through a high-importance notification channel.
- Android 13+ notification permission is checked before posting. Android channel importance, sound settings, app-level notification settings, Do Not Disturb, and device policy remain OS-controlled.
- The app's Updates screen synchronizes the durable server inbox while that screen's ViewModel is active. That supports eventual inbox recovery when the user opens Updates; it is not a background notification replay mechanism.

### Confirmed Android reliability gap

`LifeLinkFirebaseMessagingService.onMessageReceived` calls `LifeLinkNotifications.showRemoteMessage`, which starts work through the application-wide coroutine scope and returns before the Room write and notification post complete. The callback therefore does not wait for local processing to finish.

There is also a crash window inside the launched coroutine: the local update is inserted before `NotificationManager.notify`. If the process stops after the insert but before the post, a redelivered copy sees the existing row and is treated as already handled, so it can skip the missing banner/sound. The local deduplication gate currently couples inbox insertion and alert delivery without a durable "alert posted" state.

### Required implementation before calling push alerts reliable

1. Move incoming FCM processing to uniquely keyed, durable WorkManager work, carrying only the allowlisted event fields needed for routing and never private message/contact text.
2. Keep recipient/session ownership checks inside the worker immediately before local writes and notification posting.
3. Separate "inbox row exists" from "system alert has been posted" using an explicit, account-scoped delivery state or an equivalent crash-safe protocol. Preserve idempotency and avoid replaying sound for an already-active alert.
4. Handle FCM deleted-message callbacks by scheduling a durable inbox reconciliation, and decide explicitly whether recovered inbox items should produce a delayed system alert or only appear in Updates.
5. Add tests for process interruption between persistence and posting, duplicate delivery, account switching, notification permission denial, and channel routing.
6. Run the exact-head Android unit tests, lint, Detekt, Spotless, and debug build; then validate banners and channel sound on a real Android device with permission and channel settings checked.

No production database migration, provider change, Render deployment, or physical-device test was performed as part of this audit.

## Verified production updates — 2026-12-11

This dated section supersedes older statements below where they conflict with the latest live checks.

- Supabase migration ledger now records 042 (conversation read states), 043 (typing states), 045 (FCM delivery retry schedule), and 044 (conversation attachment metadata). The ledger records both 045 and 044 as applied.
- The live attachment metadata table and `messages.attachment_id` exist. The metadata table has RLS enabled and no direct client grants; the Edge Function uses its server-side privileged context only after participant authorization.
- The live `lifelink-chat-attachments` Storage bucket is private, limited to 10,485,760 bytes, and accepts only JPEG, PNG, and WebP. Supabase-managed `storage.objects` RLS remains enabled; no application policies or ownership changes were added to that table.
- Supabase Edge Function `lifelink-chat-attachments` was ACTIVE at version 2 at the time of this 2026-12-11 snapshot; the 2026-12-12 live check above confirms version 3. It creates signed upload URLs, issues 90-second signed download URLs, and restricts cleanup to unregistered objects owned by the requesting participant.
- Render's environment-variable inventory confirms `FIREBASE_SERVICE_ACCOUNT_JSON` is configured for FCM. The Render API does not contain a Supabase service-role/secret key; privileged Storage actions stay inside the Supabase Edge Function's managed server context. Secret values were not read or copied.
- The disposable PostgreSQL migration-rehearsal workflow passed on commit `e09a4d9` after the metadata-only attachment migration and the updated Storage-RLS-preservation assertions.
- Render API deployment for commit `022b460` is live. Its deployment completed successfully and repeated `GET /health` checks returned HTTP 200. That commit contains the mobile FCM transient-retry worker and the backend signed-URL verification path; later attachment hardening commits changed Android and the Edge Function, not the Render API.
- Migration 045 adds leased, bounded FCM retry scheduling with exponential backoff and jitter. Retries use the current registration token, skip inbox events already marked read, and stop after six total attempts or a permanent failure. FCM provider acceptance still does not prove that Android displayed the notification or played the chat channel sound; device-level delivery remains unverified.
- At the time of this 2026-12-11 snapshot, the Android quality gate was still running. This historical status is superseded by the 2026-12-12 exact-head result above: all four workflows passed for commit `f05d16598cf12d871543a2f4d19fd3cc36811bed`.
- No authenticated real-device attachment transfer or notification/ringtone test has been performed. Keep those as explicit validation items after the remaining Chat 6 implementation is complete.

## Confirmed deployment state

The repository contains migrations beyond 036. The 2026-12-12 live migration ledger is recorded above and confirms migrations 042, 043, 045, and 044 in addition to the previously confirmed migration set. Do not infer that every migration file between those recorded versions is live: only versions explicitly present in the live ledger are confirmed applied.

The previously confirmed sequence is:

1. lifelink_fastapi/sql/001_initial_schema.sql
2. lifelink_fastapi/sql/002_gps_request_location.sql
3. lifelink_fastapi/sql/003_roles_profiles_contacts.sql
4. lifelink_fastapi/sql/004_contact_lifecycle.sql
5. lifelink_fastapi/sql/005_audit_events.sql
6. lifelink_fastapi/sql/006_donor_operational_profile.sql
7. lifelink_fastapi/sql/007_donor_map_chat_contact_sharing.sql (applied 2026-09-29)

The later migrations include conversation blocks, shared rate-limit counters, RBAC normalization, notification/push delivery, security telemetry, and UUID identity enforcement, and the administrator-managed donor restriction flag. Their production application state must be checked against the live migration ledger before any deployment. create_all_tables() (app/db.py) may create model-backed tables and indexes at startup, but it does **not** install PostGIS types, triggers, functions, or row-level-security policies from the migration scripts. It is not a substitute for applying and verifying migrations.

Migration 036 initializes `donor_access_restricted` from the latest explicit `admin.user.update` audit event for each profile when the event includes `target_type='user'`, a matching `target_id`, and a boolean `metadata.after.can_donate` value. A latest `can_donate=false` decision becomes restricted; a latest `true` decision remains unrestricted. It does not infer administrator restrictions from a donor's ordinary opt-out or from unrelated audit actions. Historical events without a target account identifier cannot be safely mapped and require a separate read-only reconciliation before rollout. Replaying migration 036 does not overwrite an already-existing restriction column. The migration has only been rehearsed in disposable PostgreSQL; it has not been applied to production.

No production migration or production-data change was performed as part of the current PR work. Before applying 008–036, reconcile the live migration ledger and schema, take a verified backup, rehearse the exact migration set on a disposable PostgreSQL database, and obtain explicit production approval.

The live database is documented as supporting the initial schema, GPS-based requester locations, requester/donor roles, profiles, controlled contact-request records, contact lifecycle states, append-only audit events, donor operational profiles, and donor map/chat/contact sharing through migration 007. Conversation blocks and later security/push schema must remain marked unverified until the live database is checked.

The Render API endpoint is documented as `https://lifelink-api-uzje.onrender.com/`. Its last recorded live check returned HTTP 200 from `/health` and successfully served `/openapi.json`. Render free-tier cold starts can make the first request slow. This endpoint was not rechecked during the current PR work.

## Live donor database verification — 2026-09-24

The live Supabase database was inspected through the protected GitHub Actions workflow [`diagnose-donor-database.yml`](../.github/workflows/diagnose-donor-database.yml). The inspection was read-only and emitted only aggregate or schema results; it did not expose donor identifiers, names, coordinates, emails, tokens, or database credentials.

The inspection confirmed that the `donors`, `lifelink_profiles`, `request_matches`, and `donor_contact_requests` tables exist. All donor operational columns are present, including `user_id`, `last_location_precision_meters`, `donor_note`, `preferred_contact_method`, `pause_reason`, and `profile_visible`. The live blood-type enum uses the expected labels such as `A+`, `O-`, and `UNKNOWN`; therefore, the current donor-save failure is not caused by a missing migration or blood-type enum mismatch.

The live database contains two profiles and one donor-capable profile with a matching donor row. The donor data has no invalid coordinates, blank display name, invalid service radius, null blood type, or duplicate `user_id`. The one profile without a donor row is not donor-capable and is unrelated to donor setup. Donor location triggers are present. **Do not reapply SQL migrations as a speculative fix.**

Commit `e021b92` adds rollback handling and operation-specific logging to the PostgreSQL donor profile save route. After Render redeploys that commit, a failure will return `donor_profile_save_database_failure` or a sanitized `donor_profile_save_application_failure:<exception type>` instead of an opaque generic 500. The next troubleshooting step is to retry donor setup after deployment and record that operation code.

## Implementation updates in open PR #227 — 2026-12-01

The current implementation branch adds the following code-level work. These changes are in an **open PR** and are not represented as merged or deployed production functionality:

- **Requester location provenance and permission UX:** API-bound location-source values are typed and normalized; the requester UI distinguishes Android Precise and Approximate permissions, uses high-accuracy priority only when fine permission is granted, uses balanced-power priority for coarse-only access, and offers a route to app permissions for upgrading access.
- **Location reliability:** one-shot location requests are cancellable and distinguish timeout, invalid fix, permission denial, and unavailable-service outcomes. The UI retains manual map and coordinate fallbacks.
- **Admin IDS/IPS and audit behavior:** cooldown recording and admission checks use the same window; Retry-After reflects the expiry of the oldest denial still needed to cross the configured threshold; session audit queries include both session-associated and session-targeted events; response-history actor IDs are explicitly typed; and RBAC finding cleanup prunes stale roles without discarding valid sibling evidence or response history.
- **Push and session lifecycle:** Web Push treats provider 2xx responses, including 204, as successful; Android push-token removal uses a body-enabled DELETE contract; sign-out attempts push-registration revocation while the session is still available, preserves cancellation, uses a refreshed access token for remote logout, and always clears local credentials.
- **Backend readiness and backup safety:** startup schema verification checks the required backend privileges for read/write and read-only tables, verifies the subject-block UUID type while the database connection is open, and backup metadata uses per-run temporary files with safe validation errors.
- **Regression coverage:** tests cover the new RBAC reconciliation, cooldown window parameters, concurrent backup temp isolation, Web Push 204 handling, location-priority selection, sign-out ordering/cancellation/token refresh, and the push-token DELETE request body.

The branch has not applied migrations to production, changed production data, or claimed live Render/Supabase acceptance. CI, fresh review, merge, deployment, and live-device checks remain separate gates.

## Current application capabilities

The Android client currently includes Supabase email/password authentication, email-confirmation handling, persisted sessions with refresh-token renewal and one-retry handling for expired access tokens, requester/donor onboarding, authenticated donor identity, permission-aware precise/approximate GPS capture with typed location-source provenance, native MapLibre street maps using OpenFreeMap's Liberty style, tap/long-press location selection, manual latitude/longitude fallbacks, automatic requester map centering when permission is available, device location-settings resolution, bounded and cancellable one-shot location requests with classified timeout/invalid-fix/permission-denied/unavailable states, emergency-request submission, GPS-assisted matching, a dedicated post-submit donor-results state, donor cards, a requester map with request-scoped individual donor pins and a separate donor request-destination map, donor location accuracy display and update controls, donor selection and persisted contact requests, donor accept/decline responses, requester contact-status refresh, accepted-contact email disclosure, offline submission retry, active-request status polling, manual broadcast fallback, and request cancellation. The implicit Manila requester fallback has been removed, and MapLibre now applies the latest GPS target after asynchronous style loading.

The FastAPI service includes PostgreSQL/PostGIS support, Supabase JWT verification, ownership checks, blood compatibility validation, explainable distance matching, donor availability, request matching, contact-request operations, and Render deployment configuration. The PostgreSQL SQLAlchemy models now persist the enum values defined by the Supabase migrations rather than Python enum member names; this addresses a submission-time database failure mode affecting values such as blood type and request status.

## Deliberate privacy boundary

The API may use exact coordinates internally for matching, but donor coordinates are not returned in requester donor-match responses. The requester sees donor distance and estimated travel time. The requester map uses a separate request-scoped endpoint for individual donor pins only while the donor's location share is active. The donor map uses verified facility destinations for eligible active inbox requests. The legacy `/v1/donor-map` approximate-area API remains a separate legacy contract and is not used by the current requester map UI.

## Confirmed privacy behavior — "Active matched requesters only" (2026-09-29)

The following behavior is now implemented in the FastAPI service and the Android client, and is covered by end-to-end tests in `lifelink_fastapi/tests/test_privacy_flows.py`:

1. **Legacy donor map visibility API** — `GET /v1/donor-map` still returns approximate area entries with a freshness timestamp. This endpoint is not used by the current requester map UI. It is not aggregated density and must not be described as a privacy guarantee for individual donors.
2. **Donor control** — donors opt in explicitly via `PUT /v1/donors/{donor_id}/map-visibility` ("Show me on the donor map"), can pause/hide at any time, and see a location-freshness timestamp. Hiding also revokes any live exact-location share.
3. **Location precision** — the current requester map shows an individual donor pin only when a request-scoped active share authorizes the exact location. The donor map uses verified facility destinations and does not use requester GPS.
4. **Matched-requester-only exact location** — `POST /v1/emergency-requests/{request_id}/donors/{donor_id}/location-share` activates sharing for a matched donor that enabled it; `GET .../location` returns exact coordinates only to the requester of that request while a live, unexpired share exists. The donor can revoke at any time (`DELETE .../location-share`), and shares expire when the request is cancelled, fulfilled, or expires.
5. **In-app chat** — `POST /v1/emergency-requests/{request_id}/donors/{donor_id}/conversation` opens a conversation scoped to the requester and donor of one request; messages are stored server-side and readable only by those two users.
6. **Contact details** — phone and email are hidden by default; either participant can explicitly share one field at a time (`POST /v1/conversations/{id}/contact-shares`), and every share writes an append-only audit record.
7. **Tracking policy** — no always-on/background GPS. Donors refresh location while the app is open or when they press an update button.

Migration `lifelink_fastapi/sql/007_donor_map_chat_contact_sharing.sql` adds the supporting tables (`donor_location_shares`, `conversations`, `messages`, `contact_shares`) and the donor map-visibility columns. It was applied to the live Supabase database on 2026-09-29.

## Remaining work

This paragraph is a historical baseline from 2026-10-01 and is superseded by the dated production-verification section at the top of this document. Current outstanding validation includes authenticated real-device attachment upload/download, Android notification receipt and chat-channel sound playback, physical-device accessibility/performance checks, and final consolidated Chat 6 validation after the remaining implementation work is complete. Do not use the historical PR #227 or migration statements below as the current deployment record.

## Fixes landed 2026-10-01 (end-to-end audit remediation)

1. **In-app conversation is now reachable.** `ConversationScreen` and
   `PrivacyViewModel.openConversation` existed but nothing navigated to them, so the
   chat, contact sharing, and conversation-level report/block were dead code. The
   requester now opens the conversation from a matched contact card ("Message <donor>"),
   and a donor opens it from an accepted request ("Message requester").
   `LifeLinkShell` renders `ConversationScreen` when a conversation is open.
2. **Requests now expire on their own.** A background sweeper
   (`_expire_timed_out_requests_forever`, mirroring the location-share sweeper) flips
   open requests past `response_deadline` to `expired` using the same
   `is_request_expired` rule as the lazy read paths, so a timed-out request no longer
   sits in `awaiting_responses` until something happens to read it.
3. **Push notifications are configurable.** `FIREBASE_SERVICE_ACCOUNT_JSON` is declared
   in `render.yaml` (`sync: false`); push is enabled once the operator pastes the
   Firebase service-account JSON into the Render dashboard. See
   `docs/RENDER_DEPLOYMENT.md`.
4. **Release signing is scaffolded.** The release build reads
   `LIFELINK_KEYSTORE_FILE`, `LIFELINK_KEYSTORE_PASSWORD`, `LIFELINK_KEY_ALIAS`, and
   `LIFELINK_KEY_PASSWORD` from the environment or Gradle properties, falling back to
   the debug signing config when unset so CI and local builds keep working. See the
   README "Android release signing" section. A crash-reporting SDK and broader
   automated coverage of the PostgreSQL adapters remain deliberate follow-ups.

The backend now applies a configurable donor location/availability freshness cutoff through `LIFELINK_DONOR_LOCATION_MAX_AGE_MINUTES`, defaulting to 24 hours. Donors older than the cutoff are excluded from new matches; Android source labeling and explicit freshness UX remain follow-up work.

These are implementation or operational follow-ups. They do not imply that the current SQL migrations are missing or that the live donor schema is corrupt.

## Backend audit repair — 2026-11-11

The PR #184 review traced the requester **Request Chat** action across Compose, Retrofit, FastAPI, the PostgreSQL repositories, and the conversation tables. The UI opened a conversation directly, but the PostgreSQL route did not create the corresponding `donor_contact_requests` row, audit event, or donor contact-request notification. That left the chat visible to the requester while the donor inbox and contact lifecycle remained unsynchronized. The route now persists the pending contact request and sends the established notification only for a requester-initiated chat request; donor-side opens remain participant-gated and do not create a new request.

Conversation creation also now uses the existing unique `(request_id, donor_id)` constraint as the race-safe authority. Concurrent opens recover the committed winner instead of surfacing a duplicate-record failure. No migration was required because the constraint and supporting indexes already exist in migration 004/007 and the SQLAlchemy model.

The same audit found an identity-boundary defect in donor operations: a donor row may have an owning authenticated user ID that differs from the row ID, but conversation opening and location-share revocation accepted only the row ID. Both routes now accept the donor row ID or its owning user ID while retaining the existing resource and match checks.

Verification performed on the PR branch: `python3 -m compileall -q app`; full PostgreSQL-backed `python3 -m pytest -q` with `pgserver` installed — **198 passed**, coverage **62.85%**. Added a regression assertion that Request Chat produces a single pending contact record. Render push delivery and Android physical-device verification remain deployment/device checks; they were not claimed as locally verified.

The first UI modernization slice also aligns the shell with the v5 navigation contract: the Settings destination uses a settings icon rather than a profile icon, while the top-right profile shortcut remains available, and the former Messaging heading/empty copy now consistently describes the Chats destination and pending-chat behavior. The Donors destination now exposes the active authenticated match set in a list alongside privacy-safe approximate donor areas, with profile cards opening a dedicated full-screen, privacy-bounded detail view. The request results flow uses the same detail view instead of a cramped dialog; Request chat still dispatches the existing request-scoped conversation API.

The Requests tab now opens historical request details as a dedicated back-safe screen rather than a cramped dialog. It keeps the active/past status distinction, donor-response metrics, contact statuses, and a clear action to reopen the request status flow without treating the history card itself as an active request.

## Security note

This document intentionally contains no Supabase URLs beyond the public API endpoint, no publishable or service-role keys, no database connection strings, no JWT secrets, and no personal or medical information. It is a project-state record for continuity across future maintenance chats.

## Security scan triage — 2026-10-24

The scheduled full-history Gitleaks run on `main` (run 39251627310, commit `f530322d`) failed on one historical value in `.github/workflows/android-build.yml` at commit `ee80ccf`. Inspection of the commit diff confirmed the value used the `sb_publishable_*` Supabase publishable-client-key format; the current workflow references the `SUPABASE_PUBLISHABLE_KEY` GitHub Actions secret instead. Publishable keys are intended for client use and are not service-role credentials.

PR [#114](https://github.com/RamProjector/LifeLink/pull/114) adds a narrowly scoped Gitleaks allowlist for that publishable-key prefix only. The PR's Security scan passed on its first run (run 40079963502). This records scanner triage, not a general assertion that the repository contains no secrets. Any separate database password, service-role key, signing credential, or other Gitleaks finding must still be investigated and remediated. The PR has not been merged at the time of this note.

## Role capability/profile-existence audit — 2026-10-24

PR [#115](https://github.com/RamProjector/LifeLink/pull/115) addresses a mismatch in `MainActivity`: the code described `hasDonorProfile` as distinct from `canDonate`, but initialized it from the server profile's `can_donate` capability flag. That flag can be enabled by switching into donor mode before donor onboarding is complete, so it is not proof that a donor profile exists.

The change checks the authenticated user's actual `/v1/donor-profile` resource before switching back to requester mode, keeps the current role if that lookup fails, and avoids showing a role transition before the server accepts the capability update. CI and device verification are pending; this entry records the audit and intended behavior, not a claim that the change has shipped.


## Three-role RBAC implementation update — 2026-11-28

The current implementation branch standardizes the LifeLink product role model to exactly **Requester**, **Blood Donor**, and **Admin**. The Android app supports requester/donor; Admin remains web-only. Administrative work areas are permissions under the single admin role.

Migration 024 normalizes the historical RBAC registry created by migration 020. It preserves requester/donor, creates admin, consolidates the reviewed administrative permission set under admin, and refuses to remove any legacy role definition while it has an assignment. It has **not** been applied to production. The prior live snapshot reported zero RBAC assignments, but this must be checked again read-only before deployment. Keep RBAC enforcement in observe mode until non-production migration and role/permission acceptance are complete.

This is branch implementation status, not proof that the new schema is live or that the entire requester/donor/admin feature set has passed manual device and browser acceptance.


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


## Donor location eligibility and client recovery — 2026-12-09

PR #247 adds a server-computed `can_request` field to the matched-requester exact-location response. The field is true only for an active, unexpired request with a current donor match, enabled donor consent, fresh server-recorded GPS presence, valid finite coordinates, and no permanent revocation. Android uses this field to gate the request action rather than inferring authorization from local UI state.

The Android matched-location card now exposes an inline retry after a failed location read. The view model clears stale coordinates before retrying, records a location-specific error, and clears that error after a successful response. A unit regression test covers failure followed by successful retry.

Both in-memory and PostgreSQL donor-map paths validate coordinate pairs before returning approximate entries; the exact-location read also rejects invalid stored coordinates. Backend tests cover finite/range validation and eligibility conditions.

This is branch implementation status. The latest-head CI checks and connected-device UI behavior must pass before considering the work verified. The donor map still returns individual anonymous entries rather than aggregated cohorts; sparse-area density risk remains open.


## Donor-map freshness minimization — 2026-12-09

Both donor-map backends now disclose presence freshness only in 15-minute buckets. Server-side freshness eligibility continues to use the original timestamp, so stale donor locations are still excluded at the configured threshold. Regression tests cover bucket boundaries, negative ages, timezone normalization, and timestamp rounding. This reduces activity-timing precision but does not replace donor aggregation or resolve sparse-area density disclosure.


## Role-specific GPS map implementation — 2026-12-11

This section supersedes earlier statements that the requester map must not show individual donor pins or that a donor request-map endpoint does not exist.

### Implemented in the current source branch

- Backend `GET /v1/donors/{donor_id}/request-map` returns one map record per active eligible inbox request with a verified facility destination. It checks the authenticated donor identity, donor capability/setup, active inbox eligibility, declined/withdrawn state, facility verification, and coordinate validity.
- The donor request-map response contains verified facility coordinates only. It does not return the requester's private GPS coordinates. Requests without verified facility coordinates remain available in the inbox but are not mapped.
- The requester map no longer calls the public approximate donor-area feed. It reads request-scoped matched-donor location responses and creates a separate pin only when `shared=true`, request/donor IDs match, and coordinates validate.
- Requester pins are not clustered or grouped. Each marker opens the shared donor-review component. The map remains mounted behind the review screen.
- The donor map is a separate role-specific screen with one request pin per eligible request, a synchronized request selector/preview, a saved-location recenter control, refresh, and navigation to the matching highlighted Available Requests card.
- Exact donor pins are held in ViewModel memory only. They are cleared when the active request changes, donor eligibility changes, a share is revoked, or the next authorization read fails.
- Donor request-map state is scoped to the signed-in donor identity and stale responses are ignored after a decline.

### Current limitations and verification boundary

- Requester exact donor shares are revalidated periodically while the map is visible. Donor request pins refresh periodically and on manual refresh. This is polling-based; a Supabase Realtime revocation/update channel is not implemented or verified by this map slice.
- The donor request map uses verified facility coordinates only. It intentionally does not batch-fetch exact requester GPS coordinates.
- Backend integration tests cover eligible/unauthorized access and separate pins for multiple requests at the same facility.
- Android debug/release build, Detekt/Spotless, unit tests, and UI APK compilation must be checked against the latest exact `main` SHA before calling this complete.
- Physical-device GPS/map behavior, live Render deployment, live Supabase policies, and full instrumentation execution are not claimed verified by source changes alone.


## Chat attachments — source implementation update

- Migration 044 creates the conversation attachment metadata table and `messages.attachment_id`; it deliberately does not alter ownership or policies on Supabase-managed `storage.objects`.
- The private `lifelink-chat-attachments` bucket is provisioned and constrained by the JWT-verified `lifelink-chat-attachments` Edge Function (10 MiB; JPEG, PNG, WebP). The function authorizes conversation participants before issuing signed upload URLs and 90-second signed download URLs. Upload paths are uploader-scoped; cleanup is restricted to unregistered objects owned by the caller. No direct client Storage-object policies were added; `storage.objects` RLS remains enabled and the function uses its server-side privileged context.
- Added server-side metadata registration and message linkage, one-use attachment references, authenticated Storage byte verification (size, SHA-256, decoded image type, EXIF rejection, and pixel limit), and participant-scoped message responses.
- Added Android image selection, normalization/re-encoding, authenticated upload/download, integrity verification, FileProvider opening, account-scoped cache cleanup, and attachment persistence in the Room chat outbox (migration 13→14) so retries reuse the same message idempotency key.
- Added backend image verification, privacy-flow, migration, preflight, and Room migration regression tests. They have not been run in the consolidated Chat 6 validation phase.
- Live Supabase migration application, actual device Storage upload/download, and physical-device notification/audio behavior are not claimed verified.

## Android FCM durable notification processing — 2026-12-13

- FCM data messages are now handed to uniquely named WorkManager jobs instead of launching untracked application-scope work from the Firebase service callback.
- The Updates row carries a `notificationPosted` marker. The Room 15→16 migration defaults historical rows to handled, preventing old inbox history from being replayed as new alerts.
- Incoming events are inserted as not-yet-posted; the worker checks the active account/session under the account write coordinator, persists the privacy-safe inbox entry, posts the local notification, and then marks delivery handled.
- Notification identity uses a SHA-256-derived account tag plus a separate SHA-256-derived event tag, so hashCode collisions cannot make distinct events replace one another. PendingIntent data URIs are event-specific as well.
- Account cleanup recognizes both the legacy account-only tag and the new event-scoped tag prefix, so signing out after an app upgrade also clears notifications created by older versions.
- If a worker is retried after posting but before marking, it checks Android's active notifications using the exact account-and-event tag before posting again.
- Notification permission denial leaves the event in the inbox without claiming an alert was posted. Foreground chat suppression is recorded as handled.
- This does not prove provider delivery, Android OS presentation, sound audibility, or behavior on every OEM/device. Automated migration/worker tests and physical-device verification remain required.
- Firebase's deleted-message callback now schedules a network-constrained, account-guarded durable inbox sync. It restores missed entries to Updates; it does not fabricate a fresh sound/banner for messages Firebase explicitly dropped.
