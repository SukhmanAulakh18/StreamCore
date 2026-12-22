# Install on a new host

Leads here: a new deployment, or replacing a lost host (then continue with [restoring](backup-and-restore.md#restore)).

## 1. Create the infrastructure (M9.3)

Follow [deploy/terraform/aws/README.md](../../deploy/terraform/aws/README.md): `terraform apply`, then create the DNS `A` record for your domain pointing at the `public_ip` output. Wait until `dig +short your.domain` answers with that address: the certificate authority needs it.

## 2. Connect and check the first boot

```bash
terraform output -raw ssm_session_command   # on your machine, then run what it prints
sudo -i
cloud-init status --wait
docker compose version && age --version && git --version
cat /opt/streamcore/deploy.env
```

## 3. Get the source

```bash
git clone --branch <tag> <repository-url> /opt/streamcore/app
cd /opt/streamcore/app/deploy/production
```

The stack reads files from the repository (Compose file, Caddyfile, database init script, observability settings), so the host needs the whole tree. For a private repository, use a read-only deploy token or copy a release archive to the host.

## 4. Get the control plane image

There is no published image. Either:

- set `STREAMCORE_IMAGE` in `.env` to an arm64 image you built elsewhere and pushed to your registry (`docker buildx build --platform linux/arm64 -f control-plane/Dockerfile -t <registry>/streamcore:<tag> --push .` from the repository root), or
- build on the host: `docker compose build app` (Compose may require the Buildx plugin; a Gradle build may not fit in a `t4g.small`'s 2 GiB).

## 5. Secrets

```bash
./init-secrets.sh          # writes /opt/streamcore/secrets (--missing adds only new files to an existing set)
./backup-keyring.sh        # read what it says; store a copy of the keyring away from this host now
```

On your own machine, not the host, make the backup key pair and keep the private file offline:

```bash
age-keygen -o streamcore-backup.key      # PRIVATE: password manager or offline medium
age-keygen -y streamcore-backup.key      # prints the public key, age1...
```

On the host, paste only the public key: `cat > /opt/streamcore/backup-recipient.txt`, then Ctrl-D.

## 6. Configure and start

```bash
cp .env.example .env
vi .env                    # STREAMCORE_DOMAIN, STREAMCORE_ALLOWED_HOSTS, STREAMCORE_IMAGE
docker compose up -d --wait
docker compose ps
```

Then create the first account, which owns the workspace. It needs the one-time setup token, which only someone with a shell on the host can read:

```bash
sudo cat /opt/streamcore/secrets/setup_token; echo      # in the Session Manager shell
```

Open `https://your.domain/register`, fill in the form and paste the token into **Setup token**. Nobody can create that first account without it, and once any account exists the token is ignored: it cannot create another one. Others join by invitation.

Keep the file: Compose mounts it and the [production guard](../deploy/production.md#the-production-guard) wants it on every start. To retire the value you pasted, replace it: `printf '%s' "$(openssl rand -hex 32)" > /opt/streamcore/secrets/setup_token`. If Session Manager logging is on, the token you printed may be in the log; after the first account exists that no longer matters.

## 7. Verify

```bash
curl -sI https://your.domain/                 # 200, strict-transport-security, no server header
curl -sI http://your.domain/                  # 301 to https
curl -s https://your.domain/health/ready      # {"status":"UP"}
```

Then register your Kafka cluster in the console (the brokers must be reachable from the Elastic IP and listed in `STREAMCORE_ALLOWED_HOSTS`).

## 8. Backups and monitoring

Set up the [daily backup](backup-and-restore.md#daily-backup) and run it once. For monitoring, set `COMPOSE_PROFILES=observability` and `STREAMCORE_OTLP_ENDPOINT` in `.env`, then `docker compose up -d --wait`. Memory with the profile on a `t4g.small` has not been measured on a real instance.

## Not verified

Nothing was run on AWS: not the first boot, Session Manager, cloning onto the host, building the image on the host or ACME issuance. Steps 5 to 7 were run locally with `STREAMCORE_TLS_MODE=internal` (a test-only self-signed CA) and a prebuilt image.
