# ADR-0031: Account recovery is a command on the host

Status: Accepted

## Context

A lost second factor or a forgotten password had no way back. Accounts are installation-wide and belong to several workspaces, so no workspace owner can safely reset one. StreamCore sends no email.

## Decision

The application jar takes an `operator` command (`reset-second-factor`, `reset-password-link`) that connects to the database with the server's own settings, starts no web server, and exits. Nothing reachable over the network creates a reset link or removes a factor; the only new public endpoint consumes a one-time token.

Rejected: an endpoint guarded by the setup token (turns a first-run secret into a permanent remote credential over every account), and an "installation owner" role (a new privilege that the first account would hold forever, reachable with its password).

## Consequences

Recovery needs access to the host or an equivalent way to run the image with the database credentials. The audit record names whoever the operator says they are.
