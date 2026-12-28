# ADR-0029: Enterprise identity and integrations: OIDC single sign-on, a second factor, SCIM and signed webhooks

## Status
Accepted (2026-12-28). Planned for Phase 12.

## Context
ADR-0016 chose server-side sessions and left single sign-on for later, "as another way to establish the same session".
Teams that buy or adopt tools for a company check for single sign-on, provisioning that also removes access, a second
factor they can enforce, exportable audit logs and alerts into the tools they already use
([research note](../research/enterprise-and-ai-2026.md)). StreamCore has the audit log and roles, and none of the rest.

## Options considered
1. **Put an identity broker in front (Keycloak, an auth proxy).** Rejected as the default: another service to run on the
   one host ADR-0024 targets. Operators who run one can still use it, because it speaks OIDC.
2. **Build OIDC, a second factor, SCIM and webhooks into the control plane on Spring Security (chosen).**
3. **SAML first.** Deferred: OIDC covers the common identity providers (Entra ID, Okta, Google, Keycloak). SAML is added
   only when someone needs it.

## Decision

### M12.1: OIDC single sign-on
- One or more OIDC providers in configuration (issuer, client id, client secret from a file, allowed email domains).
  Authorization code flow with PKCE, the `state` and `nonce` checked, the ID token's issuer, audience and expiry checked.
- A successful login creates the same server-side session as a password login (ADR-0016). Session fixation, CSRF and the
  rate limiter work as they do today.
- Users are matched by the provider's issuer and subject, never by email alone. A new user is created only if the email is
  verified and its domain is allowed; they join no workspace until invited or provisioned. An account that SCIM
  created (no password, no identity) is claimed by the first sign-in that meets the same two conditions.
- A workspace can require single sign-on: its members must have signed in through a provider in the current session, and
  password-only sessions get 403 on its paths. Owners keep a password fallback, so a broken provider cannot lock everyone
  out.

### M12.2: A second factor
- TOTP (RFC 6238) for password logins, with one-time recovery codes stored hashed. The secret is encrypted with the
  existing keyring (ADR-0017).
- A workspace can require a second factor for its members. Single sign-on sessions count as satisfied, because the
  identity provider enforces its own.
- Passkeys (Spring Security WebAuthn) follow once TOTP is in place.

### M12.3: SCIM 2.0 provisioning
- `/scim/v2/Users` and `/scim/v2/Groups` per workspace, authenticated with a dedicated SCIM token. Groups map to roles.
- Deactivating or deleting a user removes their memberships and revokes their sessions, personal access tokens and the
  API keys they created, in one transaction, and audits it.

### M12.4: Signed webhooks
- Per workspace, HTTPS endpoints for chosen events: a new diagnostic finding, a lab run finished, a replay needing
  approval, an audit anchor failure. Bodies are signed (HMAC-SHA256 over a timestamp and the body, with the secret
  encrypted by the keyring) so receivers can check them and reject replays.
- Delivery is at least once from a Postgres outbox, retried with backoff, with a delivery log in the console. Targets are
  checked against the same allow and deny lists as cluster addresses, so a webhook cannot reach internal services.
- Formats for Slack and PagerDuty Events v2 are built in; any other receiver gets the signed JSON.

### Audit export
- The audit API already pages events; a JSON Lines export with a cursor is added for SIEM collectors.

## Consequences
- More configuration to document and test. Every flow gets integration tests against a local OIDC provider and a local
  webhook receiver in Testcontainers.
- A provider outage blocks single sign-on users; owners keep the password fallback.
- Outbound HTTP from the control plane is new for webhooks. It is limited by the address checks, a timeout and a
  per-workspace rate.
- Threat model additions: T-25 (OIDC login), T-26 (SCIM token), T-27 (webhook SSRF and signing).
