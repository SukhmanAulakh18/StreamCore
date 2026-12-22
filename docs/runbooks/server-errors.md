# Server errors

## High 5xx rate

Alert `HighServerErrorRate`: more than 5% of requests answered 5xx for 10 minutes. Impact: users see errors in part of the console or API.

### Checks

```bash
docker compose ps
docker compose logs --since 30m app | grep -E '"log.level":"(ERROR|WARN)"' | tail -40
docker compose exec -T postgres psql -U streamcore -d streamcore -Atc 'select count(*) from pg_stat_activity'
```

In Prometheus, find the route: `sum by (uri, status) (rate(http_server_requests_seconds_count{status=~"5.."}[5m]))`.

### Fix

| Finding | Action |
|---|---|
| `Kafka request failed` / 503 on cluster routes | [Kafka errors](kafka-errors.md) |
| `Credential crypto failure` | The keyring does not match a record: [keyring](keyring-lost-or-compromised.md) |
| `Unhandled error` | A bug: note the `traceId`, roll back a recent [upgrade](upgrade.md#roll-back), report it |
| Database connection errors | Check Postgres, disk space and memory: [control plane down](control-plane-down.md) |

### Verify

The query above returns to zero and the alert resolves.

### Not verified

The alert was not made to fire.
