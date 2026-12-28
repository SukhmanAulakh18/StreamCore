# Provisioning with SCIM 2.0

An identity provider can add and remove the members of a workspace and map its groups to roles, over SCIM 2.0
(ADR-0029; RFC 7643 and 7644). It works best with [single sign-on](sso.md): a user that SCIM creates has no password.

It is tested with request shapes for Entra ID and Okta that were **written from memory, not captured** from either
provider. **Neither provider has been tested by hand.** Check each step against the provider's current guide.

## Before you start

- The provider must reach `<origin>/scim/v2` over HTTPS. A provider in the cloud cannot reach an installation that is
  only reachable inside your network without your provider's on-premises agent.
- Configure [single sign-on](sso.md), or the users SCIM creates cannot sign in. The console warns about this.
- **A new user can claim the account only if the provider's ID token says `email_verified: true`** and the email's
  domain is in that provider's `allowed-email-domains`. Entra ID does not normally send `email_verified`, so with Entra
  ID, SCIM manages the access of people who already have an account, and new accounts that SCIM creates **cannot sign
  in**. Invite those people and let them register before you assign them in Entra ID.

## Create the token

As an owner, open the workspace's Settings page, section **Provisioning (SCIM)**, and create the token. It starts with
`scim_` and is shown once. It is valid for this workspace and on `/scim/v2` only. There is one active token per
workspace; to rotate, revoke it, create the next one and paste it into the provider.

## Set up the provider

Give the provider the base URL `<origin>/scim/v2` and the `scim_` token as its bearer token. It should identify users
by `userName`, and may create, update and deactivate users and push groups. StreamCore keeps `userName`, `active`,
`emails`, `name`, `displayName` and `externalId`; it accepts and ignores other attributes, passwords included.

- Microsoft Entra ID: check the provider's current guide,
  [Use SCIM to provision users and groups](https://learn.microsoft.com/en-us/entra/identity/app-provisioning/use-scim-to-provision-users-and-groups).
- Okta: check the provider's current guide,
  [SCIM 2.0 reference](https://developer.okta.com/docs/reference/scim/scim-20/).

## What a user is

- The account's email is the primary (or work) value of `emails`, or `userName` when it is an email address.
- No account with that email: one is created with no password, and it joins the workspace.
- An account with that email exists: it gets a membership here, subject to the rule below. **The account is never changed**: not its email, name,
  password or sign-in identities. Names and emails the provider sends later are kept as this workspace's SCIM record
  and returned to the provider only.
- A person who is already a member keeps their role; see "Groups and roles".
- A workspace's SCIM client sees and manages only the users and groups it provisioned in that workspace.
- The identity provider is the source of truth. A member an admin removes by hand is not added back by a group change,
  but is added back when the provider next sends `active: true`; unassign the person at the provider as well.

## Existing accounts

With `registration: first-user-only` (the default), an existing account is added as it is: accounts come from the
installation's owner, invites, single sign-on and SCIM.

With `registration: open`, anyone can register any address without proving it is theirs. SCIM then adds an existing
account only if it has a linked single sign-on identity whose **verified** email equals the provisioned one, or it is
already a member of the workspace. Otherwise the answer is `409` with `scimType` `uniqueness`, and the refusal is
audited as `scim.user_refused`. Ask the user to link single sign-on on their Account page and sign in with it once,
then provision them again. This also applies to an account SCIM created in open mode that the user has not signed in
to yet, and to identities linked before this version until their next sign-in. A provider that sends no
`email_verified` cannot meet the rule. An account whose email was changed on the Account page is held to the same rule. Accounts registered while registration was open stay after you close it, so
review them when you change the mode.

## Groups and roles

Groups arrive with no role. An owner or admin maps each group to `viewer`, `operator` or `admin` in the console (or
`PUT /api/v1/workspaces/{ws}/scim/group-roles`). The role is recomputed whenever a user's groups or a mapping change:

- At least one of the user's groups is mapped: the highest mapped role, which replaces a role set by hand.
- None is mapped, and the current role came from a group: `viewer`. Removing someone from their last mapped group
  therefore lowers them.
- None is mapped, and the role was set by hand (an invite, or a change on the Members page): it stays. An unmapped
  group never demotes a manual admin.

A user that SCIM adds starts as `viewer` unless a mapped group says otherwise. A lower role revokes the API keys the
user created.

SCIM never grants `owner`, and never changes or removes an owner's membership: deactivating or deleting an owner
answers `409` with `scimType` `mutability`.

## What deprovisioning does

`active: false` (PUT or PATCH) or DELETE, in one transaction:

- removes the membership of this workspace;
- revokes the user's personal access tokens for this workspace and the API keys they created in it;
- ends the user's console sessions if they now belong to no workspace (otherwise sessions stay, and lose this
  workspace on their next request);
- is audited as `scim.user_deprovisioned` with the counts.

Open live streams end at their next sample. Reactivating restores the membership, not the revoked credentials.
Deprovisioning does not revoke invite links the user created or webhooks they set up, and it does not delete the
account.

## Protocol and limits

- `/scim/v2/ServiceProviderConfig`, `ResourceTypes`, `Schemas`, `Users`, `Groups`.
- Filters: `userName eq "..."` (ignoring case) or `externalId eq "..."` on users, `displayName eq "..."` on groups.
  Nothing else. `startIndex` and `count` paging; 100 by default, at most 200.
- No bulk, sorting, ETags or password changes. `excludedAttributes=members` is honoured on groups.
- A request body is at most 256 KiB. Each token may send 600 requests a minute
  (`streamcore.scim.requests-per-minute`), counted per application instance; past it the answer is `429` with
  `Retry-After`. Failed tokens count against the client address like other bad bearer credentials.
- Every change is audited without the token; the actor is the token's prefix. API keys and tokens revoked along the
  way are attributed to `system`.
