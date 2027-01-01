# ADR-0037: Passkeys as a second factor

Status: Accepted

## Context

ADR-0029 added TOTP with recovery codes (M12.2) and said passkeys follow. A TOTP code can be phished: a fake sign-in page can ask for it and replay it within its 30 seconds. A passkey (WebAuthn) is bound to the site's origin, so a look-alike site gets nothing it can use. StreamCore's sessions are its own (ADR-0016), not Spring Security's login, so the Spring Security WebAuthn filters would need a second user model to fit.

## Decision

- **A passkey is a second factor, not a replacement for the password.** After a correct password, the pending login (the existing challenge) accepts a TOTP code, a recovery code or a passkey assertion. Passwordless sign-in is not part of this decision.
- **Passkeys need TOTP first.** They are added only while TOTP is on, so every account with a passkey also has recovery codes. Turning the second factor off removes the account's passkeys in the same transaction. A workspace that requires a second factor accepts either.
- **webauthn4j** (`com.webauthn4j:webauthn4j-core`, the library under Spring Security WebAuthn) verifies registrations and assertions directly, inside the existing `SecondFactorService` flow.
- **Off until configured.** Passkeys need the relying party id and the allowed origins in configuration (`streamcore.auth.passkeys.rp-id`, `streamcore.auth.passkeys.origins`); without them the passkey endpoints answer 404 and the console hides passkeys. The origin is never taken from the request.
- **What is stored:** per credential, the credential id, the COSE public key, the signature counter, a name the user gives, and the creation and last-use times. No attestation is required (`none`), and user verification is required.
- **Challenges are single use and short:** a registration or login challenge is random (32 bytes), stored server-side with the user or pending login it belongs to, and deleted when used or after 5 minutes.
- **A signature counter that goes backwards** (and is not zero) rejects the assertion and is audited, as a sign of a cloned authenticator.
- **Audit:** `auth.passkey_added`, `auth.passkey_removed`, and `auth.login` with `mfa: passkey`; a failed assertion counts toward the same limits as a wrong code.

## Consequences

- A phishing page can no longer complete a sign-in for an account that uses its passkey, though a person can still type a TOTP code into one; requiring passkeys only is not offered yet.
- Passkeys depend on a stable origin: changing the site's address makes existing passkeys stop working, and the docs say so.
- A new dependency, webauthn4j-core, in the authentication path.
- Tested with a software authenticator in the tests (webauthn4j-test), not with a real device or browser by hand.
