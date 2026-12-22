#!/usr/bin/env bash
# The keyring is backed up apart from the database (ADR-0024): a database backup alone cannot decrypt cluster
# credentials, and that is intended. Nothing is ever uploaded by this script.
#
#   sudo ./backup-keyring.sh                                        # prints what to do
#   sudo ./backup-keyring.sh --recipient-file PUB --output FILE     # writes an age-encrypted copy to FILE
#
# Use a different age key than the database backups use, and move FILE to a different place than those backups.
set -euo pipefail

keyring=${STREAMCORE_SECRETS_DIR:-/opt/streamcore/secrets}/keyring
backups=${STREAMCORE_BACKUP_DIR:-/opt/streamcore/backups}
recipients=
output=
while (($#)); do
  case $1 in
    --recipient-file) recipients=${2:-}; shift 2 || exit 2 ;;
    --output) output=${2:-}; shift 2 || exit 2 ;;
    *) echo "usage: $0 [--recipient-file PUB --output FILE]" >&2; exit 2 ;;
  esac
done

if [[ -z $recipients && -z $output ]]; then
  cat <<TEXT
The keyring is $keyring. Without it, the stored cluster credentials in any database backup cannot be read.

Keep one copy outside this host and apart from the database backups, for example in your password manager, or:

  sudo ./backup-keyring.sh --recipient-file /root/keyring-recipient.txt --output /root/keyring.age

and move keyring.age somewhere else (not the backup bucket). Repeat after every key rotation.
TEXT
  exit 0
fi
[[ -n $recipients && -n $output ]] || { echo "--recipient-file and --output go together" >&2; exit 2; }
[[ -r $keyring ]] || { echo "cannot read $keyring (run as root)" >&2; exit 1; }
case $(realpath -m "$output") in
  "$(realpath -m "$backups")"/*) echo "do not keep the keyring next to the database backups" >&2; exit 1 ;;
esac
umask 077
age --encrypt -R "$recipients" -o "$output" "$keyring"
echo "wrote $output"
