# LifeLink conversation screen redesign — 10 December 2026

## Scope

This change improves the existing Android conversation screen in `LifeLinkAndroid/` only. It preserves the current LifeLink request-scoped requester/donor conversation, privacy actions, message API, draft acknowledgement, polling, and server-confirmed send behavior. It does not copy TACResQ emergency-dispatch behavior or alter either project's backend.

## Source comparison: TACResQ as a UI reference

Reviewed the current TACResQ implementation at:

- `app/src/main/java/com/tacresq/app/ui/chat/IncidentChatScreen.kt`
- `docs/INCIDENT_CHAT.md`
- `docs/ANDROID_SCREEN_REVIEW.md`

Reusable interaction patterns, not business logic:

1. Back navigation sits at the leading edge of the conversation header; context is next to it and secondary actions remain trailing.
2. The message history scrolls independently while the composer remains anchored.
3. Initial history opens at the latest message, but newly arriving messages only move the reader when they were already near the bottom.
4. Empty, loading, refresh failure, and send failure states are distinct and recoverable.
5. The composer stays compact; character/diagnostic information should not remain visible during ordinary typing.
6. Image attachments use Android Photo Picker, a preview, bounded byte reads, private storage, and a durable retry identity. These mechanisms are supported in TACResQ's own architecture and are not portable by copying the UI alone.

TACResQ is a separate emergency-dispatch product. LifeLink keeps its requester/donor relationship, request-scoped conversation, moderation and contact-sharing behavior.

## LifeLink findings before the change

- The back action was placed after the overflow action, contrary to the conventional leading navigation pattern.
- Every message row rendered a full text button for Save/Remove saved message, adding persistent vertical noise to the history.
- The list auto-scrolled to the newest item on every message-count change, even when a participant was reading older messages.
- The composer repeated a field label while the text box was already visually clear from context.

## Implemented changes

- Moved Back to the leading side of the header and retained conversation options at the trailing side.
- Reduced excess vertical spacing around the header and conversation content.
- Added modest horizontal/vertical feed padding.
- Changed message bubbles to consistent rounded shapes with a subtle sender-side corner distinction.
- Moved save/unsave into an accessible bookmark icon inside the message bubble. The action remains available and retains its existing `PrivacyAction.ToggleSavedMessage` behavior.
- Changed the composer label to a short placeholder and retained the 2,000-character bound, IME Send action, send progress, retry state, and minimum 48 dp send target.
- Changed auto-scroll behavior: first populated history opens at the newest message; later arrivals only auto-scroll if the reader is already near the bottom. Reading older messages is not interrupted.
- Replaced the broad document picker with Android Photo Picker in image-only mode for chat attachments.
- Notification taps now wait for a successful inbox refresh before resolving a conversation ID. If the conversation is genuinely absent, the Messages screen explains that it is unavailable; network failures remain retryable and do not masquerade as a missing chat.
- Added a single-flight conversation refresh coordinator: reconnect, polling, and outbox acknowledgements coalesce instead of repeatedly cancelling slow reads. Message, contact-share, and saved-message reads run concurrently while retaining last-known data on partial failure.
- Opening a different conversation cancels the previous thread refresh immediately; inbox loads cancel superseded requests, and attachment operation completions cannot overwrite the newly selected thread.
- Pending or interrupted chat outbox work is rescheduled when the same account becomes active again, so a worker stopped by sign-out or process recreation does not leave queued messages stranded.
- Added Compose UI regression coverage for preserving the reader's scroll position and for the accessible save action.

## Messenger inbox improvements

The top-level Messages inbox was also simplified into a more familiar messenger list:

- Replaced the explanatory paragraph and separate elevated cards with a compact “Messages” heading, local search field, and flat full-row conversation entries.
- Search filters the already-loaded participant name and request reference; it does not make extra network requests or change backend behavior.
- Replaced the generic chat glyph with participant initials, retained the request reference as secondary context, and moved last-message recency to the trailing edge.
- Added a participant-scoped latest-message preview to the inbox API. The server selects the newest message in one batched query for the already-authorized conversation IDs, normalizes whitespace, and caps the preview at 120 characters. It does not expose message content for conversations outside the caller's list.
- Added a distinct no-results state and a clear-search affordance.
- Read/unread is implemented with a private per-participant server cursor, batched inbox unread counts, recipient read receipts, and a monotonic mark-through-message endpoint. Android only advances the cursor while the conversation is resumed and the reader is at the bottom; inbox counts refresh while the inbox is resumed.
- Typing indicators use a server-side 12-second lease, refreshed every four seconds only while the conversation is resumed. The UI polls the other participant's state only while resumed; stale leases are ignored and opportunistically deleted. Set/poll endpoints are participant-scoped and rate-limited.
- Added backend assertions for the latest preview as both participants send messages, plus an Android instrumentation test for inbox filtering and navigation.

## Read-state contract

Read cursors are scoped to `(conversation_id, user_id)`, can only move forward by `(created_at, message_id)`, and are advanced only through a message that belongs to the authorized conversation. Inbox unread counts include only messages from the other participant after the cursor. A sender sees a `Read` receipt only for their own messages after the other participant's cursor passes them. Read state is not a device-local boolean and cannot be cleared by a stale client.

Typing leases are scoped to `(conversation_id, user_id)` and expire after 12 seconds. Android refreshes its own lease every four seconds only while the chat is resumed, clears it when the draft is empty or the conversation is left, and polls only the other participant's active lease. No typing state is inferred from network activity or a local timer alone.

## Attachment implementation — deployed schema, signed Storage access

LifeLink's message API continues to persist text bodies (up to 2,000 characters) plus an attachment metadata reference; image binaries remain outside message rows. The private, image-only attachment path now uses a JWT-verified Supabase Edge Function, `lifelink-chat-attachments`, to authorize conversation participants and issue short-lived signed upload/download URLs. The function is active with JWT verification enabled. The private bucket `lifelink-chat-attachments` is present in the live project, limited to 10 MB and JPEG, PNG, or WebP. The Supabase-managed `storage.objects` table keeps its existing RLS enabled; this implementation does not change its ownership or add direct-client object policies.

Migration 044 is applied to the live Supabase database. It creates the RLS-protected `conversation_attachments` metadata table, the `messages.attachment_id` reference, and the participant-check RPC. The Render API verifies uploaded bytes through a short-lived signed URL, then performs the existing server-side MIME, size, SHA-256, decoder, and dimension checks. Android requests signed upload/download URLs, normalizes images before upload, persists attachment references with the durable chat outbox, retries with the same message idempotency key, verifies downloaded bytes, and opens cached files through a non-exported FileProvider. Unsent-object cleanup is restricted to the uploader and refuses to remove registered attachments.

The metadata migration and bucket configuration are verified live, and the Edge Function is deployed. **Authenticated end-to-end upload/download, device UI, and physical-device verification are still pending**; do not describe the attachment workflow as device-verified. Keep SOS/incident media separate from chat media.

## Research basis

- Android Compose edge-to-edge and IME/system-bar handling: https://developer.android.com/develop/ui/compose/system/setup-e2e and https://developer.android.com/develop/ui/compose/system/insets-ui
- Android Compose accessibility, semantic labels, and 48 dp minimum touch targets: https://developer.android.com/codelabs/jetpack-compose-accessibility
- Android Photo Picker privacy model for future media support: https://developer.android.com/training/data-storage/shared/photo-picker
- Android's messaging progression guide: https://developer.android.com/social-and-messaging/guides/communication/basic-better-best (offline support, explicit sending/failed feedback, and staged messaging capability growth)
- Compose lazy-list performance guidance: https://developer.android.com/develop/ui/compose/performance/bestpractices (stable item keys and efficient list composition)
- Compose semantics and live-region guidance: https://developer.android.com/develop/ui/compose/accessibility/semantics
- TACResQ comparative implementation and review (reference only): https://github.com/RamProjector/TACResQ-School-Project/blob/main/app/src/main/java/com/tacresq/app/ui/chat/IncidentChatScreen.kt and https://github.com/RamProjector/TACResQ-School-Project/blob/main/docs/ANDROID_SCREEN_REVIEW.md

## Verification

Required latest-head checks: Android lint, Detekt, Spotless, unit tests, debug build, inbox and conversation instrumentation tests, release build, CodeQL, secret scanning, and backend tests (to ensure no accidental backend change). Do not treat a source-level change or an APK compilation alone as proof of physical-device keyboard/inset behavior or TalkBack usability.
