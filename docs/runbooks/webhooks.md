# Webhooks

Setup, payloads and signatures: [webhooks](../webhooks.md).

## Webhook deliveries failing

Alert `WebhookDeliveriesFailing`: in the last 15 minutes at least one delivery was given up after every retry. With the default schedule that is about seven hours after the event, so the receiver has been unreachable or refusing for a long time. Impact: that event did not reach the receiver and is not sent again.

### Checks

In the console, open Settings, then Webhooks, and look at the deliveries of the endpoint. Or:

```bash
docker compose logs control-plane | grep "Webhook delivery"
```

| Last error | Meaning |
|---|---|
| `HTTP 4xx` or `HTTP 5xx` | the receiver refused: a revoked Slack URL or PagerDuty key, a wrong signature secret, or the receiver is broken |
| `HTTP 3xx (redirects are not followed)` | the URL moved; create the endpoint again with the final URL |
| `blocked: ...` | the host is no longer in `STREAMCORE_WEBHOOK_ALLOWED_HOSTS`, does not resolve, or now resolves to a blocked address |
| `timed out` or `connection failed (...)` | the receiver is down, a firewall is in the way, or (for TLS errors) its certificate is not trusted |

### Fix

Fix the receiver or the setting, then use "Send test" and check that the delivery turns `delivered`. A secret cannot be changed: delete the endpoint and create a new one.

### Not exercised

This alert has not been made to fire on a running stack. The delivery states and errors above are covered by the control plane's tests.
