# Diagnostics model

## Diagnostics model failures

Alert `DiagnosticsModelFailures`: a call to the diagnosis model failed in the last 15 minutes. Impact: none on Kafka or data; reports still carry the rule findings ([diagnostics](../diagnostics/README.md)).

The production Compose stack configures no model and passes no API key, so this alert cannot fire there unless you added both (`streamcore.diagnostics.model.provider=anthropic` and `ANTHROPIC_API_KEY`). Do not put the key in `.env` in a shared or backed-up location; there is no file-based setting for it yet.

### Checks

```bash
docker compose logs --since 30m app | grep 'Diagnosis model failed' | tail
```

### Fix

Depending on the logged error: a wrong or expired API key, no outbound route to the API, a rate limit or an outage (wait), or an unknown model name. To stop the calls, set the provider to `none` and recreate `app`.

### Verify

A new diagnosis report shows the model section without a failure.

### Not verified

The alert was not made to fire.
