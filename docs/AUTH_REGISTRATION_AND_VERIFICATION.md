# LifeLink registration and verification

## Registration contract

New Android registrations require:
- Full name (2–160 characters)
- Email address
- Mobile number in E.164 format (for example, `+639171234567`)
- Password and confirmation
- Acceptance of the current Privacy Policy and Terms

The app sends the display name and pending phone number as Supabase Auth user metadata. These metadata values are not treated as proof of verification or as authorization claims. A database trigger adds the server-managed `lifelink_phone_verification_required` marker to Auth `app_metadata` for new accounts; clients cannot set or remove that marker. New registrations are not allowed into the LifeLink shell until email confirmation and phone OTP verification have both completed. Existing accounts created before phone collection are grandfathered so a missing legacy phone does not lock all current users out; accounts that already have a phone but have not verified it must complete OTP.

After phone verification, the authenticated profile endpoint stores the required display name in `lifelink_profiles`. Existing accounts with an empty display name are routed through a required profile-completion screen before entering the app.

## Email delivery and account creation

A successful Supabase `/auth/v1/signup` or `/auth/v1/resend` HTTP response means Auth accepted the request; it does **not** prove that an email reached the user's inbox. Supabase can create or retain an Auth user before a confirmation email is delivered. Repeated signup attempts for an existing address can return a successful, intentionally non-enumerating response too.

The Android UI therefore does not claim that an email was sent. It tells the user that delivery is unconfirmed, provides a resend action, and warns against repeatedly registering the same address.

The live Auth logs inspected on 2026-12-10 showed a repeated-signup event and successful HTTP responses for signup/resend, but did not provide evidence of inbox delivery. A successful HTTP status is not delivery confirmation.

### Current email delivery: Supabase built-in service only

LifeLink currently uses Supabase Auth's built-in email service. No Resend account, external SMTP provider, API key, or custom sending domain is part of the current setup. Do not add provider credentials to Android, FastAPI, Render, or this repository.

The built-in service is suitable only for limited development/testing:
- It is restricted to email addresses belonging to the Supabase project's organization.
- Its default sending limit is approximately two emails per hour per project.
- A successful `/auth/v1/signup` or `/auth/v1/resend` response confirms that Supabase accepted the request, not that an email was delivered.

Consequently, an external test recipient may not receive confirmation or password-reset mail with the current configuration. Do not work around this by repeatedly creating accounts or by treating an accepted HTTP response as delivery confirmation. Keep the existing accurate UI wording and resend path.

No domain is needed to keep using Supabase Auth's built-in service. If LifeLink later needs reliable email delivery to arbitrary recipients, that will require a separately approved delivery configuration in Supabase Auth; it is not part of the current implementation decision.

## Phone OTP

The Android client uses Supabase Auth's existing-user phone-change flow:
1. After email confirmation for a new registration, or on sign-in to an existing account that already has an unverified phone on record, request a phone number in E.164 format. Legacy accounts with no phone on record remain accessible.
2. `PUT /auth/v1/user` sets the phone and requests an SMS challenge. If the same phone is already linked but unverified, `POST /auth/v1/resend` requests another challenge.
3. `POST /auth/v1/verify` verifies the submitted code with type `phone_change`.
4. Only a response containing the authenticated user's confirmed phone is saved as a phone-verified session.

The encrypted session stores whether phone verification is required separately from whether a phone has been verified. This distinction preserves access for pre-existing accounts that have no phone on record while enforcing both verification steps for new registrations.

A phone value in user metadata, a successful SMS-request HTTP response, or a typed number is never treated as verification.

### Required Supabase configuration

Phone OTP delivery requires an SMS provider configured under the LifeLink Supabase project's Auth phone/SMS provider settings (for example, Twilio or Vonage), including the provider's credentials and sender/service configuration. No SMS provider credentials are stored in this repository, and the current project configuration could not be inspected or changed through the available Supabase database tools. Until the provider is configured, the client surfaces the provider error and does not allow an unverified account into the app.

Configure provider rate limits and CAPTCHA before enabling public SMS signup. Use E.164 numbers and test a real phone in the Philippines before release.

## Security boundaries

- Phone and display-name metadata are user-editable and are never used for authorization or RLS.
- The app session remains encrypted with the existing Android Keystore-backed session store.
- Email and phone verification state is taken from Supabase Auth responses, not local form state.
- Profile completion is enforced in the Android startup flow; backend authentication still requires a verified email.
- Public signup never grants admin privileges.
