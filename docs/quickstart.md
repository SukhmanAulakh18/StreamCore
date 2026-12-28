# Quickstart

From `git clone` to the topics and consumer lag of a demo Kafka cluster, then of your own.

StreamCore is experimental and version 0.1 is not released. Read the [known limitations](known-limitations.md) first. The stack below is for your own machine: it speaks plain HTTP on loopback and ships example passwords and an example encryption key.

Testing StreamCore for us? Note the time just before `git clone` and again when you see topics and lag, then follow [the tester guide](testers/README.md).

The blocks marked `quickstart` in the source of this page are run by CI ([`scripts/quickstart-check.sh`](../scripts/quickstart-check.sh)), which does the browser steps through the API instead.

## Before you start

| You need | Check it with |
|---|---|
| Git | `git --version` |
| Docker with Compose v2 (`docker compose`, not `docker-compose`), and the Docker daemon running | `docker compose version` and `docker info` |
| Memory: the four containers are limited to 1 GB, 768 MB, 256 MB and 256 MB (about 2.3 GB together), and the first build needs more on top. 8 GB of RAM on the machine is a reasonable start; it is not a measured minimum. | `docker info --format '{{.MemTotal}}'` (bytes available to Docker) |
| Disk: the images and the build cache take several GB. Keeping 10 GB free leaves a margin; it is not a measured minimum. | `df -h .` and `docker system df` |
| Free ports 8080 (console and API) and 9094 (Kafka), on `127.0.0.1` only | `lsof -nP -iTCP:8080 -iTCP:9094 -sTCP:LISTEN` prints nothing when both are free |
| Internet access to Docker Hub, Maven Central and the npm registry for the first build | |

On Windows, use WSL 2 or Git Bash for the commands on this page.

## 1. Clone

```bash quickstart clone
git clone https://github.com/SukhmanAulakh18/StreamCore.git
cd StreamCore
```

Expected: a `StreamCore` directory, and your shell is inside it.

## 2. Start the stack

```bash quickstart start
docker compose up -d --build --wait
```

This starts Kafka, PostgreSQL, the control plane with the web console, and a demo producer. The first run downloads images and compiles the project, so it takes several minutes; later runs are much shorter.

Expected: the command returns without an error, after listing the containers as `Healthy` or `Started`.

## 3. Check that it answers

```bash quickstart health
curl -fsS http://localhost:8080/health/ready
```

Expected: a line of JSON containing `"status":"UP"` and a `version`. An untagged checkout reports `0.1.0-SNAPSHOT`.

## 4. Create the first account

Open <http://localhost:8080> in a browser.

1. On the sign-in page, follow the link to create an account (offered only while registration is open, as it is until the first account exists; or go to <http://localhost:8080/register>).
2. Enter a display name, an email address and a password of at least 12 characters. Common passwords are refused. The email is only a login name; the local stack sends no mail.
3. Submit. No setup token is asked for on this local stack.

Expected: you are signed in. The first account owns the workspace `local`. After it exists, registration is closed and you add people with invite links.

## 5. See the demo cluster

1. Open **Clusters**. One cluster is already there: `local-compose`.
2. Click `local-compose`. Expected: the topics `orders`, `payments`, `customer-events` and `orders.dlq`, with message counts that are not zero. Personal fields such as `email` show as `[REDACTED]`, and personal data inside other text as `[email]`, `[phone]` or `[card]`. **Create topic** makes one of your own.
3. Open **Consumer groups**. Expected: `billing-service`, `fulfillment` and `analytics`. The `fulfillment` group reads more slowly than `orders` is written, so its lag grows; once it passes 1,000, a diagnosis (**Diagnostics**) reports it as growing.
4. Open **DLQs**, then `orders.dlq`. The demo producer writes an invented failed order there every 20 seconds, with the standard dead letter headers. Expected: the failure reason reads `Card declined for [email], phone [phone]`; the address and number in the record are fake and are masked before they leave the server.

If the lists are empty, wait a few seconds and reload. The demo producer creates the topics after Kafka is up.

That is the first goal: topics and consumer lag. If you are timing yourself, stop here.

## 6. Connect your own cluster

Inspecting a cluster is read-only. Only creating a topic, replays, and lab experiments against a cluster you mark as sandbox write to it, each when you ask. Start with a development or test cluster.

**Before you enter real credentials**, set your own encryption key, because the default in `docker-compose.yml` is public. See [the keyring](deploy/compose.md#the-keyring).

**Allow the host.** StreamCore only connects to hosts on an allowlist. Create `docker-compose.override.yml` next to `docker-compose.yml`, replacing `broker.example.internal` with the host name of your broker:

```bash quickstart allowlist
cat > docker-compose.override.yml <<'EOF'
services:
  app:
    environment:
      STREAMCORE_ALLOWED_HOSTS: localhost,127.0.0.1,kafka,broker.example.internal
EOF
docker compose up -d --wait
```

Expected: the `app` container is recreated and becomes healthy again. Your account and data stay.

**Register it.** In the console choose **Clusters**, then **Register cluster**:

- **Bootstrap servers**: `host:port`, comma separated if there is more than one. The address must work from inside the `app` container. There, `localhost` is the container itself; the stack's own Kafka is `kafka:9092`.
- **Security protocol**: `PLAINTEXT`, `SSL`, `SASL_PLAINTEXT` or `SASL_SSL`.
- **Credentials**, if the protocol needs them: SASL mechanism, user name and password; a CA certificate (PEM) if your broker's certificate is not signed by a public authority; a client certificate and PKCS#8 key for mutual TLS. Rules and limits are in [cluster credentials](control-plane/README.md#cluster-credentials-milestone-42-adr-0017). TLS and `SASL_SSL` against a live broker have [not been tested](known-limitations.md#control-plane-and-console).

Then press **Test connection**. Expected: the test reports success. Click the cluster to see its topics and consumer groups.

Your brokers' advertised listeners must also be reachable from the container: Kafka clients connect to the addresses the brokers advertise, not only to the ones you typed.

**A broker on your own machine.** Use `host.docker.internal` instead of `localhost`, allowlist that name, and make the broker advertise it. Docker Desktop provides the name. On Linux, add these two lines under `app:` in the override file:

```yaml
    extra_hosts:
      - "host.docker.internal:host-gateway"
```

## Stop

```bash
docker compose down
```

keeps your data. `docker compose down -v` deletes it: accounts, registered clusters and demo topics.

## Something went wrong

**Look at the logs first.**

```bash
docker compose ps
docker compose logs --tail 100 app
docker compose logs --tail 20 kafka demo-producer
```

**`port is already allocated`.** Another program uses 8080 or 9094. Stop it, or change the left-hand port in `docker-compose.yml` and keep `127.0.0.1:` (for example `127.0.0.1:8081:8080`).

**A container is killed, exits with code 137, or the build stops without a clear error.** Docker probably ran out of memory. Give Docker more (Docker Desktop: Settings, Resources) and close other containers.

**`--wait` takes long or a service is `unhealthy`.** Kafka is allowed about two minutes to pass its healthcheck, and `app` and the demo producer wait for it. Read `docker compose logs kafka` and `docker compose logs app`, then run step 2 again.

**The build fails while downloading.** The first build needs Docker Hub, Maven Central, the npm registry and the Alpine package mirror. Behind a proxy or firewall, configure Docker for it. Run step 2 again after a temporary error.

**Registration says it is closed.** An account already exists in this data volume. Sign in, or reset.

**Apple Silicon and other ARM machines.** The pinned base images have `linux/arm64` variants. A full run of the stack on ARM has not been tested; please report what you see.

**Reset everything.** This deletes all data of this stack:

```bash
docker compose down -v
docker compose up -d --build --wait
```

Still stuck? File a [quickstart report](https://github.com/SukhmanAulakh18/StreamCore/issues/new?template=quickstart_report.yml). Do not paste passwords or event payloads.

## Next

- [Running the stack with Docker Compose](deploy/compose.md): ports, volumes, the keyring.
- [Control plane](control-plane/README.md): accounts, API, configuration.
- The API of your installation: <http://localhost:8080/openapi.yaml> (OpenAPI; also linked at the foot of the console).
- [Production stack](deploy/production.md): HTTPS, secrets and backups. Do not expose the local stack.
