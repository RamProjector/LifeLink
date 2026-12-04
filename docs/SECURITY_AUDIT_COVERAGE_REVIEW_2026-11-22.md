# LifeLink API Audit Coverage Review

**Review date:** 2026-11-22  
**Scope:** Repository review of `lifelink_fastapi/app/main_postgres.py`, `app/admin_api.py`, `app/db_models.py`, and `app/db.py`.  
**Status:** Static code review only. No production database changes or live traffic tests were performed.

## Existing controls confirmed

- The API has a shared `audit_events` writer in `app/admin_api.py`.
- Admin dashboard, user listing, user capability updates, audit reads, and error reads write audit events.
- Admin access is checked server-side using the configured admin user allowlist.
- Audit metadata is recursively redacted and bounded before being returned by admin endpoints.
- The main API has exception handlers that best-effort record database and unexpected API failures.
- Middleware records failed `/v1/admin/` responses and now captures 401/403 denials across `/v1/` routes. When a valid authenticated principal is available, the activity middleware records the real actor; missing, malformed, expired, or unverifiable credentials use a system-attributed denial event containing only route template, method, status, safe error class, and correlation ID. Authorization headers and caller-supplied identity values are never persisted.
- The admin audit API supports limit/offset and action filtering, but the current response does not expose a total count.

## Route-level coverage matrix

“Explicit event” means the route contains an explicit call to the audit writer or request-store audit method in its handler. This review does not count general error logging as a successful-operation audit event.

| Route / operation | Risk / data sensitivity | Explicit success audit found | Recommended treatment |
|---|---|---:|---|
| `PUT /v1/profile` | Account role/capability/profile changes | Added in this PR | Record create/update and changed field names only; no email or display-name values |
| `PUT /v1/push-token` | Push endpoint credential registration | Added in this PR | Record add/update outcome with actor, session, and correlation; never record token. The authenticated DELETE /v1/push-token endpoint clears the caller registration and writes api.deleted.push_token in the same transaction; Android sign-out cancels queued registration work and attempts revocation before remote session closure, while local credentials are cleared immediately. |
| `POST /v1/emergency-requests` | Creates sensitive emergency/location request | Added in this PR | Atomically record request ID, outcome, matching mode, and match count; never copy coordinates or medical details into metadata |
| `POST .../contact` | Initiates contact with selected donors | Yes | Retain; verify failed/denied attempts are also observable |
| `PATCH .../contacts/{donor_id}` | Changes contact lifecycle/status | Added in this PR | Atomically record actor, request/donor references, and previous/new status only |
| `POST .../report`, `POST .../block` | Safety/moderation actions | Yes | Retain; ensure reason text is not copied into broadly readable metadata |
| `POST .../manual-broadcast` | Expands emergency request audience | Yes | Retain; verify failures/denials |
| `POST .../cancel`, `POST .../fulfill` | Ends or resolves emergency request | Yes | Retain; ensure actor and prior/new status are represented |
| `PUT /v1/donor-profile` | Donor identity/profile changes | Yes | Atomic create/update event with changed field names only; no blood type, coordinates, contact values, or free-text note |
| `POST /v1/donor-profile/presence` | GPS/presence update | Added in this PR | Atomically record authenticated actor/resource, client-reported provider label, and coarse precision bucket; never store coordinates or raw precision |
| `PATCH /v1/donor-profile/availability` | Changes availability | Added in this PR | Atomic `donor_availability_changed` event records previous/new preference only when it changes |
| `DELETE /v1/donor-profile` | Deletes donor profile and disables donor | Added in this PR | Profile deletion, operational donor disablement, account capability reset, and audit event commit together |
| `PUT /v1/donors/{donor_id}` | Legacy donor profile create/update | Yes (added 2026-11-29) | Record create/update and changed field names only; commit audit with the profile and capability mutation |
| `POST /v1/donors/{donor_id}/presence` | Legacy GPS/presence update | Yes | Same atomic privacy-safe event as current presence route; provider label and coarse precision bucket only |
| `PATCH /v1/donors/{donor_id}/availability` | Legacy availability change | Yes | Repository records previous/new availability in the same transaction as the preference change |
| `PUT /v1/donors/{donor_id}/map-visibility` | Consent/privacy preference | Yes | Repository commits consent change, share revocations, and audit event atomically |
| `POST .../location-share` | Enables disclosure of exact GPS location | Yes | Atomic `location_share_activated` event records actor and request/donor scope; metadata excludes coordinates |
| `DELETE .../location-share` | Revokes exact GPS disclosure | Yes | Atomic `location_share_revoked` event records actor and request/donor scope |
| `GET .../location` | Reads exact GPS location | Yes | One deduplicated `exact_location_viewed` event per actor/request/donor share; commit before disclosure and fail closed; never log coordinates or precision |
| `POST /v1/conversations` | Creates/opens a conversation | Yes | Retain; verify idempotent/reused conversation outcomes |
| `PUT .../messages/{message_id}/saved`, `DELETE .../saved` | Saves/removes private message bookmark | Yes | Atomic content-free `message_saved` / `message_unsaved` events; no-op retries do not duplicate events |
| `POST .../messages` | Sends private message | Yes | Atomic content-free `message_sent` event; message body and attachments are never copied to audit metadata |
| `POST .../contact-shares` | Explicitly discloses phone/email | Yes | Disclosure and audit share one transaction; metadata records field type and conversation reference, never the disclosed value |
| `POST .../report`, `POST .../block` (conversation) | Safety/moderation actions | Yes | Retain; capture outcome and target references without sensitive report text |

Read-only profile, request history, donor inbox, donor map, and conversation-list reads are not automatically logged as full access trails. Conversation message/saved-message views and exact-location disclosure have scoped, content-free access events. Broad read auditing still requires a proportionate policy and retention period.

## Confirmed coverage gaps

1. **Denial audit coverage is implemented in source:** 401/403 responses across `/v1/` produce denial audit events. Valid principals are attributed by the application activity writer; unverifiable credentials use a system-attributed event with safe route/status/correlation metadata. Expected validation/not-found outcomes are not classified as intrusion denials.
2. **High-impact successful mutation audit coverage is implemented in source** for emergency-request creation/cancellation/fulfillment, contact lifecycle, donor profile and presence changes (including retained legacy routes), availability, map visibility, exact-location share activation/revocation, contact disclosure, message sending, and saved-message changes. These writes use content/field-limited metadata and transaction-bound audit events where the mutation is performed.
3. **Exact-location reads are explicitly audited:** one deduplicated event is committed before coordinates are returned; audit failure prevents disclosure.
4. **IDS/IPS detection and alert lifecycle are implemented in source:** IDS-03 through IDS-12, RBAC-01/02/03, deduplicated alert/finding storage, investigation status changes, escalation history, restriction controls, and the periodic scanner exist. Deployed runtime observation and controlled acceptance remain separate release gates.
5. **Admin audit/error pagination and personal `/v1/audit/me` pagination expose filtered totals and `has_more`** alongside limit/offset. Personal history derives its actor exclusively from the verified principal and records the read itself in the audit stream.
6. **Dedicated attribution fields exist** for session, log ID, action, description, peer IP, timestamp, and coarse device class. Forwarded client IP remains untrusted until the Render proxy chain is explicitly configured and verified; historical raw User-Agent values are not rewritten.

## Implementation order and current disposition

### P0 — Audit the highest-impact changes
The listed high-impact mutations and sensitive disclosures are implemented in source with transaction-bound, content-limited audit events. Preserve no-op/idempotency suppression and fail-closed behavior for exact-location disclosure and message/bookmark mutations. Remaining work is current-head regression evidence, client route tracing, and deployed non-production acceptance—not duplicate audit events.

### P1 — Denied and failed operations
- Implemented: centralized 401/403 denial auditing across /v1/, with authenticated actor attribution when verifiable and privacy-safe system attribution otherwise.
- Implemented: expected 400/404 validation and not-found outcomes are not automatically classified as intrusion denials.
- Implemented: denial/error metadata uses stable route template, method, status, correlation ID, and safe error class; credentials and request bodies are excluded.

### P2 — Attribution and dashboard
- Implemented: coarse device-class normalization for new audit/session writes. Historical raw User-Agent values remain unchanged.
- Partially implemented: server peer IP is recorded; forwarded client IP remains untrusted pending explicit Render proxy-chain configuration and verification.
- Implemented: admin audit/error endpoints, the caller-scoped personal audit-history endpoint, and the filtered security-alert feed return total and has_more pagination metadata.
- Implemented: IDS/IPS detection, deduplicated alerts/findings, status lifecycle, escalation history, account restrictions, and periodic RBAC scanning exist in source. Retention policy tuning and deployed observation remain operational acceptance items.

## Privacy and security constraints

- Never put passwords, access/refresh tokens, push tokens, message bodies, phone/email values, blood type, exact GPS coordinates, or raw request payloads in audit metadata.
- Do not trust arbitrary `X-Forwarded-For` or client-supplied device/IP headers. Accept forwarded client IP only from configured trusted proxies.
- Use actor IDs and resource IDs only where access to audit records is restricted to authorized administrators.
- Keep audit history append-only to application roles. Any exceptional retention/deletion process must be separately authorized and itself auditable.
- Do not automatically block accounts solely because of a single failed request or shared IP address.

## Validation required before implementation is considered complete

- Tests prove an audit event exists for each P0 success mutation, including profile create/update, exact-location grant/revocation, and explicit contact disclosure.
- Tests prove unauthorized access is denied and creates a safe denial event for the relevant sensitive routes.
- Tests prove audit metadata never contains forbidden fields or values.
- Tests prove audit persistence and protected mutations commit/rollback consistently.
- Tests prove ordinary users cannot read, alter, or delete audit history.
- Admin pagination tests verify stable ordering and total/cursor behavior.
- Production migration and deployment are separately reviewed and explicitly approved.



## Implementation update — 2026-11-22

The source review was cross-checked against the current PostgreSQL-backed implementation before extending this PR. Three earlier gaps in the original matrix were already addressed in the repository and are now marked accurately: donor map visibility changes are audited with their consent/share-revocation transaction; exact-location share activation and revocation each insert an audit row in the same transaction as the share state; and explicit phone/email contact disclosure commits with its audit event.

This PR additionally adds profile create/update audit events in the same transaction as `PUT /v1/profile`, plus donor availability and opt-out audit events. The events contain actor/resource references and minimal state-transition metadata only. Profile events record changed field names without email, display-name, or capability values. Availability events record only the previous/new availability preference. Donor deletion, operational donor disablement, account capability reset, and its audit row now commit together. Repeated unchanged availability/profile synchronization calls do not create duplicate audit noise. PostgreSQL regression tests cover event contents, no-op suppression, and rollback when an audit insert fails.

These are repository-level code and test changes only. CI must validate them on the updated PR head. No production database, migration, or deployment is changed.


## Implementation update — 2026-11-23

Emergency-request creation now writes an `emergency_request_created` event in the same SQLAlchemy transaction as the request and ranked matches. Metadata is limited to the resulting status, matching mode, and match count; requester coordinates, blood type, units, notes, and contact details are excluded. Idempotent retries return the existing request and do not add a second creation event. PostgreSQL integration tests cover the event contents, retry suppression, and rollback of the request when audit insertion is rejected.


## Implementation update — 2026-11-23 (contact lifecycle)

Requester contact lifecycle changes now insert a `contact_<status>` audit event in the same transaction as the status update. The event actor is the authenticated principal; metadata contains only the previous and resulting status, with request and donor references stored in their dedicated columns. The separate post-commit audit write was removed. PostgreSQL integration tests cover a successful accepted-to-contact-shared transition and verify that an injected audit insert failure rolls the status back to `accepted`.


## Implementation update — 2026-11-23 (donor profile create/update)

Donor-profile creation and meaningful updates now emit `donor_profile_created` or `donor_profile_updated` audit events. Metadata contains changed field names only, never field values, coordinates, display names, notes, or contact preferences. The donor profile, account donation capability, operational donor mirror, and audit row are committed in one transaction. PostgreSQL integration tests cover create/update metadata and rollback when the audit insert is rejected.


## Implementation update — 2026-11-23 (donor GPS presence)

The authenticated `POST /v1/donor-profile/presence` flow now writes a `donor_presence_recorded` audit event in the same transaction as the profile/operational donor location freshness update. Audit metadata is limited to the client-reported provider label (or `unknown`) and a coarse precision bucket (`high`, `medium`, `low`, or `very_low`). Coordinates and raw precision values are not copied into the audit event. The API explicitly rolls back and returns a retryable service error if the audit insert fails. PostgreSQL integration tests verify event metadata privacy and transaction rollback. The retained legacy `/v1/donors/{donor_id}/presence` route now writes the same atomic privacy-safe audit event; the legacy profile create/update and availability mutations are also covered by field-only audit events and rollback tests. The legacy route inventory is source-covered, while live client tracing remains an acceptance item.


## Implementation update — exact-location read disclosure audit

- The matched-requester exact-location GET now records `exact_location_viewed` before returning coordinates.
- The event identifies the authenticated actor, request, and donor; its metadata is empty and never contains coordinates, precision, or location payload.
- Repeated polling for the same request/donor share is deduplicated to one disclosure event, avoiding audit-volume amplification.
- The endpoint fails closed with a retryable 503 if the audit transaction cannot commit; exact coordinates are not returned in that case.
- PostgreSQL integration coverage verifies successful disclosure, metadata privacy, and duplicate-read suppression.


## Implementation update — conversation message and saved-message auditing

- Successful message sends, saved-message creation, and saved-message removal now create content-free audit events in the same transaction as their data mutation.
- Events identify the authenticated actor, request, and donor; message text, attachment content, and message payloads are excluded from metadata.
- Idempotent repeated saves and no-op unsaves do not create duplicate audit events.
- Message-send and bookmark routes fail closed with a retryable 503 when the audit transaction fails.
- PostgreSQL integration coverage checks event attribution/privacy and message rollback when audit insertion is rejected.


## Cross-feature audit acceptance criteria (carried forward from closed chat and matchability work)

- Keep message-send, save, and unsave audit records content-free. Actor/resource references are sufficient; message text, attachment bytes, and bookmark payloads must never enter audit metadata.
- Treat matchability and eligibility as server-authoritative. Audit the persisted server-side transition, not a client-provided eligibility assertion.
- Keep each sensitive mutation and its audit event in one database transaction. An audit insert failure must roll back the mutation and must not disclose exact location or report a successful message/bookmark action.
- Preserve idempotency: retries and no-op operations must not create duplicate audit events.
- Before merge, retain PostgreSQL integration evidence for privacy, rollback, actor attribution, and duplicate suppression across the current-head routes.


## 2026-11-28 device attribution update

New backend writes now normalize request User-Agent values through `device_class()` before writing either `lifelink_user_sessions.device_used` or `audit_events.device_used`. New stored labels are limited to coarse platform categories: Android device, iOS device, Windows device, macOS device, Linux device, or Unknown device. This normalization does not rewrite historical records: existing audit rows may still contain raw User-Agent values and are returned unchanged by existing audit queries. No historical User-Agent cleanup is claimed or implied. Browser versions, device model identifiers, and arbitrary User-Agent strings are not persisted in new writes. The classification is informational telemetry only and is never an authentication or authorization signal. The server peer IP remains the source for `ip_address`; forwarded headers remain untrusted until the Render proxy chain is explicitly configured and verified. Focused tests cover known platforms, missing headers, and generic OkHttp clients.


## Implementation update — 2026-11-29 (legacy donor profile route)

The retained compatibility endpoint `PUT /v1/donors/{donor_id}` now writes `donor_profile_created` or `donor_profile_updated` in the same database transaction as the donor row and the account's donor capability update. Audit metadata contains changed field names only; it excludes display-name, blood-type, location, note, and contact-preference values. No-op profile synchronization avoids duplicate audit noise. PostgreSQL integration tests cover create/update field-only metadata and rollback of the profile/capability write when the audit insert fails.

The legacy GPS-presence and availability endpoints are also explicitly audited. The legacy route inventory is now source-covered; live client request tracing and exact deployed behavior remain separate acceptance items.
