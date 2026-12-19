# demo-producer

A small workload for the local stack so the console has something to show. It is a demo, not part of the product: unlike the control plane, it creates topics and writes to Kafka.

On start it creates `orders` (6 partitions), `payments` (3) and `customer-events` (3), retrying with backoff for up to 2 minutes until Kafka is reachable (then it exits non-zero). It then produces JSON records at a steady rate and runs three consumer groups:

| Group | Topic | Behaviour |
|---|---|---|
| `billing-service` | `payments` | Keeps up. |
| `fulfillment` | `orders` | Processes about 60% of the orders rate, so lag grows; above 3,000 it catches up at full speed until lag is below 500, so lag oscillates. |
| `analytics` | `customer-events` | Polls once every 10 seconds. |

The data is fake and deterministic for a given seed. Payments carry a test card number and `cvv`, signups carry `password` and `apiKey` (so redaction in the console is visible), about 1 in 200 values is plain text and 1 in 500 is binary, most records have an `x-trace-id` header and some an `authorization` header. Once a minute a `customer-events` record has the display name `<img src=x onerror=alert(1)><script>alert(2)</script>`, which exercises the console's escaping.

## Configuration (environment)

| Variable | Default | Meaning |
|---|---|---|
| `KAFKA_BOOTSTRAP` | `localhost:9094` | Bootstrap servers (Compose sets `kafka:9092`). |
| `DEMO_RATE` | `20` | Total records per second across the three topics. |
| `DEMO_SEED` | `42` | Seed for the generated data. |

It logs one line every 10 seconds with send rates and lag, and never logs payloads. SIGTERM shuts it down cleanly.

Run it outside Compose against a broker on `localhost:9094`: `./gradlew :demo-producer:run`. Tests: `./gradlew :demo-producer:test` (the integration test needs Docker).
