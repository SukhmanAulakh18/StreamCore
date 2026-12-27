#!/usr/bin/env bash
# Runs the command blocks of docs/quickstart.md, in order, from a fresh clone of the current commit and checks the
# expected results. Browser steps are replaced by the equivalent API calls (docs/api/openapi.yaml). Needs Docker with
# Compose v2, git, curl and jq, and free ports 8080 and 9094. The stack uses its own Compose project and is always
# removed with its volumes. Times printed here are machine time, not a measure of a new user's onboarding.
#
# A block is run when its fence reads: ```bash quickstart <name>
set -euo pipefail

repo=$(cd "$(dirname "$0")/.." && pwd)
page=$repo/docs/quickstart.md
sha=$(git -C "$repo" rev-parse HEAD)
work=$(mktemp -d)
base=http://localhost:8080
api=$base/api/v1
jar=$work/cookies

export COMPOSE_PROJECT_NAME=streamcore-quickstart-check
export NO_PROXY=localhost,127.0.0.1 no_proxy=localhost,127.0.0.1
# The page clones from GitHub; point that URL at this repository without touching any git config file.
export GIT_CONFIG_COUNT=1
export GIT_CONFIG_KEY_0=url.file://$repo.insteadOf
export GIT_CONFIG_VALUE_0=https://github.com/SukhmanAulakh18/StreamCore.git

fail() {
  echo "quickstart-check: FAIL: $*" >&2
  exit 1
}

cleanup() {
  status=$?
  trap - EXIT
  exec >&3 2>&4 # a failing block leaves its output redirected to its log
  if [ "$status" -ne 0 ] && [ -n "${log:-}" ]; then cat "$log" >&2; fi
  if [ -f "$work/StreamCore/docker-compose.yml" ]; then
    cd "$work/StreamCore"
    if [ "$status" -ne 0 ]; then
      docker compose ps -a >&2 || true
      docker compose logs --tail 100 >&2 || true
    fi
    docker compose down -v --remove-orphans >&2 || true
  fi
  rm -rf "$work"
  exit "$status"
}
exec 3>&1 4>&2
trap cleanup EXIT

# Writes each marked block to $work/blocks/<nn>-<name>.
mkdir "$work/blocks"
awk -v dir="$work/blocks" '
  /^```bash quickstart / { n++; out = sprintf("%s/%02d-%s", dir, n, $3); next }
  /^```$/ { out = ""; next }
  out != "" { print > out }
' "$page"
names=$(find "$work/blocks" -type f -printf '%f\n' | sort | cut -d- -f2- | tr '\n' ' ')
[ "$names" = "clone start health allowlist " ] ||
  fail "expected the blocks 'clone start health allowlist' in $page, found '$names'"

# GET an API path with the session cookie.
get() { curl -fsS -b "$jar" "$api$1"; }

# POST JSON with the session cookie and CSRF header; prints the status code, body goes to $work/body.
post() {
  local token
  token=$(awk '$6 == "XSRF-TOKEN" { print $7 }' "$jar" 2>/dev/null || true)
  curl -sS -o "$work/body" -w '%{http_code}' -b "$jar" -c "$jar" -H 'Content-Type: application/json' \
    ${token:+-H "X-XSRF-TOKEN: $token"} -d "${2:-}" "$api$1"
}

# wait_for <description> <command...>: retries for up to 90 seconds.
wait_for() {
  local what=$1 deadline=$((SECONDS + 90))
  shift
  until "$@" >/dev/null 2>&1; do
    [ "$SECONDS" -lt "$deadline" ] || fail "timed out waiting for $what"
    sleep 2
  done
}

demo_topics_have_messages() {
  get "/workspaces/local/clusters/$1/topics" | jq -e '
    [.items[] | select(.messageCount > 0) | .name] as $n
    | ["orders", "payments", "customer-events"] - $n == []'
}

fulfillment_has_lag() {
  get "/workspaces/local/clusters/$demo/consumer-groups" | jq -e '
    ([.items[].groupId] as $g | ["analytics", "billing-service", "fulfillment"] - $g == [])
    and any(.items[]; .groupId == "fulfillment" and .totalLag > 0)'
}

# The console steps of the page (first account, demo cluster), through the API.
browser_steps() {
  grep -q '<div id="root">' <<<"$(curl -fsS "$base/")" || fail "the console page is not served"
  grep -q '<div id="root">' <<<"$(curl -fsS -H 'Accept: text/html' "$base/register")" || fail "the console does not serve /register"
  [ "$(curl -fsS "$api/auth/setup" | jq -r .setupTokenRequired)" = false ] || fail "a setup token is required"

  local account='{"email":"quickstart@example.com","password":"quickstart-check-passphrase"'
  local code
  code=$(post /auth/register "$account,\"displayName\":\"Quickstart\"}")
  [ "$code" = 201 ] || fail "registration answered $code"
  jq -e '.workspaces | length == 1' "$work/body" >/dev/null || fail "the first account has no workspace"
  rm "$jar"
  code=$(post /auth/login "$account}")
  [ "$code" = 200 ] || fail "login answered $code"
  rm -f "$work/body"
  curl -fsS -b "$jar" -c "$jar" "$api/me" >/dev/null # makes sure the CSRF cookie is set

  demo=$(get /workspaces/local/clusters | jq -r '.items[] | select(.name == "local-compose") | .id')
  [ -n "$demo" ] || fail "the cluster local-compose is not registered"
  wait_for "the demo topics to hold messages" demo_topics_have_messages "$demo"
  wait_for "consumer lag on the group fulfillment" fulfillment_has_lag
  echo "demo cluster: topics and consumer lag are visible"

  own='{"name":"own","bootstrapServers":"broker.example.internal:9092"}'
  code=$(post /workspaces/local/clusters "$own")
  [ "$code" = 422 ] || fail "a host outside the allowlist answered $code, expected 422"
}

# After the allowlist block: the reader's host is accepted, and a registered cluster can be tested and read.
# No outside broker exists here, so the bundled one stands in for it.
own_cluster_steps() {
  local code id
  wait_for "the console after the restart" get /me
  code=$(post /workspaces/local/clusters "$own")
  [ "$code" = 201 ] || fail "the allowlisted host answered $code, expected 201"
  code=$(post /workspaces/local/clusters '{"name":"stand-in","bootstrapServers":"kafka:9092"}')
  [ "$code" = 201 ] || fail "registering a cluster answered $code"
  id=$(jq -r .id "$work/body")
  code=$(post "/workspaces/local/clusters/$id/test-connection")
  [ "$code" = 200 ] || fail "test connection answered $code"
  jq -e .ok "$work/body" >/dev/null || fail "test connection reports a failure"
  demo_topics_have_messages "$id" >/dev/null || fail "the registered cluster shows no topics"
  echo "own cluster: allowlist, registration, test connection and topics work"
}

cd "$work"
timings=""
for block in "$work"/blocks/*; do
  name=${block##*-}
  echo "::: block $name"
  cat "$block"
  started=$SECONDS
  # eval keeps the block in this shell, so that "cd" carries over to the next one.
  log=$work/$name.log
  eval "$(cat "$block")" >"$log" 2>&1
  cat "$log"
  timings+="  block $name: $((SECONDS - started)) s"$'\n'
  case $name in
    clone)
      # Use exactly the commit under test, whatever branch the clone checked out.
      git fetch -q origin "$sha"
      git checkout -q "$sha"
      ;;
    health)
      grep -q '"status":"UP"' "$log" || fail "the health check does not report UP"
      grep -q '"version":"' "$log" || fail "the health check reports no version"
      log=
      started=$SECONDS
      browser_steps
      timings+="  account, topics and lag (API): $((SECONDS - started)) s"$'\n'
      ;;
    allowlist)
      own_cluster_steps
      ;;
  esac
done

echo "quickstart-check: OK ($sha)"
printf 'Machine time on this computer, not a user onboarding time:\n%s  total: %s s\n' "$timings" "$SECONDS"
