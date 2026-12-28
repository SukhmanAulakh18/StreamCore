#!/usr/bin/env bash
# Generates the secret files of the production stack with openssl (docs/deploy/production.md, "Secrets").
#
#   sudo ./init-secrets.sh             # refuses if any of the files already exists
#   sudo ./init-secrets.sh --missing   # creates only the files that are absent; never touches an existing one
#
# STREAMCORE_SECRETS_DIR (default /opt/streamcore/secrets). Run as root: each file is given to the uid of the
# container that reads it. Nothing is printed except file names.
set -euo pipefail

dir=${STREAMCORE_SECRETS_DIR:-/opt/streamcore/secrets}
missing_only=0
case "${1:-}" in
  "") ;;
  --missing) missing_only=1 ;;
  *) echo "usage: $0 [--missing]" >&2; exit 2 ;;
esac
command -v openssl >/dev/null || { echo "openssl is not installed" >&2; exit 1; }
[[ $(id -u) == 0 ]] || { echo "run as root (the files are given to the containers' users)" >&2; exit 1; }

# name uid gid mode. 10001 is the control plane, 70 postgres, 472 Grafana. The application and owner passwords are
# read by the control plane (as owner) and by the postgres init script (as group 70).
files=(
  "db_bootstrap_password 70 70 0600"
  "db_owner_password 10001 70 0640"
  "db_app_password 10001 70 0640"
  "keyring 10001 10001 0600"
  "grafana_admin_password 472 0 0600"
  "setup_token 10001 10001 0600"
  "oidc_client_secret 10001 10001 0600"
)

if ((!missing_only)); then
  for entry in "${files[@]}"; do
    read -r name _ <<<"$entry"
    if [[ -e $dir/$name ]]; then
      echo "$dir/$name exists; nothing was written. Use --missing to create only the absent files." >&2
      exit 1
    fi
  done
fi

umask 077
install -d -m 0700 "$dir"
for entry in "${files[@]}"; do
  read -r name uid gid mode <<<"$entry"
  target=$dir/$name
  if [[ -e $target ]]; then
    echo "keeping $target"
    continue
  fi
  tmp=$(mktemp "$dir/.new.XXXXXX")
  if [[ $name == keyring ]]; then
    # ADR-0017: one "id:base64key" per line, 32 random bytes, first line is the primary.
    printf 'prod-1:%s\n' "$(openssl rand -base64 32)" >"$tmp"
  elif [[ $name != oidc_client_secret ]]; then
    # oidc_client_secret stays empty: the identity provider issues it, and Compose uses the file only when
    # STREAMCORE_OIDC_CLIENT_SECRET_FILE names it (docs/auth/sso.md).
    printf '%s' "$(openssl rand -hex 32)" >"$tmp"
  fi
  chown "$uid:$gid" "$tmp"
  chmod "$mode" "$tmp"
  mv "$tmp" "$target"
  echo "wrote $target"
done
echo "Back up the keyring separately from the database backups (backup-keyring.sh)."
