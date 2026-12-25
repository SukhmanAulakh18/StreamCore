#!/usr/bin/env bash
# Encrypted database backup, run on the host (docs/runbooks/backup-and-restore.md). The host holds only the age
# PUBLIC key, so it cannot decrypt its own backups. The keyring is never part of this archive (backup-keyring.sh).
#
#   pg_dump -Fc (in the postgres container) | age -> $STREAMCORE_BACKUP_DIR -> s3://$BACKUP_BUCKET/$BACKUP_PREFIX
#
# Settings (environment, or /opt/streamcore/deploy.env):
#   STREAMCORE_BACKUP_RECIPIENT_FILE  age public key(s), default /opt/streamcore/backup-recipient.txt
#   STREAMCORE_BACKUP_DIR             local copies, default /opt/streamcore/backups
#   STREAMCORE_BACKUP_KEEP            local copies to keep, default 7
#   STREAMCORE_BACKUP_UPLOAD          s3 (default) or none
#   STREAMCORE_BACKUP_SSE             AES256 (default), aws:kms, or bucket (use the bucket's default encryption)
#   STREAMCORE_STATE_DIR              backup.prom for the BackupStale alert, default /opt/streamcore/state
#   BACKUP_BUCKET, BACKUP_PREFIX, AWS_REGION
#
# The upload runs on the host: containers cannot get the instance's AWS credentials (IMDS hop limit 1).
set -euo pipefail
# shellcheck source=lib.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib.sh"

recipients=${STREAMCORE_BACKUP_RECIPIENT_FILE:-/opt/streamcore/backup-recipient.txt}
dir=${STREAMCORE_BACKUP_DIR:-/opt/streamcore/backups}
keep=${STREAMCORE_BACKUP_KEEP:-7}
upload=${STREAMCORE_BACKUP_UPLOAD:-s3}
sse=${STREAMCORE_BACKUP_SSE:-AES256}
state=${STREAMCORE_STATE_DIR:-/opt/streamcore/state}
metrics=$state/backup.prom
partial=
succeeded=

# record PATTERN LINE...: atomically replaces the metrics matching PATTERN in backup.prom and keeps the others.
# node-exporter (another user) reads the file, hence the modes despite the umask below.
record() {
  local tmp=$state/.backup.prom.$$
  {
    if [[ -f $metrics ]]; then grep -Ev "^($1) " "$metrics" || true; fi
    printf '%s\n' "${@:2}"
  } >"$tmp"
  chmod 0644 "$tmp"
  mv "$tmp" "$metrics"
}

# Any exit before the end is a failed backup: the last success stays as it was.
on_exit() {
  [[ -z $partial ]] || rm -f "$partial"
  [[ -n $succeeded ]] ||
    record streamcore_backup_last_failure_timestamp_seconds \
      "streamcore_backup_last_failure_timestamp_seconds $(date +%s)"
}

install -d -m 0755 "$state"
trap on_exit EXIT

command -v age >/dev/null || die "age is not installed"
[[ -s $recipients ]] || die "no age recipient (public key) in $recipients"
if grep -q 'AGE-SECRET-KEY' "$recipients"; then
  die "$recipients holds a PRIVATE key. Keep it offline; this host needs the public key (age1...) only."
fi
[[ $keep =~ ^[1-9][0-9]*$ ]] || die "STREAMCORE_BACKUP_KEEP must be a positive number"
case $upload in
  s3)
    [[ -n ${BACKUP_BUCKET:-} && -n ${BACKUP_PREFIX:-} ]] || die "BACKUP_BUCKET and BACKUP_PREFIX are required"
    command -v aws >/dev/null || die "the aws CLI is not installed"
    ;;
  none) ;;
  *) die "STREAMCORE_BACKUP_UPLOAD must be s3 or none" ;;
esac

umask 077
install -d -m 0700 "$dir"
exec 9>"$dir/.lock"
flock -n 9 || die "another backup is running"

name=streamcore-$(date -u +%Y%m%dT%H%M%SZ).dump.age
partial=$dir/.$name.partial

# Over the container's local socket as the bootstrap superuser, which sees every row despite row-level security.
compose exec -T postgres pg_dump -Fc -U streamcore -d streamcore | age --encrypt -R "$recipients" -o "$partial"
mv "$partial" "$dir/$name"
size=$(stat -c %s "$dir/$name")
echo "wrote $dir/$name ($size bytes)"

if [[ $upload == s3 ]]; then
  args=()
  [[ $sse == bucket ]] || args+=(--sse "$sse")
  [[ -z ${AWS_REGION:-} ]] || args+=(--region "$AWS_REGION")
  aws s3 cp "${args[@]}" --only-show-errors "$dir/$name" "s3://$BACKUP_BUCKET/${BACKUP_PREFIX%/}/$name"
  echo "uploaded s3://$BACKUP_BUCKET/${BACKUP_PREFIX%/}/$name"
fi

# Retention of the local copies, only after everything above succeeded. The names sort by time.
mapfile -t copies < <(find "$dir" -maxdepth 1 -name 'streamcore-*.dump.age' | sort)
for ((i = 0; i < ${#copies[@]} - keep; i++)); do
  rm -f "${copies[i]}"
  echo "removed ${copies[i]}"
done

record 'streamcore_backup_last_success_timestamp_seconds|streamcore_backup_last_size_bytes' \
  "streamcore_backup_last_success_timestamp_seconds $(date +%s)" \
  "streamcore_backup_last_size_bytes $size"
succeeded=yes
