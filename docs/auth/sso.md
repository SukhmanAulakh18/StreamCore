# Single sign-on with OpenID Connect

StreamCore can sign users in through OpenID Connect providers (ADR-0029). It is off until a provider is configured.
The flow is the authorization code flow with PKCE, `state` and `nonce`; the ID token's signature, issuer, audience,
expiry and nonce are checked. A successful sign-in starts the same server-side session as a password login (ADR-0016),
and the provider's tokens are not kept.

It is tested against a small in-test provider. No real provider listed below has been tested by hand.

## Set up a provider

1. At the provider, register a confidential web application with the authorization code flow.
2. Set the redirect URI to `<origin>/login/oauth2/code/<id>`, where `<origin>` is the address the browser uses (for
   example `https://streamcore.example.com`) and `<id>` is the id you give the provider below.
3. Put the client secret in a file only the application can read. There is no property that takes the secret itself.
4. Configure:

```yaml
streamcore:
  auth:
    oidc:
      providers:
        - id: corp                       # 1 to 32 lower-case letters, digits or hyphens
          display-name: Corp ID          # "Sign in with Corp ID"; default: the id
          issuer-uri: https://id.example.com
          client-id: streamcore
          client-secret-file: /run/secrets/oidc_client_secret
          allowed-email-domains: [example.com]   # empty: no new accounts
          # scopes: [openid, email, profile]     # the default
```

As environment variables: `STREAMCORE_AUTH_OIDC_PROVIDERS_0_ID`, `..._0_DISPLAYNAME`, `..._0_ISSUERURI`,
`..._0_CLIENTID`, `..._0_CLIENTSECRETFILE`, `..._0_ALLOWEDEMAILDOMAINS` (comma separated).

The application refuses to start when an id is repeated or malformed, the issuer is not `https`, or the secret file
cannot be read or is empty. `streamcore.auth.oidc.allow-insecure-issuer=true` allows an `http` issuer for local
development; the production guard refuses it. The provider's discovery document is read at the first sign-in, not at
startup, so a provider outage does not stop the application. Behind a reverse proxy, forwarded headers must be trusted
(the production Compose stack does this), or the redirect URI will have the wrong origin.

### Production Compose stack

The stack passes through one provider. Set in `.env`:

```sh
STREAMCORE_OIDC_ID=corp
STREAMCORE_OIDC_DISPLAY_NAME="Corp ID"
STREAMCORE_OIDC_ISSUER_URI=https://id.example.com
STREAMCORE_OIDC_CLIENT_ID=streamcore
STREAMCORE_OIDC_ALLOWED_EMAIL_DOMAINS=example.com
STREAMCORE_OIDC_CLIENT_SECRET_FILE=/opt/streamcore/secrets/oidc_client_secret
```

Without `STREAMCORE_OIDC_CLIENT_SECRET_FILE` Compose mounts an empty secret, so a host that uses no provider needs no
new file. To create the file with the owner and mode the application needs, run `init-secrets.sh --missing` (it writes
it empty), then write the secret into it:

```sh
read -rs SECRET && printf '%s' "$SECRET" | sudo tee /opt/streamcore/secrets/oidc_client_secret >/dev/null
```

Then recreate the application container. The container must be able to reach the provider over HTTPS.

## Provider notes

Only standard settings are listed; check the provider's own documentation.

| Provider | Issuer | Note |
|---|---|---|
| Microsoft Entra ID | `https://login.microsoftonline.com/<tenant-id>/v2.0` | Use a tenant id, not `common`. Entra ID does not normally send `email_verified`, so with `allowed-email-domains` set it can neither create nor link accounts. Leave the list empty: users then register or are invited with a password and link afterwards, and the tenant-specific issuer is what limits who can. |
| Okta | `https://<org>.okta.com` (or `.../oauth2/<authorization-server-id>`) | |
| Google | `https://accounts.google.com` | Restrict `allowed-email-domains` to your domain. Read "Linking" below. |
| Keycloak | `https://<host>/realms/<realm>` | Turn client authentication on. New accounts need the user's email marked verified. |

## Accounts

A user is recognised by the provider's `issuer` and `sub` only, never by email.

- A known identity signs in to its account.
- An unknown identity creates an account only if the ID token says `email_verified: true`, the email's domain is in
  `allowed-email-domains` (exact match; subdomains are not implied), no account has that email, and at least one account
  already exists. The new account has no password and belongs to no workspace until it is invited: open the invite link
  after signing in.
- One exception: an account that has no password and no identity yet, which only [SCIM provisioning](scim.md) creates,
  is claimed by the first identity with that email, under the same conditions (verified, allowed domain).
- If any other account with that email exists, the sign-in is refused. Sign in with the password and link the provider on the
  Account page. Accounts are never linked by email.

## Linking

A signed-in user links a provider on the Account page and can unlink it there. Unlinking is refused when it would leave
no way to sign in, and ends the user's other sessions.

When the provider's `allowed-email-domains` is not empty, linking also requires `email_verified: true` and an email of
one of those domains (it need not equal the account's email). When it is empty, any identity of the provider can be
linked: use that only with a provider that serves your organisation alone, not a public one such as Google, or a personal
identity would satisfy "require single sign-on". The rule applies when the link is made; tightening the list later does
not remove existing links. Providers configured with the same issuer share identities.

## Require single sign-on

An owner can turn on "Require single sign-on" for a workspace (console, Settings page, Guardrails; or
`PATCH /api/v1/workspaces/{ws}/settings` with `{"requireSso": true}`). It needs a configured provider.

While it is on, a session that did not start through a configured provider gets `403` with problem type `sso-required`
on that workspace's paths. Linking a provider does not change how an existing session started: sign out and in again.

- **Owners keep password access** (break-glass, for a provider outage). The first such access of each session to each
  workspace is audited as `workspace.sso_break_glass`. An owner whose account was created by single sign-on has no
  password, so keep at least one owner with one.
- **Open live streams** of a member's password session end at their next sample once the setting is turned on.
- **Personal access tokens and API keys are not affected.** Revoke them separately; removing a user at the provider does
  not revoke them.

## Audit and rate limiting

`auth.sso_login`, `auth.sso_refused` (with a short reason), `auth.identity_linked`, `auth.identity_unlinked` and, for a
new account, `auth.registered` are audited, without tokens. A failed or refused callback counts against the login rate
limiter of the client address, so it also delays password logins from that address. Starting a sign-in
(`/oauth2/authorization/<id>`) is limited separately to 6 times `rate-limit.max-failures` (30 by default) per client
address in one `rate-limit.window`; past it the answer is `429` with `Retry-After`.

## Limits

- No SAML. Without [SCIM provisioning](scim.md), removing a user at the provider does not end a session that already
  exists (12 hour idle, 7 day absolute limit) or their memberships.
- No single logout and no back-channel logout. Signing out of StreamCore does not sign out of the provider.
- ID tokens must be signed with RS256.
- A single sign-on account cannot set a password.

See also: [second factor](mfa.md), which a single sign-on session counts as satisfying.
