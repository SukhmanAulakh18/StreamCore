# StreamCore control plane

The control plane is a Spring Boot service (Java 21, Spring Boot 4.2) that lets you register Kafka clusters and look at
them: topics and partitions, events, consumer groups with lag, and a live lag and throughput stream. It is Phase 3 of the
roadmap. The API contract is [`docs/api/openapi.yaml`](../api/openapi.yaml); the design is
[ADR-0014](../adr/0014-control-plane-read-only-kafka-inspection.md).

PostgreSQL stores cluster registrations only (metadata, never event payloads). Everything else is read from Kafka on
demand.

## Warning: no authentication

Phase 3 has no accounts, no API keys and no TLS. Anyone who can reach the port can read every registered cluster. The
service therefore listens on `127.0.0.1` by default. Only set `SERVER_ADDRESS=0.0.0.0` inside a network you trust, such as
a Compose network that is not published to the host. Accounts, credentials and TLS clusters arrive in Phase 4.

The database defaults (`streamcore` / `streamcore`) exist for local development only. Override them anywhere else.

## Run locally

```sh
docker run -d --name streamcore-pg -p 127.0.0.1:5432:5432 \
  -e POSTGRES_DB=streamcore -e POSTGRES_USER=streamcore -e POSTGRES_PASSWORD=streamcore postgres:17-alpine
./gradlew :control-plane:bootRun
curl http://127.0.0.1:8080/health/ready
curl http://127.0.0.1:8080/api/v1/workspaces/local/clusters
```

Register a cluster (the host must be on the allowlist, see below):

```sh
curl -X POST http://127.0.0.1:8080/api/v1/workspaces/local/clusters \
  -H 'Content-Type: application/json' -d '{"name":"dev","bootstrapServers":"localhost:9092"}'
```

Flyway creates the schema on start.

The web console is bundled only when you ask for it: `./gradlew :control-plane:bootJar -PconsoleDist=<dir>` (after
`npm run build` in `console/`) copies `<dir>` into the jar under `static/`. This is what `control-plane/Dockerfile` does.
Without `-PconsoleDist` the jar and `bootRun` contain no console and `GET /` returns a 404 problem response; the API and
health endpoints work either way. (The test sources carry their own placeholder `static/index.html` for the SPA-fallback
tests; it never ships in a jar.)

## Configuration

Spring Boot's usual relaxed binding applies: `streamcore.events.preview-bytes` can be set as the environment variable
`STREAMCORE_EVENTS_PREVIEWBYTES` or as a command-line argument.

| Key / environment variable | Default | Meaning |
| --- | --- | --- |
| `server.address` / `SERVER_ADDRESS` | `127.0.0.1` | Listen address. Loopback only by default. |
| `server.port` / `SERVER_PORT` | `8080` | Listen port. |
| `spring.datasource.url` / `STREAMCORE_DB_URL` | `jdbc:postgresql://localhost:5432/streamcore` | PostgreSQL JDBC URL. |
| `spring.datasource.username` / `STREAMCORE_DB_USER` | `streamcore` | Database user (development default). |
| `spring.datasource.password` / `STREAMCORE_DB_PASSWORD` | `streamcore` | Database password (development default). |
| `streamcore.clusters.allowed-hosts` / `STREAMCORE_ALLOWED_HOSTS` | `localhost,127.0.0.1,kafka` | Hosts a cluster may use. Exact, case-insensitive match; `*.example.com` allows any subdomain (not `example.com` itself). |
| `streamcore.seed-clusters[n].name` and `.bootstrap-servers` / `STREAMCORE_SEEDCLUSTERS_0_NAME`, `STREAMCORE_SEEDCLUSTERS_0_BOOTSTRAPSERVERS` | empty | Clusters registered in workspace `local` at startup if no cluster with that name exists. Each is validated and checked against the allowlist like an API request; an invalid or disallowed one is logged and skipped. Docker Compose seeds `local-compose` → `kafka:9092`. |
| `streamcore.events.preview-bytes` | `4096` | Maximum size of a payload preview in UTF-8 bytes (base64: characters). |
| `streamcore.events.scan-deadline-ms` | `5000` | Overall time budget of one event scan. |
| `streamcore.events.redact-fields` | `password, passwd, secret, token, accesstoken, refreshtoken, apikey, authorization, cookie, ssn, creditcard, cardnumber, cvv, pin, privatekey` | Field names whose JSON values are replaced. Matching ignores case, `-` and `_`. |
| `streamcore.kafka.request-timeout-ms` | `5000` | Kafka `request.timeout.ms` for every client. |
| `streamcore.kafka.default-api-timeout-ms` | `8000` | Kafka `default.api.timeout.ms` for every client. |
| `streamcore.kafka.connection-test-timeout-ms` | `5000` | Timeout of `test-connection`. |
| `streamcore.stream.max-streams` | `16` | Maximum concurrent SSE streams; more get 503. |
| `streamcore.stream.keep-alive-seconds` | `15` | Interval of SSE keep-alive comments. |
| `spring.threads.virtual.enabled` | `true` | Request threads are virtual threads. |

## Read-only guarantees

- Metadata, groups and offsets use only the Kafka `Admin` calls `describeCluster`, `listTopics`, `describeTopics`,
  `describeConfigs`, `listOffsets`, `listGroups`, `describeConsumerGroups` and `listConsumerGroupOffsets`.
- Events are read by a `KafkaConsumer` with no `group.id`, `enable.auto.commit=false`, `auto.offset.reset=none`,
  `assign()` and `seek()`, with `isolation.level=read_committed`. It never commits.
- Nothing creates topics, deletes anything, commits offsets or produces records. An integration test compares the
  cluster's topics, consumer groups and committed offsets before and after browsing.
- All clients use `client.id=streamcore-control-plane` and are closed after each request (each SSE stream owns one Admin
  client until it ends).
- Deleting a registered cluster only removes the row in PostgreSQL.

## Limits

- Event pages: at most 200 records; a scan reads at most 10,000 records or 5 seconds, whichever comes first. If that
  ends the scan early, `scanLimitReached` is `true` and `nextOffset` says where to resume.
- Previews are cut to `streamcore.events.preview-bytes` (default 4 KiB) on a UTF-8 code point boundary. For base64 the
  source bytes are cut first so the text never exceeds the limit.
- `fromEnd` is at most 10,000. List pages are at most 200. The `filter` is at most 200 characters.
- `messageCount` of a topic is the sum of (end offset minus start offset); it over-counts compacted and transactional
  topics.
- SSE: at most 16 streams per process, one sample every 1 to 60 seconds (default 2), keep-alive comment every 15 seconds.
- Consumer: `max.poll.records=500`, `fetch.max.bytes=4 MiB`.
- Only `PLAINTEXT` clusters are supported.

## Redaction (threat T-9)

- A value is decoded in this order: null stays null; valid UTF-8 that parses as a JSON object or array is `json`; other
  valid UTF-8 is `utf8`; anything else is `base64`.
- For `json`, every field whose normalised name (lower case, `-` and `_` removed) is in the deny list gets the value
  `"[REDACTED]"`, in nested objects and arrays, and the document is re-serialised compactly. `redacted` is `true` when
  something was replaced.
- The `filter` parameter matches the redacted text of the key and value, so it cannot be used to probe a hidden value.
- A header whose name is on the deny list has its value replaced by `[REDACTED]`.
- Limitation: redaction applies to text that parses as a JSON object or array. A secret inside plain text, malformed
  JSON, or an encoding the control plane does not parse (Avro, Protobuf, base64) is shown as is. Event payloads are
  never logged and never stored.

## Errors

Every error is `application/problem+json` (RFC 9457): 400 validation (with an `errors` list of `field` and `message`),
404, 409 duplicate name, 422 host not on the allowlist, 502 when Kafka cannot be reached or does not answer in time, 503
when 16 streams are open, and 500 with the detail `internal error` for anything unexpected (logged server-side, never
with a stack trace in the response).

## Security headers and static files

Every response carries `Content-Security-Policy` (`default-src 'self'; script-src 'self'; style-src 'self'; img-src
'self' data:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'`),
`X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer` and `X-Frame-Options: DENY`.

The service serves `classpath:/static/`. A `GET` that accepts `text/html`, is not under `/api/` or `/health/` and whose
last path segment has no dot gets `index.html`, so client-side routes work. Missing API paths return a 404 problem,
never HTML.

## Tests

```sh
./gradlew :control-plane:test
```

Docker must be running: the integration tests start one `postgres:17-alpine` and one `apache/kafka:4.4.0` container
(Testcontainers) per test JVM. Unit tests cover bootstrap parsing and the allowlist, cursors, payload decoding and
redaction, and problem mapping. A contract test checks that the routes under `/api/` and `/health/` are exactly the
(method, path) pairs in `docs/api/openapi.yaml`.
