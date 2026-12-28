#!/usr/bin/env bash
# Dynamic security scan (ADR-0024, M9.5): the production Compose stack with test-only internal TLS and throwaway
# secrets, then OWASP ZAP's baseline scan and its API scan of docs/api/openapi.yaml with a personal access token.
#
#   scripts/security-scan.sh                                  # builds the control plane image
#   STREAMCORE_IMAGE=streamcore/control-plane:local scripts/security-scan.sh   # uses an image that exists
#
# Needs Docker, curl, openssl, python3, free ports 80 and 443, and root (or passwordless sudo) for the secret files.
# Reports: build/security/. Exits non-zero on any High finding, on a Medium finding that security/zap-rules.tsv
# does not list with a reason, or on a missing response header.
set -euo pipefail

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
zap_image=zaproxy/zap-stable@sha256:d0fa70b1d435b883ed66ab97f8b50a5406dc75e9fbaeef80a8884293c8f9437c # 2.17.1
# A name with a dot: Java (and so ZAP) sends no SNI for "localhost", and Caddy then has no certificate to offer.
domain=streamcore.test
base=https://$domain
reports=$root/build/security
rules=$root/security/zap-rules.tsv

sudo=()
[[ $(id -u) == 0 ]] || sudo=(sudo)

tmp=$(mktemp -d)
export STREAMCORE_DOMAIN=$domain STREAMCORE_TLS_MODE=internal STREAMCORE_SECRETS_DIR=$tmp/secrets
# Bind Caddy to loopback only: CI runners can run their own proxy on another 127.0.0.x address at port 443.
export STREAMCORE_BIND_ADDRESS=127.0.0.1
export STREAMCORE_ALLOWED_HOSTS=kafka.invalid STREAMCORE_AUTH_REGISTRATION=first-user-only STREAMCORE_OTLP_ENDPOINT=
compose=(docker compose -p streamcore-scan --env-file /dev/null -f "$root/deploy/production/compose.yaml")

cleanup() {
  status=$?
  if ((status != 0)); then
    "${compose[@]}" logs --tail 50 app caddy >&2 2>/dev/null || true
  fi
  "${compose[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
  "${sudo[@]}" rm -rf "$tmp"
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

request() {
  curl --silent --show-error --insecure --noproxy '*' --resolve "$domain:443:127.0.0.1" --resolve "$domain:80:127.0.0.1" \
    --max-time 30 "$@"
}

# Caddy binds 127.0.0.1:80 and 127.0.0.1:443. If something holds those or the wildcard address on these ports, say
# what and wait for it, instead of failing later with "address already in use". Other addresses do not conflict.
ports_free() {
  [[ -z $(ss -Htln '( sport = :80 or sport = :443 )' | awk '$4 ~ /^(127\.0\.0\.1|0\.0\.0\.0|\*|\[::\]):/') ]]
}
for _ in $(seq 60); do
  ports_free && break
  sleep 1
done
if ! ports_free; then
  echo "Ports 80 or 443 are in use:" >&2
  "${sudo[@]}" ss -Htlnp '( sport = :80 or sport = :443 )' >&2 || true
  exit 1
fi

echo "== Starting the production stack"
"${sudo[@]}" env STREAMCORE_SECRETS_DIR="$STREAMCORE_SECRETS_DIR" "$root/deploy/production/init-secrets.sh" >/dev/null
if [[ -n ${STREAMCORE_IMAGE:-} ]]; then
  "${compose[@]}" up -d --wait --no-build
else
  "${compose[@]}" up -d --wait --build
fi
for _ in $(seq 30); do
  request --fail -o /dev/null "$base/health/ready" 2>/dev/null && break
  sleep 1
done

echo "== Creating the first owner and a personal access token"
umask 077
"${sudo[@]}" cat "$STREAMCORE_SECRETS_DIR/setup_token" |
  python3 -I -c 'import json,secrets,sys
print(json.dumps({"email": "scan@example.com", "password": secrets.token_urlsafe(24), "displayName": "Scan",
                  "setupToken": sys.stdin.read()}))' >"$tmp/register.json"
request --fail -c "$tmp/cookies" -H 'Content-Type: application/json' --data-binary @"$tmp/register.json" \
  -o "$tmp/me.json" "$base/api/v1/auth/register"
request --fail -b "$tmp/cookies" -c "$tmp/cookies" -o "$tmp/me.json" "$base/api/v1/me"
ws=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["workspaces"][0]["workspace"]["slug"])' "$tmp/me.json")
awk '$6 == "XSRF-TOKEN" { print "X-XSRF-TOKEN: " $7 }' "$tmp/cookies" >"$tmp/csrf-header"
request --fail -b "$tmp/cookies" -H @"$tmp/csrf-header" -H 'Content-Type: application/json' \
  --data '{"name":"zap","role":"admin","expiresInDays":1}' -o "$tmp/token.json" "$base/api/v1/workspaces/$ws/tokens"
python3 -I -c 'import json,sys
print("Authorization: Bearer " + json.load(open(sys.argv[1]))["token"])' "$tmp/token.json" >"$tmp/auth-header"

echo "== Checking response headers through Caddy"
header_failures=0
expect() { # file, header name, extended regex the value must match
  if ! grep -qiE "^$2: *$3" "$1"; then
    echo "header check failed: ${1##*/}: expected $2 matching $3" >&2
    header_failures=1
  fi
}
absent() {
  if grep -qiE "^$2:" "$1"; then
    echo "header check failed: ${1##*/}: $2 must not be sent" >&2
    header_failures=1
  fi
}
common() {
  expect "$1" Strict-Transport-Security 'max-age=31536000'
  expect "$1" X-Content-Type-Options 'nosniff'
  expect "$1" Referrer-Policy 'no-referrer'
  expect "$1" Content-Security-Policy "default-src"
  expect "$1" Permissions-Policy 'camera=\(\)'
  expect "$1" Cross-Origin-Opener-Policy 'same-origin'
  expect "$1" Cross-Origin-Resource-Policy 'same-origin'
  absent "$1" Server
  absent "$1" Via
}
request -D "$tmp/console.headers" -o "$tmp/index.html" "$base/"
common "$tmp/console.headers"
expect "$tmp/console.headers" Content-Security-Policy "default-src 'self'; script-src 'self'"
asset=$(grep -oE '/assets/[^"]+\.js' "$tmp/index.html" | head -1)
request -D "$tmp/asset.headers" -o /dev/null "$base$asset"
common "$tmp/asset.headers"
request -b "$tmp/cookies" -D "$tmp/session-api.headers" -o /dev/null "$base/api/v1/me"
common "$tmp/session-api.headers"
expect "$tmp/session-api.headers" Cache-Control 'no-store'
request -H @"$tmp/auth-header" -D "$tmp/token-api.headers" -o /dev/null "$base/api/v1/workspaces/$ws"
common "$tmp/token-api.headers"
grep -q '^HTTP/[0-9.]* 200' "$tmp/token-api.headers" || { echo "header check failed: the access token was refused" >&2; exit 1; }
expect "$tmp/token-api.headers" Cache-Control 'no-store'
# Answered by Caddy itself (a body over its limit).
head -c 1100000 /dev/zero | request -D "$tmp/caddy-error.headers" -o /dev/null -X POST --data-binary @- "$base/api/v1/auth/login" || true
common "$tmp/caddy-error.headers"
grep -q '^HTTP/[0-9.]* 413' "$tmp/caddy-error.headers" || { echo "a body over 1 MB was not refused" >&2; exit 1; }
request -D "$tmp/redirect.headers" -o /dev/null "http://$domain/"
expect "$tmp/redirect.headers" Location "https://$domain/"
absent "$tmp/redirect.headers" Server
((header_failures == 0)) || exit 1

echo "== Running ZAP"
chmod 0711 "$tmp"
work=$tmp/zap
mkdir -m 0777 "$work"
cp "$rules" "$work/zap-rules.tsv"
# A cluster for the API scan to work on. The host does not exist, so nothing is ever contacted.
request --fail -H @"$tmp/auth-header" -H 'Content-Type: application/json' \
  --data '{"name":"scan","bootstrapServers":"kafka.invalid:9092"}' -o "$tmp/cluster.json" \
  "$base/api/v1/workspaces/$ws/clusters"
cluster=$(python3 -I -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$tmp/cluster.json")
# The API description with this stack's URL and the real workspace and cluster in the paths, so requests reach the
# handlers. ZAP sends a path parameter's name literally; the two substituted ones become unused query parameters.
python3 -I - "$root/docs/api/openapi.yaml" "$work/openapi.yaml" "$base" "$ws" "$cluster" <<'PY'
import sys
source, target, base, workspace, cluster = sys.argv[1:6]
text = open(source).read()
text = text.replace("- url: http://localhost:8080", "- url: " + base, 1)
for component, name, value in (("Workspace", "ws", workspace), ("ClusterId", "clusterId", cluster)):
    marker = f"    {component}:\n      name: {name}\n      in: path\n      required: true\n"
    if marker not in text:
        sys.exit(f"openapi.yaml: the {component} path parameter moved; update scripts/security-scan.sh")
    text = text.replace(marker, f"    {component}:\n      name: {name}\n      in: query\n      required: false\n", 1)
    text = text.replace("{" + name + "}", value)
open(target, "w").write(text)
PY
# The token goes to ZAP in a properties file, never on a command line.
{
  echo 'replacer.full_list(0).description=access token'
  echo 'replacer.full_list(0).enabled=true'
  echo 'replacer.full_list(0).matchtype=REQ_HEADER'
  echo 'replacer.full_list(0).matchstr=Authorization'
  echo 'replacer.full_list(0).regex=false'
  sed 's/^Authorization: /replacer.full_list(0).replacement=/' "$tmp/auth-header"
} >"$work/replacer.properties"
chmod 0644 "$work"/*

mkdir -p "$reports"
rm -f "${reports:?}"/*
redact() { sed -E 's/sct_[A-Za-z0-9_-]{8,}/sct_***/g'; }
zap() { # log name, script, arguments...
  local log=$1 status=0
  shift
  docker run --rm --network host --add-host "$domain:127.0.0.1" -v "$work:/zap/wrk:rw" "$zap_image" "$@" >"$tmp/$log.log" 2>&1 || status=$?
  redact <"$tmp/$log.log" >"$reports/$log.log"
  grep -E '^(FAIL|WARN)|^FAIL-NEW' "$reports/$log.log" | head -60 || true
  # 0 pass, 2 warnings (-I makes them 0); 1 a FAIL rule; anything else means the scan did not run.
  if ((status != 0 && status != 2)); then
    echo "$1 exited with $status; see $reports/$log.log" >&2
    tail -20 "$reports/$log.log" >&2
    exit 1
  fi
}
zap baseline zap-baseline.py -t "$base" -m 2 -I -c zap-rules.tsv -J baseline.json -r baseline.html -z "-silent"
zap api zap-api-scan.py -t openapi.yaml -f openapi -T 15 -I -c zap-rules.tsv -J api.json -r api.html \
  -z "-silent -configfile /zap/wrk/replacer.properties"
# Only an authenticated request gets a 200 here, and nothing above asks for it: so the scan used the token.
"${compose[@]}" logs --no-log-prefix caddy 2>/dev/null |
  grep "\"uri\":\"/api/v1/workspaces/$ws/audit-events\"" | grep '"status":200' >/dev/null ||
  { echo "the API scan did not authenticate: no 200 for the audit log" >&2; exit 1; }

for name in baseline.json baseline.html api.json api.html; do
  redact <"$work/$name" >"$reports/$name"
done
chmod 0644 "$reports"/*

echo "== Result"
python3 -I - "$rules" "$reports/baseline.json" "$reports/api.json" <<'PY'
import json, sys

listed = {}
for number, line in enumerate(open(sys.argv[1]), 1):
    if not line.strip() or line.startswith("#"):
        continue
    fields = line.rstrip("\n").split("\t")
    if len(fields) < 3 or fields[1] not in ("IGNORE", "WARN") or not fields[2].strip("() "):
        sys.exit(f"zap-rules.tsv:{number}: expected id, IGNORE or WARN, and a reason")
    listed[fields[0]] = fields[2]

failed = False
for path in sys.argv[2:]:
    name = path.rsplit("/", 1)[-1]
    sites = json.load(open(path))["site"]
    if not sites:
        sys.exit(f"{name}: no site was scanned")
    for site in sites:
        for alert in site["alerts"]:
            risk, rule = int(alert["riskcode"]), alert["pluginid"]
            fails = risk >= 3 or (risk == 2 and rule not in listed)
            failed |= fails
            print(f"{name}\t{rule}\t{alert['riskdesc']}\t{alert['count']}\t{alert['name']}"
                  + ("\tlisted" if rule in listed else "") + ("\tFAILS THE SCAN" if fails else ""))
sys.exit(1 if failed else 0)
PY
echo "Security scan passed. Reports: $reports"
