# LifeLink Map, Request Review, and Realtime Reliability — Implementation Prompt

**Prepared:** 2026-12-11  
**Audited source baseline:** `main` at `8d3fc4ee5526730165ee141ef0f85fec0f073e1c`  
**Scope:** Android requester/donor map experiences, donor/request review, request creation/editing, role navigation, Supabase-backed durable updates and realtime refresh.

This is an implementation brief based on source inspection. It is not a claim that the requested behavior is already complete or that live Supabase/Render/FCM/device behavior was tested.

---

## Copy-ready implementation prompt

Continue work in `RamProjector/LifeLink` from the current `main` head. Implement the improvements below end-to-end, not as decorative UI. Trace each feature through Compose screen → ViewModel → repository → API contract → FastAPI/PostgreSQL → Supabase schema/RLS/Realtime where applicable. Keep LifeLink's donor/request matching domain; use TACResQ only as a generic reference for map clarity, camera continuity, pin emphasis, and role-aware controls. Do not import TACRU dispatch workflows.

Work in small, validated slices, commit directly to `main` only after each slice passes its relevant tests and the full configured CI suite. Do not leave placeholder controls, fake map data, fake realtime success, or undocumented partial features.

### 1. Role-specific GPS map experiences

**Requester map**
- Show individually authorized donor pins relevant to the requester's active request. Do not show approximate donor-area markers, anonymous bands, density zones, heatmaps, or grouped donor areas.
- Tapping a donor/map pin must open the same shared donor-review component used by the donor-review/list flow. Do not show a different, reduced detail page depending on whether the donor was opened from a pin or a list.
- Remove anonymous approximate donor-area pins entirely. Show individual donor pins only when that donor has an active, request-scoped location share and the backend authorizes the current requester to view it. Never derive a pin from a donor profile's stored coordinates or the legacy public donor-map endpoint.
- Each individual donor pin must correspond to one eligible donor in the active request context. Tapping it opens the same shared donor-review component as the donor list. The review's **Show location** action may focus the map only on the currently authorized, request-scoped donor location. If no active share exists, do not show a pin; retain donor review through the non-map list.
- Remove redundant donor-list cards/strips from the map surface if pins and a dedicated pin drawer already provide the same information. Do not add a second donor directory inside a map options drawer.

**Donor map**
- Make the donor role's map a distinct destination/content mode, not the requester's donor-discovery map with only a renamed title.
- Show available request pins that the signed-in donor is authorized and eligible to view. Use actual server-backed request data and coordinates; never demo fixtures in production.
- Provide a drawer/list of the visible request pins, synchronized with map selection. The drawer is for request pins and their short summaries, not a duplicate list of donors.
- Tapping a pin may show a compact preview. Double-tapping a request pin opens its full request page/detail. Provide an accessible single-tap alternative (for example, a preview with an explicit Open request action); do not make double-tap the only discoverable route.
- The donor request page must include **Show location** when an authorized request location is available. Open the donor map focused on that request.
- Keep request pin and drawer content consistent with the donor's Available Requests inbox; acceptance/decline must update both.
- Use role-specific map controls: recenter on donor/current location, map/list drawer, refresh/sync state, and only filters supported by returned data. Do not show requester-only donor visibility controls to requesters or donor-only availability controls to requesters.

### 2. Map navigation, selection, and responsive layout

- Treat the full-screen map as a real navigation subpage with its own title, back behavior, saved state, and system Back handling—not a modal bottom sheet.
- Replace the request-creation map's current `ModalBottomSheet` full-map presentation with a dedicated map subpage. The inline preview remains compact; the full map uses the entire available window and a responsive controller arrangement.
- Arrange map controllers for compact phones, landscape, medium, and expanded widths. Controls must not overlap the map pin, map drawer, system bars, keyboard, or one another. Respect safe drawing/IME insets and 48dp touch targets.
- Preserve camera state when opening a pin/request detail and returning: center, zoom, bearing/tilt if used, selected pin, and active filters. Returning must not jump to the original/default center.
- Make the most recently selected pin visually obvious and larger than other pins. Restore normal styling when selection changes or clears.
- Keep camera movement stable during refreshes and filter updates; do not reset the viewport just because unrelated Compose state changed.
- Provide distinct loading, empty, stale, offline, and error states. Retry must not erase the last known camera position or create duplicate requests.
- The pin drawer and map selection must remain synchronized, including after realtime updates.

### 3. Donor review consistency and location actions

- Create/reuse one shared donor review component for donor selection/list and map-pin navigation.
- Include only information needed to make the matching decision: donor display identity where authorized, blood type, approximate distance/travel estimate, availability/match status, and the next action.
- Remove lengthy explanatory paragraphs from the primary review surface. Put optional explanations behind small info buttons/dialogs that open only when tapped.
- Add **Show location** on the requester-side donor review. It must use the request-scoped backend authorization and existing location-share rules; never invent coordinates or fall back to a different donor's location.
- Keep the same review content and actions when navigating back from the map.

### 4. Request creation and editing

- Simplify the review/preview step: concise summary first, editable sections, essential status only. Long explanations belong behind info buttons/dialogs.
- Remove the **Use assisted donor ranking** checkbox. Matching should be automatic and consistent; do not require users to opt into a second matching mode. Before changing the payload/schema, trace `ai_matching_enabled`, server defaults, sorting behavior, stored historical drafts, and tests. Preserve compatibility for existing saved drafts and old API clients. Prefer one stable default matching strategy unless a product requirement proves two modes are needed.
- Remove redundant pledge-style checkbox rows from the visible review page, but do not silently discard the meaning of the existing `genuine_request_confirmed` and `sharing_consent_confirmed` server fields. Replace them with one concise, explicit confirmation step/dialog at submission that clearly states the request is genuine and the listed details will be shared with eligible donors. The user must affirmatively choose **Confirm and submit**; **Review details** returns without submitting. Keep backend validation and auditability aligned with the new UI.
- Make editing discoverable from the active request page and provide a dedicated **Edit request** subpage. Populate it from the server-approved editable request, preserve immutable fields and request identity, and show exactly which fields are editable.
- Include a visible **Cancel editing** action that discards only unsaved edits and returns to the active request without changing the server record. Confirm only if there are unsaved changes.
- Save must show progress, prevent duplicate submission, retain edits on failure, and show a clear retryable error. Refresh failure after a server-confirmed save must not report the save as failed.
- Keep server rules: only the request owner may edit; edits are allowed only while the request is eligible/pending and before donor contact/response; the backend remains authoritative. Do not expose edit controls for terminal or contacted requests.
- Fix the currently confusing split between request-creation wizard editing and active-request editing. They are different flows and must not share ambiguous labels/actions.

### 5. Supabase-backed updates, retention, and Render resilience

The app currently has a Render-hosted FastAPI path with PostgreSQL-backed durable notification records and FCM sending. Keep that business API as the authoritative write path unless a reviewed database transaction/RPC explicitly replaces it. Do not let Android write directly to protected tables to bypass Render.

Implement Supabase as the durable event and realtime layer:
- Persist request lifecycle and donor response events in Supabase/PostgreSQL with stable event IDs, request ID, actor/recipient IDs, event type, created timestamp, and deduplication key. Retain durable in-app history even when Render/FCM is unavailable.
- Donor acceptance/decline must commit to the authoritative database transaction first. The requester and donor inboxes should observe the committed state through Supabase Realtime as soon as possible; a Render wake-up/cold start must not be the only way the other device learns about a committed update.
- Use authenticated, private, request-scoped Realtime channels or an appropriately secured database-change subscription. Verify recipient/participant access with RLS and server-side checks. Do not publish sensitive coordinates, contact details, or private request notes in public channels.
- Prefer Supabase Broadcast with database triggers for scalable, private event delivery where appropriate; Postgres Changes may be used for a simpler initial implementation if measured scale and RLS behavior are acceptable. Keep the implementation compatible with the stable Supabase Kotlin SDK already selected by the project; do not adopt an alpha SDK release solely to add realtime.
- Realtime events are hints to refresh authoritative request/notification state, not trusted commands. On reconnect, app resume, token refresh, channel error, or sequence gap, fetch the durable state and reconcile by event ID/version.
- Keep polling/API refresh as a fallback when Realtime is disconnected. Display connection/sync state without blocking accept/decline actions unnecessarily.
- Use idempotent donor response writes and a unique constraint/event key so retries cannot create duplicate acceptance events or notifications.
- Define retention explicitly for request history and notification/event history; do not delete active requests or accepted donor responses during cleanup. Keep terminal history and timestamps. Add indexes for recipient/request/time queries.
- Verify that Supabase Realtime replication/publication is enabled for only the required tables and that RLS policies cover requester, selected/eligible donor, accepted donor, and unrelated account cases.
- Never expose Supabase service-role/secret keys in Android. Client subscriptions must use the signed-in user's JWT.
- FCM remains a supplementary OS notification channel. Realtime/in-app state and durable history must work if FCM delivery or Render push sending is delayed. Do not claim a banner/ringtone was delivered based only on token registration or event creation.

### 6. Role style and navigation

- Keep requester and donor top-level destinations clear and role-specific. Donor tabs should say **Available Requests**, **Map**, and **Messages** where appropriate; requester tabs should remain request-focused.
- Role switching must update navigation, map data, actions, and screen state together. Do not leak stale selected requests, donors, pins, drawers, or camera targets across roles/accounts.
- Preserve the user's last map camera separately per role and account.
- Keep one clear primary action per screen. Avoid nested cards, redundant descriptions, duplicate donor lists, decorative toggles, and controls with no end-to-end action.

### 7. Testing and release criteria

Add tests before marking each item complete:
- Shared donor review renders identically from list and pin entry points.
- Requester map pins represent individual donors only when request-scoped location authorization is active; no anonymous area pin, approximate donor-area marker, density zone, or heatmap is rendered.
- Requester map and donor map render different authorized datasets and controls.
- Donor request pins match Available Requests results; unavailable/ineligible requests never appear.
- Pin preview → full request → Back restores exact camera/zoom/filter/selected pin.
- Selected marker is visibly emphasized and reverts correctly.
- Drawer selection and pin selection remain synchronized.
- Full-map subpage works on compact, landscape, medium, and expanded layouts, with system Back and explicit back button.
- Request edit entry point is visible only in allowed states; cancel editing does not write; successful save updates; failure preserves draft; concurrent/stale edits are rejected.
- Confirmation dialog preserves explicit genuine-request and sharing acknowledgement; no assisted-ranking checkbox remains.
- Realtime tests cover authorized requester/donor, unrelated user denial, duplicate event, disconnect/reconnect, token refresh, stale event, and Render/FCM unavailable fallback.
- Database tests cover atomic response + event creation, retention, idempotency, and RLS. Do not apply production migrations without preflight and approval.
- Run unit tests, API tests, SQL/RLS tests, Android UI tests, debug/release builds, static analysis, and all repository CI checks against the exact final SHA. Report any manual live-device/production acceptance that remains untested.

### 8. Explicitly do not add

- No public exact-location donor directory.
- No fabricated request pins or coordinates.
- No duplicate donor directory/list inside the map drawer.
- No fake realtime, notification, acceptance, or FCM delivery success.
- No assisted matching opt-in checkbox.
- No redundant pledge checkbox rows; preserve explicit confirmation semantics with a concise confirmation dialog.
- No modal-sheet masquerading as the full-screen map page.
- No unnecessary descriptions on primary screens; use tap-to-open info dialogs for optional detail.
- No destructive production data cleanup, broad schema rewrite, or direct client write bypass of the authoritative API.
- No copying TACResQ emergency dispatch logic into LifeLink.

---

## Verified current-source findings

| Area | Current source evidence | Finding |
|---|---|---|
| Requester donor map pin | `feature/privacy/DonorMapScreen.kt` | Anonymous area pin opens `DonorAreaDetailsScreen`; the matched-donor strip opens `MatchedDonorProfileScreen`. These are different review experiences. |
| Donor role map | `core/navigation/LifeLinkShell.kt` | Both roles currently route `ShellTab.MAP` to the same `DonorMapScreen`. Donor role changes labels, but the map content is not a donor request map. |
| Map contents | `core/location/MapLibreLocationPicker.kt` | Current donor map markers are `DonorMapArea` entries; no request-pin marker model or request-detail callback is wired into this map. |
| Map camera | `MapLibrePrivacySafeDonorMap` | Current code avoids resetting the camera for unrelated Compose updates, but it does not expose/save the user's live camera and selected marker for navigation round trips. |
| Request full map | `feature/emergencyrequest/EmergencyRequestScreen.kt` | The expanded picker is currently shown in a `ModalBottomSheet`, not a dedicated navigation subpage. |
| Request edit backend/client | `EmergencyRequestViewModel.kt`, `LifeLinkApi.kt`, `ActiveRequestScreen.kt` | Edit actions, API contracts, and an active-request edit dialog exist. The user-reported failure is not yet proven to be a missing backend feature; inspect visibility, eligibility state, navigation, and live API behavior. |
| Request review options | `EmergencyRequestScreen.kt` | Review currently includes two confirmation check rows and an assisted donor ranking checkbox. ViewModel validation requires genuine-request and sharing confirmations. |
| Donor request card | `feature/donor/DonorScreen.kt` | Inbox cards show blood type, units, urgency, facility, area, distance, accept/decline, and message requester; there is no Show location action in this card. |
| Donor profile review | `MatchedDonorProfileScreen.kt` | It shows approximate distance and estimated travel, with an approximate-location explanation; it has no map action. |
| Durable notifications | `lifelink_fastapi/app/main_postgres.py` | Notification rows are persisted in PostgreSQL; the API exposes account-scoped list/read operations. FCM sending is separate and can fail without rolling back the request/message. |
| Donor acceptance | `DonorRepository.kt` and donor response API | Acceptance currently writes through the Render-hosted API and then updates local Room state. There is no verified Supabase Realtime subscription in this inspected path. |
| Donor/request source contracts | `LifeLinkApi.kt`, `DonorRepository.kt` | Donor inbox currently uses legacy `/v1/donors/{donorId}/requests` contract; trace it against the current donor-profile contract before adding request coordinates or map-specific endpoints. |

## Research references

- Supabase Realtime subscriptions: https://supabase.com/docs/guides/realtime/subscribing-to-database-changes
- Supabase Realtime authorization: https://supabase.com/docs/guides/realtime/authorization
- Supabase Postgres Changes: https://supabase.com/docs/guides/realtime/postgres-changes
- Supabase Row Level Security: https://supabase.com/docs/guides/database/postgres/row-level-security
- Supabase Kotlin stable API reference: https://supabase.com/docs/reference/kotlin/v2
- Android adaptive layouts: https://developer.android.com/develop/ui/compose/layouts/adaptive

**Research decision:** Supabase documents Broadcast as the recommended scalable/security-oriented option and Postgres Changes as simpler but less scalable. The Kotlin v4 docs are currently alpha; use the project's compatible stable Kotlin SDK unless a deliberate SDK upgrade is separately tested.


---

## 8. Follow-up source verification — current main

**Verified against:** `main` at `8ec5ca9c9b109495378970c90e707749b63eef6b`  
**Verification date:** 2026-12-11  
**Purpose:** Record implementation blockers found by tracing the actual Android and FastAPI contracts before changing behavior.

### Confirmed contract gaps

1. **The current full-screen map is a donor-discovery map, not a role-aware request map.**
   - `feature/privacy/DonorMapScreen.kt` consumes `PrivacyUiState.map` and `eligibleDonors`.
   - Its map source is `GET /v1/donor-map`, whose `DonorMapOut` contract is explicitly approximate donor areas.
   - `core/navigation/LifeLinkShell.kt` routes both role map destinations through the same `DonorMapScreen`. Changing only the title or selected tab would not create a donor request map.
   - There is no request-pin endpoint or request-pin response model in the inspected Android API contract.

2. **The donor inbox does not currently contain the data needed to draw request pins.**
   - FastAPI `DonorInboxItem` currently returns request ID, blood type, units, urgency, facility name, area, distance, status, and response time.
   - `donor_request_inbox_postgres` builds this list from `SqlAlchemyDonorStore.inbox(donor_row.id)`, so the existing query already has an eligibility/match boundary that must be retained.
   - The response does not include request coordinates, a map-safe location representation, or a version/updated timestamp.
   - Android `DonorRequestResponse`, `DonorRequest`, and Room `DonorRequestEntity` likewise have no coordinate or map-location fields.

3. **Exact-location APIs already in the repository have a different meaning and must not be reused incorrectly.**
   - Existing `/v1/emergency-requests/{requestId}/donors/{donorId}/location` returns a donor's exact location to a matched requester only while an active, unexpired donor location share exists.
   - That is not the requester's location being shown to an eligible donor. A separate request-location authorization contract is needed before a donor map can expose request coordinates.
   - Facility coordinates exist in the backend facility model, but the inbox currently exposes only facility name and area. A missing facility must remain a non-mappable approximate area; never fabricate a coordinate.

4. **Supabase is configured as a client connection target, but Android Realtime is not implemented in the inspected dependency graph.**
   - `LifeLinkAndroid/app/build.gradle.kts` includes Retrofit, Room, MapLibre, Firebase Messaging, and standard Android dependencies; it does not include a Supabase Kotlin client or Realtime dependency.
   - The app build config contains a Supabase URL and publishable key, but configuration values alone do not create an authenticated channel, durable event contract, or RLS authorization.
   - No Realtime subscription, request event table, or `supabase_realtime` publication was found in the searched application/migration sources.
   - Existing donor acceptance remains a FastAPI write via `POST /v1/donors/{donorId}/requests/{requestId}/response`; its transaction and notification behavior must remain authoritative until a reviewed replacement is proven.

### Safe implementation order after this verification

1. Define a donor-authorized **request location** response separately from donor exact-location sharing. It must enforce authenticated donor identity, eligible match, active request state, and the product's intended location precision. Decide whether it returns a verified facility point or a deliberately approximate request area; do not default to exact coordinates.
2. Add backend contract and authorization tests for eligible donor, unrelated donor, requester, expired/cancelled request, and request without a verified facility/location.
3. Extend Android domain/Room/API models only after the response contract is settled; include a Room migration and migration tests.
4. Add the donor request map as a distinct destination using the same eligible inbox source, not the public approximate donor map. Ensure drawer and inbox share one repository state.
5. Add the selected-request detail/open action and map camera state only after the request map data is real.
6. Select and pin a compatible Supabase Kotlin SDK version, then implement private authenticated Realtime plus authoritative API reconciliation and reconnect fallback. Do not claim Realtime until subscription authorization and convergence tests pass.

**No functional behavior is claimed complete by this verification.** The current map remains shared donor discovery; donor request pins and Supabase Realtime are not implemented. This section records verified source facts to prevent an unsafe UI-only implementation.


## Follow-up implementation update — role-specific maps

**Supersedes:** the earlier "Confirmed contract gaps" statements that there was no donor request-map endpoint or that Android still routed both roles through the same map.

### Current source behavior

1. **Requester map:** one independent donor pin per currently authorized request-scoped donor location share. Android reads the existing matched-donor location endpoint for eligible donors and accepts only matching request/donor IDs, `shared=true`, and valid coordinates. The public approximate donor-area endpoint is no longer used by this UI. There is no clustering, grouping, heatmap, or donor list drawer.
2. **Donor map:** a distinct role-specific screen uses `GET /v1/donors/{donor_id}/request-map`. The endpoint derives data from the donor's active eligible inbox and returns verified facility coordinates only. It does not expose requester GPS. Multiple requests at the same facility remain separate records/pins.
3. **Selection:** donor map request selection opens the matching Available Requests card and highlights it. The selected request ID is retained across the map/inbox tab round trip. Requester donor pins open the shared donor-review component while keeping the map mounted behind it.
4. **Invalidation:** requester pin reads are periodically revalidated; request map responses are generation-guarded so an older response cannot restore a declined request pin. Account/request state is used to hide stale pin datasets.
5. **Tests:** backend integration coverage verifies two requests at one verified facility remain two pins and unauthorized donor access is denied. Android unit/UI test sources cover authorized requester pins, stale pin clearing, marker review navigation, and donor request selection.

### Verification boundary

This update records source implementation, not live deployment. Check all CI workflows against the exact current `main` SHA. Android debug/release compilation and UI APK compilation are distinct from actually running instrumentation tests on a device. The map slice still uses periodic refresh rather than verified Supabase Realtime delivery for revocation.
