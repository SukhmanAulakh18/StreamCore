# ADR-0028: Agent access: a read-only MCP server, grounded fixes and human-approved actions

## Status
Accepted (2026-12-28). Planned for Phase 11 (M11.5 to M11.7).

## Context
People increasingly ask an AI assistant (Claude, an IDE agent) about their systems instead of opening a console. Other
Kafka tools ship MCP servers for this ([research note](../research/enterprise-and-ai-2026.md)). StreamCore's own model
reads one stored snapshot through three tools and suggests a fix in free text; the fix is not tied to a runbook and the
evaluation does not score it.

The risks are the ones OWASP ranks highest: prompt injection through cluster data (topic, group and client ids are
attacker-controlled text) and excessive agency. A model that can write to a cluster on its own turns a misdiagnosis into
an outage. 2026 benchmarks put full root-cause accuracy of the best agents at about half of incidents.

## Options considered
1. **No agent access.** Leaves users to paste console output into a chat, which leaks more than a scoped tool would.
2. **A read-only MCP server behind personal access tokens, then proposed actions that a person approves (chosen).**
3. **An MCP server with write tools (reset offsets, start replays).** Rejected: an assistant would act with the user's
   full role on text it read from the cluster.
4. **Adopt a community Kafka MCP server.** Rejected: it would bypass workspaces, roles, row-level security and the audit
   log, and talk to Kafka with its own credentials.

## Decision

### M11.5: A read-only MCP server
- Endpoint `POST /mcp` in the control plane, MCP 2026-07-28 stateless Streamable HTTP, built on the MCP Java SDK. No
  session, so any instance answers any request.
- Authentication: `Authorization: Bearer sct_...` only. Cookies, sessions and `sc_` API keys are refused, so a browser
  page cannot drive it and a CI key cannot be reused as an assistant. The token's workspace and role apply; the server is
  a resource server and never passes the token on (no token passthrough).
- Tools, all read-only and all mapped to existing services and their role checks: list clusters, list topics, describe a
  topic, list consumer groups with lag, describe a group, the latest diagnostic report, and run a diagnosis (operator,
  rules only unless the workspace enabled the model). No tool returns record payloads, keys or headers, whatever the
  workspace's payload setting; no tool returns cluster credentials or configs.
- Tool output is data: text from the cluster is returned as JSON string fields, never as instructions, and each result
  says it comes from the cluster.
- Every call is audited as `mcp.tool_called` with the tool, arguments (ids only) and token id, and counted in metrics.
  Requests are rate limited per token.
- The console's token page explains how to connect an assistant, with a copyable config.

### M11.6: Fixes grounded in the runbooks
- The model gets one more tool, `get_runbook`, over the runbook sections in `docs/runbooks`, bundled at build time and
  looked up by section anchor; no vector store, the corpus is a few dozen sections.
- The diagnosis schema gains `runbook` (an anchor or null). The validator rejects an anchor that does not exist.
- The evaluation adds the expected runbook per case and scores runbook precision.

### M11.7: Proposed actions, approved by a person
- The model may propose one action from a fixed list (start a replay, reset a group's offsets to a time), stored as a
  proposal on the report with its reasoning. It never executes anything.
- A proposal becomes a normal request in the existing flows and passes every existing check: role, the second-approver
  guardrail (ADR-0026) and the audit log. The approver sees that the model proposed it.
- Proposals are off unless the workspace enables them, and are always off for workspaces marked production unless a
  second approver is required.

Narrowed on 2026-12-28: the only action is a replay. StreamCore has no offset reset to map a proposal onto, and adding
one is a write path into consumer groups with its own risks (members that are still running, lost or repeated records),
so it needs its own ADR first. "Production" means what the replay flow means: a target cluster that is not a sandbox
(there is no production flag on a workspace).
Extended on 2027-01-01 by ADR-0038: offset resets.

### Unchanged
- The model stays off by default and its output stays labelled unverified.
- Credentials, payloads, keys, headers and configs never reach a model or an MCP client.

## Consequences
- A new public surface. It is covered by the access table test, the OpenAPI contract, ZAP and the threat model (T-23,
  T-24).
- A token used by an assistant can read everything its role can read. Tokens stay short-lived (30 days by default) and
  revocable, and the audit log shows each call.
- The MCP specification is young; a breaking revision may need a new endpoint version.
