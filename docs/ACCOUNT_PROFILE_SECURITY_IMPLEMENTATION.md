# Android account profile and security controls

## Scope

The Android Profile screen exposes account email and password management alongside the existing display-name and donor-profile controls. Administrator access remains web-only; these controls are for ordinary LifeLink accounts.

## Email change

- The app submits the requested address to Supabase Auth `PUT /auth/v1/user` using the current account's access token and the `lifelink://auth/email-change` redirect.
- A 401 response may refresh the same account's session once before retrying. The operation checks the active account again before returning a result.
- The app does not optimistically replace the current email. The old address remains active until Supabase completes its configured confirmation flow.
- The first confirmation callback is treated as pending and tells the user to check the other inbox. The final `email_change` callback retrieves the authoritative user from Supabase and only then saves the returned identity/session. If another account is currently signed in, the callback is rejected unless its user ID matches that active account.

## Password change

- The user supplies their current password and a different new password with at least six characters.
- The repository re-authenticates with the current account email and password, verifies the returned Supabase user ID matches the signed-in account, and only then submits the new password.
- The locally stored session is replaced only after the password update succeeds and only if the original session is still current. A concurrent account switch or session replacement prevents the old operation from overwriting the new session. Coroutine cancellation is propagated instead of being converted into a successful-looking completion.
- Access and refresh tokens are not written to logs. The active session remains stored through the existing AES-256-GCM Android Keystore-backed `AuthSessionStore`; the stale plaintext preference format is migrated/cleared by that store and is not reintroduced by these flows.

## Recovery and phone verification

Password-reset requests retain the neutral response that avoids revealing whether an email address has a LifeLink account. The recovery callback remains separate from the authenticated password-change flow.

Phone-number verification is not implemented because no approved SMS OTP provider is configured. The UI explicitly says that a phone number is neither saved nor verified until a real provider is configured.

## Operational boundaries

These are source-code capabilities only. This change does not alter Supabase Auth settings, email templates, redirect allow-lists, SMTP delivery, SMS providers, production user records, or database migrations. Supabase email delivery and the complete two-inbox confirmation flow still require non-production provider/device acceptance before release.
