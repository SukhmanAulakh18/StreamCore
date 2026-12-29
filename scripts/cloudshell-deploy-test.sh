#!/usr/bin/env bash
# Argument checks of deploy/terraform/aws/cloudshell-deploy.sh. Everything it could reach (aws, curl, git) is replaced
# by a command that fails the test, and HOME is a throwaway directory, so nothing outside is ever contacted.
set -euo pipefail

script=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/deploy/terraform/aws/cloudshell-deploy.sh
tmp=$(mktemp -d)
trap 'rm -rf "${tmp:?}"' EXIT
mkdir "$tmp/bin" "$tmp/home"
for tool in aws curl git; do
  printf '#!/bin/sh\necho "STUB %s was called" >&2\nexit 99\n' "$tool" >"$tmp/bin/$tool"
  chmod +x "$tmp/bin/$tool"
done

failures=0
expect() { # name, exit status, text the output must contain, arguments...
  local name=$1 want=$2 text=$3 status=0 output
  shift 3
  output=$(HOME=$tmp/home PATH=$tmp/bin:$PATH bash "$script" "$@" 2>&1) || status=$?
  if [[ $status == "$want" && $output == *"$text"* && $output != *STUB* ]]; then
    echo "ok   $name"
  else
    echo "FAIL $name: status $status (want $want), expected '$text' in:" >&2
    echo "$output" >&2
    failures=$((failures + 1))
  fi
}

ok=(--release v1.2.3 --email a@example.com)
commit=0123456789012345678901234567890123456789

expect "--help" 0 "usage: cloudshell-deploy.sh" --help
expect "no arguments" 2 "--release is required"
expect "no email" 2 "--email is required" --release v1.2.3
expect "missing value" 2 "--email needs a value" --release v1.2.3 --email
expect "unknown argument" 2 "unknown argument: --force" "${ok[@]}" --force
expect "a branch as release" 2 "--release must be a version tag" --release main --email a@example.com
expect "ref without build" 2 "--ref needs --build" --ref "$commit" --email a@example.com
expect "a branch as ref" 2 "never a branch" --build --ref main --email a@example.com
expect "a short commit as ref" 2 "never a branch" --build --ref 0123456 --email a@example.com
expect "release and ref" 2 "not both" --build --release v1.2.3 --ref "$commit" --email a@example.com
expect "bad email" 2 "--email is not an address" --release v1.2.3 --email 'a"]@example.com'
expect "bad region" 2 "--region" "${ok[@]}" --region ../x
expect "bad budget" 2 "--budget" "${ok[@]}" --budget 0
expect "x86 instance type" 2 "Graviton" "${ok[@]}" --instance-type t3.small
expect "destroy without state" 1 "nothing to destroy" --destroy

((failures == 0)) || exit 1
