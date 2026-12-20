#!/usr/bin/env bash
# Prints one JSON object describing the machine and JVM a benchmark runs on (ADR-0021).
# Usage: scripts/bench-env.sh [benchmark-dir]   (default: the JVM temp dir, normally /tmp)
# Proxy host/port values in JVM options are replaced by "<set>"; nothing else is redacted, so do not put secrets in JVM flags.
set -euo pipefail

dir="${1:-${TMPDIR:-/tmp}}"
root="$(cd "$(dirname "$0")/.." && pwd)"

json_str() { python3 -c 'import json,sys; print(json.dumps(sys.argv[1]))' "$1"; }

redact() {
  # Replace the value of any *proxy*Host/Port/User/Password style system property with <set>.
  sed -E 's/(-D[A-Za-z.]*[Pp]roxy[A-Za-z.]*=)[^ ]+/\1<set>/g; s/(-Dhttp\.nonProxyHosts=)[^ ]+/\1<set>/g'
}

cpu_model="$(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2- | sed 's/^ *//' || true)"
[ -n "$cpu_model" ] || cpu_model="$(lscpu 2>/dev/null | sed -n 's/^Model name: *//p' | head -1)"
cores="$(nproc)"
mem_kb="$(awk '/MemTotal/ {print $2}' /proc/meminfo)"
os="$( (. /etc/os-release 2>/dev/null && echo "${PRETTY_NAME:-unknown}") || echo unknown)"
kernel="$(uname -r)"
java_ver="$(java -version 2>&1 | grep -v '^Picked up' | tr '\n' ';' | sed 's/;$//')"
jto="$(printf '%s' "${JAVA_TOOL_OPTIONS:-}" | redact)"
jo="$(printf '%s' "${_JAVA_OPTIONS:-}" | redact)"
fs_type="$(df -T "$dir" | awk 'NR==2 {print $2}')"
device="$(df -P "$dir" | awk 'NR==2 {print $1}')"
mount_opts="$(findmnt -no OPTIONS -T "$dir" 2>/dev/null || true)"
commit="$(git -C "$root" rev-parse HEAD 2>/dev/null || echo unknown)"
dirty="$(git -C "$root" status --porcelain 2>/dev/null | grep -q . && echo true || echo false)"
virt="$(systemd-detect-virt 2>/dev/null || true)"
[ -n "$virt" ] || virt="$(grep -qi hypervisor /proc/cpuinfo && echo 'hypervisor flag present' || echo none)"
now="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

cat <<EOF
{
  "cpuModel": $(json_str "$cpu_model"),
  "cores": $cores,
  "memoryKiB": $mem_kb,
  "virtualization": $(json_str "$virt"),
  "os": $(json_str "$os"),
  "kernel": $(json_str "$kernel"),
  "java": $(json_str "$java_ver"),
  "JAVA_TOOL_OPTIONS": $(json_str "$jto"),
  "_JAVA_OPTIONS": $(json_str "$jo"),
  "benchmarkDir": $(json_str "$dir"),
  "filesystemType": $(json_str "$fs_type"),
  "device": $(json_str "$device"),
  "mountOptions": $(json_str "$mount_opts"),
  "gitCommit": $(json_str "$commit"),
  "workingTreeDirty": $dirty,
  "date": $(json_str "$now")
}
EOF
