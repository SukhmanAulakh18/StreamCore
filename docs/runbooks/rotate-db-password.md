# Rotate a database password

Leads here: a password may have leaked, or policy. Three roles (ADR-0018): `streamcore_app` (file `db_app_password`), `streamcore_owner` (`db_owner_password`, migrations), and the bootstrap superuser `streamcore` (`db_bootstrap_password`, used only inside the Postgres container). Impact: one application restart.

## Fix

Application password (owner: the same with `db_owner_password` and `streamcore_owner`):

```bash
printf '%s' "$(openssl rand -hex 32)" > /opt/streamcore/secrets/db_app_password   # in place: keeps owner and mode
docker compose exec -T postgres psql -v ON_ERROR_STOP=1 -U streamcore -d streamcore <<'SQL'
\set pw `cat /run/secrets/db_app_password`
alter role streamcore_app password :'pw';
SQL
docker compose up -d --no-deps --force-recreate --wait app
```

The superuser password is read by Postgres only when the data volume is first created; change the role the same way (`db_bootstrap_password`, `alter role streamcore`) and nothing needs a restart.

## Verify

`docker compose ps` shows `app` healthy (it connects over the network with the new password) and you can sign in. Do not test with `psql -h 127.0.0.1` inside the Postgres container: the image trusts local connections without a password.

## If it fails

The app log shows `password authentication failed`: the file and the role differ. Run the `alter role` step again, then recreate `app`.

## Not verified

The application password rotation was run locally; the owner and superuser variants were not.
