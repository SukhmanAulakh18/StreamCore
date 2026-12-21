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
