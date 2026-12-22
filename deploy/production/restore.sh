#!/usr/bin/env bash
# Restores a backup made by backup.sh into the stack's database (docs/runbooks/backup-and-restore.md).
#
#   sudo ./restore.sh --identity KEYFILE [--force] (FILE | s3://bucket/key)
#
# KEYFILE is the age PRIVATE key, supplied by the operator for this run and removed afterwards. The database must be
# empty (a fresh volume); --force drops and recreates it. The application and Caddy are stopped first and are not
# started again: check the result, then `docker compose up -d --wait`.
set -euo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

usage="usage: $0 --identity KEYFILE [--force] (FILE | s3://bucket/key)"
identity=
force=0
source=
while (($#)); do
  case $1 in
    --identity) identity=${2:-}; shift 2 || die "$usage" ;;
    --force) force=1; shift ;;
    -*) die "$usage" ;;
    *) [[ -z $source ]] || die "$usage"; source=$1; shift ;;
  esac
done
[[ -n $identity && -n $source ]] || die "$usage"
[[ -r $identity ]] || die "cannot read the identity file $identity"
command -v age >/dev/null || die "age is not installed"

umask 077
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

file=$source
if [[ $source == s3://* ]]; then
  args=()
  [[ -z ${AWS_REGION:-} ]] || args+=(--region "$AWS_REGION")
  file=$work/backup.dump.age
  aws s3 cp "${args[@]}" --only-show-errors "$source" "$file"
fi
[[ -r $file ]] || die "cannot read $file"

# Decrypts and authenticates the whole file before anything is changed; no plaintext is written to disk.
age --decrypt -i "$identity" "$file" >/dev/null || die "the backup cannot be decrypted with that key; nothing was changed"

compose up -d --wait postgres
compose stop caddy app

psql_admin() {
  compose exec -T postgres psql -v ON_ERROR_STOP=1 -U streamcore "$@"
}
tables=$(psql_admin -d streamcore -Atc "select count(*) from information_schema.tables
  where table_schema not in ('pg_catalog', 'information_schema')")
if ((tables > 0)); then
  ((force)) || die "the database is not empty ($tables tables); nothing was changed. --force replaces it."
  # The same database-level setup as deploy/postgres/init/01-roles.sh.
  psql_admin -d postgres <<'SQL'
drop database streamcore with (force);
create database streamcore owner streamcore_owner;
revoke all on database streamcore from public;
grant connect on database streamcore to streamcore_owner, streamcore_app;
\connect streamcore
revoke create on schema public from public;
grant usage on schema public to streamcore_app;
grant all on schema public to streamcore_owner;
SQL
fi

age --decrypt -i "$identity" "$file" |
  compose exec -T postgres pg_restore -U streamcore -d streamcore --exit-on-error --single-transaction
echo "restored $source"
echo "Now start the stack with the keyring that was in use when the backup was made: docker compose up -d --wait"
