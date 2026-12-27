# Runbooks

For the one-host production stack of [docs/deploy/production.md](../deploy/production.md). Commands run on the host, in a Session Manager shell, as root (`sudo -i`), from the Compose project:

```bash
cd /opt/streamcore/app/deploy/production
```

Each runbook ends with what has not been exercised. None has been run against a real AWS account or a public certificate authority.

## Operations

| Runbook | Come here when |
|---|---|
| [install.md](install.md) | Setting up a new host |
| [upgrade.md](upgrade.md) | Moving to a new version |
| [backup-and-restore.md](backup-and-restore.md) | Setting up backups, a failed `streamcore-backup` unit, data loss, a restore drill |
| [rotate-keyring.md](rotate-keyring.md) | Scheduled key rotation |
| [rotate-db-password.md](rotate-db-password.md) | A database password must change |
| [keyring-lost-or-compromised.md](keyring-lost-or-compromised.md) | The app refuses to start over the keyring, or the keyring leaked |
| [leaked-token.md](leaked-token.md) | A personal access token or API key was exposed, or is being used by someone else |
| [audit-chain.md](audit-chain.md#nightly-check) | Setting up the nightly audit check, a restore that no longer matches its anchors |
| [certificates.md](certificates.md) | Browser certificate warnings, HTTPS does not answer |

## Alerts

Rules: `deploy/observability/alerts.yml`. No Alertmanager is configured: alerts show in Prometheus (`http://localhost:9090/alerts` through port forwarding, see [production.md](../deploy/production.md#reaching-grafana-and-prometheus)) and notify nobody. Only `BackupStale` was made to fire while writing the runbooks (on a local stack).

| Alert | Runbook |
|---|---|
| `ControlPlaneDown` | [control-plane-down.md](control-plane-down.md#control-plane-down) |
| `HighServerErrorRate` | [server-errors.md](server-errors.md#high-5xx-rate) |
| `KafkaAdminErrorRate` | [kafka-errors.md](kafka-errors.md#kafka-admin-error-rate) |
| `AuditChainBroken` | [audit-chain.md](audit-chain.md#audit-chain-broken) |
| `AuditAnchorStale` | [audit-chain.md](audit-chain.md#audit-anchor-stale) |
| `ReplayJobFailures` | [replay-failures.md](replay-failures.md#replay-job-failures) |
| `DiagnosticsModelFailures` | [diagnostics-model.md](diagnostics-model.md#diagnostics-model-failures) |
| `DiagnosisModelFailing` | [diagnostics-model.md](diagnostics-model.md#diagnosis-model-failing) |
| `DiagnosisModelSpendHigh` | [diagnostics-model.md](diagnostics-model.md#diagnosis-model-spend-high) |
| `BackupStale` | [backup-stale.md](backup-stale.md#backup-stale) |

There is no alert for a full disk or an expiring certificate.
