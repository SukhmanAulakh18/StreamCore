# Second factor (TOTP)

A user can protect password sign-in with a time-based one-time password (RFC 6238) from any authenticator app. Design:
[ADR-0029](../adr/0029-enterprise-identity-and-integrations.md). Passkeys are not implemented.

It needs the encryption keyring (`STREAMCORE_KEYRING` or `STREAMCORE_KEYRING_FILE`,
[ADR-0017](../adr/0017-cluster-credentials.md)): secrets are stored envelope-encrypted, are part of the startup keyring
check and are re-wrapped by `streamcore.crypto.rewrap`.

## Setting it up

On the console's Account page choose "Set up authenticator", scan the QR code with the app (or type in the
secret, or paste the `otpauth://` address) and
enter the code it shows. The factor is on only after that code is accepted. You then get ten
recovery codes, **shown once**: keep them somewhere the authenticator is not.

- Codes are SHA-1, 6 digits, 30 seconds. One step either side is accepted for clock differences, and a code is accepted
  only once, so after using one wait for the next.
- Replacing the authenticator needs a current code; the old one works until the new one is confirmed. New recovery
  codes replace the old ones.
- Turning it off needs the password and a code, and ends your other sessions.
- A lost authenticator: sign in with a recovery code, then replace or turn off the factor. Both accept a recovery code
  in place of an app code. Without the authenticator and the recovery codes, the
  installation's operator can [turn the factor off](#operator-reset).

## Signing in

A right password alone does not sign in. `POST /api/v1/auth/login` answers `202` with
`{"secondFactorRequired": true}`, and `POST /api/v1/auth/login/totp` with `{"code": "..."}` or
`{"recoveryCode": "..."}` (and the CSRF header) creates the session. The pending login is bound to the browser, ends
after five minutes or five failures, and ends if the password changes. Wrong codes count against the same
per-account and per-address limiter as wrong passwords, and a right password does not reset that count.

Single sign-on does not ask for this code: the second factor is the identity provider's job there.

## Require a second factor in a workspace

An owner can turn on "Require a second factor" (Settings page, Guardrails; or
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

## Operator reset

A workspace owner or admin cannot reset anyone's factor: an account is shared by every workspace it belongs to. The
person who runs the installation can, with a command on the host. It is not reachable over the network, and it needs
what running the database already needs.

```sh
docker compose run --rm --no-deps control-plane operator reset-second-factor ada@example.com --by "Your Name"
```

In the [production stack](../deploy/production.md) the service is called `app`. The command turns the factor off,
deletes the recovery codes, ends every session of that user and writes `auth.second_factor_reset` (with `--by`, which
is what the operator says, not something verified) to the audit log. Access tokens and API keys keep working. Check
who is asking by some other channel first. Steps: [lost authenticator](../runbooks/lost-second-factor.md).

## Password reset

StreamCore sends no email, so there is no self-service reset. "Forgot your password?" on the sign-in page says to ask
the operator, who creates a one-time link on the host:

```sh
docker compose run --rm --no-deps control-plane operator reset-password-link ada@example.com --by "Your Name" \
  --url https://streamcore.example
```

`--url` is the address people open the console at (default `http://localhost:8080`). The link works once, for 30
minutes, and a newer one replaces it; only the token's SHA-256 is stored. Choosing the new password ends every session
of the user and revokes all of their personal access tokens, as a password change does. **Workspace API keys keep
working**, because they belong to the workspace (revoke any the person could read if the account was compromised,
[leaked token](../runbooks/leaked-token.md)), and a second factor is still asked for at sign-in. An
account that signs in only with single sign-on has no password and gets no link.

## Audit

`auth.totp_enrolment_started`, `auth.totp_enabled`, `auth.totp_disabled`, `auth.recovery_codes_regenerated`,
`auth.recovery_code_used`, `auth.second_factor_failed`, `auth.second_factor_reset`, `auth.password_reset_link_created`,
`auth.password_reset` and `auth.login` (with `mfa`). No secret, code or reset token is recorded.

## Storage

The TOTP secret and a random per-user key are in one envelope (AES-256-GCM, bound to the user). Recovery codes are 80
random bits each and stored as HMAC-SHA256 under that per-user key, so a copy of the database cannot be used to test
guesses, and rotating the keyring does not invalidate codes. A slow hash would add nothing at that entropy.
