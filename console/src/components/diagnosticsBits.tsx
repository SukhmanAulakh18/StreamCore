import type { DiagnosticCounts, DiagnosticSeverity, DiagnosticStatus } from "@/api/types";
import { Badge, type BadgeTone } from "@/components/ui/badge";

export const DIAGNOSTIC_POLL_MS = 1500;

/** Most severe first: the order findings are shown in. */
export const SEVERITIES: { id: DiagnosticSeverity; label: string; tone: BadgeTone; count: keyof DiagnosticCounts }[] = [
  { id: "CRITICAL", label: "Critical", tone: "danger", count: "critical" },
  { id: "WARNING", label: "Warning", tone: "warn", count: "warning" },
  { id: "INFO", label: "Info", tone: "neutral", count: "info" },
];

export function DiagnosticStatusBadge({ status }: { status: DiagnosticStatus }) {
  if (status === "RUNNING") {
    return (
      <Badge tone="accent">
        <span aria-hidden className="live-dot size-1.5 shrink-0 rounded-full bg-current" />
        RUNNING
      </Badge>
    );
  }
  return (
    <Badge tone={status === "DONE" ? "ok" : "danger"} dot>
      {status}
    </Badge>
  );
}

export function SeverityCounts({ counts }: { counts: DiagnosticCounts }) {
  const present = SEVERITIES.filter((s) => counts[s.count] > 0);
  if (present.length === 0) return <span className="text-muted">No rule matched</span>;
  return (
    <span className="flex flex-wrap gap-1.5">
      {present.map((s) => (
        <Badge key={s.id} tone={s.tone}>
          <span className="num">{counts[s.count]}</span> {s.label.toLowerCase()}
        </Badge>
      ))}
    </span>
  );
}
