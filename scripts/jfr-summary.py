#!/usr/bin/env python3
"""Summarise a JFR recording: top CPU frames and top allocation sites (ADR-0021).

Usage: scripts/jfr-summary.py recording.jfr [--top N] [--focus PREFIX]

CPU: jdk.ExecutionSample (Java code) and jdk.NativeMethodSample (inside native methods, e.g. read syscalls), each
counted by the top (self) frame, plus the number of samples whose stack contains a frame under PREFIX. Allocation: jdk.ObjectAllocationSample, weighted by sample weight (bytes), grouped by object class and by
the first stack frame under PREFIX (the allocating engine/bench code), falling back to the top frame.
Uses `jfr print`, which ships with the JDK; no dependencies.
"""
import re
import subprocess
import sys
from collections import Counter


def jfr_events(path, event):
    out = subprocess.run(
        ["jfr", "print", "--events", event, "--stack-depth", "64", path],
        capture_output=True, text=True, check=True,
    ).stdout
    for block in out.split(event + " {")[1:]:
        yield block


def frames(block):
    m = re.search(r"stackTrace = \[(.*?)^\s*\]", block, re.S | re.M)
    if not m:
        return []
    result = []
    for line in m.group(1).splitlines():
        line = line.strip()
        if not line or line == "...":
            continue
        result.append(re.sub(r"\s+line:.*$", "", line))
    return result


def pct(n, total):
    return f"{100.0 * n / total:5.1f}%" if total else "  n/a"


def main():
    args = sys.argv[1:]
    top, focus, path = 15, "io.github.sukhmanaulakh18", None
    i = 0
    while i < len(args):
        if args[i] == "--top":
            top = int(args[i + 1]); i += 2
        elif args[i] == "--focus":
            focus = args[i + 1]; i += 2
        else:
            path = args[i]; i += 1
    if not path:
        sys.exit(__doc__)

    # JFR samples a thread running Java code (ExecutionSample) and a thread inside a native method such as a
    # read(2) syscall (NativeMethodSample) separately, so both are reported; native time is not in ExecutionSample.
    for event in ("jdk.ExecutionSample", "jdk.NativeMethodSample"):
        cpu = Counter()
        in_focus = 0
        total = 0
        for b in jfr_events(path, event):
            fs = frames(b)
            if not fs:
                continue
            total += 1
            cpu[fs[0]] += 1
            if any(f.startswith(focus) for f in fs):
                in_focus += 1
        print(f"{event}: {total} samples; stacks containing {focus}*: {in_focus}")
        print(f"Top {top} self frames:")
        for f, n in cpu.most_common(top):
            print(f"  {pct(n, total)}  {n:6d}  {f}")
        print()

    by_class, by_site = Counter(), Counter()
    weight_total = 0
    for b in jfr_events(path, "jdk.ObjectAllocationSample"):
        w = re.search(r"weight = ([\d.]+) (\w+)", b)
        if not w:
            continue
        unit = {"bytes": 1, "kB": 1e3, "MB": 1e6, "GB": 1e9}.get(w.group(2), 1)
        weight = float(w.group(1)) * unit
        cls = re.search(r"objectClass = (\S+)", b)
        fs = frames(b)
        site = next((f for f in fs if f.startswith(focus)), fs[0] if fs else "?")
        weight_total += weight
        by_class[cls.group(1) if cls else "?"] += weight
        by_site[site] += weight
    print(f"\nAllocation samples (jdk.ObjectAllocationSample), total sampled weight {weight_total / 1e6:.1f} MB")
    print(f"Top {top} object classes by sampled weight:")
    for c, w in by_class.most_common(top):
        print(f"  {pct(w, weight_total)}  {w / 1e6:10.1f} MB  {c}")
    print(f"Top {top} allocation sites (first {focus}* frame, else top frame):")
    for s, w in by_site.most_common(top):
        print(f"  {pct(w, weight_total)}  {w / 1e6:10.1f} MB  {s}")


if __name__ == "__main__":
    main()
