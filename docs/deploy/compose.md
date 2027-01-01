# Running the stack with Docker Compose

`docker-compose.yml` at the repository root starts a complete local StreamCore: a Kafka broker, PostgreSQL, the control plane with the web console bundled in, and a demo producer that gives you something to look at. It is meant for a local machine or a trusted network; nothing here is hardened for production use (see [The loopback rule](#the-loopback-rule)).

```bash
docker compose up -d --build --wait
```

Then open <http://localhost:8080> and **register**: the first account on a fresh install becomes the **owner** of the existing workspace `local`, where the cluster `local-compose` is already registered. After that, registration is closed; the owner adds people with invite links (Members) or an admin turns registration on, see [docs/control-plane/README.md](../control-plane/README.md).

You will see the topics `orders`, `payments` and `customer-events`, the consumer groups `billing-service`, `fulfillment` and `analytics` (with `fulfillment` building lag), the redacted event explorer and the live view.

Stop and delete all data:

```bash
docker compose down -v
```

`docker compose down` (without `-v`) keeps the Kafka and PostgreSQL volumes.

## What runs

| Service | Image | Purpose | Memory limit |
|---|---|---|---|
| `kafka` | `apache/kafka:4.4.0` (pinned by digest) | Single-node KRaft broker (broker and controller in one process). Topic auto-creation is off. | 1 GB |
| `postgres` | `postgres:17-alpine` (pinned by digest) | Control-plane metadata. On the first start of an empty volume `deploy/postgres/init/01-roles.sh` creates two roles; Flyway then migrates as `streamcore_owner` and the app runs as `streamcore_app` (ADR-0018). | 256 MB |
| `app` | built from `control-plane/Dockerfile` | Control plane API plus the bundled console. Runs as uid 10001, read-only root filesystem. | 768 MB |
| `demo-producer` | built from `demo-producer/Dockerfile` | Creates the three topics, writes about 20 records/s and runs three consumer groups. Restarts unless stopped. See [demo-producer/README.md](../../demo-producer/README.md). | 256 MB |

The limits are `mem_limit` values, which plain `docker compose` honours. They are modest starting points, not tuned numbers.

## Ports

| Host address | Container | Use |
|---|---|---|
| `127.0.0.1:8080` | `app:8080` | Console and API |
| `127.0.0.1:9094` | `kafka:9094` | Kafka for tools on your machine (`localhost:9094`) |

PostgreSQL is not published. Containers reach Kafka at `kafka:9092`. The control plane's management port (`app:9091`, unauthenticated) is reachable inside the Compose network only and is deliberately not published.

## Hardening

`app` and `demo-producer` run as uid 10001 with `read_only: true` (only `/tmp` is writable, a tmpfs that counts against the memory limit), `no-new-privileges` and all capabilities dropped. These settings do not make the stack production-ready: passwords and the keyring are still local examples.

For a deployment on a host with HTTPS, secrets in files and backups, use the [production stack](production.md), not this file.

## Logs and observability

The `app` service logs JSON (`STREAMCORE_LOG_FORMAT=json`); set it to `text` for readable lines. Metrics, traces and the optional `observability` profile (Collector, Prometheus, Grafana) are described in [observability.md](observability.md).

### The loopback rule

Both published ports bind to `127.0.0.1` on purpose. The control plane now has accounts, sessions and roles, but the stack speaks plain HTTP on loopback, so the committed file sets `STREAMCORE_AUTH_SECURE_COOKIE: "false"` (the `Secure` flag adds nothing on loopback and Safari would refuse the cookie). Every other deployment keeps the default `true`. Before exposing it beyond loopback, put TLS in front of it (a reverse proxy), remove that override so `STREAMCORE_AUTH_SECURE_COOKIE` is `true` again, set strong passwords below, and read the registration and rate-limit notes in the control-plane README (behind a proxy, client addresses need `server.forward-headers-strategy` to be configured; it is not trusted by default). Inside the container the app listens on `0.0.0.0` (`SERVER_ADDRESS`), which is safe only because the container network is private and the host mapping is loopback.

Passkeys are off. To try them on this machine, set `STREAMCORE_AUTH_PASSKEYS_RP_ID=localhost` and
`STREAMCORE_AUTH_PASSKEYS_ORIGINS=http://localhost:8080` before `docker compose up` ([passkeys](../auth/mfa.md#passkeys)).

## Volumes and credentials

- `kafka-data` and `postgres-data` are named volumes. `down -v` removes them.
- PostgreSQL has three logins, all with local-only defaults for a database that is not reachable from outside the Compose network: the bootstrap superuser `streamcore` (init script and admin work only), `streamcore_owner` (migrations) and `streamcore_app` (runtime, no DDL). Override the passwords with `STREAMCORE_DB_BOOTSTRAP_PASSWORD`, `STREAMCORE_DB_OWNER_PASSWORD` and `STREAMCORE_DB_PASSWORD` (shell environment or an `.env` file) **before the first start**: the roles are created once, when the `postgres-data` volume is empty.
- Upgrading a Phase 3 volume is not supported by Compose: its database has no `streamcore_owner` and `streamcore_app` roles because the init script only runs on an empty volume. Run `docker compose down -v` (this deletes registered clusters; they are re-seeded), or create the roles by hand as described in the control-plane README and move table ownership to `streamcore_owner`.

## Pointing the console at your own Kafka

The control plane refuses to register a cluster whose host is not on an allowlist (SSRF guard). To use your own broker:

1. Add its host to the `app` service environment, for example `STREAMCORE_ALLOWED_HOSTS: localhost,127.0.0.1,kafka,broker.example.internal`, and run `docker compose up -d`.
2. Register it in the console (Clusters, Register cluster) or with the API, using a bootstrap address the **container** can reach. `localhost` inside the container is the container itself; for a broker on your own machine use the host address your Docker setup provides (for example `host.docker.internal` on Docker Desktop) and allowlist that name.

The cluster may use `PLAINTEXT`, `SSL`, `SASL_PLAINTEXT` or `SASL_SSL`; passwords and keys you enter are stored encrypted (see "The keyring" below). Browsing only reads: it lists topics and groups and previews records. The control plane writes to Kafka only when someone asks it to create a topic or approves a replay, or runs a lab experiment on a sandbox. Further settings are in [docs/control-plane/README.md](../control-plane/README.md).

## The keyring

Cluster passwords and TLS private keys are stored encrypted (ADR-0017). The key-encryption keys (KEKs) come from the environment, never from the database: `STREAMCORE_KEYRING="id:base64key[,id:base64key...]"` (or `STREAMCORE_KEYRING_FILE=/path`, one `id:base64key` per line, `#` comments; set exactly one). Each key is 32 random bytes in base64; ids are 1 to 32 characters of `A-Za-z0-9_-`. The first entry is the primary and encrypts new credentials; the others can still decrypt.

- The committed `docker-compose.yml` ships a **local-only example key** (`local-example-1`) so the stack starts. It is public: anyone with the repository can decrypt a database encrypted with it. For anything beyond a laptop, generate your own with `openssl rand -base64 32`, put `STREAMCORE_KEYRING=prod-1:<key>` in an untracked `.env` file next to the compose file, keep it out of git, and **back it up**. Losing the keyring means re-entering every credential.
- The control plane refuses to start if any stored cluster references a key id that is missing from the keyring, or if credentials exist and no keyring is set. Without a keyring (and without credentials) it starts, but cannot store credentials.
- Do not change the key bytes under an existing id; add a new id instead.

### Rotation

1. Generate a new key and put it **first**, keeping the old one: `STREAMCORE_KEYRING=prod-2:<new>,prod-1:<old>`. Restart. New and edited credentials now use `prod-2`; old ones still decrypt.
2. Re-wrap the stored data keys under the primary (data is not re-encrypted): run the application once with `--streamcore.crypto.rewrap=true`, for example `docker compose run --rm app --streamcore.crypto.rewrap=true` (same database and keyring as the running service). It re-wraps every row, logs the count and exits with code 0. It is an admin action from a shell; there is no API for it.
3. Remove the old key from the keyring and restart. Startup would refuse if any row still used it.

To change a key's secret value because it leaked, rotate as above and then re-enter the credentials too: a leaked KEK plus an old database dump still decrypts that dump.

## Without Docker for the app

`./gradlew :control-plane:bootRun` runs the API on `127.0.0.1:8080` against a PostgreSQL you provide (see the control-plane README). It does not include the console unless you pass `-PconsoleDist=<dir>` with a built `console/dist`.

## Verifying it works

`scripts/gate.sh` starts the stack, waits for `/health/ready`, runs the Playwright test in `e2e/` and prints two timings. The test registers the first account (or signs in, on a re-run; `E2E_EMAIL` and `E2E_PASSWORD` override the defaults), then checks the topics and lag, redaction, safe rendering of a record containing `<script>` markup, the CSP header the live view, and the access controls (API keys, invites and the viewer role, audit chain, CSRF, cookie flags, logout). It leaves the stack running.

## Troubleshooting

- **First start is slow.** The first `--build` downloads base images and Gradle and npm dependencies and compiles everything. Kafka takes some seconds to pass its healthcheck (up to about two minutes are allowed), and `app` and `demo-producer` wait for it; `--wait` returns when all services are healthy.
- **`port is already allocated` on 8080 or 9094.** Another process uses it. Stop that process, or change the left-hand side of the mapping in `docker-compose.yml` (keep `127.0.0.1:`).
- **The console shows no topics yet.** The demo producer creates them shortly after Kafka is up; reload after a few seconds. `docker compose logs demo-producer` shows its status line every 10 seconds (rates and lag, never payloads).
- **Reset everything.** `docker compose down -v`, then `up` again.
- **Apple Silicon and other ARM machines.** The pinned base images publish `linux/arm64` variants (checked with `docker buildx imagetools inspect` for `apache/kafka:4.4.0`, `postgres:17-alpine`, `eclipse-temurin:21-jre-alpine`, `node:24-alpine` and `gradle:9.9.4-jdk21`). The Compose file pins them by digest, which refers to the multi-platform index, so Docker selects the right variant. A full ARM run of the stack has not been tested.

## Sandbox cluster and the lab profile

The seeded `local-compose` cluster is created as a **sandbox** (`STREAMCORE_SEEDCLUSTERS_0_SANDBOX: "true"`), so replays and lab experiments can target it without the production approval rules. Seeding never changes a cluster that already exists: on a stack created before Phase 5, mark it once in the console (cluster → Edit → Sandbox) or with `PATCH /api/v1/workspaces/local/clusters/{id}` and `{"isSandbox": true}`.

Toxiproxy for the lab's dependency-failure experiment is in the `lab` profile and does not start by default:

```bash
docker compose --profile lab up -d toxiproxy
```

See [docs/lab/README.md](../lab/README.md) for running experiments.
