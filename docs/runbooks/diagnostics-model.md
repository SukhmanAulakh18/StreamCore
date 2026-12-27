# Diagnostics model

## Diagnosis model failing

Alert `DiagnosisModelFailing`: more than 20% of at least 5 model runs in the last 30 minutes did not end in an answer. Impact: none on Kafka or data; reports still carry the rule findings.

### Checks

The panel "Diagnosis model runs by outcome" says how they ended: `refusal`, `schema_failed` (the answer did not match the schema), `max_tokens`, `timeout` or `error`. For `error`, check the log as below.

### Fix

`timeout`: raise `streamcore.diagnostics.model.timeout` or lower `effort`. `max_tokens`: raise `max-tokens`. `error`: see the next section. `refusal` or `schema_failed` after a model or prompt change: go back to the previous setting.

### Verify

New reports show an answer, and the alert clears within 30 minutes.

### Not verified

The alert was not made to fire.

## Diagnosis model spend high

Alert `DiagnosisModelSpendHigh`: the estimated cost of the last 24 hours is over the limit set in `deploy/observability/alerts.yml`. It is off until you replace `+Inf` in the rule `streamcore:diagnosis_model_daily_spend_limit_usd` with a USD amount.

### Checks

The panels "Diagnosis model tokens" and "Diagnosis model estimated cost". The cost is an estimate from the configured prices and leaves out models without one; the API provider's console has the bill. The audit log shows who started reports (`diagnostics.started`).

### Fix

Set `streamcore.diagnostics.model.daily-token-budget`, lower `effort`, or set the provider to `none`, and recreate `app`.

### Verify

The estimate falls as the 24-hour window moves on.

### Not verified

The alert was not made to fire.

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
