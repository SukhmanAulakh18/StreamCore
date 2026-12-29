#!/usr/bin/env bash
# Starts the production stack with the public demo overlay (deploy/production/demo.compose.yaml), test-only internal TLS
# and throwaway secrets, then checks that the first account sees the demo cluster with its topics and consumer groups,
# and that Kafka publishes no port.
#
#   scripts/demo-stack-check.sh                                   # builds the two images if they are absent
#   STREAMCORE_IMAGE=... STREAMCORE_DEMO_IMAGE=... scripts/demo-stack-check.sh
#
# Needs Docker, curl, openssl, python3, free ports 80 and 443, and root (or passwordless sudo) for the secret files.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
domain=streamcore.test
base=https://$domain

sudo=()
[[ $(id -u) == 0 ]] || sudo=(sudo)

tmp=$(mktemp -d)
export STREAMCORE_DOMAIN=$domain STREAMCORE_TLS_MODE=internal STREAMCORE_SECRETS_DIR=$tmp/secrets
export STREAMCORE_BIND_ADDRESS=127.0.0.1 STREAMCORE_AUTH_REGISTRATION=first-user-only
export STREAMCORE_ALLOWED_HOSTS='' STREAMCORE_OTLP_ENDPOINT=''
compose=(docker compose -p streamcore-demo-check --env-file /dev/null
  -f "$root/deploy/production/compose.yaml" -f "$root/deploy/production/demo.compose.yaml")

cleanup() {
  status=$?
  if ((status != 0)); then
    "${compose[@]}" ps >&2 2>/dev/null || true
    "${compose[@]}" logs --tail 50 app kafka demo-producer >&2 2>/dev/null || true
  fi
  "${compose[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
  "${sudo[@]}" rm -rf "$tmp"
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

request() {
  curl --silent --show-error --fail --insecure --noproxy '*' --resolve "$domain:443:127.0.0.1" --max-time 30 "$@"
}

echo "== Starting the production stack with the demo"
"${sudo[@]}" env STREAMCORE_SECRETS_DIR="$STREAMCORE_SECRETS_DIR" "$root/deploy/production/init-secrets.sh" >/dev/null
"${compose[@]}" up -d --wait
for _ in $(seq 30); do
  request -o /dev/null "$base/health/ready" 2>/dev/null && break
  sleep 1
done

echo "== Creating the first owner"
umask 077
"${sudo[@]}" cat "$STREAMCORE_SECRETS_DIR/setup_token" |
  python3 -I -c 'import json,secrets,sys
print(json.dumps({"email": "demo@example.com", "password": secrets.token_urlsafe(24), "displayName": "Demo",
                  "setupToken": sys.stdin.read()}))' >"$tmp/register.json"
request -c "$tmp/cookies" -H 'Content-Type: application/json' --data-binary @"$tmp/register.json" -o "$tmp/me.json" \
  "$base/api/v1/auth/register"
request -b "$tmp/cookies" -o "$tmp/me.json" "$base/api/v1/me"
ws=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["workspaces"][0]["workspace"]["slug"])' "$tmp/me.json")

echo "== The app sees the demo cluster"
request -b "$tmp/cookies" -o "$tmp/clusters.json" "$base/api/v1/workspaces/$ws/clusters"
cluster=$(python3 -I -c 'import json,sys
found = [c["id"] for c in json.load(open(sys.argv[1]))["items"] if c["name"] == "demo-kafka" and c["isSandbox"]]
if not found:
    sys.exit("no sandbox cluster named demo-kafka: " + open(sys.argv[1]).read())
print(found[0])' "$tmp/clusters.json")

# The producer creates its topics and the consumers join a few seconds after start.
seen() { # path under the cluster, expected name
  for _ in $(seq 30); do
    if request -b "$tmp/cookies" -o "$tmp/list.json" "$base/api/v1/workspaces/$ws/clusters/$cluster/$1" &&
      grep -q "\"$2\"" "$tmp/list.json"; then
      echo "$1: $2"
      return 0
    fi
    sleep 2
  done
  echo "$2 did not appear under $1: $(head -c 2000 "$tmp/list.json")" >&2
  return 1
}
seen topics orders
seen topics orders.dlq
seen consumer-groups fulfillment

echo "== Kafka is not reachable from outside"
kafka=$("${compose[@]}" ps -q kafka)
ports=$(docker inspect -f '{{range $p, $b := .NetworkSettings.Ports}}{{range $b}}{{$p}} {{end}}{{end}}' "$kafka")
[[ -z $ports ]] || { echo "Kafka publishes ports: $ports" >&2; exit 1; }
networks=$(docker inspect -f '{{range $n, $_ := .NetworkSettings.Networks}}{{$n}} {{end}}' "$kafka")
[[ $networks == "streamcore-demo-check_demo " ]] || { echo "Kafka is on other networks: $networks" >&2; exit 1; }
[[ $(docker network inspect -f '{{.Internal}}' streamcore-demo-check_demo) == true ]] ||
  { echo "the demo network is not internal" >&2; exit 1; }
echo "Demo stack check passed."
if [[ -n ${DEMO_CHECK_STATS:-} ]]; then
  # For sizing (docs/runbooks/public-demo.md): let the demo run for this many seconds, then print memory use.
  sleep "$DEMO_CHECK_STATS"
  docker stats --no-stream --format '{{.Name}} {{.MemUsage}}' | grep '^streamcore-demo-check'
  for c in $("${compose[@]}" ps -q); do
    docker inspect -f '{{.Name}} oom={{.State.OOMKilled}} restarts={{.RestartCount}}' "$c"
  done
  free -m
fi
