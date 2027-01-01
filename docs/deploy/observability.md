# Observability

What the control plane exports, and how to run the local monitoring stack (ADR-0024, M9.1).

## What is exported

| Signal | Where | Notes |
|---|---|---|
| Metrics | `GET :9091/actuator/prometheus` | Prometheus text format. |
| Health, info | `GET :9091/actuator/health`, `/actuator/info` | The application port keeps `/health/live` and `/health/ready`. |
| Traces | OTLP/HTTP to `STREAMCORE_OTLP_ENDPOINT` | Off when the variable is unset. |
| Logs | standard output | `STREAMCORE_LOG_FORMAT=json` for JSON with `traceId` and `spanId`. |

Settings are listed in the [control-plane README](../control-plane/README.md#configuration).

## Security: never expose port 9091

The actuator endpoints have **no authentication**. Keep the port on a private network: never publish it to the internet or put it behind the public proxy. `docker-compose.yml` does not publish it. Outside a container it listens on the same address as the application (`127.0.0.1` by default). Prometheus (9090) has no authentication either, so the profile binds it, and Grafana, to loopback.

## Metrics

Besides the standard Spring Boot metrics (`http_server_requests_seconds`, `jvm_*`, `process_*`, connection pool and others):

| Metric | Type | Tags |
|---|---|---|
| `streamcore_diagnostics_reports_deleted_total` | counter | Diagnostic reports removed by retention. |
| `streamcore_replay_jobs_total` | counter | `state`: planned, approved, running, succeeded, failed, cancelled, rejected, expired. Counts transitions; a resumed job does not count `running` again. |
| `streamcore_offset_resets_total` | counter | `state`: pending, approved, applied, failed, rejected, cancelled, expired. Counts transitions of offset reset requests. |
| `streamcore_lab_runs_total` | counter | `result`: passed, failed, error. Cancelled runs are not counted. |
| `streamcore_diagnostics_reports_total` | counter | `status`: DONE, FAILED |
| `streamcore_diagnostics_model_calls_total` | counter | `status`: OK, REFUSED, FAILED, SKIPPED, SKIPPED_BUDGET. SKIPPED includes every report made with no model configured. |
| `streamcore_diagnostics_model_runs_total` | counter | `outcome`: ok, refusal, schema_failed, max_tokens, timeout, error, skipped_budget. Runs with a model configured. |
| `streamcore_diagnostics_model_cost_usd_total` | counter | none. Estimated cost in USD; runs on a model without a configured price add nothing. |
| `gen_ai_client_operation_duration_seconds` | histogram | one observation per model request: `gen_ai_operation_name` (chat), `gen_ai_provider_name` (anthropic), `gen_ai_request_model`, `gen_ai_response_model`, `gen_ai_response_finish_reasons`, `error` (exception class or none). |
| `gen_ai_client_token_usage` | summary (`_count`, `_sum`) | `gen_ai_token_type`: input, output, and the model tags above. `input` includes cached tokens. |
| `streamcore_diagnostics_model_cache_tokens_total` | counter | `type`: creation, read. The cached part of the input tokens. |
| `streamcore_kafka_admin_seconds` | histogram | `operation`: open, describe_cluster, list_topics, describe_topics, topic_configs, list_groups, describe_groups, committed_offsets, end_offsets, offsets_for_time (a dead letter queue's recent records, and an offset reset to a timestamp, from the time index), scan (record reads), alter_group_offsets (an approved offset reset). `outcome`: success, timeout, authentication, authorization, not_found, error. The replay producer is not timed. |
| `streamcore_mcp_tool_calls_total` | counter | `tool`: the seven MCP tools and `unknown`. `outcome`: ok, denied, error, invalid. |
| `streamcore_audit_verify_total` | counter | `result`: ok, broken |

Counters are per process and start at zero after a restart.

### Label policy

Tag values come from fixed sets only: never a topic name, group id, cluster name, email, workspace id or other text from a user or a cluster. HTTP metrics carry the route template (`/api/v1/workspaces/{ws}/...`), and an unknown request method is recorded as `OTHER`. New metrics must follow the same rule. The model ids come from the configuration; a serving model that is neither the requested one nor one with a configured price is labelled `other`.

## Traces

Every HTTP request and scheduled task is a span. Sampling is `1.0` by default (`STREAMCORE_TRACE_SAMPLING`). Before export, spans keep only these attributes: `method`, `status`, `outcome`, `uri` (the route template), `exception` (class name), `error`, `code.function`, `code.namespace`, and for diagnosis model requests `error.type` and the `gen_ai.*` attributes below. The request path, span events (exception messages and stack traces) and status descriptions are removed, so no payload, record key, header, credential or invite token leaves the process. There are no spans for Kafka or database calls yet.

Each request to the diagnosis model is a span named `chat <model>`, following the OpenTelemetry GenAI conventions as far as Micrometer observations allow (all values are strings): `gen_ai.operation.name`, `gen_ai.provider.name`, `gen_ai.request.model`, `gen_ai.response.model`, `gen_ai.response.finish_reasons`, `gen_ai.usage.input_tokens` (cached ones included), `gen_ai.usage.output_tokens`, `gen_ai.usage.cache_creation.input_tokens` and `gen_ai.usage.cache_read.input_tokens`. No prompt, answer, tool input or snapshot content is recorded. The span is not a child of the request that started the report.

Logs carry the trace id whether or not spans are exported. A client's W3C `traceparent` header is honoured.

## Logs

JSON logs use Spring Boot structured logging (ECS, or Logstash with `STREAMCORE_LOG_FORMAT=logstash`). The secret masking filter applies to log messages in every format. It does not rewrite exception stack traces, so code must keep passing exception class names rather than messages that may hold secrets.

## Running the profile

```bash
export GRAFANA_ADMIN_PASSWORD="$(openssl rand -base64 24)"   # or put it in the untracked .env file
export STREAMCORE_OTLP_ENDPOINT=http://otel-collector:4318/v1/traces
docker compose --profile observability up -d --build --wait
```

- Grafana: <http://localhost:3000>, user `admin`, the password above. The dashboard "StreamCore overview" is provisioned. There is no default password: the Grafana container exits with a message if it is unset.
- Prometheus: <http://localhost:9090> (targets under Status, rules under Alerts).
- Traces: `docker compose logs otel-collector`. The collector only prints a summary per batch (debug exporter).

Stop with `docker compose --profile observability down` (`-v` also deletes the metrics data). Grafana keeps no volume: dashboards come from the files, and UI changes are lost when the container is recreated.

Configuration lives in `deploy/observability/`. To check it:

```bash
d="$PWD/deploy/observability"
docker run --rm -v "$d/prometheus.yml:/etc/prometheus/prometheus.yml:ro" -v "$d/alerts.yml:/etc/prometheus/alerts.yml:ro" \
  --entrypoint promtool prom/prometheus:v3.17.0 check config /etc/prometheus/prometheus.yml
docker run --rm -v "$d/otel-collector.yml:/c.yml:ro" otel/opentelemetry-collector:0.167.0 validate --config=/c.yml
```

## Backup metrics

Only in the [production stack](production.md), where `backup.sh` runs on the host. It writes `backup.prom` into `/opt/streamcore/state` (`STREAMCORE_STATE_DIR`), atomically, and `node-exporter` serves that file with every collector except `textfile` disabled; it mounts the directory read-only and publishes no port.

| Metric | Meaning |
|---|---|
| `streamcore_backup_last_success_timestamp_seconds` | end of the last backup that succeeded |
| `streamcore_backup_last_size_bytes` | size of that archive |
| `streamcore_backup_last_failure_timestamp_seconds` | last run that failed |

Prometheus finds `node-exporter` by name, so the local stack, which has none, shows no target for it.

## Audit anchor metrics

`audit-anchor.sh` writes `audit_anchor.prom` into the same directory ([runbook](../runbooks/audit-chain.md)).

| Metric | Meaning |
|---|---|
| `streamcore_audit_anchor_last_success_timestamp_seconds` | end of the last check that passed |
| `streamcore_audit_anchor_last_run_ok` | 1 if the last run passed; 0 if it found a problem or could not run |
| `streamcore_audit_anchor_workspaces_checked` | workspace chains verified by the last run (0 when it failed) |

## Alerts

Defined in `deploy/observability/alerts.yml`. No Alertmanager is configured, so alerts appear in the Prometheus UI only and notify nobody. Each names a [runbook](../runbooks/README.md). The thresholds are starting points, not tuned from production data.

| Alert | Fires when | Runbook |
|---|---|---|
| `ControlPlaneDown` | the scrape fails for 2 minutes | `docs/runbooks/control-plane-down.md#control-plane-down` |
| `HighServerErrorRate` | more than 5% of requests are 5xx for 10 minutes | `docs/runbooks/server-errors.md#high-5xx-rate` |
| `KafkaAdminErrorRate` | more than 10% of Kafka operations fail for 10 minutes (not_found excluded) | `docs/runbooks/kafka-errors.md#kafka-admin-error-rate` |
| `AuditChainBroken` | a verification found a broken chain in the last hour, or the last nightly check failed | `docs/runbooks/audit-chain.md#audit-chain-broken` |
| `AuditAnchorStale` | for 5 minutes: no nightly check passed in 26 hours, or ever ([production stack](production.md) only) | `docs/runbooks/audit-chain.md#audit-anchor-stale` |
| `ReplayJobFailures` | a replay job failed in the last 15 minutes | `docs/runbooks/replay-failures.md#replay-job-failures` |
| `DiagnosisModelFailing` | more than 20% of at least 5 model runs failed in 30 minutes | `docs/runbooks/diagnostics-model.md#diagnosis-model-failing` |
| `DiagnosisModelSpendHigh` | the estimated model cost of the last 24 hours is over a limit you set; off by default | `docs/runbooks/diagnostics-model.md#diagnosis-model-spend-high` |
| `BackupStale` | for 5 minutes: the last backup failed, is older than 26 hours, or none ever succeeded ([production stack](production.md) only) | `docs/runbooks/backup-stale.md#backup-stale` |

The application verifies an audit chain only when someone asks (`POST .../audit-events/verification`). The [nightly check](../runbooks/audit-chain.md#nightly-check) in the production stack verifies all of them; without it `AuditChainBroken` cannot fire on its own.

In the [production stack](production.md) the same files are used; Grafana and Prometheus listen on the host's loopback only.

## Adding a trace backend

Add a Tempo or Jaeger service to the `observability` profile (pinned by digest) and point the collector at it in `otel-collector.yml`:

```yaml
exporters:
  otlp:
    endpoint: tempo:4317   # or jaeger:4317
    tls:
      insecure: true       # only on the private Compose network
service:
  pipelines:
    traces:
      exporters: [otlp]
```

Then add it as a Grafana data source under `deploy/observability/grafana/provisioning/datasources/`. This has not been run here.

## Images: SBOM and scan

The CI `images` job builds the control-plane image and uploads an artifact with:

- a CycloneDX SBOM of the jar's runtime dependencies (`./gradlew :control-plane:cyclonedxDirectBom`); it does not list the base image's OS packages;
- a Trivy report of HIGH and CRITICAL findings in the image (OS packages and jars).

**Gate:** the job fails only on a CRITICAL finding that has a fix available (`--severity CRITICAL --ignore-unfixed --exit-code 1`). HIGH findings, and CRITICAL ones without a fix, are reported and do not fail the build; review the report when updating base images and dependencies. The demo producer image is not scanned: it is not part of a deployment.
