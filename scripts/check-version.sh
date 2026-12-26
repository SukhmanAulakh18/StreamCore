#!/usr/bin/env bash
# Checks that Gradle, the console and the API contract all say the version being released (ADR-0025).
# Usage: scripts/check-version.sh 0.1.0   (the tag without its "v")
set -euo pipefail

version=${1:?usage: check-version.sh <version>}
cd "$(dirname "$0")/.."

if ! [[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-[0-9A-Za-z.-]+)?$ ]]; then
  echo "not a MAJOR.MINOR.PATCH version: $version" >&2
  exit 2
fi

failed=0
check() { # file, found, accepted alternative
  if [[ $2 != "$version" && $2 != "${3:-$version}" ]]; then
    echo "$1 says '$2', expected '$version'" >&2
    failed=1
  fi
}

# The first match only: the top-level "version" of each file.
check gradle.properties "$(sed -n 's/^version=//p' gradle.properties)" "$version-SNAPSHOT"
check console/package.json "$(sed -n 's/^  "version": "\(.*\)",$/\1/p' console/package.json)"
# package-lock.json repeats it: once at the top and once for the root package.
check console/package-lock.json "$(sed -n 's/^  "version": "\(.*\)",$/\1/p' console/package-lock.json)"
check 'console/package-lock.json (root package)' \
  "$(sed -n '/^    "": {$/,/}/s/^      "version": "\(.*\)",$/\1/p' console/package-lock.json)"
check docs/api/openapi.yaml "$(sed -n '/^info:/,/^[a-z]*:$/s/^  version: //p' docs/api/openapi.yaml | head -n 1)"

if ((failed)); then
  exit 1
fi
echo "version $version: Gradle, console and OpenAPI agree"
