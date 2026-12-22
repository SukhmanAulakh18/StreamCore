# Keyring lost or compromised

Leads here: the app exits at start with "Cluster credentials were encrypted with key id ... which is not in the keyring" or "no keyring is configured"; or someone else may have read the keyring.

## Lost

Impact: stored cluster passwords and TLS keys cannot be decrypted. Accounts, the audit log and other data are unaffected.

Checks: find a copy first (your [keyring backup](backup-and-restore.md#keyring-backup), a password manager). If you find it, write it into `/opt/streamcore/secrets/keyring` (in place, owner `10001:10001`, mode 0600), `docker compose up -d --wait`, done.

If it is gone for good, clear the unreadable records and enter the credentials again. This changes the database directly and is **not recorded in the audit log**: write down what you did.

```bash
./backup.sh
docker compose stop app
# a new keyring (only if the file is gone or unusable)
(umask 077; printf 'new-1:%s\n' "$(openssl rand -base64 32)" > /opt/streamcore/secrets/keyring)
chown 10001:10001 /opt/streamcore/secrets/keyring; chmod 0600 /opt/streamcore/secrets/keyring
docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -U streamcore -d streamcore -c \
  "update clusters set credentials_ciphertext = null, credentials_key_id = null, credential_summary = null where credentials_key_id = 'prod-1'"
docker compose up -d --force-recreate --wait app
```

Then, in the console, edit each affected cluster and enter its credentials. Back up the new keyring.

## Compromised

Impact: whoever has the key and a copy of the database (or a backup) can read every stored credential. Rotating the keyring does not undo that. **Change the credentials at Kafka.**

1. Find out how it leaked and close that (host access, a copy in the wrong place).
2. [Rotate the keyring](rotate-keyring.md) and remove the old key.
3. Change the SASL passwords and client certificates on the Kafka side, then enter the new ones in the console.
4. If the host itself may be compromised, build a [new host](install.md) with new database passwords and restore into it; rotate API keys and review the audit log.
5. Old backups still decrypt with the old key: delete those you can (the host role cannot delete from S3; use your own credentials) or protect the old key accordingly.

## Verify

The app starts, "test connection" succeeds for each cluster with credentials, and the old Kafka credentials are refused by the brokers.

## Not verified

Clearing the records and starting with a new keyring is exercised by `RestoreDrillTest`. The compromise steps involve your brokers and were not run.
