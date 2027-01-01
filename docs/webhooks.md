# Webhooks

A workspace can send events to other systems: your own HTTPS service (signed JSON), a Slack incoming webhook or PagerDuty. Design: [ADR-0029](adr/0029-enterprise-identity-and-integrations.md).

## Setup

1. The operator lists the receiver's host in `STREAMCORE_WEBHOOK_ALLOWED_HOSTS` (`streamcore.webhooks.allowed-hosts`; comma separated, exact name or `*.example.com` for subdomains) and restarts. The list is empty by default and separate from `STREAMCORE_ALLOWED_HOSTS`, which guards cluster addresses. For Slack add `hooks.slack.com`, for PagerDuty `events.pagerduty.com` (or `events.eu.pagerduty.com`).
2. A keyring must be configured, as for cluster credentials.
3. An admin or owner opens Settings, then Webhooks, and adds an endpoint. The API is `/api/v1/workspaces/{ws}/webhooks` ([contract](api/openapi.yaml)). Creating, changing and deleting need a console session.

| Format | You give | Stored secret | Signed |
|---|---|---|---|
| `json` | the URL | a generated `whsec_...` key, shown once | yes |
| `slack` | the incoming webhook URL | the URL; only its host is shown afterwards | no |
| `pagerduty` | the Events API v2 routing key, and optionally another URL | the routing key | no |

Secrets are encrypted with the keyring ([ADR-0017](adr/0017-cluster-credentials-envelope-encryption.md)); key rotation re-wraps them too. A secret or URL cannot be changed: delete the endpoint and add a new one. "Send test" queues a `webhook.test` event.

To try it on the local Compose stack, where the list is empty, name the host when you start it: `STREAMCORE_WEBHOOK_ALLOWED_HOSTS=hooks.slack.com docker compose up -d --wait`. The URL must be `https` and resolve to a public address, so a receiver on your own machine does not qualify.

## Events

| Event | When | `severity` |
|---|---|---|
| `diagnostics.finding` | a diagnostic report has a finding of warning or above | `warning` or `critical` |
| `lab.run_finished` | a lab run ends | `warning` for failed or error, otherwise `info` |
| `replay.approval_needed` | a production replay is planned in a workspace that requires a second approver | `warning` |
| `offset_reset.approval_needed` | a production offset reset is requested in a workspace that requires a second approver | `warning` |

An audit anchor failure has no event: the nightly check is a script on the host, outside the application. Its alerts are `AuditChainBroken` and `AuditAnchorStale`.

Payloads hold ids, names, severities, a summary and a console path. They never hold record content, credentials, configuration or tokens.

```json
{
  "id": "1f0c8c4e-6a51-4d57-9a39-7b1f3f1c2d10",
  "event": "diagnostics.finding",
  "workspaceId": "7a2b0d7e-3a55-4a4e-8d0b-6f6a2b9c1e22",
  "occurredAt": "2026-12-28T10:15:30.123456Z",
  "severity": "warning",
  "summary": "Diagnostics on cluster orders: 1 finding(s), highest warning",
  "url": "/w/acme/clusters/<clusterId>/diagnostics/<reportId>",
  "data": {
    "clusterId": "<clusterId>",
    "clusterName": "orders",
    "reportId": "<reportId>",
    "findings": [{ "ruleId": "lag-without-members", "severity": "warning" }]
  }
}
```

`data` for `lab.run_finished`: `runId`, `experiment`, `status`. For `replay.approval_needed`: `replayId`, `sourceTopic`, `targetClusterId`, `targetClusterName`, `targetTopic`, `plannedRecords`. For `offset_reset.approval_needed`: `offsetResetId`, `group`, `topic`, `clusterId`, `clusterName`. For `webhook.test`: `webhookId`, `name`. `url` is a path in your console; put your console's address in front of it.

Slack receives `{"text": "..."}` with the severity, summary and path. PagerDuty receives a `trigger` event; its `dedup_key` is one per cluster for diagnostics, so repeated findings stay one incident, and one per run or replay otherwise. StreamCore never sends `resolve`.

## Verifying a signature

A `json` request carries:

- `StreamCore-Webhook-Id`: the delivery id. A retry has the same id: use it to ignore duplicates.
- `StreamCore-Webhook-Timestamp`: unix seconds when this attempt was signed.
- `StreamCore-Webhook-Signature`: `v1=` and the hex HMAC-SHA256 of `timestamp + "." + body`, keyed with the whole secret string (including `whsec_`).

Compute over the raw bytes received, compare in constant time, and reject a timestamp more than 5 minutes from your clock, so a captured request cannot be replayed later.

```python
import hashlib, hmac, time

def verify(secret: str, headers, body: bytes) -> bool:
    ts = headers["StreamCore-Webhook-Timestamp"]
    if abs(time.time() - int(ts)) > 300:
        return False
    mac = hmac.new(secret.encode(), ts.encode() + b"." + body, hashlib.sha256).hexdigest()
    return hmac.compare_digest("v1=" + mac, headers["StreamCore-Webhook-Signature"])
```

```java
static boolean verify(String secret, String timestamp, String signature, byte[] body) throws Exception {
    if (Math.abs(Instant.now().getEpochSecond() - Long.parseLong(timestamp)) > 300) {
        return false;
    }
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    mac.update((timestamp + ".").getBytes(StandardCharsets.US_ASCII));
    String expected = "v1=" + HexFormat.of().formatHex(mac.doFinal(body));
    return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
            signature.getBytes(StandardCharsets.US_ASCII));
}
```

## Delivery and retries

- An event is written to an outbox in the same database transaction as the thing that caused it, and sent by a worker that polls every 5 seconds. Several control plane instances share the work.
- Delivery is **at least once**, and order is not guaranteed.
- A 2xx answer is success. Anything else, a timeout (5 s to connect, 10 s for the request) or a connection error is retried after 30 s, 2 min, 10 min, 1 h and 6 h. After the sixth attempt the delivery is `failed` and is not sent again ([runbook](runbooks/webhooks.md#webhook-deliveries-failing)).
- Redirects are never followed.
- Disabling an endpoint marks its waiting deliveries `failed`.

## Which targets are allowed

- `https` only. TLS certificates are verified against the host name, with the JVM's trust store.
- The host must be in `STREAMCORE_WEBHOOK_ALLOWED_HOSTS`. A host on the cluster list is not allowed by that.
- Every address the host resolves to must be public. Loopback and private networks are refused unless `streamcore.webhooks.allow-private-addresses=true`. Link-local addresses (including the cloud metadata services) and multicast are always refused.
- The check runs when the endpoint is created and again before each attempt, and the connection goes to the address that passed, so a changed DNS answer cannot redirect it.
- No HTTP proxy is used: the control plane needs a direct route to the receiver.

## Limits and settings

- 10 endpoints per workspace; each poll sends at most 20 deliveries per workspace.
- The console and API show the 50 most recent deliveries of an endpoint. Old rows are not deleted yet; they go when the endpoint is deleted.

| Property (`streamcore.webhooks.*`) | Default | Meaning |
|---|---|---|
| `allowed-hosts` (`STREAMCORE_WEBHOOK_ALLOWED_HOSTS`) | empty | hosts a webhook may use |
| `allow-private-addresses` | `false` | allow loopback and private receivers |
| `allow-http` | `false` | allow `http` URLs, for development; refused in production |
| `worker-enabled` | `true` | whether this instance sends |
| `poll-interval` | `5s` | pause between rounds |
| `batch-size` | `20` | deliveries per workspace and round |
| `retry-schedule` | `30s,2m,10m,1h,6h` | waits between attempts; its length sets the number of retries |
| `connect-timeout`, `request-timeout` | `5s`, `10s` | per attempt |
| `max-endpoints-per-workspace` | `10` | |

Metrics: `streamcore_webhook_deliveries_total{outcome="delivered|retry|failed"}` and `streamcore_webhook_pending`.
