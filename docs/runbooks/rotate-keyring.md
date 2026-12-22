# Rotate the keyring

Leads here: scheduled rotation. If the key **leaked**, use [keyring-lost-or-compromised.md](keyring-lost-or-compromised.md) instead.

Rotation re-wraps the per-record data keys under a new primary key (ADR-0017); the credential ciphertext itself is not re-encrypted. Impact: two short restarts.

## Checks

```bash
cut -d: -f1 /opt/streamcore/secrets/keyring      # key ids only; the first is the primary
./backup.sh
```

## Fix

Write the file **in place** (`cat >`), so that owner, mode and the container's mount stay. Pick a new id (`prod-2` here).

```bash
cd /opt/streamcore/secrets
(umask 077; { printf 'prod-2:%s\n' "$(openssl rand -base64 32)"; cat keyring; } > keyring.new && cat keyring.new > keyring && rm keyring.new)
cd /opt/streamcore/app/deploy/production
docker compose up -d --no-deps --force-recreate --wait app
docker compose run --rm --no-deps app --streamcore.crypto.rewrap=true    # logs "Re-wrapped N credential record(s)", exits 0
docker compose exec -T postgres psql -U streamcore -d streamcore -Atc \
  'select credentials_key_id, count(*) from clusters where credentials_key_id is not null group by 1'
```

Only when every row shows the new id, remove the old line and restart:

```bash
(cd /opt/streamcore/secrets; umask 077; grep -v '^prod-1:' keyring > keyring.new && cat keyring.new > keyring && rm keyring.new)
docker compose up -d --no-deps --force-recreate --wait app
```

Then [back up the new keyring](backup-and-restore.md#keyring-backup). **Keep the old key with the old backups**: a backup made before the rotation needs it.

## Verify

The app is healthy (it refuses to start if a row still uses a missing id) and "test connection" succeeds for a cluster with credentials.

## Not verified

The steps above were run locally on a stack with one cluster; "test connection" was not (no SASL broker).
