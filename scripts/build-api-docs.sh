#!/usr/bin/env bash
# Lints docs/api/openapi.yaml and renders it to one static HTML file with no script, font or other remote resource.
# Usage: scripts/build-api-docs.sh [output.html]    (default build/api-docs/index.html; needs Node 22.13 or newer)
set -euo pipefail
cd "$(dirname "$0")/.."
REDOCLY="@redocly/cli@2.97.0"
out="${1:-build/api-docs/index.html}"
export REDOCLY_TELEMETRY=off REDOCLY_SUPPRESS_UPDATE_NOTICE=true

npx --yes "$REDOCLY" lint docs/api/openapi.yaml
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
npx --yes "$REDOCLY" bundle docs/api/openapi.yaml --ext json -o "$work/openapi.json"
node scripts/render-api-docs.mjs "$work/openapi.json" "$out"
