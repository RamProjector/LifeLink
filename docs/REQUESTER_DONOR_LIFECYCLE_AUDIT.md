# Requester and Donor Lifecycle Audit Checklist

**Prepared:** 2026-10-26  
**Status:** Audit plan; not a claim of production verification  
**Related roadmap:** [Future Update Roadmap](FUTURE_UPDATE_ROADMAP.md)

## Why this exists

LifeLink has API and Android model definitions for many requester and donor operations. The presence of a Retrofit endpoint or response model does not prove that the screen is reachable, the server enforces the correct state transition, the database persists it, or a second account is denied access. Use this checklist before extending lifecycle behavior.

## Endpoint inventory to verify against current source

The Android API interface currently describes these families of operations:

| Area | Known client contract | Required verification |
|---|---|---|
| Request creation and status | Create emergency request; retrieve status; cancel/fulfill; requester history | Ownership, allowed state transitions, idempotency, history includes every terminal state |
| Requester-to-donor contact | Select/contact donors; retrieve contact states; contact/meeting status actions | Match ownership, consent, no disclosure after close/expiry, duplicate prevention |
| Donor profile and availability | Read/write donor profile; update availability; donor opportunities; accept/decline response | Profile belongs to authenticated user; setup completion; availability triggers match recomputation; no self-response |
| Conversations | Open request-scoped conversation; list conversations/messages; send message | Only the two participants can read/write; request is still eligible; bounded message size/rate |
| Contact sharing | List/create contact shares | Explicit field-by-field consent; authorization; revocation/expiry semantics; audit record |
| Location sharing | Activate/revoke exact-location share; read shared location; set map visibility | Donor opt-in, requester must be the matched request owner, share expires and revokes, no coordinates in unrelated responses |
| Report/block | Report or block a conversation | Action is reachable, abuse-resistant, effects are explicit and consistently enforced |
| Admin | Admin identity/dashboard/users/audit/error records | Server-side allowlist; bounded pagination; no privilege elevation through profile editing |

Re-check names and behavior in the current OpenAPI contract and implementation before coding. This table is an inventory of client contracts, not a substitute for backend route tests.

## Required state model

For each request, document and test transitions among the actual backend statuses. At minimum, verify active/open, completed or fulfilled, cancelled, and expired behavior. Do not invent status values; use the enum and schema already in the repository.

For each donor response/contact, document pending, accepted, declined, cancelled/withdrawn, and any other existing states. Define which party may cause each transition, whether it is idempotent, and which notifications or audit events follow. An accepted donor contact is not proof that blood was donated. A fulfilled request is terminal history.

## Authorization matrix

Use two distinct authenticated test users (A and B), with A and B each capable of requester and/or donor behavior where supported. Also test unauthenticated calls and an admin account where relevant.

| Operation | Owner/participant | Unrelated user | Must fail when |
|---|---|---|---|
| Read request/history | Request owner, and only explicitly permitted participants for specific views | Denied | Wrong owner ID, invalid token, or unauthorized request ID |
| Edit/cancel/fulfill/repost request | Request owner subject to lifecycle rules | Denied | Terminal/expired state or conflicting active request |
| View/respond to donor opportunity | Eligible donor, excluding own requests | Denied | Ineligible, stale, own, closed, or expired request |
| Read/send conversation messages | Actual conversation participants | Denied | Not a participant, blocked state where enforced, or invalid conversation ID |
| Share contact details | Authorized conversation participant | Denied | No valid relationship/consent or policy forbids disclosure |
| Share/read exact location | Donor controls opt-in; request owner reads only during valid share | Denied | No match, no opt-in, revoked/expired share, closed request |
| Read admin records/change capabilities | Explicitly allowlisted admin | Denied | Authenticated user is not in server-side admin allowlist |

Do not rely on client visibility to enforce this matrix. Test API calls directly with altered IDs and fields.

## Requester lifecycle checklist

- [ ] Active request can be reopened after app restart and sign-in.
- [ ] Active and terminal history is clearly separated and ordered deterministically.
- [ ] Each history item opens the correct detail, responses, and contact timeline.
- [ ] Editing is only available in server-approved states; stale donor commitments cannot survive silently.
- [ ] Repost/reactivation is blocked when another active request exists.
- [ ] Server/database enforce one active request atomically under concurrent requests.
- [ ] Cancel/fulfill/expiry closes pending contacts and revokes associated location shares.
- [ ] Failed network writes show an actionable state and cannot create duplicate requests on retry.
- [ ] Signing out and switching account clears or re-scopes account-specific UI/cache.

## Donor lifecycle checklist

- [ ] Donor profile is restored from the server before deciding setup is incomplete.
- [ ] Availability is distinct from profile existence, profile visibility, and verification.
- [ ] Going available or changing match-relevant profile fields recomputes matches without duplicates.
- [ ] Inbox excludes the donor's own requests.
- [ ] Accept/decline is durable across quick navigation or sign-out and reports failures honestly.
- [ ] Closed/expired requests cannot be accepted after stale inbox display.
- [ ] Donor history shows accepted, declined, cancelled, fulfilled, and expired outcomes where the backend supports them.
- [ ] Donor can reach the request-scoped conversation from the relevant opportunity/commitment.
- [ ] Location/contact sharing is opt-in, scoped, revocable, and understandable.
- [ ] Pausing availability explains that it changes matching; it does not imply medical ineligibility.

## UI state checklist for every screen

For every list/detail/action screen, check:
- initial loading and refresh;
- no records;
- API timeout/offline and retry;
- authentication expiry and reauthentication;
- validation errors that identify the field/action without leaking internal details;
- stale data and server conflict (e.g., another user closed the request);
- double tap/retry and idempotency;
- process death/recreation and account switch;
- large text, TalkBack/keyboard focus, accessible names, and adequate touch targets.

## Minimum test layers

1. **Unit tests:** state mapping, permitted transitions, retry/idempotency, UI state restoration.
2. **API tests:** owner vs unrelated user, forged IDs, invalid transitions, stale/expired requests, duplicate operations, sensitive response fields.
3. **Database integration:** real transaction/concurrency behavior, uniqueness/locking, persistence of terminal history, cascade/revocation behavior. Mock-only tests cannot prove concurrency guarantees.
4. **Android checks:** formatting/lint/build, ViewModel/repository tests, navigation reachability, lifecycle/account-switch regression.
5. **Live verification:** only after automated tests pass, use explicitly authorized test accounts and non-destructive data. Never print real contact details or precise coordinates in test logs.

## Definition of audit completion

Mark a checklist item complete only with a source path or test name plus observed result. Use these labels in future status notes: **implemented**, **automated-test verified**, **emulator/device verified**, **live deployment verified**, or **not verified**. These labels are not interchangeable.

## References

- OWASP API Security Top 10: https://owasp.org/API-Security/editions/2023/en/0x11-t10/
- Supabase Row Level Security: https://supabase.com/docs/guides/database/postgres/row-level-security
- Android app architecture: https://developer.android.com/topic/architecture
- WCAG 2.2: https://www.w3.org/TR/WCAG22/


## Implementation evidence update — 2026-11-28

The PostgreSQL request-creation endpoint now enforces one active request per authenticated requester:

- An idempotency-key transaction lock still makes retries of the same create operation safe.
- A second transaction-scoped advisory lock is keyed by the request owner's ID, serializing different create intents for the same requester across API workers.
- Under that lock, overdue active requests are transitioned to `expired` and their open matches/contacts are closed before checking for another active request.
- If a non-expired active request remains (`matching`, `awaiting_responses`, `partially_fulfilled`, or `manual_broadcast`), the API returns HTTP 409 with the `active_request_exists` code.
- The lock remains held until the new request and its creation audit event commit. A failed/conflicting create rolls back and releases the lock.

Regression evidence added:
- `test_requester_cannot_create_two_active_requests_concurrently` uses two different idempotency keys and concurrent PostgreSQL-backed API requests; it asserts exactly one create succeeds, the other receives 409, and only one active row exists.
- `test_overdue_active_request_is_expired_before_replacement` verifies an overdue active request is closed before a replacement is created.
- Existing lifecycle tests were adjusted to use separate requester accounts or close/expire the prior request when they need multiple simultaneous examples for other test purposes.

**Status:** implemented and automated-PostgreSQL verified on code head `055bc65a1adcf357ac70072c66b57366a84a374c`. The backend/PostgreSQL suite passed **356 tests**, including both new one-active-request regressions and the concurrent two-idempotency-key race. Required lint, Docker/Admin Console, Android quality, Android APK, fake-backend UI APK, Gitleaks, and Python/Java-Kotlin CodeQL workflows also passed on this exact code head (runs are recorded in `docs/IDS_IPS_RELEASE_GATE_2026-11-28.md`, section 15). No production migration or live database change was made for this application-level transaction lock.

This does not yet complete the broader requester lifecycle checklist. Editing a pending request and explicitly reposting an inactive request remain separate feature/acceptance items and must not be marked complete based on the one-active-request guard alone.

## Implementation evidence update — 2026-11-29

The PostgreSQL API now includes the following source-level lifecycle operations on PR #227:

- `PATCH /v1/emergency-requests/{request_id}` edits an authenticated requester's pending request only while the request is active and before any donor has been contacted or responded. It preserves the original request ID and idempotency key, recalculates eligible matches, retains old match rows as history, and writes an audit event in the same transaction.
- `POST /v1/emergency-requests/{request_id}/repost` accepts only cancelled or expired requests. It creates a new request ID and server-generated idempotency key, preserves the source request as terminal history, uses the requester-scoped advisory lock, and rejects reposting while another active request exists.
- PostgreSQL regression cases were added for pending edit, post-contact edit rejection, unrelated-user denial, repost identity/key rotation, active-request conflict, and unrelated-user repost denial.

**Verification status:** source implemented; regression tests added but not yet executed on the current PR head. The Android Retrofit/ViewModel/UI flows are not yet wired to these endpoints, and emulator/device acceptance is not verified. Do not mark the requester lifecycle feature complete until backend CI, Android integration, and the UI acceptance checklist pass.

Android source integration has also been added on the same PR branch:

- Retrofit contracts cover owner-only editable details, pending request PATCH, and repost.
- The repository maps the server-owned editable payload into the request draft, persists the updated active-request snapshot, and uses a 24-hour future deadline for a repost. The backend writes a source-linked repost audit event atomically with the new request and assigns a random server-generated idempotency key; a retry resolves the audit mapping and returns the same new request instead of creating duplicates.
- The requester ViewModel exposes edit/repost actions and loading/error states. The active-request screen provides a guarded edit dialog for blood type, units, urgency, and note while keeping saved location/deadline/contact/consent unchanged; request history exposes Repost only for cancelled/expired items.
- Android ViewModel regression tests were added for edit and repost state flows.

These Android changes are source-level only. The latest branch CI is running; Detekt, Spotless, Android Lint, unit tests, and APK assembly must be confirmed on the exact final head, and physical-device acceptance remains outstanding.