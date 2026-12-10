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

## Recovery, email delivery, and phone verification

Password-reset requests retain the neutral response that avoids revealing whether an email address has a LifeLink account. The recovery callback remains separate from the authenticated password-change flow.

Registration now requires a full name and an E.164 mobile number. The name and pending phone number are carried in Supabase Auth user metadata; they are not treated as verified profile claims. Email confirmation is required first, then the user must complete Supabase phone-change OTP verification before the app shell is available. Phone verification state is persisted only after Supabase returns a confirmed phone. New accounts require phone OTP before entering the app. Legacy accounts with no phone metadata remain accessible so they are not locked out before an SMS provider is configured; accounts that already have a phone but have not verified it must complete OTP. Existing profiles without a display name must complete their profile before entering the app.

The Android client now implements the Supabase `PUT /auth/v1/user`, `POST /auth/v1/resend`, and `POST /auth/v1/verify` phone-change flow. A server-side Auth trigger marks new users in protected `app_metadata`, and the FastAPI session dependency checks `auth.users.phone_confirmed_at` before allowing protected API access. The LifeLink Supabase project still requires an SMS provider and credentials in Auth provider settings; no provider secret is committed or inferred. Until the provider is configured and a real-device SMS test passes, live SMS delivery is not verified.

Email signup/resend success is not presented as proof of delivery. Auth can record a user before a confirmation email reaches an inbox, and repeated signup can return a non-enumerating success response. LifeLink currently uses Supabase Auth's built-in email service only; no Resend account, custom SMTP provider, API key, or custom domain is configured. Supabase's default service is restricted to project organization addresses and approximately two emails per hour, so it is for limited testing rather than general public registration. The live logs reviewed on 2026-12-10 showed successful signup/resend HTTP responses and a repeated-signup event, but no proof of email delivery.

## Operational boundaries

These are source-code capabilities only. This change does not alter Supabase Auth settings, email templates, redirect allow-lists, SMTP delivery, SMS providers, production user records, or database migrations. Supabase email delivery and the complete two-inbox confirmation flow still require non-production provider/device acceptance before release.
