#!/usr/bin/env bash
# Tests deploy/production/audit-anchor.sh against the local Compose stack: seeds audit entries through the API,
# anchors them, then tampers with the database as its superuser and expects the check to fail.
#
#   scripts/audit-anchor-check.sh        # uses streamcore/control-plane:local, builds it if missing
#
# Own Compose project, removed with its volumes at the end. Needs Docker, curl, jq, python3 and free ports 8080 and
# 9094: stop a running local stack first. Anchors go to a temporary directory (no S3).
set -euo pipefail

repo=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
export COMPOSE_PROJECT_NAME=streamcore-anchor-check
export STREAMCORE_COMPOSE_FILE=$repo/docker-compose.yml
export STREAMCORE_DEPLOY_ENV=/dev/null
export STREAMCORE_ANCHOR_UPLOAD=none
export STREAMCORE_ANCHOR_DIR=$work/anchors
export STREAMCORE_STATE_DIR=$work/state
api=http://127.0.0.1:8080/api/v1
jar=$work/cookies

compose() { docker compose --project-directory "$repo" -f "$repo/docker-compose.yml" "$@"; }
cleanup() {
  compose down -v --timeout 5 >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT

fail() {
  echo "FAILED: $*" >&2
  exit 1
}

# post <path> [json]: session cookie and CSRF header; prints the response body.
post() {
  local token
  token=$(awk '$6 == "XSRF-TOKEN" { print $7 }' "$jar" 2>/dev/null || true)
  curl -fsS -b "$jar" -c "$jar" -H 'Content-Type: application/json' ${token:+-H "X-XSRF-TOKEN: $token"} \
    -d "${2:-}" "$api$1"
}

# superuser: SQL on stdin, as the database's superuser.
superuser() { compose exec -T postgres psql -U streamcore -d streamcore -qAt -v ON_ERROR_STOP=1; }

# What the application's own verification says about workspace $1: true or false.
app_verifies() { post "/workspaces/$1/audit-events/verification" | jq -r .ok; }

metric() { awk -v m="streamcore_audit_anchor_$1" '$1 == m { print $2 }' "$work/state/audit_anchor.prom"; }

# check <expected exit: ok|fail>
check() {
  local status=ok
  "$repo/deploy/production/audit-anchor.sh" >"$work/out" 2>&1 || status=fail
  sed 's/^/  | /' "$work/out"
  sed 's/^/  prom: /' "$work/state/audit_anchor.prom"
  [ "$status" = "$1" ] || fail "audit-anchor.sh: expected $1, got $status"
  [ "$(metric last_run_ok)" = "$([ "$1" = ok ] && echo 1 || echo 0)" ] || fail "wrong last_run_ok"
}
anchors() { find "$work/anchors" -name 'anchor-*.json' | wc -l; }

echo "::: start"
compose up -d --wait app
account='{"email":"anchor@example.com","password":"anchor-check-passphrase"'
curl -fsS -c "$jar" -H 'Content-Type: application/json' -d "$account,\"displayName\":\"Anchor\"}" \
  "$api/auth/register" >/dev/null
post /auth/login "$account}" >/dev/null
curl -fsS -b "$jar" -c "$jar" "$api/me" >/dev/null # sets the CSRF cookie

echo "::: seed two workspaces, with characters that need JSON escaping"
for ws in alpha beta; do
  post /workspaces "{\"slug\":\"$ws\",\"name\":\"$ws\"}" >/dev/null
  post "/workspaces/$ws/clusters" '{"name":"a/b \"quoted\" \\ é 中 😀","bootstrapServers":"kafka:9092"}' >/dev/null
  post "/workspaces/$ws/api-keys" '{"name":"key <&> é/\\","role":"viewer"}' >/dev/null
  post "/workspaces/$ws/tokens" '{"name":"token","role":"viewer"}' >/dev/null
done
[ "$(app_verifies alpha)" = true ] || fail "the application does not verify the seeded chain"
# A failed login stores the attempted email, which anyone can choose, in the global chain.
curl -sS -o /dev/null -H 'Content-Type: application/json' "$api/auth/login" \
  -d '{"email":"a\u0001\u001f\t\n\"\\\\u00e9/\u007f\u2028\ud83d\ude00@example.com","password":"wrong-passphrase"}'
failed=$(superuser <<<"select count(*) from audit_events where action = 'auth.login_failed' and actor_label ~ '[[:cntrl:]]'")
[ "$failed" = 1 ] || fail "the failed login with control characters was not recorded"

echo "::: a clean database passes, and passes again"
check ok
[ "$(metric workspaces_checked)" -ge 2 ] || fail "fewer than two workspaces checked"
check ok
[ "$(anchors)" = 2 ] || fail "expected two anchors"

echo "::: s3 mode, against a stand-in for the aws CLI that copies to a directory"
mkdir "$work/bin" "$work/bucket"
cat >"$work/bin/aws" <<'STUB'
#!/usr/bin/env bash
# Only "s3 cp [options] SRC DST": s3://anchors/ is the directory $STUB_BUCKET.
args=("$@")
src=${args[-2]/#s3:\/\/anchors/$STUB_BUCKET}
dst=${args[-1]/#s3:\/\/anchors/$STUB_BUCKET}
mkdir -p "$(dirname "$dst")"
if [[ " $* " == *" --recursive "* ]]; then
  mkdir -p "$src" "$dst" && cp -R "$src." "$dst"
else
  cp "$src" "$dst"
fi
STUB
chmod +x "$work/bin/aws"
s3() {
  PATH=$work/bin:$PATH STUB_BUCKET=$work/bucket ANCHOR_BUCKET=anchors STREAMCORE_ANCHOR_UPLOAD=s3 \
    STREAMCORE_ANCHOR_DIR=$work/s3-local "$@"
}
s3 check ok
[ "$(find "$work/bucket" -name 'anchor-*.json' | wc -l)" = 1 ] || fail "no anchor was uploaded"
last_success=$(metric last_success_timestamp_seconds)

alpha=$(superuser <<<"select id from workspaces where slug = 'alpha'")
# The oldest row of alpha's chain that is not its head.
victim=$(superuser <<<"select id from audit_events where chain = 'ws:$alpha' order by id limit 1")

echo "::: one edited row fails chain verification"
superuser <<SQL
alter table audit_events disable trigger user;
update audit_events set details = '{"forged": true}' where id = $victim;
alter table audit_events enable trigger user;
SQL
[ "$(app_verifies alpha)" = false ] || fail "the application accepts the edited row"
check fail
grep -q "chain verification failed, first bad row id $victim" "$work/out" || fail "wrong reason"

echo "::: a rewritten, internally consistent chain fails the anchor comparison"
# Every later hash is recomputed with the real scheme, as an attacker who has the source would.
superuser <<SQL >"$work/rows"
select json_build_object('id', id, 'chain', chain, 'workspaceId', workspace_id,
  'at', to_char(at at time zone 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'), 'actorType', actor_type, 'actorId', actor_id,
  'actorLabel', actor_label, 'action', action, 'target', target, 'details', details,
  'prevHash', encode(prev_hash, 'hex')) from audit_events where chain = 'ws:$alpha' order by id
SQL
{
  echo "alter table audit_events disable trigger user;"
  PYTHONPATH="$repo/deploy/production" python3 -B - "$work/rows" <<'PY'
import json, sys
from audit_anchor import row_hash
prev = None
for line in open(sys.argv[1], "rb"):
    row = json.loads(line)
    digest = row_hash(prev, row)
    link = "null" if prev is None else f"decode('{prev}', 'hex')"
    print(f"update audit_events set prev_hash = {link}, hash = decode('{digest}', 'hex') where id = {row['id']};")
    prev = digest
PY
  echo "alter table audit_events enable trigger user;"
} | superuser
[ "$(app_verifies alpha)" = true ] || fail "the rewritten chain is not internally consistent"
echo "  the application's own verification accepts the rewritten chain"
check fail
grep -q "history differs from anchor" "$work/out" || fail "wrong reason"
! grep -q "chain verification failed" "$work/out" || fail "the rewritten chain should verify"
[ "$(anchors)" = 2 ] || fail "a failed run wrote an anchor"
[ "$(metric last_success_timestamp_seconds)" = "$last_success" ] || fail "a failed run changed the last success"

echo "::: the bucket's anchor still catches it when the host's copies are gone"
rm -rf "$work/s3-local"
s3 check fail
grep -q "history differs from anchor" "$work/out" || fail "wrong reason"

echo "::: removing the newest rows of a chain fails too"
# Start again from a good database state: a fresh anchor directory, baselined on what is there now.
rm -rf "$work/anchors"
check ok
superuser <<SQL
alter table audit_events disable trigger user;
delete from audit_events where id = (select max(id) from audit_events where chain = 'ws:$alpha');
alter table audit_events enable trigger user;
SQL
[ "$(app_verifies alpha)" = true ] || fail "a truncated chain should still verify on its own"
check fail
grep -q "is gone" "$work/out" || fail "wrong reason"

echo "audit anchor check passed"
