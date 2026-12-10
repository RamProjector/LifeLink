# LifeLink Backend-to-UI Function Audit — 2026-12-11

**Repository:** `RamProjector/LifeLink`  
**Audited branch / baseline:** `main` — `502b4c0a3e1009a060128db3aa5ad6707321a80e`  
**Scope:** Android Compose UI → ViewModels → repositories/API client → FastAPI routes → SQLAlchemy stores / notification delivery.  
**Status:** Source-level audit. This is not a claim that live Supabase, Render, FCM, or physical-device behavior was exercised.

## 1. Function map

| User-facing area | Android UI / state | Client data path | Backend contract | Audit focus |
|---|---|---|---|---|
| Sign-in, registration, recovery | `feature/auth/AuthScreen.kt`, `AuthViewModel.kt` | `core/auth/SupabaseAuthRepository.kt` | Supabase Auth + `/v1/profile` | Confirmation, token refresh, profile bootstrap, session/account isolation |
| Account profile and role | `MainActivity.kt`, `LifeLinkShell.kt` | `LifeLinkApi.upsertProfile/getProfile` | `PUT/GET /v1/profile` | Distinguish display role from server-enforced capabilities |
| Request creation/edit/history | `EmergencyRequestScreen.kt`, `EmergencyRequestViewModel.kt` | `EmergencyRequestRepository.kt` | `/v1/emergency-requests` and subroutes | Idempotency, editability, stale status, retries, cancellation/fulfilment |
| Donor setup/profile | `BecomeDonorScreen.kt`, `BecomeDonorViewModel.kt` | `DonorProfileRepositoryImpl.kt` | `/v1/donor-profile` | Enrollment, required fields, profile ownership, save/refresh consistency |
| Donor inbox/availability | `DonorScreen.kt`, `DonorViewModel.kt` | `DonorRepository.kt` | `/v1/donors/{id}/requests`, response, availability | Legacy/current donor API overlap, polling, stale inbox, response state |
| Donor map and exact location | `DonorMapScreen.kt`, `MatchedDonorProfileScreen.kt`, `PrivacyViewModel.kt` | `PrivacyRepositoryImpl.kt` | `/v1/donor-map`, map visibility, location-share routes | Approximation, consent, expiry/revocation, stale response handling |
| Conversations | `MessagingScreen.kt`, `ConversationScreen.kt` | `PrivacyRepositoryImpl.kt` | `/v1/conversations`, messages, saved messages, contact share, report/block | Participant authorization, ordering, send/retry, sync/reconnect |
| Activity/notifications | `UpdatesScreen.kt`, `UpdatesViewModel.kt` | `UpdatesRepository.kt` | `/v1/notifications`, read, read-all; FCM token routes | Visible sync failures, event taxonomy, local/remote reconciliation |
| Health facilities | request/map UI | `LifeLinkApi.nearbyHealthFacilities` | `GET /v1/health-facilities/nearby` | Empty vs unavailable vs failure, provider attribution |
| Push registration | app startup + `PushTokenRegistrationWorker` | `PUT/DELETE /v1/push-token` | FCM token persistence and backend delivery | Token refresh, invalid-token cleanup, actual device delivery |

## 2. Confirmed findings

### F1 — Activity actions can fail silently (Android, confirmed)

- `UpdatesViewModel.refresh()`, `markRead()`, and `markAllRead()` wrap repository calls in `runCatching` and discard the result.
- The periodic sync loop also suppresses non-cancellation errors without exposing a state to the screen.
- `UpdatesRepository` correctly throws on failed HTTP responses, so the failure exists but is hidden by the ViewModel.
- Result: the activity list can remain stale and read-state changes can fail without any user-visible retry/error feedback.

**Recommended repair:** expose a small `UpdatesUiState` (refreshing, action-in-progress, and recoverable error), preserve locally cached updates, provide retry, and only show success after the server/local operation succeeds. Keep cancellation propagated.

### F2 — Legacy and current donor contracts coexist (confirmed; impact needs call-site verification)

- Current self-service profile contract: `/v1/donor-profile`, `/presence`, `/availability`.
- Legacy workspace contract: `/v1/donors/{donor_id}`, `/presence`, `/availability`, `/requests`, and `/response`.
- Android exposes both sets in `LifeLinkApi.kt`; the current setup repository and the older donor workspace repository use different paths and response models.
- The backend enforces ownership for the path-based donor routes and derives the current profile identity from the authenticated principal.

**Recommended repair:** map every live UI action to its intended contract, test that both paths read/write the same canonical donor record, then retire only genuinely unused legacy paths. Do not remove a route based on naming alone.

### F3 — Request refresh has a nullable failure boundary (confirmed; caller semantics need verification)

- `EmergencyRequestRepository.refreshActiveRequest()` returns `null` for unsuccessful HTTP responses and empty response bodies.
- This collapses “not found/no active request” and “server/network/API failure” into the same nullable result at this repository boundary.

**Recommended repair:** use an explicit result type that distinguishes a legitimate absent request from transport/HTTP/decoding failures. Preserve the last known active request on transient failures and show a retryable state.

### F4 — Notification event taxonomy is only partially represented in the client (confirmed)

- Backend durable notification creation currently emits event types including `contact_request`, `donor_response`, `location_share`, `message`, and `contact_share`.
- The client maps these to safe local categories; unknown values become `SYSTEM`.
- Request status and some contact updates are also synthesized locally from observed app state, rather than being guaranteed server notification records.

**Recommended repair:** define and test one shared event-type contract; avoid presenting local observations as proof that a push notification was delivered. Ensure duplicate delivery remains idempotent by notification ID.

### F5 — Polling and push are separate mechanisms (confirmed)

- Donor inbox refresh is polled by the ViewModel every 30 seconds.
- Activity notification sync is polled every 60 seconds.
- FCM token registration is a separate startup/worker path; durable notification listing is a separate API path.

**Recommended repair:** keep polling as a recovery/fallback mechanism, expose its last successful sync and failure state, and verify FCM delivery independently. Do not treat successful token registration as proof that a notification reached Android.

## 3. Route inventory from the active PostgreSQL FastAPI app

- Profile: `GET/PUT /v1/profile`
- Activity: `GET /v1/notifications`, `PATCH /v1/notifications/{id}/read`, `POST /v1/notifications/read-all`
- Push token: `PUT/DELETE /v1/push-token`
- Request lifecycle: create, list, detail, editable, edit, repost, cancel, fulfill, contact selected donors, contact list/status, report/block, manual broadcast
- Donor lifecycle: current `/v1/donor-profile` family and legacy `/v1/donors/{donor_id}` family
- Map/privacy: donor map, map visibility, location-share activation/revocation, matched exact location
- Messaging: conversations, messages, saved messages, contact shares, report, block
- Facilities: nearby health facilities
- Operational: health/readiness, admin/audit/security endpoints

## 4. Priority order for implementation

1. **P0 — Make failures visible and recoverable:** activity sync/read actions; request refresh result semantics; donor refresh failure visibility.
2. **P0 — Verify canonical donor path:** prove current profile setup and donor inbox operate on the same user identity and donor row; test availability changes and matching consequences.
3. **P1 — Request lifecycle state correctness:** distinguish absent, expired, rejected, pending, and temporarily unavailable; ensure no optimistic false success.
4. **P1 — Messaging reliability:** inspect send idempotency, history pagination/ordering, reconnect behavior, and message authorization; add only features supported end-to-end.
5. **P1 — Notification reliability:** event taxonomy, account-scoped persistence, duplicate handling, push token refresh/cleanup, Android notification channel and permission behavior.
6. **P2 — Facilities/map and profile polish:** empty/error states, stale data, attribution, accessibility, and responsive layouts.

## 5. Guardrails

- No destructive production database changes or schema changes without migration/preflight and explicit approval.
- Do not add mock success, fake delivery receipts, fabricated unread counts, typing indicators, or nonfunctional attachment controls.
- Do not remove a backend route until Android and any other clients have been checked for call sites.
- Preserve account scoping and server-side authorization; UI role state is never authorization.
- Keep local cached data available during transient outages, but label it as cached/stale when appropriate.
- A passing CI run is not proof of live FCM delivery, GPS behavior, or physical-device UX.
- Each repair needs a regression test at the layer where the defect exists and a full quality-gate run before being considered complete.
