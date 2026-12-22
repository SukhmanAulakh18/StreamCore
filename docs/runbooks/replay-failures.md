# Replay failures

## Replay job failures

Alert `ReplayJobFailures`: a replay job ended `failed` in the last 15 minutes. Impact: that replay is incomplete: some records may already have been written to the target.

### Checks

Open the job in the console (Replays) or `GET /api/v1/workspaces/{ws}/replays/{id}`: it has the error and progress. Then:

```bash
docker compose logs --since 30m app | grep -E 'Replay ' | tail -30
```

### Fix

Correct the cause (broker unreachable, missing write permission on the target topic, topic gone; see [Kafka errors](kafka-errors.md)). Before starting another replay of the same range, check what the target already received: replayed records can be duplicated, and consumers of the target may act on them.

### Verify

The new job ends `succeeded`; the alert resolves 15 minutes after the last failure.

### Not verified

The alert was not made to fire.
