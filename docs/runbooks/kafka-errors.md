# Kafka errors

## Kafka admin error rate

Alert `KafkaAdminErrorRate`: more than 10% of Kafka operations failed for 10 minutes (`not_found` excluded). Impact: cluster pages, previews, diagnostics or replays fail. StreamCore only reads, except replays and lab runs on sandbox or approved targets.

### Checks

In Prometheus: `sum by (operation, outcome) (rate(streamcore_kafka_admin_seconds_count[10m]))`. Then:

```bash
docker compose logs --since 30m app | grep -i kafka | tail -30
grep STREAMCORE_ALLOWED_HOSTS .env
timeout 5 bash -c '</dev/tcp/broker.example.internal/9092' && echo reachable    # from the host
```

"Test connection" on the cluster's page reports the reason without secrets.

### Fix

| Outcome | Action |
|---|---|
| `timeout` | Broker down, or the network or broker firewall does not admit the Elastic IP. Brokers must advertise addresses reachable from the host |
| `authentication` | Password or certificate changed or expired: edit the cluster's credentials |
| `authorization` | Grant the principal the ACLs to describe and read |
| `error` | Read the log and broker logs |

### Verify

"Test connection" succeeds and the error ratio drops.

### Not verified

The alert was not made to fire.
