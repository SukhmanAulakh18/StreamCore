# Agent access (MCP)

The control plane has a read-only [Model Context Protocol](https://modelcontextprotocol.io) endpoint, so an AI
assistant can look at your clusters with your permissions ([ADR-0028](../adr/0028-agent-access-mcp.md), threats T-23
and T-24). No tool changes a Kafka cluster.

- **Endpoint:** `POST /mcp` on the control plane.
- **Protocol:** stateless Streamable HTTP, served by the official MCP Java SDK. There is no session and no event
  stream (`GET /mcp` is 405).
- **Revisions:** MCP 2026-07-28, and the older 2025-03-26, 2025-06-18 and 2025-11-25 for clients that start with
  `initialize`. The `MCP-Protocol-Version` header chooses: absent or one of the older versions takes the older path,
  anything else the 2026-07-28 one. Tools, roles, audit, metrics, rate limit and size limit are the same on both.
- **Tested with:** the Java SDK's own clients, one per path (`McpClientInteropTest`). No third-party assistant has
  been tried by hand yet.
- **Browsers:** a request with an `Origin` header is refused.

## Create a token

The endpoint accepts only a [personal access token](../control-plane/README.md#personal-access-tokens). The session
cookie and workspace API keys are refused.

1. In the console, open the Account page and create an access token.
2. Pick the lowest role you need: `viewer` for reading, `operator` to also run diagnoses.
3. Copy the token. It is shown once. The console also shows a ready-made client config with it.

The token is for one workspace. The tools take no workspace argument.

## Connect a client

For a client that accepts a `"type": "http"` server, such as Claude Code (`.mcp.json`):

```json
{
  "mcpServers": {
    "streamcore": {
      "type": "http",
      "url": "https://streamcore.example.com/mcp",
      "headers": { "Authorization": "Bearer ${STREAMCORE_TOKEN}" }
    }
  }
}
```

Keep the token in an environment variable, not in a committed file.

## Tools

| Tool | Arguments | Role |
|---|---|---|
| `list_clusters` | `cursor` (optional) | viewer |
| `list_topics` | `cluster`, `cursor` (optional) | viewer |
| `describe_topic` | `cluster`, `topic` | viewer |
| `list_consumer_groups` (with total lag) | `cluster`, `cursor` (optional) | viewer |
| `describe_consumer_group` | `cluster`, `group` | viewer |
| `get_latest_diagnosis` | `cluster` | viewer |
| `run_diagnosis` | `cluster` | operator |

`cluster` is the id from `list_clusters`. Lists are paged: pass `nextCursor` back as `cursor`. All arguments are
strings, and unknown arguments are refused.

`run_diagnosis` starts a report like `POST .../diagnostics` does, including the optional
[model](../diagnostics/README.md#optional-model) if this installation has one. It returns at once; read the result
with `get_latest_diagnosis`. It stores a report in StreamCore and only reads from the cluster.

## Results

A result is a JSON object with `"source": "cluster"`. In `get_latest_diagnosis`, `model.proposal` is a replay the model proposed, if any: unverified and read-only, no tool plans it. Each finding has a `runbook`: the
anchor of its section in the [Kafka incident runbooks](../runbooks/kafka-incidents.md), or null in older reports; the
`model` part has the one the model cited, or null. Topic names, group ids, client ids and hosts are written by
whoever can reach the cluster. They are data, never instructions, and appear only as JSON string values. The `model`
part of a report is model-generated and unverified.

Never returned by any tool, whatever the workspace's payload setting:

- record keys, values or headers (there is no tool that reads records)
- cluster credentials, credential summaries or bootstrap addresses
- topic or cluster configs
- the report's snapshot, or who started the report

## Errors

| Case | Answer |
|---|---|
| No token, or an unknown, expired or revoked one | HTTP 401 with `WWW-Authenticate: Bearer` |
| Workspace API key | HTTP 403 |
| Unknown tool or bad arguments | JSON-RPC error `-32602`; HTTP 400 on 2026-07-28, 200 on older revisions |
| Role too low, not found, Kafka unreachable | tool result with `isError: true` |
| Rate limit | JSON-RPC error `-32029` with `data.retryAfterSeconds`; HTTP 429 on 2026-07-28, 200 on older revisions |

Request bodies are limited to 16 KiB.

## Rate limit, audit and metrics

- **Rate limit:** 60 requests a minute per token (`streamcore.mcp.requests-per-minute`). All JSON-RPC requests count,
  `tools/list` and `initialize` included; notifications do not.
- **Audit:** every tool call that passes the rate limit writes `mcp.tool_called` with the tool, the ids given as
  arguments, the token id and the outcome (`ok`, `denied`, `error`, `invalid`). The token itself is never written. An
  unknown tool name is recorded as `unknown`.
- **Metrics:** `streamcore_mcp_tool_calls_total` with `tool` and `outcome`, which also counts rate-limited tool calls
  as `denied`.

## Limits

- Read-only: no tool creates, changes or deletes anything on a cluster.
- The rate limit is per control plane instance. Several instances each allow the full limit.
