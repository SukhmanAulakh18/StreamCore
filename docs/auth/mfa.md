# Second factor (TOTP)

A user can protect password sign-in with a time-based one-time password (RFC 6238) from any authenticator app. Design:
[ADR-0029](../adr/0029-enterprise-identity-and-integrations.md). Passkeys are not implemented.

It needs the encryption keyring (`STREAMCORE_KEYRING` or `STREAMCORE_KEYRING_FILE`,
[ADR-0017](../adr/0017-cluster-credentials.md)): secrets are stored envelope-encrypted, are part of the startup keyring
check and are re-wrapped by `streamcore.crypto.rewrap`.

## Setting it up

On the console's Account page choose "Set up authenticator", add the secret (or the `otpauth://` address) to the app and
enter the code it shows. There is no QR code. The factor is on only after that code is accepted. You then get ten
recovery codes, **shown once**: keep them somewhere the authenticator is not.

- Codes are SHA-1, 6 digits, 30 seconds. One step either side is accepted for clock differences, and a code is accepted
  only once, so after using one wait for the next.
- Replacing the authenticator needs a current code; the old one works until the new one is confirmed. New recovery
  codes replace the old ones.
- Turning it off needs the password and a code, and ends your other sessions.
- A lost authenticator: sign in with a recovery code, then replace or turn off the factor. Both accept a recovery code
  in place of an app code. There is no administrator reset: without the authenticator and the recovery codes the
  account cannot sign in with its password.

## Signing in

A right password alone does not sign in. `POST /api/v1/auth/login` answers `202` with
`{"secondFactorRequired": true}`, and `POST /api/v1/auth/login/totp` with `{"code": "..."}` or
`{"recoveryCode": "..."}` (and the CSRF header) creates the session. The pending login is bound to the browser, ends
after five minutes or five failures, and ends if the password changes. Wrong codes count against the same
per-account and per-address limiter as wrong passwords, and a right password does not reset that count.

Single sign-on does not ask for this code: the second factor is the identity provider's job there.

## Require a second factor in a workspace

An owner can turn on "Require a second factor" (Members page, Guardrails; or
`PATCH /api/v1/workspaces/{ws}/settings` with `{"requireMfa": true}`). The owner must have set up their own first,
otherwise the answer is `409`.

While it is on, a member's session without a second factor gets `403` with problem type `mfa-required` on that
workspace's paths. A session satisfies it when it was opened with a TOTP or recovery code, when it confirmed an
enrolment, or when it started through a configured single sign-on provider (StreamCore does not check which
authentication methods the provider used; enforce a second factor there).

- **Owners keep access** without one (the same break-glass rule as
  [require single sign-on](sso.md#require-single-sign-on)). The first such access of each session to each workspace is
  audited as `workspace.mfa_break_glass`.
- **Open live streams** of a member's session without a factor end at their next sample.
- **Personal access tokens and API keys are not affected**, including ones created before the setting was turned on.
- Members set the factor up on the Account page, which stays reachable.

## Audit

`auth.totp_enrolment_started`, `auth.totp_enabled`, `auth.totp_disabled`, `auth.recovery_codes_regenerated`,
`auth.recovery_code_used`, `auth.second_factor_failed` and `auth.login` (with `mfa`). No secret or code is recorded.

## Storage

The TOTP secret and a random per-user key are in one envelope (AES-256-GCM, bound to the user). Recovery codes are 80
random bits each and stored as HMAC-SHA256 under that per-user key, so a copy of the database cannot be used to test
guesses, and rotating the keyring does not invalidate codes. A slow hash would add nothing at that entropy.
