# Sourced by backup.sh and restore.sh (not executable on its own).
# shellcheck shell=bash

# Non-secret host settings (bucket, prefix, region), written on first boot by the Terraform user data.
deploy_env=${STREAMCORE_DEPLOY_ENV:-/opt/streamcore/deploy.env}
if [[ -r $deploy_env ]]; then
  set -a
  # shellcheck disable=SC1090
  . "$deploy_env"
  set +a
fi

die() {
  echo "$*" >&2
  exit 1
}

# The Compose project is the directory of these scripts; its .env is read as for a manual `docker compose`.
# STREAMCORE_COMPOSE_FILE points the scripts at another stack (scripts/audit-anchor-check.sh).
compose() {
  local file
  file=${STREAMCORE_COMPOSE_FILE:-$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/compose.yaml}
  docker compose --project-directory "$(dirname "$file")" -f "$file" "$@"
}
