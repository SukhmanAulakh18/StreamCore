#!/usr/bin/env bash
# Runs each time the codespace starts: pulls the release images and starts Kafka, Postgres, the control plane and
# the demo producer, then prints the console address and the one-time setup token.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ -s .devcontainer/.env ]] || bash .devcontainer/setup.sh
compose=(docker compose --env-file .devcontainer/.env -f docker-compose.yml -f .devcontainer/compose.codespaces.yaml)

if [[ -n ${CODESPACE_NAME:-} && -n ${GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN:-} ]]; then
  host="${CODESPACE_NAME}-8080.${GITHUB_CODESPACES_PORT_FORWARDING_DOMAIN}"
  url="https://$host"
  # Passkeys are bound to this address (docs/auth/mfa.md).
  export STREAMCORE_AUTH_PASSKEYS_RP_ID="$host" STREAMCORE_AUTH_PASSKEYS_ORIGINS="$url"
else
  url="http://localhost:8080"
fi

for _ in $(seq 1 30); do docker info >/dev/null 2>&1 && break; sleep 2; done
"${compose[@]}" pull app demo-producer
"${compose[@]}" up -d --no-build --wait app demo-producer

token=$(sed -n 's/^STREAMCORE_SETUP_TOKEN=//p' .devcontainer/.env)
cat <<MSG

StreamCore is running: $url
Setup token for the first account (it becomes the owner; keep it private): $token
The address is private to you until you set port 8080 to Public in the Ports tab.
MSG
