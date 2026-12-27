#!/usr/bin/env bash
# Upgrade test: starts the control plane of an older commit with the dev Compose file, seeds data through the public API,
# then starts the control plane of this checkout on the same PostgreSQL volume and checks that the data survived.
# Needs Docker with Compose v2, git, curl and jq, and free ports 8080 and 9094. The stack uses its own Compose project
# and is always removed with its volumes.
#
# UPGRADE_FROM           git ref to upgrade from. Default: the newest v* tag that does not contain HEAD, otherwise
#                        b940b03 (the last state before the first release). After v0.1.0 is tagged, the tag is used.
# UPGRADE_BASE_IMAGE     use this prebuilt image for the old version instead of building it
# UPGRADE_CURRENT_IMAGE  use this prebuilt image for this checkout instead of building it
set -euo pipefail

repo=$(cd "$(dirname "$0")/.." && pwd)
from=${UPGRADE_FROM:-$(git -C "$repo" -c versionsort.suffix=- tag -l 'v*' --sort=-v:refname --no-contains HEAD | sed -n 1p)}
from=${from:-b940b03}
work=$(mktemp -d)
base=http://localhost:8080
api=$base/api/v1
jar=$work/cookies

export COMPOSE_PROJECT_NAME=streamcore-upgrade-check
export NO_PROXY=localhost,127.0.0.1 no_proxy=localhost,127.0.0.1

fail() {
  echo "upgrade-check: FAIL: $*" >&2
  exit 1
}

# compose_in <source dir> <image> <compose args...>: that version's Compose file, with its own image tag so that the two
# builds do not overwrite each other.
compose_in() {
  local dir=$1 image=$2
  shift 2
  printf 'services:\n  app:\n    image: %s\n' "$image" >"$work/image.yml"
  docker compose --project-directory "$dir" -f "$dir/docker-compose.yml" -f "$work/image.yml" "$@"
}

cleanup() {
  status=$?
  trap - EXIT
  if [ "$status" -ne 0 ]; then
    compose_in "$repo" unused ps -a >&2 || true
    compose_in "$repo" unused logs --tail 100 app postgres >&2 || true
  fi
  compose_in "$repo" unused down -v --remove-orphans >&2 || true
  rm -rf "$work"
  exit "$status"
}
trap cleanup EXIT

# start <source dir> <prebuilt image or empty> <default tag>
start() {
  local dir=$1 image=${2:-$3}
  [ -n "$2" ] || compose_in "$dir" "$image" build app
  compose_in "$dir" "$image" up -d --wait --no-build app
  grep -q '"status":"UP"' <<<"$(curl -fsS "$base/health/ready")" || fail "/health/ready is not UP"
}

csrf() { awk '$6 == "XSRF-TOKEN" { print $7 }' "$jar" 2>/dev/null || true; }

# GET an API path with the session cookie.
get() { curl -fsS -b "$jar" -c "$jar" "$api$1"; }

# post <expected status> <path> [json]: session cookie and CSRF header; prints the response body.
post() {
  local token code
  token=$(csrf)
  code=$(curl -sS -o "$work/body" -w '%{http_code}' -b "$jar" -c "$jar" -H 'Content-Type: application/json' \
    ${token:+-H "X-XSRF-TOKEN: $token"} -d "${3:-}" "$api$2")
  [ "$code" = "$1" ] || fail "POST $2 answered $code, expected $1: $(cat "$work/body")"
  cat "$work/body"
}

# Status code of a GET with a bearer credential (API key or access token).
bearer_status() { curl -sS -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $1" "$api$2"; }

login() {
  rm -f "$jar"
  post 200 /auth/login "$account}" >/dev/null
  get /me >/dev/null # makes sure the CSRF cookie is set
}

# The ids of everything that was seeded, one per line.
snapshot() {
  local ws path
  get /workspaces | jq -r '.items[] | "workspace \(.id) \(.slug)"' | sort
  for ws in local upgrade; do
    for path in clusters api-keys tokens; do
      get "/workspaces/$ws/$path" | jq -r --arg p "$ws/$path" '.items[] | "\($p) \(.id) \(.name)"' | sort
    done
    get "/workspaces/$ws/audit-events?limit=100" | jq -r --arg p "$ws/audit" '.items[] | "\($p) \(.id)"' | sort
  done
  get /workspaces/upgrade/clusters |
    jq -r '.items[] | select(.name == "with-credentials") | "sasl-user \(.credentialSummary.saslUsername)"'
}

# Checks the audit hash chain of a workspace and prints the number of entries checked.
verify_audit() {
  local result
  result=$(post 200 "/workspaces/$1/audit-events/verification")
  jq -e '.ok and .checked > 0' <<<"$result" >/dev/null || fail "audit chain of '$1' does not verify: $result"
  jq -r .checked <<<"$result"
}

migrations() {
  compose_in "$repo" unused exec -T postgres psql -U streamcore -d streamcore -Atc \
    "select string_agg(version, ',' order by installed_rank), bool_and(success) from flyway_schema_history"
}

account='{"email":"upgrade@example.com","password":"upgrade-check-passphrase"'

git -C "$repo" rev-parse --verify -q "$from^{commit}" >/dev/null || fail "unknown ref '$from' (shallow clone?)"
mkdir "$work/base"
git -C "$repo" archive "$from" | tar -x -C "$work/base"

echo "::: old version: $from ($(git -C "$repo" rev-parse --short "$from^{commit}"))"
start "$work/base" "${UPGRADE_BASE_IMAGE:-}" streamcore/control-plane:upgrade-base

echo "::: seed"
post 201 /auth/register "$account,\"displayName\":\"Upgrade\"}" >/dev/null
login
post 201 /workspaces '{"slug":"upgrade","name":"Upgrade check"}' >/dev/null
post 201 /workspaces/upgrade/clusters '{"name":"plain","bootstrapServers":"kafka:9092"}' >/dev/null
post 201 /workspaces/upgrade/clusters '{"name":"with-credentials","bootstrapServers":"kafka:9092",
  "securityProtocol":"SASL_PLAINTEXT",
  "credentials":{"sasl":{"mechanism":"PLAIN","username":"upgrade-user","password":"upgrade-secret"}}}' >/dev/null
key=$(post 201 /workspaces/upgrade/api-keys '{"name":"upgrade-key","role":"viewer"}' | jq -r .key)
token=$(post 201 /workspaces/upgrade/tokens '{"name":"upgrade-token","role":"viewer"}' | jq -r .token)
for credential in "$key" "$token"; do
  [ "$(bearer_status "$credential" /workspaces/upgrade/clusters)" = 200 ] || fail "a new credential does not work"
done
checked_local=$(verify_audit local)
checked_upgrade=$(verify_audit upgrade)
snapshot >"$work/before"
grep -q '^sasl-user upgrade-user$' "$work/before" || fail "the cluster credentials were not stored"
echo "seeded $(wc -l <"$work/before") records; migrations before: $(migrations)"

echo "::: upgrade to this checkout ($(git -C "$repo" rev-parse --short HEAD) plus any local changes)"
compose_in "$work/base" unused down --remove-orphans # keeps the volumes
start "$repo" "${UPGRADE_CURRENT_IMAGE:-}" streamcore/control-plane:upgrade-current

echo "::: checks"
logs=$(compose_in "$repo" unused logs app)
if grep -E 'FlywayException|FlywayValidateException|Migration .*failed' <<<"$logs"; then
  fail "the log reports a migration error"
fi
after=$(migrations)
[[ $after == *'|t' ]] || fail "a migration is not marked successful: $after"
echo "migrations after: $after"
login
snapshot >"$work/after"
# Everything seeded must still be listed; the upgrade itself and the new login may add audit entries.
missing=$(grep -Fxv -f "$work/after" "$work/before" || true)
[ -z "$missing" ] || fail "missing after the upgrade: $missing"
for credential in "$key" "$token"; do
  [ "$(bearer_status "$credential" /workspaces/upgrade/clusters)" = 200 ] || fail "an old credential stopped working"
done
[ "$(verify_audit local)" -ge "$checked_local" ] || fail "audit entries of 'local' disappeared"
[ "$(verify_audit upgrade)" -ge "$checked_upgrade" ] || fail "audit entries of 'upgrade' disappeared"

echo "upgrade-check: OK ($from -> $(git -C "$repo" rev-parse --short HEAD)): login, API key, access token, listed data and audit chain"
