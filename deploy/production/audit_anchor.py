"""Verifies the audit hash chains and writes an anchor of their heads (run by audit-anchor.sh).

stdin: every audit_events row as one JSON object per line, ordered by chain and id.
argv:  the directory of earlier anchor-*.json files, and the new anchor file to write.

The hash scheme is that of the control plane (AuditLog.java, Canonical.java, ADR-0018):
SHA-256(previous hash bytes || canonical JSON). scripts/audit-anchor-check.sh runs this against rows written by
the real application, so a change to the scheme that is not mirrored here fails CI.
"""

import datetime
import hashlib
import json
import pathlib
import re
import sys
from decimal import Decimal


def quote(text):
    # Like Jackson: raw non-ASCII, upper-case hex in \u escapes. The first alternative skips escaped backslashes.
    encoded = json.dumps(text, ensure_ascii=False)
    return re.sub(r"(\\\\)|\\u([0-9a-f]{4})", lambda m: m[1] or "\\u" + m[2].upper(), encoded)


def canonical(value):
    """Object keys sorted at every level (in Java's UTF-16 order), no whitespace."""
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, str):
        return quote(value)
    if isinstance(value, int):
        return str(value)
    if isinstance(value, Decimal):
        return format(value.normalize(), "f")
    if isinstance(value, list):
        return "[" + ",".join(map(canonical, value)) + "]"
    keys = sorted(value, key=lambda k: k.encode("utf-16-be"))
    return "{" + ",".join(quote(k) + ":" + canonical(value[k]) for k in keys) + "}"


HASHED = ("action", "actorId", "actorLabel", "actorType", "at", "chain", "details", "target", "workspaceId")


def row_hash(prev_hex, row):
    text = canonical({k: row[k] for k in HASHED})
    return hashlib.sha256(bytes.fromhex(prev_hex or "") + text.encode("utf-8")).hexdigest()


def main(previous_dir, out):
    # (chain, head id) -> (head hash, row count, anchor file), from every earlier anchor: one forged or bad anchor
    # added later cannot hide what an older one recorded.
    expected = {}
    errors = []
    anchors = sorted(pathlib.Path(previous_dir).glob("anchor-*.json"))
    for path in anchors:
        for chain, head in json.loads(path.read_text(encoding="utf-8"))["chains"].items():
            seen = expected.setdefault((chain, head["headId"]), (head["headHash"], head["entries"], path.name))
            if seen[:2] != (head["headHash"], head["entries"]):
                errors.append(f"anchors {seen[2]} and {path.name} disagree about {chain} row {head['headId']}")

    heads = {}
    broken = set()
    for line in sys.stdin.buffer:
        row = json.loads(line, parse_float=Decimal)
        chain = row["chain"]
        head = heads.get(chain, {"headId": None, "headHash": None, "entries": 0})
        own_chain = "global" if row["workspaceId"] is None else "ws:" + row["workspaceId"]
        if chain not in broken and (
            chain != own_chain or row["prevHash"] != head["headHash"] or row_hash(row["prevHash"], row) != row["hash"]
        ):
            broken.add(chain)
            errors.append(f"{chain}: chain verification failed, first bad row id {row['id']}")
        heads[chain] = {"headId": row["id"], "headHash": row["hash"], "entries": head["entries"] + 1}
        anchored = expected.pop((chain, row["id"]), None)
        if anchored and anchored[:2] != (row["hash"], head["entries"] + 1):
            errors.append(
                f"{chain}: history differs from anchor {anchored[2]} at row id {row['id']}"
                f" (hash {row['hash']}, {head['entries'] + 1} rows; anchored {anchored[0]}, {anchored[1]} rows)"
            )
    for (chain, head_id), (_, _, name) in expected.items():
        errors.append(f"{chain}: row id {head_id}, the head in anchor {name}, is gone")

    if not anchors:
        print("no earlier anchor: this run is the baseline", file=sys.stderr)
    if errors:
        for error in errors[:20]:
            print("AUDIT CHECK FAILED: " + error, file=sys.stderr)
        sys.exit(f"AUDIT CHECK FAILED: {len(errors)} problem(s), {len(anchors)} earlier anchor(s); no anchor written")
    now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    pathlib.Path(out).write_text(
        json.dumps({"version": 1, "at": now, "chains": heads}, sort_keys=True, indent=1) + "\n", encoding="utf-8"
    )
    print(f"{sum(h['entries'] for h in heads.values())} rows in {len(heads)} chains match, {len(anchors)} earlier anchor(s)")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
