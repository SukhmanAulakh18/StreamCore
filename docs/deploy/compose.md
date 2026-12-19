# Running the stack with Docker Compose

`docker-compose.yml` at the repository root starts a complete local StreamCore: a Kafka broker, PostgreSQL, the control plane with the web console bundled in, and a demo producer that gives you something to look at. It is for one local user; there is no authentication until Phase 4 and nothing here is hardened for shared or production use.

```bash
docker compose up -d --build --wait
```

Then open <http://localhost:8080>. The cluster `local-compose` is already registered. You will see the topics `orders`, `payments` and `customer-events`, the consumer groups `billing-service`, `fulfillment` and `analytics` (with `fulfillment` building lag), the redacted event explorer and the live view.

Stop and delete all data:

```bash
docker compose down -v
```

`docker compose down` (without `-v`) keeps the Kafka and PostgreSQL volumes.

## What runs

| Service | Image | Purpose | Memory limit |
|---|---|---|---|
| `kafka` | `apache/kafka:4.4.0` (pinned by digest) | Single-node KRaft broker (broker and controller in one process). Topic auto-creation is off. | 1 GB |
| `postgres` | `postgres:17-alpine` (pinned by digest) | Control-plane metadata (Flyway migrates it on start). | 256 MB |
| `app` | built from `control-plane/Dockerfile` | Control plane API plus the bundled console. Runs as uid 10001. | 768 MB |
| `demo-producer` | built from `demo-producer/Dockerfile` | Creates the three topics, writes about 20 records/s and runs three consumer groups. Restarts unless stopped. See [demo-producer/README.md](../../demo-producer/README.md). | 256 MB |

The limits are `mem_limit` values, which plain `docker compose` honours. They are modest starting points, not tuned numbers.

## Ports

| Host address | Container | Use |
|---|---|---|
| `127.0.0.1:8080` | `app:8080` | Console and API |
| `127.0.0.1:9094` | `kafka:9094` | Kafka for tools on your machine (`localhost:9094`) |

PostgreSQL is not published. Containers reach Kafka at `kafka:9092`.

### The loopback rule

Both published ports bind to `127.0.0.1` on purpose. The control plane has no login in Phase 3, so anyone who can reach port 8080 can read topics and message previews of every registered cluster. Do not change the mapping to `0.0.0.0` or put the port behind a proxy until accounts and the security baseline land in Phase 4. Inside the container the app listens on `0.0.0.0` (`SERVER_ADDRESS`), which is safe only because the container network is private and the host mapping is loopback.

## Volumes and credentials

- `kafka-data` and `postgres-data` are named volumes. `down -v` removes them.
- The PostgreSQL user, database and password are all `streamcore`. These are local-only defaults for a database that is not reachable from outside the Compose network. Change them (in both `postgres` and `app`) for anything else.

## Pointing the console at your own Kafka

The control plane refuses to register a cluster whose host is not on an allowlist (SSRF guard). To use your own broker:

1. Add its host to the `app` service environment, for example `STREAMCORE_ALLOWED_HOSTS: localhost,127.0.0.1,kafka,broker.example.internal`, and run `docker compose up -d`.
2. Register it in the console (Clusters, Register cluster) or with the API, using a bootstrap address the **container** can reach. `localhost` inside the container is the container itself; for a broker on your own machine use the host address your Docker setup provides (for example `host.docker.internal` on Docker Desktop) and allowlist that name.

Only PLAINTEXT connections are supported in Phase 3. The control plane only reads: it lists topics and groups and previews records, and never creates, changes or deletes anything in Kafka. Further settings are in [docs/control-plane/README.md](../control-plane/README.md).

## Without Docker for the app

`./gradlew :control-plane:bootRun` runs the API on `127.0.0.1:8080` against a PostgreSQL you provide (see the control-plane README). It does not include the console unless you pass `-PconsoleDist=<dir>` with a built `console/dist`.

## Verifying it works

`scripts/phase3-gate.sh` starts the stack, waits for `/health/ready`, runs the Playwright test in `e2e/` and prints two timings. The test checks the topics and lag, redaction, safe rendering of a record containing `<script>` markup, the CSP header and the live view. It leaves the stack running.

## Troubleshooting

- **First start is slow.** The first `--build` downloads base images and Gradle and npm dependencies and compiles everything. Kafka takes some seconds to pass its healthcheck (up to about two minutes are allowed), and `app` and `demo-producer` wait for it; `--wait` returns when all services are healthy.
- **`port is already allocated` on 8080 or 9094.** Another process uses it. Stop that process, or change the left-hand side of the mapping in `docker-compose.yml` (keep `127.0.0.1:`).
- **The console shows no topics yet.** The demo producer creates them shortly after Kafka is up; reload after a few seconds. `docker compose logs demo-producer` shows its status line every 10 seconds (rates and lag, never payloads).
- **Reset everything.** `docker compose down -v`, then `up` again.
- **Apple Silicon and other ARM machines.** The pinned base images publish `linux/arm64` variants (checked with `docker buildx imagetools inspect` for `apache/kafka:4.4.0`, `postgres:17-alpine`, `eclipse-temurin:21-jre-alpine`, `node:24-alpine` and `gradle:8.14.3-jdk21`). The Compose file pins them by digest, which refers to the multi-platform index, so Docker selects the right variant. A full ARM run of the stack has not been tested.
