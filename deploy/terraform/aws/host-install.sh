#!/usr/bin/env bash
# Runs on the host, sent by cloudshell-deploy.sh through SSM Run Command: installs or updates the stack with the public
# demo, following docs/runbooks/install.md. Safe to run again: secrets are only created when absent.
#
#   host-install.sh <ref> images|build <base64 PEM public key>
#
# The last line of output is TOKEN_ENC=<the setup token, encrypted to the caller's key>, so that the token itself never
# appears in the SSM command history. Everything verbose goes to /var/log/streamcore-install.log.
set -euo pipefail

ref=${1:?usage: host-install.sh <ref> images|build <public key>}
mode=${2:?}
pubkey=${3:?}

export HOME=/root
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)
prod=$root/deploy/production
log=/var/log/streamcore-install.log
umask 077
: >>"$log"

die() {
  echo "$*" >&2
  exit 1
}
run() { # label, command...
  local label=$1
  shift
  echo "== $label"
  "$@" >>"$log" 2>&1 || {
    tail -n 40 "$log" >&2
    die "$label failed (full log on the host: $log)"
  }
}

# shellcheck disable=SC1091
. /opt/streamcore/deploy.env
domain=${DOMAIN_NAME:?/opt/streamcore/deploy.env has no DOMAIN_NAME}

if [[ $mode == images ]]; then
  version=${ref#v}
  images=()
  for name in control-plane demo-producer; do
    image=ghcr.io/sukhmanaulakh18/streamcore-$name
    echo "== Pulling $image:$version"
    docker pull "$image:$version" >>"$log" 2>&1 ||
      die "cannot pull $image:$version. Is $ref released, and is the package public (docs/release.md)? Otherwise run again with --build."
    # Pin what was pulled by digest.
    images+=("$(docker image inspect --format '{{index .RepoDigests 0}}' "$image:$version")")
  done
  app_image=${images[0]}
  demo_image=${images[1]}
elif [[ $mode == build ]]; then
  # The Dockerfiles need BuildKit. Buildx v0.30.1 (linux/arm64), pinned like Compose in user_data.
  if ! docker buildx version >/dev/null 2>&1; then
    buildx_image=docker/buildx-bin@sha256:cc16bd35c1bbdde2c9d4ee08cf33be55b17e6ed2188816292dbde51064105e25
    buildx_sha256=31d012d52d6df68aef4b55db62330967b562811f0de30cdfaa4505f314797c76
    run "Fetching Buildx" docker pull "$buildx_image"
    container=$(docker create "$buildx_image" /buildx)
    tmp=$(mktemp -d)
    docker cp "$container:/buildx" "$tmp/docker-buildx"
    docker rm "$container" >/dev/null
    echo "$buildx_sha256  $tmp/docker-buildx" | sha256sum --check --status || die "the Buildx binary has the wrong digest"
    install -D -m 0755 "$tmp/docker-buildx" /usr/local/lib/docker/cli-plugins/docker-buildx
    rm -rf "${tmp:?}"
  fi
  commit=$(git -C "$root" rev-parse --short=12 HEAD)
  app_image=streamcore/control-plane:$commit
  demo_image=streamcore/demo-producer:$commit
  run "Building the control plane (several minutes)" \
    docker buildx build --load -f "$root/control-plane/Dockerfile" -t "$app_image" "$root"
  run "Building the demo producer" docker buildx build --load -f "$root/demo-producer/Dockerfile" -t "$demo_image" "$root"
else
  die "mode must be images or build"
fi

run "Creating the missing secrets" "$prod/init-secrets.sh" --missing

# Set the keys this script manages and keep any other line the operator added.
env_file=$prod/.env
touch "$env_file"
managed='STREAMCORE_DOMAIN|STREAMCORE_IMAGE|STREAMCORE_DEMO_IMAGE|COMPOSE_FILE|STREAMCORE_SECRETS_DIR'
{
  grep -vE "^($managed)=" "$env_file" || true
  echo "STREAMCORE_DOMAIN=$domain"
  echo "STREAMCORE_IMAGE=$app_image"
  echo "STREAMCORE_DEMO_IMAGE=$demo_image"
  echo "COMPOSE_FILE=compose.yaml:demo.compose.yaml"
  echo "STREAMCORE_SECRETS_DIR=/opt/streamcore/secrets"
} >"$env_file.new"
mv "$env_file.new" "$env_file"

# Containers read configuration from the clone as other users, so it must not keep the restrictive umask.
chmod -R go+rX "$root/deploy"
chmod 600 "$env_file"

cd "$prod"
run "Starting the stack" docker compose up -d --wait --no-build --remove-orphans

echo "== Stack is up"
key=$(mktemp)
printf '%s' "$pubkey" | base64 -d >"$key"
token=$(openssl pkeyutl -encrypt -pubin -inkey "$key" -pkeyopt rsa_padding_mode:oaep -pkeyopt rsa_oaep_md:sha256 \
  -in /opt/streamcore/secrets/setup_token | base64 -w0)
rm -f "${key:?}"
echo "TOKEN_ENC=$token"
