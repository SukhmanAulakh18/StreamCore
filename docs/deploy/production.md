# Production stack

One host, one Compose project: [`deploy/production/`](../../deploy/production/) (ADR-0024, M9.2). Install with [the install runbook](../runbooks/install.md); day-to-day work is in the [runbooks](../runbooks/README.md).

"Production" here means: HTTPS, secrets in files, unsafe settings refused and backups. It is **not** highly available, and it has not run on a real host or with a public certificate (see [What was exercised](#what-was-exercised)).

## Architecture

```
internet -- 80, 443 --> caddy ──(edge)──> app:8080 ──(db, no route out)──> postgres:5432
                                          app ──────> your Kafka cluster
                                          app:9091 <─(monitoring)── prometheus <─ grafana       [profile observability]
                                          app ──(monitoring)──> otel-collector
```

| Port on the host | Service | Reachable from |
|---|---|---|
| 80 | Caddy: redirect to HTTPS, ACME challenge | anywhere (security group) |
| 443 (TCP) | Caddy: HTTPS. HTTP/3 is off | anywhere |
| 127.0.0.1:3000 | Grafana (profile) | the host; port forwarding |
| 127.0.0.1:9090 | Prometheus (profile, no authentication) | the host; port forwarding |

The application (8080, and the unauthenticated actuator on 9091) and Postgres publish nothing. Kafka is your own cluster and not part of the stack. Every container drops all capabilities and sets `no-new-privileges`; app, Caddy, Postgres and the observability containers have a read-only root filesystem. Caddy runs as the container's root with only `NET_BIND_SERVICE` added back, to listen on 80 and 443 (its binary carries that file capability). Postgres runs as uid 70 from the start.

## Released image

Each [release](../release.md) publishes a multi-arch (amd64, arm64) control plane image with build provenance and an SBOM. For example, `STREAMCORE_IMAGE=ghcr.io/sukhmanaulakh18/streamcore-control-plane:0.3.0`. Whenever you prefer, the stack builds the image on the host (`STREAMCORE_IMAGE` unset).

To run a released image, take the digest from the release notes and verify it before use:

```sh
gh attestation verify oci://ghcr.io/sukhmanaulakh18/streamcore-control-plane@sha256:<digest> --owner SukhmanAulakh18
```

Then pin it by digest, not by tag, in `deploy/production/.env`:

```sh
STREAMCORE_IMAGE=ghcr.io/sukhmanaulakh18/streamcore-control-plane@sha256:<digest>
```

and run `docker compose pull app`, then `docker compose up -d --no-build --wait`. Check out the same tag of this repository, so that the Compose file and the image match. The running version is in the console footer and in `/health/ready`.

## HTTPS

Caddy (`deploy/production/caddy/Caddyfile`) serves `STREAMCORE_DOMAIN` with certificates it obtains and renews itself, sends `Strict-Transport-Security: max-age=31536000; includeSubDomains`, redirects HTTP to HTTPS, removes `Server` and `Via`, and limits request bodies to 1 MB. `includeSubDomains` applies to every subdomain of the name you serve. Access logs are JSON on standard output without request or response headers (so no cookies or API keys), query strings or invitation tokens.

`STREAMCORE_TLS_MODE=internal` switches to a self-signed local CA. **Testing only.** `STREAMCORE_BIND_ADDRESS` limits ports 80 and 443 to one address (default: all addresses).

## Client addresses

Caddy replaces any `X-Forwarded-*` header a client sends. The application (`server.forward-headers-strategy=native`) believes those headers only from Caddy's fixed address on the edge network, `172.30.250.10` (`server.tomcat.remoteip.internal-proxies`). That address is what the login rate limiter and the audit log record. If `172.30.250.0/24` collides with your network, change the subnet, `ipv4_address` and the pattern together. If you put a load balancer or CDN in front of Caddy, Caddy sees its address; configuring Caddy's `trusted_proxies` is then up to you.

## Secrets

`init-secrets.sh` writes them with `openssl rand` to `STREAMCORE_SECRETS_DIR` (default `/opt/streamcore/secrets`, mode 0700) and never overwrites. Compose mounts them as `/run/secrets/...`.

| File | Owner:group, mode | Read by |
|---|---|---|
| `db_bootstrap_password` | 70:70, 0600 | postgres (first start) |
| `db_owner_password` | 10001:70, 0640 | app (migrations), postgres (first start) |
| `db_app_password` | 10001:70, 0640 | app, postgres (first start) |
| `keyring` | 10001:10001, 0600 | app |
| `grafana_admin_password` | 472:0, 0600 | grafana (user `admin`) |
| `setup_token` | 10001:10001, 0600 | app (only until the first account exists) |
| `oidc_client_secret` | 10001:10001, 0600 | app (only with single sign-on; created empty, and used only when `STREAMCORE_OIDC_CLIENT_SECRET_FILE` points at it) |

The application reads `STREAMCORE_KEYRING_FILE` (ADR-0017) and, for database passwords, `STREAMCORE_DB_PASSWORD_FILE` / `STREAMCORE_DB_OWNER_PASSWORD_FILE` (also `SPRING_DATASOURCE_PASSWORD_FILE` / `SPRING_FLYWAY_PASSWORD_FILE`), and `STREAMCORE_SETUP_TOKEN_FILE`: only these names, trimmed contents, and setting the variable and its `_FILE` form together is an error. File permissions are not checked by the application. Values are not logged. Nothing secret is in `.env`, the Compose file, an image or Terraform state. Anyone with root on the host can read all of them.

The diagnostics model is not configured in this stack (there is no file setting for its API key yet).

Single sign-on is optional: one OpenID Connect provider is configured with the `STREAMCORE_OIDC_*` variables in `.env`, including `STREAMCORE_OIDC_CLIENT_SECRET_FILE` ([single sign-on](../auth/sso.md)). Without them Compose mounts an empty secret, so upgrading a host that does not use it needs no new file.

## The production guard

With the Spring profile `production` (set by the Compose file; `streamcore.profile=production` works too) the application refuses to start, before it connects to the database, when:

- `streamcore.crypto.dev-key=true`;
- there is no keyring, it has no key, it cannot be read, or it holds the public example key of `docker-compose.yml`;
- the database password (or the migration or lab effects password, when set) is a known default such as `streamcore_app`, or shorter than 16 characters;
- `streamcore.auth.secure-cookie=false`;
- there is no setup token of at least 32 characters, whatever the registration mode (the first account owns the installation; see [install](../runbooks/install.md#6-configure-and-start)). This holds with `open` registration too.
- `server.forward-headers-strategy` is not `native`, `server.tomcat.remoteip.internal-proxies` is unset, invalid or matches unrelated addresses, or `trusted-proxies` is set.

All problems are listed in one message; values are never printed. The proxy-pattern check tries a few sample addresses: it catches broad patterns, not every wrong one. The session cookie is `Secure`, `HttpOnly`, `SameSite=Lax`.

## Allowed hosts

The control plane only connects out to hosts that the operator lists in `.env`. There are two separate lists, and neither allows what the other does:

- `STREAMCORE_ALLOWED_HOSTS`: Kafka bootstrap hosts.
- `STREAMCORE_WEBHOOK_ALLOWED_HOSTS`: [webhook](../webhooks.md) receivers, for example `hooks.slack.com,events.pagerduty.com`. Empty by default, so no webhook can be added until it is set. Receivers on private networks also need `streamcore.webhooks.allow-private-addresses=true`, which the Compose file does not pass by default.

After a change, run `docker compose up -d`.

## Passkeys

Off by default. To offer [passkeys](../auth/mfa.md#passkeys) as a second factor, set both in `.env`:
`STREAMCORE_AUTH_PASSKEYS_RP_ID` (the domain, for example `streamcore.example.com`) and
`STREAMCORE_AUTH_PASSKEYS_ORIGINS` (the address people open, for example `https://streamcore.example.com`; comma
separated for more than one). Changing the domain later stops existing passkeys from working.

## Retention and account recovery

`STREAMCORE_DIAGNOSTICS_RETENTION` in `.env` sets how long diagnostic reports are kept (default `30d`). A forgotten password or a lost authenticator is reset on the host with the [operator command](../auth/mfa.md#operator-reset).

## Reaching Grafana and Prometheus

They are never public. From your machine, with the Session Manager plugin:

```bash
aws ssm start-session --region <region> --target <instance-id> \
  --document-name AWS-StartPortForwardingSession --parameters portNumber=3000,localPortNumber=3000
```

then open `http://localhost:3000` (`admin`, password in `secrets/grafana_admin_password`). Use `portNumber=9090` for Prometheus.

## Backups and the keyring

A daily `pg_dump`, encrypted on the host with `age` to a public key whose private half is offline, is kept locally (7) and uploaded to S3 by the host. The keyring is **not** in it and is backed up [separately](../runbooks/backup-and-restore.md#keyring-backup): a stolen backup alone reveals no broker credential (it does reveal everything else to whoever holds the private key), and a backup without its keyring cannot restore them. Accounts' passwords are Argon2 hashes and API keys SHA-256 hashes in the dump.

With the observability profile, `backup.sh` records each run for the [`BackupStale` alert](../runbooks/backup-stale.md), which a `node-exporter` (textfile collector only, not published) exposes to Prometheus: see [observability](observability.md#backup-metrics).

## Audit anchors

A nightly [`audit-anchor.sh`](../../deploy/production/audit-anchor.sh) verifies every audit chain and records each chain's head in an anchor, which on AWS is uploaded to an S3 bucket with Object Lock. Later runs fail if the database no longer matches an earlier anchor, including a rewritten chain that is consistent in itself. [Install the timer](../runbooks/audit-chain.md#nightly-check) as for backups.

Without AWS (`STREAMCORE_ANCHOR_UPLOAD=none`) anchors stay in `/opt/streamcore/anchors`. **A local anchor does not protect against a host compromise**: whoever controls the host can rewrite the log and the anchors together. Copy them elsewhere if that matters.

## Limits

- One host and one disk: no high availability, no failover. A lost host means a new one and a restore, losing changes since the last backup (up to a day).
- Upgrades and database password rotation restart the single application instance: downtime.
- No point-in-time recovery, no alert delivery (no Alertmanager), the failed-backup alert shows in Prometheus only and needs the observability profile.
- Memory use on a `t4g.small` has not been measured there.

## Security scan

[`scripts/security-scan.sh`](../../scripts/security-scan.sh) runs this stack with `STREAMCORE_TLS_MODE=internal` under the name `streamcore.test`, throwaway secrets in a temporary directory and its own Compose project (`streamcore-scan`), checks the response headers through Caddy, runs the OWASP ZAP baseline and API scans, and removes everything. It needs Docker, curl, openssl, python3, free ports 80 and 443 on 127.0.0.1 (it binds Caddy there), the subnet 172.30.250.0/24, and root or passwordless sudo. Do not run it on a host that runs the stack.

```bash
scripts/security-scan.sh                                                    # builds the image
STREAMCORE_IMAGE=streamcore/control-plane:local scripts/security-scan.sh    # uses a built image
```

Reports are written to `build/security/`. What it found and what is accepted: [scan results](../security/scan-results.md).

## What was exercised

Locally on amd64 with `STREAMCORE_TLS_MODE=internal`, domain `localhost`, a locally built image: all services of the stack with the observability profile started healthy; HSTS, redirect, absent `Server`, secure cookie, ignored spoofed `X-Forwarded-For`; keyring and application-password rotation; backup (upload disabled), restore into a fresh volume and with `--force`. Not exercised: AWS in any form, ACME certificates, arm64, the S3 upload, the systemd timer on a host, building the image through this Compose file.
