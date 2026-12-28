import type { LabRunStatus } from "@/api/types";
import { Badge } from "@/components/ui/badge";

const TONE: Record<LabRunStatus, "neutral" | "accent" | "ok" | "warn" | "danger"> = {
  running: "accent",
  passed: "ok",
  failed: "danger",
  error: "danger",
  cancelled: "warn",
};

export function LabStatusBadge({ status }: { status: LabRunStatus }) {
  return (
    <Badge tone={TONE[status]} dot>
      {status}
    </Badge>
  );
}

/** What a finished run means: with seeded bugs on, a failure is the demonstration working. Null while there is no result. */
export function labVerdict(status: LabRunStatus, seeded: number): { tone: "ok" | "danger"; text: string } | null {
  if (status === "failed") {
    return seeded > 0
      ? { tone: "ok", text: "Failed as expected — the checker caught the seeded bugs." }
      : { tone: "danger", text: "Failed — an invariant broke with no seeded bug on." };
  }
  if (status === "passed") {
    return seeded > 0
      ? { tone: "danger", text: "Passed although seeded bugs were on — the checker did not catch them." }
      : { tone: "ok", text: "Passed — every invariant held, with no seeded bug on." };
  }
  return null;
}

/** Text only. Scalars as they are, anything nested as indented JSON. */
export function fmtValue(v: unknown): string {
  if (v === null) return "null";
  if (typeof v === "string") return v;
  if (typeof v === "number" || typeof v === "boolean") return String(v);
  return JSON.stringify(v, null, 2) ?? String(v);
}

export function isScalar(v: unknown): boolean {
  return v === null || typeof v !== "object";
}
