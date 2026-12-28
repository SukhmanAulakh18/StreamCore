# ADR-0016: Identity: server-side sessions, hashed API keys and four roles

## Status
Accepted (2026-12-19). Implemented in Phase 4.

## Context
Phase 3 has a single local user and no authentication, so it must listen on loopback. Phase 4 adds accounts and workspaces so that a team can share one self-hosted instance. Threats T-1 (tenant isolation), T-4 (API key leakage) and T-7 (CSRF) apply.

## Options considered
For the console:
1. JWTs in local storage
2. JWTs in cookies, stateless
3. Server-side sessions in PostgreSQL behind an opaque cookie

For machine access:
1. Reuse user passwords with HTTP Basic
2. Long random API keys, stored hashed

## Decision
- **Console sessions** are server-side, stored in PostgreSQL (Spring Session JDBC) behind an opaque `SC_SESSION` cookie: `HttpOnly`, `SameSite=Lax`, `Secure` unless explicitly disabled for plain-HTTP localhost, 12 h idle timeout, 7 day absolute limit. Logout and password change delete the session rows. The session id is rotated at login (session fixation).
- **CSRF** for cookie sessions uses Spring Security's double-submit token: an `XSRF-TOKEN` cookie readable by the console and an `X-XSRF-TOKEN` header on every mutation. Requests authenticated by API key carry no cookies and are exempt.
- **Passwords** are hashed with Argon2id (Spring Security's `Argon2PasswordEncoder`, its current defaults). Length 12–128, checked against a small bundled list of common passwords. Login errors never say whether the email exists. Failed logins are rate limited per email and per client IP with exponential backoff.
- **Registration** is controlled by `streamcore.auth.registration`: `open`, or `first-user-only` (the default), where only the first account can register and later users are added by an owner or admin through an invite link that holds a single-use token, valid for 7 days and stored hashed.
- **Roles** per workspace, ordered `owner > admin > operator > viewer`. The first user owns the existing `local` workspace. Each endpoint declares a minimum role (the table in `docs/architecture/data-model-and-api.md`), enforced in one place.
- **API keys** look like `sc_<8-char id>_<43-char secret>`, where the secret is 32 random bytes in base64url. The database stores the id (unique, used for lookup) and SHA-256 of the secret, compared in constant time. A fast hash is enough because the secret has 256 bits of entropy; slow hashing protects low-entropy passwords. The full key is shown once at creation. A key belongs to one workspace, carries a role no higher than its creator's, may expire, can be revoked, and records `last_used_at` at most once a minute. It is sent only as `Authorization: Bearer`.
- **The workspace in the path** (`/api/v1/workspaces/{slug}`) is resolved to a workspace id and checked against the principal's membership before any controller runs. Controllers and repositories receive the resolved id, never the raw slug or a client-supplied id.

## Reasons
- Server-side sessions can be revoked at once; stateless tokens cannot without a deny list.
- Tokens in local storage are readable by any script that runs in the page; an `HttpOnly` cookie is not.
- One origin (ADR-0015) makes `SameSite=Lax` plus a CSRF token simple and complete.
- Separate API keys can be scoped, expired and revoked without touching a user's password.

## Trade-offs
- A database read per request for the session; acceptable at this scale, and cacheable later.
- `first-user-only` adds an invite flow, but an open signup on a shared server would let anyone create an account.
- No SSO or OIDC at first; added later as another way to establish the same session ([ADR-0029](0029-enterprise-identity-and-integrations.md)).

## Validation
Integration tests: authentication required on every `/api/**` path (generated from the OpenAPI contract), role matrix per endpoint, CSRF rejection without the header, session fixation, logout invalidation, login rate limit, key hashing, scope, expiry and revocation, and no user enumeration in login responses.

## Revisit when
Someone needs SSO (OIDC) or a hosted multi-tenant edition.
