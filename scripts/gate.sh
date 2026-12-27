#!/usr/bin/env bash
# Gate: from a clean checkout, `docker compose up` must give a working console. Starts the stack, waits for
# /health/ready, runs the Playwright gate (sign-up of the first account, Phase 3 topics/lag/redaction checks, Phase 4
# API keys, invites, roles, audit, CSRF, cookies, logout) and prints both timings. Re-runnable against a running stack.
# The stack is left running. Requires Docker with Compose v2 and Node 24.
#
# Optional: E2E_EMAIL / E2E_PASSWORD (the first account), STREAMCORE_URL (default http://127.0.0.1:8080), PLAYWRIGHT_CHROMIUM_PATH (use an installed Chromium).
set -euo pipefail

cd "$(dirname "$0")/.."
url="${STREAMCORE_URL:-http://127.0.0.1:8080}"
start=$SECONDS

docker compose up -d --build --wait

until grep -q '"UP"' <<<"$(curl -fsS "$url/health/ready" 2>/dev/null)"; do
  if (( SECONDS - start > 900 )); then
    echo "gate: /health/ready did not report UP within 15 minutes" >&2
    exit 1
  fi
  sleep 2
done
ready=$(( SECONDS - start ))

cd e2e
npm ci --no-audit --no-fund
if [[ -z "${PLAYWRIGHT_CHROMIUM_PATH:-}" ]]; then
  npx playwright install chromium
fi
STREAMCORE_URL="$url" npx playwright test
passed=$(( SECONDS - start ))

echo
echo "Gate passed."
echo "  start -> /health/ready UP:   ${ready}s"
echo "  start -> gate test passed:   ${passed}s (includes npm ci and the browser install, if any)"
echo "The stack is still running at $url. Clean up with: docker compose down -v"
