#!/usr/bin/env bash
# Nightly audit-chain check with an off-host anchor, run on the host (docs/runbooks/audit-chain.md).
#
#   audit_events (psql in the postgres container) -> audit_anchor.py: recompute every chain, compare with every
#   earlier anchor -> anchor-<time>.json in $STREAMCORE_ANCHOR_DIR -> s3://$ANCHOR_BUCKET/$ANCHOR_PREFIX
#
# An anchor holds, per chain, the head row's id and hash and the number of rows: no details, names or secrets.
# No new anchor is written when the check fails. It only reads the database.
#
# Settings (environment, or /opt/streamcore/deploy.env):
#   STREAMCORE_ANCHOR_UPLOAD  s3 (default) or none. none keeps anchors on this host only: whoever controls the host
#                             can rewrite the log and the anchors together
#   STREAMCORE_ANCHOR_DIR     local anchors, default /opt/streamcore/anchors. With s3, the bucket's anchors are the
#                             ones compared against, not these
#   STREAMCORE_STATE_DIR      audit_anchor.prom for the alerts, default /opt/streamcore/state
#   ANCHOR_BUCKET, ANCHOR_PREFIX (default streamcore-anchors), AWS_REGION
#
# The upload runs on the host: containers cannot get the instance's AWS credentials (IMDS hop limit 1).
set -euo pipefail
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck source=lib.sh
. "$here/lib.sh"

dir=${STREAMCORE_ANCHOR_DIR:-/opt/streamcore/anchors}
upload=${STREAMCORE_ANCHOR_UPLOAD:-s3}
prefix=${ANCHOR_PREFIX:-streamcore-anchors}
prefix=${prefix%/}
state=${STREAMCORE_STATE_DIR:-/opt/streamcore/state}
metrics=$state/audit_anchor.prom
work=
succeeded=
checked=0

# write_metrics OK: atomically replaces audit_anchor.prom; a failed run keeps the last success timestamp.
# node-exporter (another user) reads the file, hence the modes despite the umask below.
write_metrics() {
  local tmp=$state/.audit_anchor.prom.$$
  {
    if [[ $1 == 1 ]]; then
      echo "streamcore_audit_anchor_last_success_timestamp_seconds $(date +%s)"
    elif [[ -f $metrics ]]; then
      grep '^streamcore_audit_anchor_last_success_timestamp_seconds ' "$metrics" || true
    fi
    echo "streamcore_audit_anchor_last_run_ok $1"
    echo "streamcore_audit_anchor_workspaces_checked $checked"
  } >"$tmp"
  chmod 0644 "$tmp"
  mv "$tmp" "$metrics"
}

# Any exit before the end is a failed run.
on_exit() {
  [[ -z $work ]] || rm -rf "$work"
  [[ -n $succeeded ]] || write_metrics 0
}

install -d -m 0755 "$state"
umask 077
install -d -m 0700 "$dir"
exec 9>"$dir/.lock"
# Before the trap: a second run must not record a failure over the first one's result.
flock -n 9 || die "another audit anchor check is running"
trap on_exit EXIT
work=$(mktemp -d)

command -v python3 >/dev/null || die "python3 is not installed"
args=()
[[ -z ${AWS_REGION:-} ]] || args+=(--region "$AWS_REGION")
case $upload in
  s3)
    [[ -n ${ANCHOR_BUCKET:-} ]] || die "ANCHOR_BUCKET is required (or STREAMCORE_ANCHOR_UPLOAD=none)"
    command -v aws >/dev/null || die "the aws CLI is not installed"
    previous=$work/previous
    mkdir "$previous"
    aws s3 cp "${args[@]}" --recursive --only-show-errors "s3://$ANCHOR_BUCKET/$prefix/" "$previous/"
    ;;
  none) previous=$dir ;;
  *) die "STREAMCORE_ANCHOR_UPLOAD must be s3 or none" ;;
esac

name=anchor-$(date -u +%Y%m%dT%H%M%SZ)-$$.json
# Over the container's local socket as the bootstrap superuser, which sees every row despite row-level security.
# One statement, so one snapshot of all chains.
compose exec -T postgres psql -U streamcore -d streamcore -qAt -v ON_ERROR_STOP=1 -v FETCH_COUNT=1000 -c "
  select json_build_object('id', id, 'chain', chain, 'workspaceId', workspace_id,
    'at', to_char(at at time zone 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"'),
    'actorType', actor_type, 'actorId', actor_id, 'actorLabel', actor_label, 'action', action, 'target', target,
    'details', details, 'prevHash', encode(prev_hash, 'hex'), 'hash', encode(hash, 'hex'))
  from audit_events order by chain, id" |
  python3 -I "$here/audit_anchor.py" "$previous" "$work/$name"
checked=$(python3 -I -c 'import json,sys; print(sum(c.startswith("ws:") for c in json.load(open(sys.argv[1]))["chains"]))' \
  "$work/$name")

if [[ $upload == s3 ]]; then
  aws s3 cp "${args[@]}" --only-show-errors "$work/$name" "s3://$ANCHOR_BUCKET/$prefix/$name"
  echo "uploaded s3://$ANCHOR_BUCKET/$prefix/$name"
fi
mv "$work/$name" "$dir/$name"
echo "audit chains verified and anchored: $dir/$name ($checked workspaces)"

write_metrics 1
succeeded=yes
