# A leaked access token or API key

Come here when a `sct_...` personal access token or a `sc_...` API key was committed, pasted into a chat or a ticket, printed in a log, or shows use that its owner does not recognise.

Revoke first, investigate second. Revoking takes effect on the next request and cannot be undone.

## Revoke a personal access token

The first 8 characters after `sct_` are enough to find it.

1. The owner of the token: console, **Account**, **Access tokens**, choose the workspace, **Revoke**.
2. A workspace admin, when the owner cannot: list every member's tokens and revoke by id, with a console session (a token or key cannot call these):
   - `GET /api/v1/workspaces/{ws}/tokens?scope=all`
   - `DELETE /api/v1/workspaces/{ws}/tokens/{id}`
3. If the account itself may be compromised, also change its password: this signs out other sessions and revokes all of the user's tokens in every workspace. Workspace API keys are not revoked by it; revoke any that may have leaked. Removing the member from the workspace revokes all of that member's tokens and API keys there.

## Revoke an API key

Console, **API keys**, **Revoke** (admin), or `DELETE /api/v1/workspaces/{ws}/api-keys/{id}`.

## Find out what it did

In the audit log, look for events whose actor is the token or key: actor type `access_token` with label `sct_<8 characters> (<email>)`, or `api_key` with label `sc_<id>`. `access_token.first_used` shows when a token was first used, and the token list shows the last use. Reads are not audited, so assume that everything the role could read was read: cluster settings (not credentials), topic contents and consumer groups.

With an admin role, also check for clusters created or repointed, replays planned or approved, and diagnostics started.

## Afterwards

- Remove the secret from where it leaked. A secret that was in a public repository stays leaked even after the commit is removed.
- Create a new token with the smallest role and the shortest expiry that work. Keep it in a file with mode `0600`, not on a command line.
