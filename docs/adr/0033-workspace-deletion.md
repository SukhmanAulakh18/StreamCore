# ADR-0033: Deleting a workspace keeps its audit chain

Status: Accepted

## Context

There was no way to delete a workspace. Its data hangs off `workspaces.id`, and `audit_events` is append-only, hash-chained per workspace and anchored nightly (ADR-0018, ADR-0024). Removing a chain would look exactly like tampering to the anchor check, and would let an owner erase the record of what they did.

## Decision

`DELETE /api/v1/workspaces/{ws}`: owner only, console session only, with the workspace's name typed. In one transaction it deletes the clusters (with their stored credentials, topic settings and diagnostic reports), replay jobs, lab runs, webhooks and their outbox, access tokens, API keys, SCIM tokens and mappings, invites, memberships and the workspace with its settings.

- **The audit chain stays.** `V20` drops the foreign key from `audit_events` to `workspaces`; no audit row is changed or removed. The chain ends with `workspace.deleted`, and the `global` chain records `workspace.deleted` with the slug, the name, the number of entries in the workspace's chain and the hash of its last one. The nightly anchor reads chains from `audit_events`, so it keeps checking deleted ones.
- **Refused** while a replay or a lab run is running (cancel it or wait), and when no other workspace has an owner: the installation keeps one usable workspace.
- **A user's only workspace** may be deleted. They can create another.

## Consequences

A deleted workspace's audit entries stay in the database but no API shows them, since nobody is a member; reading them takes database access. They hold email addresses: an installation that must erase them has no supported way, and the anchors would report it. The slug can be taken again by a new workspace, which starts a new chain. Kafka itself is not touched: topics, records and consumer groups stay.
