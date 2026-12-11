# LifeLink role-specific GPS maps and location-sharing privacy

**Updated:** 2026-12-11  
**Scope:** requester donor pins, donor request-destination pins, and request-scoped location disclosure.

## Requester map — one pin per shared donor

The requester map is not a public donor-discovery map. It shows one individual marker for each eligible donor whose location is actively shared for the requester's current request.

Android reads each candidate through the existing request-scoped matched-donor location endpoint. A marker is created only when the server response confirms all of the following:

- The donor is matched and eligible for the active request.
- The donor's location share is currently active and not revoked or expired.
- The returned request ID and donor ID match the selected request and candidate donor.
- Latitude and longitude are finite and within geographic bounds.

The client does not fall back to donor profile coordinates, approximate areas, or the legacy public `/v1/donor-map` feed. It does not cluster, merge, or compact donor markers. Each marker has its own donor identity mapping and opens the shared donor-review screen. The map remains mounted behind that review so Back preserves the current map camera.

When no donor has an active share, the map shows no donor pins. Donor review remains available through the normal request workflow; the map does not add a donor directory or donor list drawer.

The Android requester map revalidates locations while visible and clears stale pins when the active request changes, the donor is no longer eligible, a share is revoked, or an authorization read fails. The current implementation uses periodic refresh. A realtime revocation event path has not yet been verified, so revocation visibility is bounded by the refresh interval rather than guaranteed instant delivery.

## Donor map — one pin per eligible request

The donor map is a separate role-specific experience. It maps eligible blood requests, not donors.

### Backend contract

`GET /v1/donors/{donor_id}/request-map` returns one map record for each request in the signed-in donor's active eligible inbox when that request has a verified facility destination.

Authorization and filtering:

- Authenticated principal must match the requested donor identity.
- Donor participation capability and completed donor setup are required.
- The source dataset is the donor's server-authorized active inbox.
- Declined and withdrawn matches/contacts are excluded.
- The request must still be active and within its response deadline.
- The associated facility must be verified and have valid coordinates.
- The response uses facility coordinates only. It does not expose the requester's private GPS coordinates.
- Requests without a verified facility destination remain in Available Requests and are not given fabricated coordinates.

The exact request-location endpoint remains separate and is fetched lazily only when the donor explicitly opens the request's location action. It must not be used to eagerly fetch all request coordinates for the map.

### Android interaction

- One marker per request ID; overlapping requests at the same facility remain separate records.
- Marker and compact request-list selection are synchronized.
- Selecting a request shows a concise preview with blood type, units, urgency/status, facility, area, and distance.
- **Open in Available Requests** navigates to the exact matching request card and highlights it.
- Returning to the map restores the selected request and recenters on it.
- The map offers a saved-donor-location recenter control and a refresh action.
- The request list contains request summaries only, never donor profiles.

## Legacy donor-area contract

The older `GET /v1/donor-map` response and Android `DonorMapArea` model describe approximate donor areas. They are no longer used by the requester map UI. Do not describe those entries as anonymous aggregation: the old response could still expose one approximate entry per donor and did not guarantee a minimum cohort size.

Keep the legacy backend contract and database objects until all deployed clients and consumers are traced. Do not remove production schema or data as part of this UI change.

## Audit and privacy safeguards

- Exact donor pins are held in Android view-model memory only; they are not written to Room or analytics.
- The backend rechecks the request-scoped share on every exact-location read.
- Revocation, expiry, request completion, or donor ineligibility must make the next authorization read return no usable pin.
- Exact coordinates must never appear in logs, notification payloads, analytics, accessibility descriptions, or the donor-review text.
- Verified facility coordinates are public destination coordinates, not requester GPS. The donor map must continue to use only the facility location returned by the authorized request-map endpoint.

## Verification status

- Backend request-map authorization and verified-facility filtering have been implemented and covered by PostgreSQL integration tests, including multiple requests at the same facility.
- Android requester and donor map screens, pin callbacks, request selection, and shared donor review are implemented in the current branch.
- Android debug/release builds, Detekt/Spotless, unit tests, and UI APK compilation remain CI acceptance gates.
- Live Render deployment, live Supabase state, physical-device GPS behavior, and full instrumentation execution are not claimed verified unless their corresponding checks are explicitly green.
