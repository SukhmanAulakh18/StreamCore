#!/bin/sh
# Creates the two database roles StreamCore needs (ADR-0018). Runs once, when the postgres container
# initialises an empty data directory (mounted into /docker-entrypoint-initdb.d/ by docker-compose.yml).
#
#   streamcore_owner  owns the database and runs Flyway migrations. The app never connects as it at runtime.
#   streamcore_app    the runtime role: LOGIN only, no CREATE on the schema. Flyway grants it table privileges.
#
# Required environment (set by Compose): POSTGRES_USER, POSTGRES_DB (bootstrap superuser and database name),
# STREAMCORE_DB_OWNER_PASSWORD, STREAMCORE_DB_APP_PASSWORD, or the same names with _FILE and the path of a file that
# holds the password (deploy/production uses Compose secrets). Never commit real passwords.
# Other deployments: see "Database roles" in docs/control-plane/README.md for the equivalent SQL.

# NAME_FILE, when set, replaces NAME. A missing or unreadable file fails the initialisation.
if [ -n "${STREAMCORE_DB_OWNER_PASSWORD_FILE:-}" ]; then
    STREAMCORE_DB_OWNER_PASSWORD=$(cat "$STREAMCORE_DB_OWNER_PASSWORD_FILE") || exit 1
fi
if [ -n "${STREAMCORE_DB_APP_PASSWORD_FILE:-}" ]; then
    STREAMCORE_DB_APP_PASSWORD=$(cat "$STREAMCORE_DB_APP_PASSWORD_FILE") || exit 1
fi

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
    -v dbname="$POSTGRES_DB" \
    -v owner_pw="${STREAMCORE_DB_OWNER_PASSWORD:?STREAMCORE_DB_OWNER_PASSWORD is required}" \
    -v app_pw="${STREAMCORE_DB_APP_PASSWORD:?STREAMCORE_DB_APP_PASSWORD is required}" <<'SQL'
create role streamcore_owner login password :'owner_pw' nosuperuser nocreatedb nocreaterole noinherit;
create role streamcore_app   login password :'app_pw'   nosuperuser nocreatedb nocreaterole noinherit;

alter database :"dbname" owner to streamcore_owner;
revoke all on database :"dbname" from public;
grant connect on database :"dbname" to streamcore_owner, streamcore_app;

-- The app may use the schema but never create objects in it.
revoke create on schema public from public;
grant usage on schema public to streamcore_app;
grant all on schema public to streamcore_owner;
SQL
