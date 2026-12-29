#!/usr/bin/env bash
# Runs once when the codespace is created: makes this codespace's own keyring key and one-time setup token.
# The committed docker-compose.yml key is public, so a stack reachable from the internet must not use it.
set -euo pipefail
cd "$(dirname "$0")"
env_file=.env # ignored by git (.gitignore: .env)
if [[ -s $env_file ]]; then
  echo "$env_file exists; keeping its keyring and setup token."
  exit 0
fi
umask 077
{
  echo "STREAMCORE_KEYRING=codespace-1:$(openssl rand -base64 32)"
  echo "STREAMCORE_SETUP_TOKEN=$(openssl rand -hex 24)"
} > "$env_file"
echo "Made $env_file with a new keyring key and setup token. Back the file up if you store cluster passwords."
