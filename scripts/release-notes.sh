#!/usr/bin/env bash
# Prints the CHANGELOG.md section of one version, without its heading (ADR-0025). Fails if it is missing or empty.
# Usage: scripts/release-notes.sh 0.1.0
set -euo pipefail

version=${1:?usage: release-notes.sh <version>}
cd "$(dirname "$0")/.."

awk -v version="$version" '
  /^## \[/ { if (found) exit; found = index($0, "## [" version "]") == 1; next }
  /^\[[^]]*\]: / { if (found) exit }
  found { if (/[^[:space:]]/) { while (blank > 0) { print ""; blank-- } print; printed = 1 } else if (printed) blank++ }
  END { if (!printed) { print "CHANGELOG.md has no section for " version > "/dev/stderr"; exit 1 } }
' CHANGELOG.md
