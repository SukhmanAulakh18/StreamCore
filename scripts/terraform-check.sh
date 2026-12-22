#!/usr/bin/env bash
# Static checks for deploy/terraform/aws: format, validate and, if checkov is
# installed, a policy scan. Uses no AWS credentials and never plans or applies.
# Set REQUIRE_CHECKOV=1 (CI should) to fail when checkov is missing.
set -euo pipefail

cd "$(dirname "$0")/../deploy/terraform/aws"

echo "== terraform fmt"
terraform fmt -check -recursive

echo "== terraform init (no backend)"
terraform init -backend=false -input=false -lockfile=readonly

echo "== terraform validate"
terraform validate

echo "== checkov"
if command -v checkov >/dev/null 2>&1; then
  checkov --directory . --framework terraform --compact --quiet --skip-download
elif [[ "${REQUIRE_CHECKOV:-0}" == "1" ]]; then
  echo "checkov is required but not installed" >&2
  exit 1
else
  echo "checkov not installed, policy scan skipped"
fi
